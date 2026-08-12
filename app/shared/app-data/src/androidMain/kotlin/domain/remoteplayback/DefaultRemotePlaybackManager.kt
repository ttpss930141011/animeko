/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.him188.ani.app.domain.media.player.data.filenameOrNull
import me.him188.ani.app.domain.media.resolver.EpisodeMetadata
import me.him188.ani.app.domain.media.resolver.MediaResolver
import me.him188.ani.datasources.api.Media
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.SeekableInputMediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.coroutines.CoroutineContext

/**
 * [RemotePlaybackManager] 的 Android 实现: 桥接 [MediaResolver] 解析出的本地/远程媒体数据,
 * 通过 [LanMediaServer] 暴露到局域网, 再交给具体协议的 [RemotePlaybackTarget] (如 DLNA) 投放.
 *
 * 线程安全: 按 [RemotePlaybackManager] 契约要求可从任意线程调用.
 * - [startDiscovery]/[stopDiscovery] 用 `@Synchronized` 串行化, 保证 [multicastLock] 的 acquire/release 配对.
 * - [startCasting]/[disconnect] 用 [sessionLock] 串行化, 保证 [activeTarget]/[openedMediaData]/[managerState] 的读改写一致.
 */
class DefaultRemotePlaybackManager(
    parentCoroutineContext: CoroutineContext,
    private val context: Context,
    private val targets: List<RemotePlaybackTarget>,
    private val server: LanMediaServer,
    private val getMediaResolver: () -> MediaResolver, // MediaResolver 是 Koin factory, 惰性取
    private val upstreamFetcher: UpstreamFetcher,
) : RemotePlaybackManager {
    private val scope = CoroutineScope(parentCoroutineContext + SupervisorJob(parentCoroutineContext[Job]))

    private data class Candidate(
        val media: Media,
        val episode: EpisodeMetadata,
        val resolvedUri: ResolvedMediaUri?,
        val onCastFollowFailed: (() -> Unit)?,
    )
    private val candidate = MutableStateFlow<Candidate?>(null)

    /**
     * 从 [EpisodeMetadata] 派生出跨换源稳定的剧集识别键.
     *
     * [EpisodeMetadata] 本身不带任何跨番剧稳定的 subject/episode ID (仅 `title`/`ep`/`sort` 三个字段),
     * 因此组合 [EpisodeMetadata.sort] 与 [EpisodeMetadata.title]:
     * - [EpisodeMetadata.sort] 是剧集在专辑内的排序序号, 同一集换源/换 media 时保持不变; 但单独使用会
     *   跨番剧碰撞——不同番剧的同一集序号往往相同(例如两部番剧的第 1 集都是 "1"), 这是真机确认的 Bug B2:
     *   同时投放/续投两部不同番剧的第 1 集时, 旧实现会把它们视为同一集.
     * - 叠加 [EpisodeMetadata.title] 缩小碰撞面(不同番剧标题通常不同), 但仍非绝对安全: 残余碰撞风险——
     *   两部番剧标题都为空/相同 (如都是无标题特典) 且 sort 也相同时仍会碰撞. [EpisodeMetadata.ep] (番剧
     *   官方集数) 在特典/OVA 等场景可能缺失 (`null`), 不适合补上第三维度. 真正杜绝碰撞需要 subject/episode
     *   级别的稳定 ID, 目前 [EpisodeMetadata] 不携带, 留作已知的残余风险.
     */
    private fun EpisodeMetadata.episodeKey(): String = "$sort:$title"

    // 串行化 startCasting()/disconnect() 对会话状态(activeTarget/openedMediaData)的读改写
    private val sessionLock = Mutex()
    @Volatile private var activeTarget: RemotePlaybackTarget? = null
    private var openedMediaData: MediaData? = null // 投放会话独立持有, 与本地播放器无关
    private var multicastLock: WifiManager.MulticastLock? = null

    /**
     * 目前投放中的设备/media/剧集识别键, 一起构成 onMediaLoaded 的唯一同步决策点 (见下方用法).
     *
     * @param episodeKey 剧集的跨换源稳定识别键, 见 [EpisodeMetadata.episodeKey].
     * @param failedMediaId 上一次自动续投失败的 mediaId; 非 null 时代表"续投意图仍保留, 但目前处于本机
     *   恢复播放的等待状态" (等价于旧版本口中的"非 Active"), 用于防止选择器重新吐出同一个坏源时无限重试,
     *   也用于换集判断是否要把 TV 拉回旧集. 续投成功后归零, 由 [startCasting] 的成功分支设置.
     */
    private data class ActiveCastInfo(
        val device: RemoteDevice,
        val mediaId: String,
        val episodeKey: String,
        val failedMediaId: String?,
    )

    // 目前投放中的设备/media/剧集, 用于换集/换源自动续投判断. 字段合并成单一快照, 在 startCasting 的成功/
    // 失败分支整体设定, cleanupSessionLocked 视 preserveActiveCastInfo 决定是否整体清空; onMediaLoaded 只做
    // 一次读取 (不持锁, 遵循 activeTarget 同样的 @Volatile 纪律), 避免像旧版本拆成两个独立 @Volatile 字段那样
    // 出现"设备已换但 mediaId 还没更新"之类的撕裂读取.
    @Volatile private var activeCastInfo: ActiveCastInfo? = null

    /** 换集自动续投目前排程/执行中的协程, 与它所针对的目标 mediaId 绑定为同一个快照, 避免撕裂读取. */
    private data class CastFollowSchedule(val job: Job, val targetMediaId: String)

    // 用于对快速连续换集去抖动: 同一目标 mediaId 的续投已在排程/执行中时不重复触发; 目标变了则取消旧的, 让最新
    // 的换集赢 (startCasting 的 CancellationException 分支已负责清理). 仅在 onMediaLoaded 内读写.
    @Volatile private var castFollowJob: CastFollowSchedule? = null

    // manager 自身(而非某个 target)产生的失败, 例如投放前置的 resolve/open 失败. 与 targets 的 sessionState 一并
    // 参与 combine, 使这类失败也能在 UI 可见, 而不是被 catch 吞掉.
    private val managerState = MutableStateFlow<RemotePlaybackSessionState>(RemotePlaybackSessionState.Idle)

    override val isSupported: Boolean get() = true
    override val devices: StateFlow<List<RemoteDevice>> =
        combine(targets.map { it.devices }) { lists -> lists.toList().flatten() }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val sessionState: StateFlow<RemotePlaybackSessionState> =
        combine(listOf(managerState) + targets.map { it.sessionState }) { states ->
            // 优先序: Active > Connecting > 其他非 Idle(如 Failed) > Idle. 避免换集自动续投时,
            // 已断开的旧 target 残留的 Failed 状态掩盖新 target 刚建立的 Active/Connecting.
            states.firstOrNull { it is RemotePlaybackSessionState.Active }
                ?: states.firstOrNull { it is RemotePlaybackSessionState.Connecting }
                ?: states.firstOrNull { it !is RemotePlaybackSessionState.Idle }
                ?: RemotePlaybackSessionState.Idle
        }.stateIn(scope, SharingStarted.Eagerly, RemotePlaybackSessionState.Idle)

    @Synchronized
    override fun startDiscovery() {
        // 幂等: 重复调用不重新获取锁, 避免遗漏 release 造成 multicast lock 泄漏
        if (multicastLock?.isHeld != true) {
            multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("ani-remote-playback").also { it.acquire() }
        }
        targets.forEach { it.startDiscovery() }
    }

    @Synchronized
    override fun stopDiscovery() {
        targets.forEach { it.stopDiscovery() }
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
    }

    override fun onMediaLoaded(
        media: Media,
        episode: EpisodeMetadata,
        resolvedUri: ResolvedMediaUri?,
        onCastFollowFailed: (() -> Unit)?,
    ): Boolean {
        val newCandidate = Candidate(media, episode, resolvedUri, onCastFollowFailed)
        candidate.value = newCandidate
        val newEpisodeKey = episode.episodeKey()

        // 唯一同步决策点: 对 activeCastInfo 做一次快照读取, 不持锁 (与 activeTarget 同纪律), 也不在此之后再读
        // 任何会话状态 (含 sessionState) —— "目前是否 Active" 完全由这次快照的 failedMediaId 是否为 null
        // 推导 (见下), 不需要额外读取 sessionState 这个组合流.
        val info = activeCastInfo ?: return false // 当前没有在投放, 远端不会接管, 本机正常自动播放.
        val isActive = info.failedMediaId == null

        if (info.episodeKey != newEpisodeKey) {
            if (!isActive) {
                // 上一次自动续投已失败 (本机已恢复播放), 使用者在此之后又切换了集数: 不应把 TV 拉回旧集,
                // 清掉续投意图, 让本机正常播放新集.
                activeCastInfo = null
                logger.info { "Follow intent cleared: reason=episode switched after follow failure" }
                return false
            }
            // 仍处于 Active (自上次成功后未曾失败): 换集自动续投, 现有行为不变, 落入下方统一的排程逻辑.
        } else if (media.mediaId == info.mediaId || media.mediaId == info.failedMediaId) {
            // 同一集内: 要么已经在投放这个 media (选源抖动), 要么选择器重新吐出了上一次失败的同一个源
            // (防止无限重试同一个坏源). 两种情形都不需要 (重新) 排程续投, 只依据目前是否仍 Active 决定
            // 这次加载要不要让本机保持暂停.
            return isActive
        }
        // 走到这里: 需要把新 media 续投到 info.device —— 同一集出现了真正没试过的新源, 或换集且原本 Active.

        // 去抖动: 若已有 pending job 瞄准同一个新 mediaId, 直接沿用, 不重复排程 startCasting.
        val pending = castFollowJob
        if (pending != null && pending.targetMediaId == media.mediaId) return true
        // 目标 mediaId 不同 (或没有 pending job): 取消旧的, 最新的续投赢.
        pending?.job?.cancel()

        logger.info { "Cast-follow scheduled: mediaId=${media.mediaId}, device=${info.device.name}" }

        val job = scope.launch {
            // 排程与执行之间, 使用者可能已经主动断开投放 (点了断开连接). 执行前重新检查: 使用者意图优先,
            // 不自动重连. 但 onMediaLoaded 已经因为返回 true 而让本机播放器保持暂停, 跳过续投必须视同
            // "续投失败"唤醒本机播放, 否则本机会永久卡在暂停 (既没有投放也不会自动播放).
            if (activeCastInfo == null) {
                withContext(Dispatchers.Main.immediate) { newCandidate.onCastFollowFailed?.invoke() }
            } else {
                startCastingLocked(info.device, 0, isAutoFollow = true)
                // 陈旧 callback 防护 + 至多一次: 只有当前仍是最新 candidate, 且续投后确实没有成功切到这个
                // media 时才 invoke (CAS 清空引用保证不会被重复调用).
                if (activeCastInfo?.mediaId != media.mediaId &&
                    candidate.compareAndSet(newCandidate, newCandidate.copy(onCastFollowFailed = null))
                ) {
                    withContext(Dispatchers.Main.immediate) { newCandidate.onCastFollowFailed?.invoke() }
                }
            }
        }
        castFollowJob = CastFollowSchedule(job, media.mediaId)
        job.invokeOnCompletion {
            // 仅当 castFollowJob 仍指向这次调度的 job 时才清空, 避免清掉之后换集触发的新 job.
            castFollowJob = castFollowJob?.takeIf { it.job !== job }
        }
        return true
    }

    override fun onMediaCleared() {
        candidate.value = null
    }

    override suspend fun startCasting(device: RemoteDevice, startPositionMillis: Long): Unit =
        startCastingLocked(device, startPositionMillis, isAutoFollow = false)

    private suspend fun startCastingLocked(
        device: RemoteDevice,
        startPositionMillis: Long,
        isAutoFollow: Boolean,
    ): Unit = sessionLock.withLock {
        val target = targets.firstOrNull { it.supports(device) } ?: return@withLock
        val current = candidate.value ?: run {
            logger.warn("startCasting but no media loaded"); return@withLock
        }
        // sessionState 是所有 target.sessionState 用 combine + firstOrNull{!is Idle} 取的; 若切换设备时
        // 不主动断开旧 target, 它残留的非 Idle 状态会一直掩盖新 target 的状态. 主动断开让旧 target 自身状态
        // 归位到 Idle, 从而 unmask 新 target 的状态.
        // 整段(含 resolve/open)都必须包在 try 内: WEB 源重新 resolve 会因 WebView 提取器未附着而抛
        // IllegalStateException, 若逃逸到调用方协程(无 handler)会直接崩溃应用.
        try {
            // 会话复用检测: isAutoFollow 且 activeTarget 正是这次要用的 target(意味着上一次
            // startCastingLocked 是刚成功的, 没有经过 cleanupSessionLocked 把它清空), 且请求的设备与
            // activeCastInfo 记录的活跃设备一致——三个条件同时成立时, 说明这是"仍在同一投放会话内换源/
            // 换集"(真机确认的场景: Active on X -> 切到 Y -> 续投 Y). 此时下面的预清理绝不能断开 target:
            // target.disconnect() (无论是这里的 activeTarget?.let 还是紧接着的 Failed-sweep) 会调用
            // CastRemotePlaybackTarget.disconnect(), 它无条件 endCurrentSession() 并清空
            // lastSessionDevice, 使 load() 的会话优先路径(见该类 load() 内注释)永远判定不到活跃会话,
            // 又退回依赖 MediaRouter discovery 的冷路径——sheet 已关闭, discovery 未运行, 会瞬间以
            // DEVICE_UNREACHABLE 失败, 原样复现本要修的 bug. 因此这三个条件成立时跳过预断开, 并把
            // target 排除在 Failed-sweep 之外, 把断连/复用的决定权完全交给 load() 自己.
            val reuseLiveSession = isAutoFollow &&
                activeTarget === target &&
                activeCastInfo?.device?.id == device.id
            if (!reuseLiveSession) {
                activeTarget?.let { runCatching { it.disconnect() } }
            }
            // 换集/重试 = 归零: 旧的 Failed 不留到新会话; reuseLiveSession 时 target 本身正是要复用会话的
            // 那个, 排除在外(理由同上), 其余仍带 Failed 状态的 target(如另一协议的陈旧失败)照常清理.
            targets.asSequence()
                .filter { !(reuseLiveSession && it === target) }
                .filter { it.sessionState.value is RemotePlaybackSessionState.Failed }
                .forEach { it.disconnect() } // disconnect 已硬化: 不抛、必回 Idle
            // 切设备/重投前清掉旧会话(含 managerState 归位到 Idle), 但不停前台服务: 马上就要重新
            // start() 投放, stopForegroundService=false 避免 stop()/start() 落在同一个前台服务生命周期内
            // 造成"启动义务窗口"被打断 (ForegroundServiceDidNotStartInTimeException). 若服务已在运行,
            // 之后的 start() 只是无害的 intent 重投; 若服务尚未运行, stop() 本来就是 no-op.
            // preserveActiveCastInfo=isAutoFollow: 使用者主动发起的投放 (isAutoFollow=false) 在预清理阶段就
            // 立即清掉陈旧的续投意图, 与旧版本行为一致——若拖到最终结果才清, 期间若有并发的 onMediaLoaded
            // 读到这个陈旧 activeCastInfo(指向另一台设备/另一个 media), 会把新加载的 media 错误地排程续投到
            // 那台旧设备, 形成三方竞态(使用者主动换设备 vs 陈旧续投意图 vs 并发 onMediaLoaded, review 已指出).
            // 自动续投 (isAutoFollow=true) 则保留: 这次尝试最终是否要保留续投意图取决于成功/失败结果 (见下方
            // 两个分支的显式赋值), 预清理阶段不应提前清空——尤其失败重试链中途, activeCastInfo 可能已带着
            // 上一轮失败标记的 failedMediaId, 预清理不得把它连带清空.
            cleanupSessionLocked(stopForegroundService = false, preserveActiveCastInfo = isAutoFollow)
            val (url, contentType) = current.resolvedUri?.let { snapshot ->
                // WEB/在线源: 播放器已经解析出可直接拉流的地址, 直接复用快照, 不再重新 resolve/open
                // (那会命中未附着的 WebView 提取器而抛异常). openedMediaData 保持 null, 无需清理.
                val isHls = snapshot.uri.substringBefore('?').endsWith(".m3u8")
                val ct = if (isHls) {
                    "application/vnd.apple.mpegurl"
                } else {
                    // WEB 源无法从 URL 判断容器时按 mp4 处理, Cast 默认 receiver 不支持 mkv
                    contentTypeForFilename(snapshot.uri.substringBefore('?').substringAfterLast('/'), default = "video/mp4")
                }
                val resolvedUrl = if (snapshot.headers.isEmpty() && !isHls) {
                    snapshot.uri
                } else {
                    server.serve(LanMediaServer.Item.Proxy(snapshot.uri, snapshot.headers, upstreamFetcher))
                }
                resolvedUrl to ct
            } ?: run {
                // BT/本地源: 没有可复用的快照, 走原有的重新 resolve 流程.
                val provider = getMediaResolver().resolve(current.media, current.episode)
                val data = provider.open(scope)
                openedMediaData = data
                when (data) {
                    is SeekableInputMediaData -> {
                        // originalTitle 是番剧发布标题, 不是真实文件名; 优先用实际文件名推断扩展名,
                        // 否则回退标题(几乎总会落到 mkv 默认值, 但仍优于无值).
                        val filename = data.filenameOrNull ?: current.media.originalTitle
                        val ct = contentTypeForFilename(filename)
                        server.serve(
                            LanMediaServer.Item.Stream(
                                length = data.fileLength() ?: 0L,
                                contentTypeValue = ct,
                                open = { data.createInput(Dispatchers.IO).asByteSource() },
                            ),
                        ) to ct
                    }

                    is UriMediaData -> {
                        val isHls = data.uri.substringBefore('?').endsWith(".m3u8")
                        if (data.headers.isEmpty() && !isHls) {
                            data.uri to "video/mp4"
                        } else {
                            server.serve(LanMediaServer.Item.Proxy(data.uri, data.headers, upstreamFetcher)) to
                                (if (isHls) "application/vnd.apple.mpegurl" else "video/mp4")
                        }
                    }
                    // MediaData is sealed with only these two subtypes (compiler-verified exhaustive `when`);
                    // a future third subtype will fail this `when` at compile time, forcing an explicit decision here.
                }
            }
            RemotePlaybackForegroundService.start(context)
            activeTarget = target
            target.load(device, RemoteLoadRequest(url, contentType, current.episode.title, startPositionMillis))
            // target.load() 失败(设备不可达/拒绝加载)时只置 Failed 状态而不抛异常, 需要在此显式检测并清理;
            // 加载成功后设备侧的后续失败(如遥控器关闭电视)不在此处自动清理, 交由 UI 断开连接处理, 保持修复最小化.
            if (target.sessionState.value is RemotePlaybackSessionState.Failed) {
                val reason = (target.sessionState.value as RemotePlaybackSessionState.Failed).reason
                logger.warn {
                    "startCasting failed: mediaId=${current.media.mediaId}, device=${device.name}, " +
                        "reason=$reason, isFollow=$isAutoFollow"
                }
                if (isAutoFollow) {
                    onCastFollowFailedLocked(current.media.mediaId, current.episode.episodeKey())
                } else {
                    // 使用者主动投放失败: 没有活跃会话需要保活, 也没有可保留的续投意图.
                    if (activeCastInfo != null) logger.info { "Follow intent cleared: reason=cast failed" }
                    cleanupSessionLocked(stopForegroundService = true, preserveActiveCastInfo = false)
                }
            } else {
                logger.info { "Casting active: mediaId=${current.media.mediaId}, device=${device.name}" }
                // 记录本次成功投放的 media/device/剧集 快照, 供换集/换源自动续投判断"识别键是否真的改变";
                // failedMediaId 归零——续投成功即视为上一次失败的意图已兑现, 不再需要防同源重试.
                activeCastInfo = ActiveCastInfo(
                    device, current.media.mediaId, current.episode.episodeKey(), failedMediaId = null,
                )
            }
        } catch (e: CancellationException) {
            // 投放过程中被取消 (如 sheet 在连接中被关闭, 或续投被更晚到达的新源抢占) 也必须清理会话资源,
            // 否则前台服务/局域网 server/activeTarget 会泄漏.
            // isAutoFollow=true (自动续投尝试被取消, 典型场景: onMediaLoaded 里更新的换集/换源到达, 对旧
            // mediaId 的 pending/in-flight job 调用 pending.job.cancel() 抢占): 这次取消不代表续投意图本身
            // 失效, 只是有更新的调度者(新 job)接管了它——必须 preserveActiveCastInfo=true, 否则这里把
            // activeCastInfo 提前清空, 而新 job 的 precheck(`if (activeCastInfo == null)`, onMediaLoaded)
            // 不持锁、可能恰好在这次清空之后、新 job 自己进入 startCastingLocked(isAutoFollow=true) 之前读到 null, 误判成
            // "续投意图已消失"而直接放弃, 从未真正尝试新源(TOCTOU: 旧 job 的取消清理与新 job 的 precheck
            // 在锁外交错). 新 job 随后会在自己的 startCastingLocked 里按同一套成功/失败分支重新决定
            // activeCastInfo 的去留, 这里不清反而是把决定权正确地交还给它.
            // isAutoFollow=false (使用者主动取消, 如 sheet 在连接中被关闭): 没有"更新的调度者"接盘, 维持
            // 既有的全清行为.
            if (!isAutoFollow && activeCastInfo != null) logger.info { "Follow intent cleared: reason=cast cancelled" }
            cleanupSessionLocked(stopForegroundService = true, preserveActiveCastInfo = isAutoFollow)
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "startCasting failed, cleaning up session" }
            if (isAutoFollow) {
                onCastFollowFailedLocked(current.media.mediaId, current.episode.episodeKey())
            } else {
                if (activeCastInfo != null) logger.info { "Follow intent cleared: reason=cast error" }
                cleanupSessionLocked(stopForegroundService = true, preserveActiveCastInfo = false)
            }
            managerState.value =
                RemotePlaybackSessionState.Failed(device, RemotePlaybackSessionState.Failed.ErrorReason.MEDIA_NOT_READY)
        }
    }

    /**
     * 调用方必须持有 [sessionLock]. 自动续投失败的统一收尾: 清理本次会话资源 (openedMediaData/FGS, 与使用者
     * 主动投放失败同一套参数), 但保留 [activeCastInfo] 并标记 [ActiveCastInfo.failedMediaId], 让之后到达的
     * 新源仍可续投——真机 root cause: 换源抖动时第一个坏源若清空意图, 后续好源到达时不会再续投.
     *
     * 同时把 [ActiveCastInfo.episodeKey] 更新为本次尝试所属剧集的 [attemptedEpisodeKey]: 若不更新,
     * activeCastInfo.episodeKey 会停留在触发这次续投之前的旧剧集——真机确认的 Bug B: Active on 剧集 X ->
     * 切到剧集 Y -> 续投 Y 失败后, activeCastInfo.episodeKey 仍是 X; 之后剧集 Y 内再换源, [onMediaLoaded]
     * 会拿 Y 的 key 与陈旧的 X 比较, 误判为"又换集了"并直接清空续投意图 (见 [onMediaLoaded] 里
     * `info.episodeKey != newEpisodeKey` 分支的 `!isActive` 早退), 导致 Y 剩下的源永远不会被续投.
     */
    private fun onCastFollowFailedLocked(failedMediaId: String, attemptedEpisodeKey: String) {
        cleanupSessionLocked(stopForegroundService = true, preserveActiveCastInfo = true)
        activeCastInfo = activeCastInfo?.copy(episodeKey = attemptedEpisodeKey, failedMediaId = failedMediaId)
        logger.warn {
            "Cast-follow failed, resuming local playback; keeping follow intent for episode=$attemptedEpisodeKey"
        }
    }

    // 仅读取 @Volatile activeTarget, 不涉及会话状态迁移, 无需持锁
    override suspend fun play() { activeTarget?.play() }
    override suspend fun pause() { activeTarget?.pause() }
    override suspend fun seekTo(positionMillis: Long) { activeTarget?.seekTo(positionMillis) }

    override suspend fun disconnect(): Unit = sessionLock.withLock {
        activeTarget?.disconnect()
        // 用户主动断开: 没有后续的重新 start(), 必须停前台服务, 也不再保留续投意图——照旧清意图.
        if (activeCastInfo != null) logger.info { "Follow intent cleared: reason=user disconnect" }
        cleanupSessionLocked(stopForegroundService = true, preserveActiveCastInfo = false)
    }

    /**
     * 调用方必须持有 [sessionLock].
     *
     * @param stopForegroundService 是否停止 [RemotePlaybackForegroundService]. 每个调用点都必须显式决定
     * (无默认值), 避免遗漏思考: `startCasting()` 入口清理旧会话时会在同一次调用里紧接着重新 start(),
     * 传 false 让服务在两者之间保持存活, 防止 stop()/start() 落在系统的 startForeground 履约窗口内造成
     * [android.app.ForegroundServiceDidNotStartInTimeException]; 其余所有收尾路径(加载失败/取消/异常/
     * 用户断开)之后都不会再有 start(), 必须传 true 真正释放前台服务.
     * @param preserveActiveCastInfo 是否保留 [activeCastInfo] (续投意图). 每个调用点也必须显式决定, 原则是
     * "谁在续投链路上, 谁保留": 自动续投相关路径 (`startCastingLocked` 入口的预清理、取消、以及续投失败的
     * [onCastFollowFailedLocked]) 在 `isAutoFollow=true` 时统一传 true, 只清理会话资源而不清意图——取消场景
     * 尤其重要: 一次自动续投尝试被更新的续投请求取消 (latest-wins 抢占) 不代表续投意图失效, 只是换了个新
     * job 接盘, 若这里连带清空, 新 job 不持锁的 precheck (`onMediaLoaded` 里的 `activeCastInfo == null`)
     * 可能读到误判成"意图已消失"而直接放弃 (见调用点注释); 失败分支会随后由 [onCastFollowFailedLocked]
     * 显式标记 [ActiveCastInfo.failedMediaId], 成功分支会整体覆写 [activeCastInfo]. 其余路径 (使用者主动
     * 发起投放的预清理/失败/取消/异常, 以及主动断开 [disconnect]) 统一传 false: 用户操作没有"更新的调度者"
     * 接盘, 应立即清空陈旧意图, 避免它误导并发的 [onMediaLoaded] 调用.
     */
    private fun cleanupSessionLocked(stopForegroundService: Boolean, preserveActiveCastInfo: Boolean) {
        activeTarget = null
        if (!preserveActiveCastInfo) {
            activeCastInfo = null
        }
        server.removeAll()
        openedMediaData?.let { runCatching { it.close() } }
        openedMediaData = null
        if (stopForegroundService) {
            RemotePlaybackForegroundService.stop(context)
        }
        // 归位 manager 自身的失败状态: 无论是投放前清理旧会话(startCasting 开头)还是用户主动 disconnect(),
        // 陈旧的 Failed 都不应继续掩盖后续的正常状态.
        managerState.value = RemotePlaybackSessionState.Idle
    }

    private fun contentTypeForFilename(name: String, default: String = "video/x-matroska"): String = when (name.substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        else -> default // BT 番剧绝大多数是 mkv
    }

    private companion object {
        private val logger = logger<DefaultRemotePlaybackManager>()
    }
}
