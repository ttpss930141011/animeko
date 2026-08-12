/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DlnaRemotePlaybackTargetTest {
    private val descXml = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>客厅电视</friendlyName>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/avt/ctrl</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()
    private fun target(
        scope: TestScope,
        soap: SoapCaller,
        ssdp: suspend () -> List<SsdpResult> = { listOf(SsdpResult("http://h/desc.xml", "uuid:tv1")) },
        fetchDescription: suspend (location: String) -> String? = { descXml },
    ) = DlnaRemotePlaybackTarget(
        // 用 backgroundScope 而非 scope.coroutineContext: target 内部的 while(true) 发现/轮询循环
        // 依赖外部显式 cancel 才会结束, runTest 要求测试体结束时其自身 Job 树下的子协程必须已完成;
        // backgroundScope 下的协程在测试结束时会被自动 cancel, 不受该限制 (TestScope API 细节适配).
        parentCoroutineContext = scope.backgroundScope.coroutineContext,
        discoverer = SsdpSearch { ssdp() },
        fetchDescription = fetchDescription,
        avTransport = AvTransportClient(soap),
    )

    @Test fun discoveryPublishesDevices() = runTest {
        val t = target(this, SoapCaller { _, _, _ -> "" })
        t.startDiscovery()
        runCurrent(); advanceTimeBy(4000); runCurrent()
        assertEquals(listOf(RemoteDevice("uuid:tv1", "客厅电视", RemoteDevice.Type.DLNA)), t.devices.value)
        t.stopDiscovery()
    }
    @Test fun loadSetsUriPlaysAndPolls() = runTest {
        val actions = mutableListOf<String>()
        val soap = SoapCaller { _, action, _ ->
            actions += action.substringAfter('#').removeSuffix("\"")
            when {
                action.contains("GetTransportInfo") ->
                    "<CurrentTransportState>PLAYING</CurrentTransportState>"
                action.contains("GetPositionInfo") ->
                    "<TrackDuration>0:24:00</TrackDuration><RelTime>0:01:30</RelTime>"
                else -> ""
            }
        }
        val t = target(this, soap)
        t.startDiscovery(); runCurrent(); advanceTimeBy(4000); runCurrent()
        t.load(t.devices.value.single(), RemoteLoadRequest("http://1.2.3.4:1/t", "video/mp4", "EP1", 90_000))
        advanceTimeBy(1500); runCurrent()
        assertTrue(actions.take(2) == listOf("SetAVTransportURI", "Play"), "actual: $actions")
        val state = t.sessionState.value
        assertTrue(state is RemotePlaybackSessionState.Active && state.isPlaying && state.positionMillis == 90_000L)
        t.disconnect()
        assertTrue(actions.contains("Stop"))
        assertEquals(RemotePlaybackSessionState.Idle, t.sessionState.value)
    }
    @Test fun discoverySurvivesFetchFailure() = runTest {
        var round = 0
        val t = target(
            this,
            SoapCaller { _, _, _ -> "" },
            fetchDescription = {
                round++
                if (round == 1) throw RuntimeException("simulated fetchDescription failure") else descXml
            },
        )
        t.startDiscovery()
        // round 1: fetchDescription throws; the loop must survive it instead of dying.
        runCurrent(); advanceTimeBy(4000); runCurrent()
        assertEquals(emptyList(), t.devices.value, "round 1 failed, no devices should be published yet")
        // round 2 (after the 5s poll interval): fetchDescription succeeds.
        advanceTimeBy(5000); runCurrent()
        assertEquals(listOf(RemoteDevice("uuid:tv1", "客厅电视", RemoteDevice.Type.DLNA)), t.devices.value)
        t.stopDiscovery()
    }
}
