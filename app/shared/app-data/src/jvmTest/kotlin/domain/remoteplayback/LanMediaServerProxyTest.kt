/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LanMediaServerProxyTest {
    private fun fetcherServing(map: Map<String, Pair<String, String>>) = // url -> (contentType, body)
        UpstreamFetcher { url, headers, range, consumer ->
            recordedHeaders = headers; recordedRange = range
            val (ct, body) = map.getValue(url)
            consumer(UpstreamResponse(200, ct, body.length.toLong(), null, ByteReadChannel(body)))
        }
    private var recordedHeaders: Map<String, String> = emptyMap()
    private var recordedRange: String? = null
    private fun urlFor(url: String, range: String? = null) = (URL(
        url.replaceFirst(Regex("//[0-9.]+:"), "//127.0.0.1:"),
    ).openConnection() as HttpURLConnection).apply { range?.let { setRequestProperty("Range", it) } }

    @Test
    fun forwardsHeadersAndAddsCors() = runTest {
        LanMediaServer().use { server ->
            val url = server.serve(
                LanMediaServer.Item.Proxy(
                    "https://up.example.com/v.mp4", mapOf("Referer" to "https://site.example"),
                    fetcherServing(mapOf("https://up.example.com/v.mp4" to ("video/mp4" to "BODY"))),
                ),
            )
            val conn = urlFor(url, range = "bytes=0-1")
            assertEquals(200, conn.responseCode)
            assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
            assertEquals("BODY", conn.inputStream.readBytes().decodeToString())
            assertEquals("https://site.example", recordedHeaders["Referer"])
            assertEquals("bytes=0-1", recordedRange)
        }
    }

    @Test
    fun rewritesM3u8UrisToSubRoute() = runTest {
        LanMediaServer().use { server ->
            val url = server.serve(
                LanMediaServer.Item.Proxy(
                    "https://up.example.com/hls/index.m3u8", emptyMap(),
                    fetcherServing(
                        mapOf(
                            "https://up.example.com/hls/index.m3u8" to
                                ("application/vnd.apple.mpegurl" to "#EXTM3U\nseg1.ts\n"),
                        ),
                    ),
                ),
            )
            val body = urlFor(url).inputStream.readBytes().decodeToString()
            val expectedSub = URLEncoder.encode("https://up.example.com/hls/seg1.ts", "UTF-8")
            assertTrue(body.contains("/sub?u=$expectedSub"), "actual: $body")
        }
    }

    @Test
    fun subRouteFetchesGivenUrl() = runTest {
        LanMediaServer().use { server ->
            val url = server.serve(
                LanMediaServer.Item.Proxy(
                    "https://up.example.com/hls/index.m3u8", emptyMap(),
                    fetcherServing(mapOf("https://up.example.com/hls/seg1.ts" to ("video/mp2t" to "TSDATA"))),
                ),
            )
            val sub = url + "/sub?u=" + URLEncoder.encode("https://up.example.com/hls/seg1.ts", "UTF-8")
            assertEquals("TSDATA", urlFor(sub).inputStream.readBytes().decodeToString())
        }
    }

    /** 包一层以观察 body channel 是否被 `cancel()` 而非被完整拷贝——HttpURLConnection 对 HEAD 响应本就不会
     *  把 body 字节暴露给调用方, 所以仅靠客户端可见的空 body 不足以证明服务端没有拷贝上游 body. */
    private class CancelTrackingChannel(private val delegate: ByteReadChannel) : ByteReadChannel by delegate {
        var cancelled = false
            private set

        override fun cancel(cause: Throwable?) {
            cancelled = true
            delegate.cancel(cause)
        }
    }

    @Test
    fun headOnProxyDoesNotStreamBody() = runTest {
        LanMediaServer().use { server ->
            var fetchCount = 0
            lateinit var tracked: CancelTrackingChannel
            val body = "BODY".repeat(10_000) // 大体积 body, 若被完整拷贝会明显体现在响应字节数上
            val fetcher = UpstreamFetcher { url, headers, range, consumer ->
                fetchCount++
                tracked = CancelTrackingChannel(ByteReadChannel(body))
                consumer(UpstreamResponse(200, "video/mp4", body.length.toLong(), null, tracked))
            }
            val url = server.serve(LanMediaServer.Item.Proxy("https://up.example.com/v.mp4", emptyMap(), fetcher))
            val conn = urlFor(url).apply { requestMethod = "HEAD" }
            assertEquals(200, conn.responseCode)
            assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
            assertEquals(body.length.toLong(), conn.contentLengthLong)
            assertTrue(conn.inputStream.readBytes().isEmpty())
            assertEquals(1, fetchCount)
            assertTrue(tracked.cancelled, "upstream body channel should be cancelled, not copied, for HEAD")
        }
    }

    @Test
    fun corsPresentOn404() = runTest {
        LanMediaServer().use { server ->
            val url = server.serve(
                LanMediaServer.Item.Proxy(
                    "https://up.example.com/v.mp4", emptyMap(),
                    fetcherServing(mapOf("https://up.example.com/v.mp4" to ("video/mp4" to "BODY"))),
                ),
            )
            val base = url.substringBeforeLast('/')
            val conn = urlFor("$base/no-such-token")
            assertEquals(404, conn.responseCode)
            assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
        }
    }
}
