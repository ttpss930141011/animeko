/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.ui.subject.episode.remoteplayback

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.him188.ani.app.domain.remoteplayback.RemotePlaybackManager
import me.him188.ani.app.platform.LocalContext
import me.him188.ani.app.platform.PermissionManager
import me.him188.ani.app.domain.remoteplayback.RemotePlaybackSessionState
import me.him188.ani.app.ui.lang.Lang
import me.him188.ani.app.ui.lang.remote_playback_casting_to
import me.him188.ani.app.ui.lang.remote_playback_devices_title
import me.him188.ani.app.ui.lang.remote_playback_disconnect
import me.him188.ani.app.ui.lang.remote_playback_failed
import me.him188.ani.app.ui.lang.remote_playback_searching
import org.jetbrains.compose.resources.stringResource
import org.koin.mp.KoinPlatform
import org.openani.mediamp.MediampPlayer

/**
 * 调用方用 `if (showSheet) { RemotePlaybackSheet(...) }` 整体挂载/卸载这个 sheet (见 EpisodePage.kt), 因此
 * Compose 的 `remember` 在 sheet 关闭时就已丢失, 无法用它记住"上次关闭时看到的 Failed 实例"以实现"关闭即已读"
 * 语义. 用文件级 var 顶替, 在多个 sheet 挂载周期之间存活; 只做引用相等比较, 不涉及契约/manager API 改动
 * (按任务范围要求, 不给 RemotePlaybackManager 加已读状态). 目前 app 同一时刻只有一个投放会话/一个 sheet 实例,
 * 不构成跨会话串扰; 若未来出现多个并存的投放会话, 这里需要按 session 拆分.
 *
 * 必须用 `===` (引用相等) 而非 `==` (结构相等) 比较: [RemotePlaybackSessionState.Failed] 只有 device/reason
 * 两个字段, 一次新的失败很可能与已关闭/已读的那次结构完全相同 (同设备同原因的重试), 若按结构相等比较会被
 * 误判成"已读过", 错误地隐藏这次全新的失败. 每次重试都必然先经过 Connecting 状态 (见 onMediaLoaded/
 * startCastingLocked 的续投流程), 所以一个真正新的 Failed 一定是新的实例; StateFlow 的 conflation 也不会在
 * 中间插入过 Connecting 之后又重新下发同一个旧实例. 因此引用相等足以且必须用来区分"同一个已读实例"与
 * "结构相同但语义全新的失败".
 */
private var lastDismissedFailed: RemotePlaybackSessionState.Failed? = null

/**
 * 设备选择与投放控制 Sheet.
 *
 * 依据 [RemotePlaybackManager.sessionState] 在两种视图间切换:
 * - 非 [RemotePlaybackSessionState.Active]: 展示可投放设备列表 (含 [RemotePlaybackSessionState.Failed] 的错误提示,
 *   但若这正是上一次关闭 sheet 时展示过的那个 Failed 实例 (引用相等, 见 [lastDismissedFailed]), 视为已读,
 *   不重复显示错误列);
 * - [RemotePlaybackSessionState.Active]: 展示进度条与播放/暂停/断开控制.
 */
@Composable
fun RemotePlaybackSheet(
    manager: RemotePlaybackManager,
    player: MediampPlayer,
    onDismissRequest: () -> Unit,
) {
    val devices by manager.devices.collectAsStateWithLifecycle()
    val session by manager.sessionState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // sheet 打开期间才做设备发现; 关闭时若正停在 Failed, 记为已读——rememberUpdatedState 保证 onDispose 读到
    // 的是关闭那一刻的最新 session, 而不是这个 DisposableEffect 首次建立时捕获的旧值 (effect 的 key 是
    // manager, 不随 session 变化重建, 直接在 onDispose 里闭包捕获 session 会读到过期值).
    val latestSession = rememberUpdatedState(session)
    val context = LocalContext.current
    DisposableEffect(manager) {
        // Android 17+ 需先取得局域网权限, 否则 SSDP/连接电视会被系统静默拦截, 设备列表永远为空.
        val discoveryJob = scope.launch {
            KoinPlatform.getKoin().get<PermissionManager>().requestLocalNetworkPermission(context)
            manager.startDiscovery()
        }
        onDispose {
            discoveryJob.cancel()
            manager.stopDiscovery()
            (latestSession.value as? RemotePlaybackSessionState.Failed)?.let { lastDismissedFailed = it }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        when (val s = session) {
            is RemotePlaybackSessionState.Active -> Column(Modifier.padding(16.dp)) {
                Text(
                    stringResource(Lang.remote_playback_casting_to, s.device.name),
                    style = MaterialTheme.typography.titleMedium,
                )
                var dragFraction by remember { mutableStateOf<Float?>(null) }
                Slider(
                    value = dragFraction
                        ?: if (s.durationMillis > 0) s.positionMillis.toFloat() / s.durationMillis else 0f,
                    onValueChange = { dragFraction = it },
                    onValueChangeFinished = {
                        val fraction = dragFraction
                        dragFraction = null
                        if (fraction != null && s.durationMillis > 0) {
                            scope.launch { manager.seekTo((fraction * s.durationMillis).toLong()) }
                        }
                    },
                    enabled = s.durationMillis > 0,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(
                    Modifier.padding(top = 8.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton({ scope.launch { if (s.isPlaying) manager.pause() else manager.play() } }) {
                        Icon(
                            if (s.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                        )
                    }
                    TextButton({ scope.launch { manager.disconnect() } }) {
                        Text(stringResource(Lang.remote_playback_disconnect))
                    }
                }
            }

            else -> Column(Modifier.padding(16.dp)) {
                Text(stringResource(Lang.remote_playback_devices_title), style = MaterialTheme.typography.titleMedium)
                // 必须引用相等(===): 上次关闭 sheet 时展示过的这同一个 Failed 实例视为已读, 不再重复显示
                // 错误列(装置清单照常); 一个新的 Failed 实例即便 device/reason 结构相同(如同设备同原因的
                // 重试失败)也仍然照常显示——每次重试都先经过 Connecting, 新的 Failed 必是新实例.
                if (s is RemotePlaybackSessionState.Failed && s !== lastDismissedFailed) {
                    Text(
                        stringResource(Lang.remote_playback_failed),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (devices.isEmpty()) {
                    Row(
                        Modifier.padding(vertical = 24.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(stringResource(Lang.remote_playback_searching), Modifier.padding(start = 12.dp))
                    }
                } else {
                    val connecting = s is RemotePlaybackSessionState.Connecting
                    devices.forEach { device ->
                        ListItem(
                            headlineContent = { Text(device.name) },
                            leadingContent = { Icon(Icons.Rounded.Tv, contentDescription = null) },
                            modifier = Modifier.clickable(enabled = !connecting) {
                                scope.launch {
                                    val position = player.currentPositionMillis.value
                                    player.pause() // 本地暂停, 电视接管
                                    manager.startCasting(device, position)
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
