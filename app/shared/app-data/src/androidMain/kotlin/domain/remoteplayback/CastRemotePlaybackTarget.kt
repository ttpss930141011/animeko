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
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.coroutines.CoroutineContext

/**
 * [RemotePlaybackTarget] 的 Google Cast (Chromecast) 实现, 基于 androidx `MediaRouter` 发现设备,
 * 通过 Cast SDK 的 `SessionManager`/`RemoteMediaClient` 建立会话并投放媒体.
 *
 * 线程安全: 按 [RemotePlaybackTarget] 契约要求可从任意线程调用.
 * - 所有 `MediaRouter`/`CastContext`/`SessionManager`/`RemoteMediaClient` 调用必须在主线程执行
 *   (Cast SDK 与 MediaRouter 均非线程安全, 只能从创建它们的 Looper 线程访问), 因此非 suspend 入口用
 *   `scope.launch(Dispatchers.Main.immediate)`, suspend 入口用 `withContext(Dispatchers.Main.immediate)`.
 * - [startDiscovery]/[stopDiscovery] 用 `@Synchronized` 串行化 [discoveryActive] 标志的读改写,
 *   防止并发调用导致 [routerCallback] 被重复添加或遗漏移除 (对齐 DlnaRemotePlaybackTarget 的 discoveryJob 模式).
 * - [load]/[disconnect] 用 [sessionLock] 串行化, 防止两次 load()/disconnect() 交叉执行导致
 *   [pendingSessionListener]/[activeRemoteMediaClient]/[activeProgressListener] 状态错乱.
 *   Cast 会话建立是异步回调驱动的([SessionManagerListener] 在 `router.selectRoute()` 之后才触发),
 *   这部分状态迁移发生在 [sessionLock] 之外, 但因为回调总是在主线程触发, 与本类其余的主线程操作天然串行,
 *   不会产生数据竞争.
 */
class CastRemotePlaybackTarget(
    private val context: Context,
    parentCoroutineContext: CoroutineContext,
) : RemotePlaybackTarget {
    private val scope = CoroutineScope(parentCoroutineContext + SupervisorJob(parentCoroutineContext[Job]))
    private val sessionLock = Mutex() // 串行化 load()/disconnect() 对会话状态的读改写

    private val _devices = MutableStateFlow(emptyList<RemoteDevice>())
    override val devices: StateFlow<List<RemoteDevice>> = _devices.asStateFlow()
    private val _sessionState = MutableStateFlow<RemotePlaybackSessionState>(RemotePlaybackSessionState.Idle)
    override val sessionState: StateFlow<RemotePlaybackSessionState> = _sessionState.asStateFlow()

    // 惰性求值一次即可: GMS 是否可用不会在进程生命周期内变化.
    private val gmsAvailable: Boolean by lazy {
        GoogleApiAvailability.getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }

    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(
            CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID),
        ).build()

    // 稳定的单例回调引用: add/removeCallback 必须传入同一实例, 否则 stopDiscovery 无法真正移除回调 (泄漏).
    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes(router)
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes(router)
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes(router)
    }

    @Volatile private var discoveryActive = false

    // load() 注册后跟随会话全生命周期存活的监听器(不止等待 onSessionStarted): onSessionStartFailed
    // 或 onSessionEnded 触发时会自行从 sessionManager 移除并置空, 使得会话建立后 TV/接收端主动结束会话
    // 时仍能收到回调把状态迁回 Idle. disconnect() 与下一次 load() 的最前面也会防御性地移除它, 避免用户在
    // "连接中"/"已连接" 状态下断开, 或快速切换设备导致监听器重复注册/永久残留.
    @Volatile private var pendingSessionListener: SessionManagerListener<CastSession>? = null

    // 当前投放会话正在使用的 client/progress listener, 用于 play/pause/seek 及 disconnect() 时的清理.
    @Volatile private var activeRemoteMediaClient: RemoteMediaClient? = null
    @Volatile private var activeProgressListener: RemoteMediaClient.ProgressListener? = null

    // 会话建立成功时记录的目标设备快照, 供 load() 的"会话优先"路径判断当前活跃 CastSession 是否属于本次请求
    // 的设备, 见 load() 内注释. 只在主线程内的 load()/onSessionStarted/onSessionEnded/disconnect() 读写,
    // 与 pendingSessionListener 等字段同一并发纪律 (无需额外加锁).
    @Volatile private var lastSessionDevice: RemoteDevice? = null

    private fun publishRoutes(router: MediaRouter) {
        _devices.value = router.routes
            .filter { it.matchesSelector(selector) && !it.isDefault }
            .map { RemoteDevice(it.id, it.name, RemoteDevice.Type.GOOGLE_CAST) }
    }

    /**
     * `CastContext.getSharedInstance(context)` 在 Cast 模块缺失/初始化失败时会抛出 `IllegalStateException`
     * (实践中偶尔也会是其他 RuntimeException), 必须兜住, 否则无 GMS 或 Cast 模块损坏的设备会直接崩溃.
     * 这里的调用是同步的 getter, 不含挂起点, 用 runCatching 是安全的 (不会误吞 CancellationException).
     */
    private fun sharedCastContextOrNull(): CastContext? =
        runCatching { CastContext.getSharedInstance(context) }
            .onFailure { logger.warn(it) { "CastContext unavailable" } }
            .getOrNull()

    @Synchronized
    override fun startDiscovery() {
        if (!gmsAvailable || discoveryActive) return // 无 GMS: devices 恒为空, UI 只会显示 DLNA 设备
        discoveryActive = true
        scope.launch(Dispatchers.Main.immediate) {
            if (sharedCastContextOrNull() == null) { // 初始化失败(如 Cast 模块损坏): 保持 devices 为空, 不崩溃
                discoveryActive = false
                return@launch
            }
            MediaRouter.getInstance(context)
                .addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        }
    }

    @Synchronized
    override fun stopDiscovery() {
        if (!gmsAvailable || !discoveryActive) return
        discoveryActive = false
        scope.launch(Dispatchers.Main.immediate) {
            MediaRouter.getInstance(context).removeCallback(routerCallback)
        }
    }

    override fun supports(device: RemoteDevice) = device.type == RemoteDevice.Type.GOOGLE_CAST

    override suspend fun load(device: RemoteDevice, request: RemoteLoadRequest): Unit = sessionLock.withLock {
        withContext(Dispatchers.Main.immediate) {
            val castContext = sharedCastContextOrNull() ?: run {
                _sessionState.value = RemotePlaybackSessionState.Failed(
                    device, RemotePlaybackSessionState.Failed.ErrorReason.DEVICE_UNREACHABLE,
                )
                return@withContext
            }

            // 会话优先路径: `router.routes` 只在 discovery 运行期间(RemotePlaybackSheet 打开、
            // startDiscovery()/stopDiscovery() 绑定的 DisposableEffect 存活期间)才会被填充; 换集/换源
            // 自动续投发生时 sheet 早已关闭, discovery 未运行, routes 恒为空, 若仍先做下面的 route 查找,
            // 会在触达网络之前就以 DEVICE_UNREACHABLE 瞬间失败(真机现象: 每次自动续投在 6-32ms 内失败,
            // 根本没有到达网络层). 若已存在一个连接到同一设备的活跃 CastSession(典型场景: 上一次 load()
            // 已经建立了会话, 这次只是同一投放会话内的换源/换集续投), 直接复用它的 RemoteMediaClient, 完全
            // 跳过 route 查找与 selectRoute().
            //
            // 用 lastSessionDevice(本类在会话建立成功时记录的 RemoteDevice 快照)判断"是否同一设备", 而不是
            // 比较 `currentSession.castDevice.deviceId`: 后者是 Cast 协议自身的设备 ID, 与 RemoteDevice.id
            // 为 Cast 设备存的 MediaRouter routeId(见 RemoteDevice.id 的 kdoc: "Cast: routeId")是两套不同的
            // 命名空间, 没有已知的安全桥接方式能在不做 route 查找的前提下互相验证 —— 而 route 查找正是这条
            // 路径要绕开的东西. lastSessionDevice 本身就是从上一次(成功)的 route 匹配中得到的同一个
            // RemoteDevice, 直接比较 .id 是同命名空间内的安全比较.
            val currentSession = runCatching { castContext.sessionManager.currentCastSession }.getOrNull()
            if (currentSession != null && currentSession.isConnected && lastSessionDevice?.id == device.id) {
                // 会话已经建立(不是刚 selectRoute() 触发的 onSessionStarted), 不需要再注册新的
                // SessionManagerListener —— 建立这个会话时注册的监听器仍存活(见该字段 kdoc: 跟随会话全
                // 生命周期, 不止等待 onSessionStarted), 会继续负责 onSessionEnded 等后续事件. 关键: 这里
                // 绝不能调用 removePendingSessionListener() —— pendingSessionListener 此刻持有的正是这个
                // 仍存活会话的监听器(不是"上一次 load() 遗留的陈旧回调"), 移除它会让 TV 侧之后主动结束会话时
                // 再也收不到 onSessionEnded, 状态永久卡在 Active/Connecting (且 lastSessionDevice 也不会被
                // 清空, 污染下一次 load() 的判断). 这条路径本身也没有注册新监听器, 没有"pending"需要清理.
                // 状态迁移镜像原有 setResultCallback 处理: Connecting → (loadOn 内部) load → Active 或
                // Failed(LOAD_REJECTED).
                _sessionState.value = RemotePlaybackSessionState.Connecting(device)
                loadOn(currentSession, device, request)
                return@withContext
            }

            // 冷路径(需要重新 selectRoute() 建立新会话): 上一次 load() 若仍在等待回调或旧会话仍存活(如
            // 快速连续切换到不同设备, 上面的会话优先分支因设备不同而不匹配), 先移除避免 SessionManagerListener
            // 重复注册/泄漏. 必须放在这里(会话优先分支之后)而不是方法最前面, 否则会连同上面分支要复用的
            // 会话监听器一起误删.
            removePendingSessionListener()
            val router = MediaRouter.getInstance(context)
            val route = router.routes.firstOrNull { it.id == device.id } ?: run {
                _sessionState.value = RemotePlaybackSessionState.Failed(
                    device, RemotePlaybackSessionState.Failed.ErrorReason.DEVICE_UNREACHABLE,
                )
                return@withContext
            }
            _sessionState.value = RemotePlaybackSessionState.Connecting(device)
            try {
                // `castContext.sessionManager` 在 Cast 模块状态异常时会抛出 IllegalStateException
                // (javap 确认的 SDK 契约), 必须兜住, 否则会直接崩溃并把状态卡在 Connecting.
                val sessionManager = castContext.sessionManager
                val listener = object : SessionManagerListener<CastSession> {
                    override fun onSessionStarted(session: CastSession, sessionId: String) {
                        lastSessionDevice = device
                        loadOn(session, device, request)
                    }
                    override fun onSessionStartFailed(session: CastSession, error: Int) {
                        pendingSessionListener = null
                        sessionManager.removeSessionManagerListener(this, CastSession::class.java)
                        _sessionState.value = RemotePlaybackSessionState.Failed(
                            device, RemotePlaybackSessionState.Failed.ErrorReason.DEVICE_UNREACHABLE,
                        )
                    }
                    // 监听器在会话建立成功后不再移除(区别于旧实现), 而是持续存活到会话结束或 disconnect(),
                    // 这样 TV/接收端主动结束会话时才能收到 onSessionEnded 并把状态迁回 Idle. 若 onSessionEnded
                    // 在 onSessionStarted/onSessionStartFailed 之前触发(会话尚未建立即结束的边界情况), 同样
                    // 需要把 Connecting 迁回 Idle 并自行反注册, 否则状态会永久卡死.
                    override fun onSessionEnded(session: CastSession, error: Int) {
                        pendingSessionListener = null
                        sessionManager.removeSessionManagerListener(this, CastSession::class.java)
                        removeActiveProgressListener()
                        lastSessionDevice = null
                        _sessionState.value = RemotePlaybackSessionState.Idle
                    }
                    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {}
                    override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                    // 有意不处理 onSessionSuspended: 挂起通常是网络抖动等瞬时状况, SDK 可能随后自动
                    // onSessionResumed; 此时强行置 Idle 并摘除 progress listener 反而会造成状态抖动.
                    // 保持当前状态不变, 彻底失联的情况由用户主动 disconnect() 兜底.
                    override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    override fun onSessionStarting(session: CastSession) {}
                    override fun onSessionEnding(session: CastSession) {}
                    override fun onSessionResuming(session: CastSession, sessionId: String) {}
                }
                pendingSessionListener = listener
                sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                router.selectRoute(route)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to start cast session" }
                // 用 removePendingSessionListener() 而非直接置空: addSessionManagerListener() 可能已经
                // 成功执行(异常来自其后的 router.selectRoute()), 仅置空 pendingSessionListener 会让监听器
                // 继续注册在 sessionManager 上却无人持有引用移除它, 之后可能对不相关的会话触发回调.
                removePendingSessionListener()
                _sessionState.value = RemotePlaybackSessionState.Failed(
                    device, RemotePlaybackSessionState.Failed.ErrorReason.DEVICE_UNREACHABLE,
                )
            }
        }
    }

    /** 调用方必须持有 [sessionLock]; 主线程内同步调用, 无需额外加锁. */
    private fun removePendingSessionListener() {
        val listener = pendingSessionListener ?: return
        pendingSessionListener = null
        // sessionManager getter 可能抛出 IllegalStateException(见 load() 内注释), 这里只是尽力清理,
        // 失败也不应阻塞调用方(load()/disconnect() 的主流程).
        runCatching {
            sharedCastContextOrNull()?.sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
        }.onFailure { logger.warn(it) { "Failed to remove pending session listener" } }
    }

    /** 调用方必须持有 [sessionLock]; 主线程内同步调用, 无需额外加锁. */
    private fun removeActiveProgressListener() {
        val client = activeRemoteMediaClient
        val listener = activeProgressListener
        activeRemoteMediaClient = null
        activeProgressListener = null
        if (client != null && listener != null) {
            client.removeProgressListener(listener)
        }
    }

    // 由 SessionManagerListener.onSessionStarted 在主线程同步调用, 不持有 sessionLock(load() 早已返回),
    // 但因主线程串行执行, 与 load()/disconnect() 的主线程分支不会交叉写同一字段.
    private fun loadOn(session: CastSession, device: RemoteDevice, request: RemoteLoadRequest) {
        val client = session.remoteMediaClient ?: run {
            _sessionState.value = RemotePlaybackSessionState.Failed(
                device, RemotePlaybackSessionState.Failed.ErrorReason.LOAD_REJECTED,
            )
            return
        }
        removeActiveProgressListener() // 防止上一次 loadOn() 遗留的 progress listener 叠加
        val mediaInfo = MediaInfo.Builder(request.url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(request.contentType)
            .setMetadata(
                MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                    putString(MediaMetadata.KEY_TITLE, request.title)
                },
            ).build()
        client.load(
            MediaLoadRequestData.Builder()
                .setMediaInfo(mediaInfo)
                .setCurrentTime(request.startPositionMillis)
                .setAutoplay(true)
                .build(),
        ).setResultCallback { result ->
            // 接收端拒绝媒体(如不支持的编码格式)时, ProgressListener 不会有任何回调触发, 若不在这里显式
            // 处理, 状态会永远卡在 Connecting, 设备选择弹窗也会一直禁用所有行且无法恢复.
            // 回调按 Cast SDK 契约在主线程执行(javap 确认 PendingResult.setResultCallback 签名), 与本类
            // 其余主线程操作天然串行, 直接写状态是安全的.
            if (!result.status.isSuccess) {
                removeActiveProgressListener()
                _sessionState.value = RemotePlaybackSessionState.Failed(
                    device, RemotePlaybackSessionState.Failed.ErrorReason.LOAD_REJECTED,
                )
            }
        }
        val progressListener = RemoteMediaClient.ProgressListener { position, duration ->
            _sessionState.value = RemotePlaybackSessionState.Active(
                device = device,
                isPlaying = client.isPlaying,
                positionMillis = position,
                durationMillis = duration.coerceAtLeast(0),
            )
        }
        client.addProgressListener(progressListener, 1000)
        activeRemoteMediaClient = client
        activeProgressListener = progressListener
    }

    // 仅读取 @Volatile activeRemoteMediaClient, 不涉及会话状态迁移, 无需持锁; 实际 SDK 调用仍需切主线程.
    override suspend fun play() {
        withContext(Dispatchers.Main.immediate) { activeRemoteMediaClient?.play() }
    }
    override suspend fun pause() {
        withContext(Dispatchers.Main.immediate) { activeRemoteMediaClient?.pause() }
    }
    override suspend fun seekTo(positionMillis: Long) {
        withContext(Dispatchers.Main.immediate) {
            activeRemoteMediaClient?.seek(MediaSeekOptions.Builder().setPosition(positionMillis).build())
        }
    }

    override suspend fun disconnect(): Unit = sessionLock.withLock {
        withContext(Dispatchers.Main.immediate) {
            // `sessionManager` getter 及 endCurrentSession() 可能抛出 IllegalStateException(见 load() 内
            // 注释), 兜住避免崩溃; 无论成功与否都必须在下面无条件清理本地状态并回到 Idle, 否则异常会让状态
            // 卡在断开前(Connecting/Active), UI 无法恢复.
            runCatching {
                removePendingSessionListener()
                sharedCastContextOrNull()?.sessionManager?.endCurrentSession(true)
            }.onFailure { logger.warn(it) { "Cast disconnect failed" } }
            removeActiveProgressListener()
            lastSessionDevice = null
            _sessionState.value = RemotePlaybackSessionState.Idle
        }
    }

    private companion object {
        private val logger = logger<CastRemotePlaybackTarget>()
    }
}
