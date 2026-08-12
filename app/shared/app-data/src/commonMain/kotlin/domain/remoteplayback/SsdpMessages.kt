/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

object SsdpMessages {
    const val ADDRESS = "239.255.255.250"
    const val PORT = 1900
    const val ST_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    fun mSearch(): String =
        "M-SEARCH * HTTP/1.1\r\nHOST: $ADDRESS:$PORT\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $ST_AV_TRANSPORT\r\n\r\n"
    fun parseResponse(raw: String): Map<String, String> =
        raw.split("\r\n").drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.take(i).trim().lowercase() to line.substring(i + 1).trim()
        }.toMap()
}
