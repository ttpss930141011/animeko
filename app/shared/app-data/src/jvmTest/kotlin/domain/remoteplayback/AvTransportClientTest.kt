/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AvTransportClientTest {
    private var lastAction: String? = null
    private var lastBody: String? = null
    private fun caller(response: String = OK) = SoapCaller { _, action, body ->
        lastAction = action; lastBody = body; response
    }
    private val OK = "<s:Envelope><s:Body/></s:Envelope>"

    @Test fun setUriSendsActionAndEscapedUrl() = runTest {
        AvTransportClient(caller()).setAvTransportUri("http://h/ctrl", "http://192.168.1.2:1/t?a=1&b=2", "META")
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"", lastAction)
        assertTrue(lastBody!!.contains("<CurrentURI>http://192.168.1.2:1/t?a=1&amp;b=2</CurrentURI>"))
        assertTrue(lastBody!!.contains("<CurrentURIMetaData>META</CurrentURIMetaData>"))
        assertTrue(lastBody!!.contains("<InstanceID>0</InstanceID>"))
    }
    @Test fun playSendsSpeedOne() = runTest {
        AvTransportClient(caller()).play("http://h/ctrl")
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", lastAction)
        assertTrue(lastBody!!.contains("<Speed>1</Speed>"))
    }
    @Test fun seekUsesRelTime() = runTest {
        AvTransportClient(caller()).seek("http://h/ctrl", 3_723_000)
        assertTrue(lastBody!!.contains("<Unit>REL_TIME</Unit>"))
        assertTrue(lastBody!!.contains("<Target>1:02:03</Target>"))
    }
    @Test fun parsesPositionInfo() = runTest {
        val resp = "<s:Envelope><s:Body><u:GetPositionInfoResponse>" +
            "<Track>1</Track><TrackDuration>0:24:00</TrackDuration><RelTime>0:01:30</RelTime>" +
            "</u:GetPositionInfoResponse></s:Body></s:Envelope>"
        val info = AvTransportClient(caller(resp)).getPositionInfo("http://h/ctrl")
        assertEquals(AvTransportClient.PositionInfo(90_000, 1_440_000), info)
    }
    @Test fun positionInfoNullWhenNotImplemented() = runTest {
        val resp = "<s:Envelope><s:Body><u:GetPositionInfoResponse>" +
            "<TrackDuration>NOT_IMPLEMENTED</TrackDuration><RelTime>NOT_IMPLEMENTED</RelTime>" +
            "</u:GetPositionInfoResponse></s:Body></s:Envelope>"
        assertNull(AvTransportClient(caller(resp)).getPositionInfo("http://h/ctrl"))
    }
    @Test fun parsesTransportState() = runTest {
        val resp = "<s:Envelope><s:Body><u:GetTransportInfoResponse>" +
            "<CurrentTransportState>PLAYING</CurrentTransportState>" +
            "</u:GetTransportInfoResponse></s:Body></s:Envelope>"
        assertEquals("PLAYING", AvTransportClient(caller(resp)).getTransportState("http://h/ctrl"))
    }
}
