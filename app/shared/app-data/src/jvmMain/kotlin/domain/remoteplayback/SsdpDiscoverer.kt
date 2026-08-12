/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.him188.ani.utils.logging.logger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class SsdpResult(val location: String, val usn: String)

fun interface SsdpSearch {
    suspend fun search(): List<SsdpResult>
}

class SsdpDiscoverer : SsdpSearch {
    private val timeout: Duration = 3.seconds

    /** 发 M-SEARCH 并收集 unicast 响应. 阻塞 IO, 切到 Dispatchers.IO. */
    override suspend fun search(): List<SsdpResult> = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, SsdpResult>() // usn -> result, 去重
        runCatching {
            DatagramSocket().use { socket ->
                socket.soTimeout = 1000
                val payload = SsdpMessages.mSearch().toByteArray(Charsets.US_ASCII)
                val target = InetAddress.getByName(SsdpMessages.ADDRESS)
                repeat(2) { socket.send(DatagramPacket(payload, payload.size, target, SsdpMessages.PORT)) }
                val deadline = System.currentTimeMillis() + timeout.inWholeMilliseconds
                val buffer = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val headers = SsdpMessages.parseResponse(String(packet.data, 0, packet.length, Charsets.US_ASCII))
                    val location = headers["location"] ?: continue
                    val usn = headers["usn"] ?: location
                    results[usn] = SsdpResult(location, usn)
                }
            }
        }.onFailure { logger.warn("SSDP search failed", it) }
        results.values.toList()
    }

    private companion object {
        private val logger = logger<SsdpDiscoverer>()
    }
}
