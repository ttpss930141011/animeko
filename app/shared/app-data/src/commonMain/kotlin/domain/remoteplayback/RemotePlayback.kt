/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.him188.ani.app.domain.media.resolver.EpisodeMetadata
import me.him188.ani.datasources.api.Media

data class RemoteDevice(
    val id: String,          // DLNA: USN; Cast: routeId
    val name: String,
    val type: Type,
) {
    enum class Type { DLNA, GOOGLE_CAST }
}

data class RemoteLoadRequest(
    val url: String,
    val contentType: String, // e.g. "video/x-matroska"
    val title: String,
    val startPositionMillis: Long,
)

/** 播放器已解析出的可直接拉流地址快照 (WEB/在线源). 纯数据, 无所有权问题. */
data class ResolvedMediaUri(val uri: String, val headers: Map<String, String>)

sealed class RemotePlaybackSessionState {
    data object Idle : RemotePlaybackSessionState()
    data class Connecting(val device: RemoteDevice) : RemotePlaybackSessionState()
    data class Active(
        val device: RemoteDevice,
        val isPlaying: Boolean,
        val positionMillis: Long,
        val durationMillis: Long, // 未知时为 0
    ) : RemotePlaybackSessionState()
    data class Failed(val device: RemoteDevice, val reason: ErrorReason) : RemotePlaybackSessionState() {
        enum class ErrorReason { DEVICE_UNREACHABLE, LOAD_REJECTED, MEDIA_NOT_READY }
    }
}

/** 单一协议后端 (DLNA / Cast) 的 SPI. 实现必须线程安全. */
interface RemotePlaybackTarget {
    val devices: StateFlow<List<RemoteDevice>>
    val sessionState: StateFlow<RemotePlaybackSessionState>
    fun startDiscovery()
    fun stopDiscovery()
    fun supports(device: RemoteDevice): Boolean
    suspend fun load(device: RemoteDevice, request: RemoteLoadRequest)
    suspend fun play()
    suspend fun pause()
    suspend fun seekTo(positionMillis: Long)
    suspend fun disconnect()
}

/** UI 与 PlayerSession 的唯一入口. */
interface RemotePlaybackManager {
    val isSupported: Boolean
    val devices: StateFlow<List<RemoteDevice>>
    val sessionState: StateFlow<RemotePlaybackSessionState>
    fun startDiscovery()
    fun stopDiscovery()
    /**
     * 由 [me.him188.ani.app.domain.episode.PlayerSession.loadMedia] 调用, 记录当前可投放的候选.
     *
     * 若调用时投放会话正处于 [RemotePlaybackSessionState.Active] 且 [media] 与当前正在投放的媒体不同 (换集),
     * 实现可自动将新 media 续投到同一设备.
     *
     * @param resolvedUri 播放器已解析出的可直接拉流地址快照 (WEB/在线源). BT/本地源为 `null`, 由投放时重新 resolve.
     * @param onCastFollowFailed 换集自动续投失败时调用, 至多一次 (含"排程后、执行前使用者已主动断开"的情形,
     *   此时也视同续投失败). 仅用于自动续投场景, 使用者主动发起的投放 (如首次选择设备投放) 失败不会调用它.
     *   实现保证在自己的 (结构化的) scope 内以 `Dispatchers.Main.immediate` 呼叫此回调, 调用方无需自行切换调度器.
     * @return `true` 表示远端投放将 (或已经) 接管这个 media (目前正在投放中, 或已排程自动续投) —— 调用方应让
     *   本机播放器保持暂停 (`playWhenReady = false`), 避免与刚重连的远端设备同时出声; `false` 表示远端不会处理
     *   这个 media, 调用方应按正常流程自动播放本机. 这是唯一的、同步的决策点: 返回值在调用当下就已确定, 调用方
     *   不应再对 [sessionState] 做任何后续 (尤其是 suspend 之后的) 读取来决定是否播放——换集时会话状态可能先被
     *   自动续投拆回 [RemotePlaybackSessionState.Idle] 再重连, 延后读取会与之竞争, 使本机在 TV 重连前误判为
     *   "未投放"而自动播放.
     */
    fun onMediaLoaded(
        media: Media,
        episode: EpisodeMetadata,
        resolvedUri: ResolvedMediaUri? = null,
        onCastFollowFailed: (() -> Unit)? = null,
    ): Boolean
    fun onMediaCleared()
    suspend fun startCasting(device: RemoteDevice, startPositionMillis: Long)
    suspend fun play()
    suspend fun pause()
    suspend fun seekTo(positionMillis: Long)
    suspend fun disconnect()
}

object NoopRemotePlaybackManager : RemotePlaybackManager {
    override val isSupported: Boolean get() = false
    override val devices: StateFlow<List<RemoteDevice>> = MutableStateFlow(emptyList())
    override val sessionState: StateFlow<RemotePlaybackSessionState> =
        MutableStateFlow(RemotePlaybackSessionState.Idle)
    override fun startDiscovery() {}
    override fun stopDiscovery() {}
    override fun onMediaLoaded(
        media: Media,
        episode: EpisodeMetadata,
        resolvedUri: ResolvedMediaUri?,
        onCastFollowFailed: (() -> Unit)?,
    ): Boolean = false
    override fun onMediaCleared() {}
    override suspend fun startCasting(device: RemoteDevice, startPositionMillis: Long) {}
    override suspend fun play() {}
    override suspend fun pause() {}
    override suspend fun seekTo(positionMillis: Long) {}
    override suspend fun disconnect() {}
}
