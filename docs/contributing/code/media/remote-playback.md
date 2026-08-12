# 远程投放 (DLNA / Chromecast)

远程投放（俗称"投屏"）让用户把当前正在播放的剧集投放到同一局域网内的电视/接收设备上继续播放，本地播放器只负责控制（播放/暂停/进度/断开），不再渲染画面。

所有代码位于包 `me.him188.ani.app.domain.remoteplayback` 下。

## 架构总览

```
UI (RemotePlaybackSheet / EpisodeVideo 投放按钮)
        │  startCasting(device, positionMillis) / play() / pause() / seekTo() / disconnect()
        ▼
RemotePlaybackManager  (commonMain 契约)
        │  Android: DefaultRemotePlaybackManager
        │  Desktop / iOS: NoopRemotePlaybackManager
        ▼
targets: List<RemotePlaybackTarget>
        ├── DlnaRemotePlaybackTarget  (jvmMain, SSDP 发现 + UPnP AVTransport SOAP)
        └── CastRemotePlaybackTarget (androidMain, MediaRouter + Google Cast SDK)
        │
        ▼
LanMediaServer  (jvmMain, 内嵌 ktor CIO server, 把本地媒体暴露给电视/接收器拉流)
```

- **契约层**：`app/shared/app-data/src/commonMain/kotlin/domain/remoteplayback/RemotePlayback.kt`
  定义 `RemoteDevice`、`RemoteLoadRequest`、`RemotePlaybackSessionState`（`Idle` / `Connecting` /
  `Active` / `Failed`）、单协议后端 SPI `RemotePlaybackTarget`，以及 UI 与 `PlayerSession` 使用的唯一入口
  `RemotePlaybackManager`（含空实现 `NoopRemotePlaybackManager`）。
- **Android 实现**：
  `app/shared/app-data/src/androidMain/kotlin/domain/remoteplayback/DefaultRemotePlaybackManager.kt`
  是 `RemotePlaybackManager` 在 Android 上的唯一实现，持有 `targets: List<RemotePlaybackTarget>`
  （当前为 DLNA + Cast 两个）与一个 `LanMediaServer`。
- **Desktop / iOS**：都注册 `NoopRemotePlaybackManager`（见「已知限制」）。
- **UI 入口**：
  - `app/shared/src/commonMain/kotlin/ui/subject/episode/EpisodeVideo.kt` 的投放按钮
    （`TAG_CAST_BUTTON`，图标 `Icons.Rounded.Cast` / `CastConnected`）。仅当
    `vm.remotePlaybackManager.isSupported` 为真时才显示（`EpisodePage.kt`）。
  - `app/shared/src/commonMain/kotlin/ui/subject/episode/remoteplayback/RemotePlaybackSheet.kt`：
    设备选择 + 投放中控制（进度条、播放/暂停、断开）的 Bottom Sheet，按
    `manager.sessionState` 在两种视图间切换。

### 时序：从"点击投放"到"电视开始播放"

- `PlayerSession.loadMedia(...)` 把候选 `Media` 记录进 `onMediaLoaded(...)`；用户选设备后
  `RemotePlaybackSheet` 触发 `manager.startCasting(device, positionMillis)`，独立 re-resolve 出一份
  专供投放的 `MediaData`，交给 `LanMediaServer.serve(...)` 生成局域网直链（或直接用原始 WEB URL），
  启动 `RemotePlaybackForegroundService` 后调用 `target.load(...)`。
- 具体协议后端接管：`DlnaRemotePlaybackTarget`（`jvmMain`）用 `SsdpDiscoverer` 发现设备，通过
  `AvTransportClient` 调 UPnP AVTransport 的 `SetAVTransportURI`/`Play` 并轮询状态；
  `CastRemotePlaybackTarget`（`androidMain`）用 `MediaRouter` + Cast SDK 建立 `CastSession` 并调用
  `RemoteMediaClient.load(...)`。
- `RemotePlaybackManager.sessionState` 是所有 target 状态的 `combine`，驱动 UI 渲染；
  `play()/pause()/seekTo()` 转发给 `activeTarget`，`disconnect()` 统一清理 server/`MediaData`/前台服务。

## 已知限制（明确"不做"）

- **弹幕不投放**：投放只转发视频流本身，弹幕仍只在手机本地渲染，不会出现在电视画面上。
- **内嵌 ASS 字幕能否显示取决于电视端解码器**：`LanMediaServer` 只是把原始文件（含内嵌字幕轨）原样转发，
  不做字幕烧录/转码。DLNA 直拉 mkv 时部分电视自带的解码器能显示内嵌 ASS 字幕，但并非所有型号都支持；
  Chromecast 默认 receiver（`DEFAULT_MEDIA_RECEIVER_APPLICATION_ID`）不支持内嵌字幕轨，不会显示。
- **不转码**：`LanMediaServer`/`Item.Stream`、`Item.Proxy` 都是直接转发字节流（支持 HTTP Range），
  不做任何编解码转换。因此 HEVC 10-bit 等编码在不支持硬解的低端 receiver（尤其部分 Chromecast/低端 TV）上
  会加载失败或黑屏，属预期行为而非 bug。
- **WEB 源带防盗链 header 时经手机代理**：若 `MediaResolver` 解析出的 `UriMediaData` 带自定义请求头
  （`data.headers.isNotEmpty()`）或目标是 `.m3u8`，`LanMediaServer.Item.Proxy` 会代理该请求
  （转发 header、补 CORS、m3u8 时用 `M3u8UrlRewriter` 改写子资源 URL 回落本机），因此手机进程必须存活；
  没有特殊 header 的普通 WEB 直链则直接把原始 URL 交给设备，不经过代理。
- **iOS / Desktop 未实现**：两端都注册 `NoopRemotePlaybackManager`
  （`isSupported = false`），投放入口在 UI 上不显示，所有方法均为空操作。
- **Cast 需要手机具备 GMS（Google Play 服务）**：`CastRemotePlaybackTarget.gmsAvailable` 用
  `GoogleApiAvailability.isGooglePlayServicesAvailable(...)` 在首次使用时惰性判定一次；不可用时
  `startDiscovery()`/`stopDiscovery()` 直接返回，`devices` 永远为空列表，此时 UI 只会显示 DLNA 设备
  （不会崩溃，也不会提示"无 GMS"）。
- **TV/接收端自行结束会话时，前台通知需要手动断开清除**：若电视侧主动挂断（如遥控器关闭、切换应用），
  DLNA 端目前没有服务端主动推送通知的手段，`DlnaRemotePlaybackTarget` 的状态依赖下一次轮询才能感知；
  Cast 端通过 `SessionManagerListener.onSessionEnded` 能把 `sessionState` 自动迁回 `Idle`，但两条路径都
  **不会**自动停止 `RemotePlaybackForegroundService` 或清理 `LanMediaServer`——只有用户在 Sheet 里点击
  "断开"（`manager.disconnect()`）才会调用 `cleanupSessionLocked()` 停掉前台服务、清空局域网 server。
  在电视自行挂断后，前台通知会继续常驻，需要用户手动断开。

## 安全说明

- `LanMediaServer` 用 ktor CIO 引擎绑定 `0.0.0.0:0`（系统随机分配端口），意味着同一局域网内的任意设备
  理论上都能访问该端口，而不仅限于目标投放设备。
- 该 server **只在投放会话期间存在**：`ensureStarted()` 惰性启动（首次 `serve(...)` 时才真正监听端口），
  `close()`/`removeAll()` 会在会话结束时清空所有已注册的 `Item`；进程内没有活跃投放会话时端口虽然可能仍
  处于监听状态，但 `items` 为空，任何请求都只会收到 404。
- 每次 `serve(item)` 生成的 URL 都带一个 16 位十六进制随机 token（`http://<ip>:<port>/<token>`），
  由 `java.security.SecureRandom` 生成（而非普通 `kotlin.random.Random`），作为访问该媒体流的唯一凭证；
  token 与具体会话一一对应，不做持久化、不可枚举猜测。
- 断开投放（`disconnect()`/`startCasting` 切换设备/清理失败会话）时统一调用
  `server.removeAll()`（即 `items.clear()`），已发出的 token 立即失效。

## 验证状态：待真机验证

以下 checklist 摘自 Task 10（DLNA 路径实现）报告，需要在真实设备/网络环境下人工验证，本任务未在
CI/开发机环境执行（无物理 DLNA 电视、Chromecast 或可用 Wi-Fi 网络）：

1. WEB 源（mp4/m3u8，无特殊 header）→ 选择设备 → 电视开始播放，进度条正常推进。
2. BT 源（H.264 mkv）→ 电视通过手机的局域网 server 拉流 → 拖动进度条 seek 正常工作。
3. 暂停/继续/断开均正常；断开后本地播放器可以继续播放。
4. 息屏 5 分钟后投放仍存活（前台服务保活生效）。
5. 不支持的编码（如低端 receiver 上的 HEVC 10-bit mkv）→ UI 显示失败提示，不崩溃。

Cast（Chromecast）路径新增以下验证项（Phase B，Task 11/12 引入，同样待真机验证）：

6. 有 GMS 的手机 + 同网段 Chromecast/Google TV 设备 → 设备列表中出现该设备，选择后能成功建立会话并播放。
7. 电视/接收端主动结束会话（如遥控器关闭电视）→ App 内状态能感知到并恢复（Cast 路径依赖
   `onSessionEnded` 回调；见「已知限制」中关于前台通知的说明，仍需手动断开清理服务与局域网 server）。
8. 无 GMS 的设备上，投放设备列表只显示 DLNA 设备，不显示 Cast 设备，也不报错。
