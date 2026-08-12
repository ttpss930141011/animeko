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
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class LanMediaServerTest {
    private class FakeByteSource(private val data: ByteArray) : ByteSource {
        private var pos = 0L
        override suspend fun seekTo(offset: Long) {
            pos = offset
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(length, data.size - pos.toInt())
            data.copyInto(buffer, offset, pos.toInt(), pos.toInt() + n)
            pos += n
            return n
        }

        override fun close() {}
    }

    private val data = ByteArray(10_000) { (it % 251).toByte() }
    private fun item() = LanMediaServer.Item.Stream(
        length = data.size.toLong(),
        contentTypeValue = "video/x-matroska", open = { FakeByteSource(data) },
    )

    private fun urlFor(url: String, range: String? = null, method: String = "GET"): HttpURLConnection =
        (URL(url.replaceFirst(Regex("//[0-9.]+:"), "//127.0.0.1:")).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            range?.let { setRequestProperty("Range", it) }
        }

    @Test
    fun fullBodyAndContentType() = runTest {
        LanMediaServer().use { server ->
            val conn = urlFor(server.serve(item()))
            assertEquals(200, conn.responseCode)
            assertEquals("video/x-matroska", conn.contentType)
            assertEquals("bytes", conn.getHeaderField("Accept-Ranges"))
            assertContentEquals(data, conn.inputStream.readBytes())
        }
    }

    @Test
    fun rangeRequestReturns206WithCorrectSlice() = runTest {
        LanMediaServer().use { server ->
            val conn = urlFor(server.serve(item()), range = "bytes=100-199")
            assertEquals(206, conn.responseCode)
            assertEquals("bytes 100-199/10000", conn.getHeaderField("Content-Range"))
            assertContentEquals(data.copyOfRange(100, 200), conn.inputStream.readBytes())
        }
    }

    @Test
    fun headRequestHasLengthNoBody() = runTest {
        LanMediaServer().use { server ->
            val conn = urlFor(server.serve(item()), method = "HEAD")
            assertEquals(200, conn.responseCode)
            assertEquals("10000", conn.getHeaderField("Content-Length"))
        }
    }

    @Test
    fun unsatisfiableRangeReturns416() = runTest {
        LanMediaServer().use { server ->
            assertEquals(416, urlFor(server.serve(item()), range = "bytes=99999-").responseCode)
        }
    }

    @Test
    fun unknownTokenReturns404() = runTest {
        LanMediaServer().use { server ->
            val base = server.serve(item()).substringBeforeLast('/')
            assertEquals(404, urlFor("$base/nonexistent").responseCode)
        }
    }
}
