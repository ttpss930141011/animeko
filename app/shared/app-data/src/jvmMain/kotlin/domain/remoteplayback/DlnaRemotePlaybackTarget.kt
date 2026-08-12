/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.coroutines.CoroutineContext

class DlnaRemotePlaybackTarget(
    parentCoroutineContext: CoroutineContext,
    private val discoverer: SsdpSearch,
    private val fetchDescription: suspend (location: String) -> String?,
    private val avTransport: AvTransportClient,
) : RemotePlaybackTarget {
    private val scope = CoroutineScope(parentCoroutineContext + SupervisorJob(parentCoroutineContext[Job]))
    private val controlUrls = java.util.concurrent.ConcurrentHashMap<String, String>() // deviceId(usn) -> controlUrl; load() 会从 UI 协程读
    private val sessionLock = Mutex() // 串行化 load()/disconnect() 对会话状态(pollJob/activeControlUrl)的读改写
    @Volatile private var discoveryJob: Job? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var activeControlUrl: String? = null

    // deviceId(usn) -> controlUrl, 最近一次成功 load() 后缓存. 换集/换源自动续投发生时 RemotePlaybackSheet
    // 早已关闭, startDiscovery()/stopDiscovery() 未运行, controlUrls 不再刷新, 若该设备恰好从 SSDP 的
    // 5 秒周期广播中掉出过一轮(真机常见), controlUrls[device.id] 会 miss 并瞬间以 DEVICE_UNREACHABLE 失败,
    // 即便设备实际仍在同一网络地址上可达. 用这个缓存兜底: 仍在同一续投会话内时, 设备地址不太可能变化.
    @Volatile private var lastSessionControlUrl: Pair<String, String>? = null

    private val _devices = MutableStateFlow(emptyList<RemoteDevice>())
    override val devices: StateFlow<List<RemoteDevice>> = _devices.asStateFlow()
    private val _sessionState = MutableStateFlow<RemotePlaybackSessionState>(RemotePlaybackSessionState.Idle)
    override val sessionState: StateFlow<RemotePlaybackSessionState> = _sessionState.asStateFlow()

    @Synchronized
    override fun startDiscovery() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch {
            while (true) {
                try {
                    val found = discoverer.search().mapNotNull { result ->
                        val xml = fetchDescription(result.location) ?: return@mapNotNull null
                        UpnpDeviceDescriptionParser.parseOrNull(xml, result.location, result.usn)
                    }
                    for (d in found) controlUrls[d.usn] = d.controlUrl
                    _devices.value = found.map { RemoteDevice(it.usn, it.friendlyName, RemoteDevice.Type.DLNA) }
                } catch (e: CancellationException) {
                    // sheet 关闭时 stopDiscovery() 取消这个循环: 这是正常的生命周期收尾, 不是发现失败,
                    // 不应记 warn 噪音 (旧版本用 runCatching 会把它当普通异常连全堆栈一起打一次 WARN).
                    throw e
                } catch (e: Exception) {
                    logger.warn("DLNA discovery round failed", e)
                }
                delay(5000)
            }
        }
    }
    @Synchronized
    override fun stopDiscovery() {
        discoveryJob?.cancel(); discoveryJob = null
    }
    override fun supports(device: RemoteDevice) = device.type == RemoteDevice.Type.DLNA

    override suspend fun load(device: RemoteDevice, request: RemoteLoadRequest): Unit = sessionLock.withLock {
        // 优先用本轮 discovery 查到的最新 controlUrl; miss 时(discovery 未运行或该设备刚好掉出了一轮
        // SSDP 广播周期, 见 lastSessionControlUrl 字段注释)退而用上一次成功连接同一设备时缓存的 controlUrl,
        // 都 miss 才真正判定不可达.
        val controlUrl = controlUrls[device.id]
            ?: lastSessionControlUrl?.takeIf { it.first == device.id }?.second
            ?: run {
                _sessionState.value = RemotePlaybackSessionState.Failed(
                    device, RemotePlaybackSessionState.Failed.ErrorReason.DEVICE_UNREACHABLE,
                )
                return@withLock
            }
        _sessionState.value = RemotePlaybackSessionState.Connecting(device)
        try {
            avTransport.setAvTransportUri(
                controlUrl, request.url,
                DidlLite.videoItem(request.title, request.url, request.contentType),
            )
            avTransport.play(controlUrl)
            if (request.startPositionMillis > 0) {
                // 部分电视要求 PLAYING 后才能 seek; 简单等一拍再 seek, 失败不致命
                delay(1000)
                runCatching { avTransport.seek(controlUrl, request.startPositionMillis) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "DLNA load failed" }
            _sessionState.value = RemotePlaybackSessionState.Failed(
                device, RemotePlaybackSessionState.Failed.ErrorReason.LOAD_REJECTED,
            )
            return@withLock
        }
        lastSessionControlUrl = device.id to controlUrl
        activeControlUrl = controlUrl
        // 确保上一个 poll 循环彻底停止(不再写 _sessionState)后再启动新的, 避免旧循环的迟到写入覆盖新状态
        pollJob?.cancelAndJoin()
        startPolling(device, controlUrl)
    }

    private fun startPolling(device: RemoteDevice, controlUrl: String) {
        pollJob = scope.launch {
            while (true) {
                delay(1000)
                val transportState = runCatching { avTransport.getTransportState(controlUrl) }.getOrNull()
                val position = runCatching { avTransport.getPositionInfo(controlUrl) }.getOrNull()
                _sessionState.value = RemotePlaybackSessionState.Active(
                    device = device,
                    isPlaying = transportState == "PLAYING" || transportState == "TRANSITIONING",
                    positionMillis = position?.positionMillis ?: 0,
                    durationMillis = position?.durationMillis ?: 0,
                )
            }
        }
    }

    // 仅读取 @Volatile activeControlUrl, 不涉及 pollJob/session 状态迁移, 无需持锁
    override suspend fun play() { activeControlUrl?.let { runCatching { avTransport.play(it) } } }
    override suspend fun pause() { activeControlUrl?.let { runCatching { avTransport.pause(it) } } }
    override suspend fun seekTo(positionMillis: Long) {
        activeControlUrl?.let { runCatching { avTransport.seek(it, positionMillis) } }
    }
    override suspend fun disconnect(): Unit = sessionLock.withLock {
        // 必须先等待 poll 循环真正退出, 再发送 Stop 与写 Idle; 否则一次迟到的轮询迭代可能在
        // Idle 之后又写回 Active, 留下过期的 "已连接" 状态.
        pollJob?.cancelAndJoin()
        pollJob = null
        activeControlUrl?.let { runCatching { avTransport.stop(it) } }
        activeControlUrl = null
        _sessionState.value = RemotePlaybackSessionState.Idle
    }

    private companion object {
        private val logger = logger<DlnaRemotePlaybackTarget>()
    }
}
