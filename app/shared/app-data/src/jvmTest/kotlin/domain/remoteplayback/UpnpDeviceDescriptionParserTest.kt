/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpnpDeviceDescriptionParserTest {
    private val xml = """
        <?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>客厅电视</friendlyName>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/rc/ctrl</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/avt/ctrl</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    @Test
    fun parsesFriendlyNameAndResolvesRelativeControlUrl() {
        val device = UpnpDeviceDescriptionParser.parseOrNull(xml, "http://192.168.1.50:49152/desc.xml", "uuid:abc")
        assertEquals(UpnpAvTransportDevice("uuid:abc", "客厅电视", "http://192.168.1.50:49152/avt/ctrl"), device)
    }

    @Test
    fun nullWhenNoAvTransportService() {
        val noAvt = xml.replace("urn:schemas-upnp-org:service:AVTransport:1", "urn:x")
        assertNull(UpnpDeviceDescriptionParser.parseOrNull(noAvt, "http://h/d.xml", "u"))
    }

    @Test
    fun absoluteControlUrlKeptAsIs() {
        val abs = xml.replace("/avt/ctrl", "http://192.168.1.50:8080/x")
        assertEquals(
            "http://192.168.1.50:8080/x",
            UpnpDeviceDescriptionParser.parseOrNull(abs, "http://192.168.1.50:49152/desc.xml", "u")!!.controlUrl,
        )
    }

    @Test
    fun nullOnMalformedXml() {
        assertNull(UpnpDeviceDescriptionParser.parseOrNull("not xml", "http://h/d.xml", "u"))
    }

    @Test
    fun urlBaseWinsOverLocationForRelativeControlUrl() {
        val withBase = xml.replace(
            "<device>",
            "<URLBase>http://192.168.1.50:8080/</URLBase><device>",
        )
        assertEquals(
            "http://192.168.1.50:8080/avt/ctrl",
            UpnpDeviceDescriptionParser.parseOrNull(withBase, "http://192.168.1.50:49152/desc.xml", "u")!!.controlUrl,
        )
    }
}
