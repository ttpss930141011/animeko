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
import kotlin.test.assertTrue

class SsdpMessagesTest {
    @Test fun msearchContainsRequiredHeaders() {
        val m = SsdpMessages.mSearch()
        assertTrue(m.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(m.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(m.contains("MAN: \"ssdp:discover\"\r\n"))
        assertTrue(m.contains("ST: ${SsdpMessages.ST_AV_TRANSPORT}\r\n"))
        assertTrue(m.endsWith("\r\n\r\n"))
    }
    @Test fun parseResponseLowercasesHeaderNames() {
        val resp = "HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.50:49152/desc.xml\r\nUSN: uuid:abc::urn:x\r\n\r\n"
        val headers = SsdpMessages.parseResponse(resp)
        assertEquals("http://192.168.1.50:49152/desc.xml", headers["location"])
        assertEquals("uuid:abc::urn:x", headers["usn"])
    }
}
