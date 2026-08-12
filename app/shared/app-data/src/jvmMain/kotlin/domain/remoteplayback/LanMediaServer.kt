/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.parseRangesSpecifier
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.toByteArray
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.him188.ani.utils.logging.logger
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** 局域网 HTTP 媒体服务器, 把本地(含 BT 缓存)的媒体流暴露给同网段的 DLNA/Cast 设备拉取. */
class LanMediaServer : AutoCloseable {
    private val secureRandom = SecureRandom()

    sealed class Item {
        class Stream(
            val length: Long,
            val contentTypeValue: String,
            val open: suspend () -> ByteSource,
        ) : Item()

        /** 代理一个 WEB 源: 转发上游 header, 补 CORS, 并在 m3u8 时改写子资源 URL 回落本 server. */
        class Proxy(
            val rootUrl: String,
            val headers: Map<String, String>,
            val fetcher: UpstreamFetcher,
        ) : Item()
    }

    private val items = ConcurrentHashMap<String, Item>()
    private val startLock = Mutex()
    private var engine: EmbeddedServer<*, *>? = null
    private var boundPort: Int = -1

    /** 注册一个可拉取的媒体, 返回给 receiver 用的 URL. */
    suspend fun serve(item: Item): String {
        ensureStarted()
        val token = buildString { repeat(16) { append("0123456789abcdef"[secureRandom.nextInt(16)]) } }
        items[token] = item
        val host = LanIp.findOrNull() ?: "127.0.0.1"
        return "http://$host:$boundPort/$token"
    }

    fun removeAll() = items.clear()

    private suspend fun ensureStarted() {
        startLock.withLock {
            if (engine == null) {
                val server = embeddedServer(CIO, port = 0, host = "0.0.0.0") {
                    routing {
                        route("/{token}") {
                            head { handle(isHead = true) }
                            get { handle(isHead = false) }
                            get("/sub") { handleProxySub(isHead = false) }
                            head("/sub") { handleProxySub(isHead = true) }
                        }
                    }
                }.also { it.start(wait = false) }
                boundPort = server.engine.resolvedConnectors().first().port
                engine = server
                logger.info("LanMediaServer started on 0.0.0.0:$boundPort")
            }
        }
    }

    private suspend fun io.ktor.server.routing.RoutingContext.handle(isHead: Boolean) {
        when (val item = items[call.parameters["token"]]) {
            null -> {
                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                call.respond(HttpStatusCode.NotFound)
            }

            is Item.Stream -> serveStream(call, item, isHead)
            is Item.Proxy -> proxyTo(call, item, url = item.rootUrl, isHead = isHead)
        }
    }

    private suspend fun io.ktor.server.routing.RoutingContext.handleProxySub(isHead: Boolean) {
        val item = items[call.parameters["token"]] as? Item.Proxy ?: run {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            return call.respond(HttpStatusCode.NotFound)
        }
        val u = call.request.queryParameters["u"] ?: run {
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
            return call.respond(HttpStatusCode.BadRequest)
        }
        proxyTo(call, item, u, isHead)
    }

    /** 代理任意 URL: 转发上游 header/Range, 补 CORS, 若为 m3u8 则改写子资源 URL 落回本 server 的 `/sub` 路由.
     *  HEAD 请求只回应头部, 不拉取/转发上游 body——DLNA/Cast 设备用 HEAD 探测媒体信息, 若照常整份拉取/转发
     *  上游 body 会造成不必要的整份下载. */
    private suspend fun proxyTo(call: ApplicationCall, item: Item.Proxy, url: String, isHead: Boolean) {
        val range = call.request.header(HttpHeaders.Range)
        item.fetcher.fetch(url, item.headers, range) { upstream ->
            call.response.header(HttpHeaders.AccessControlAllowOrigin, "*") // WEB 源需要 CORS 才能被 receiver 播放
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            upstream.contentRange?.let { call.response.header(HttpHeaders.ContentRange, it) }
            val ct = upstream.contentType ?: "application/octet-stream"
            val isM3u8 = ct.contains("mpegurl", ignoreCase = true) || url.substringBefore('?').endsWith(".m3u8")
            if (isHead) {
                // 不读取 body: 主动 cancel 掉上游 channel, 避免 fetcher 侧仍在后台把整份文件拉取下来.
                upstream.body.cancel(null)
                val headContentType = if (isM3u8) "application/vnd.apple.mpegurl" else ct
                call.respond(
                    FixedLengthNoContent(
                        HttpStatusCode.fromValue(upstream.status),
                        upstream.contentLength,
                        ContentType.parse(headContentType),
                    ),
                )
                return@fetch
            }
            if (isM3u8) {
                val text = upstream.body.toByteArray().decodeToString()
                // 用相对路径 /{token}/sub?u=..., receiver 会基于 playlist URL 解析回本 server
                val token = call.parameters["token"]
                val rewritten = M3u8UrlRewriter.rewrite(text, url) { abs ->
                    "/$token/sub?u=" + URLEncoder.encode(abs, "UTF-8")
                }
                call.respondText(
                    rewritten,
                    ContentType.parse("application/vnd.apple.mpegurl"),
                    HttpStatusCode.fromValue(upstream.status),
                )
            } else {
                call.respondBytesWriter(
                    contentType = ContentType.parse(ct),
                    status = HttpStatusCode.fromValue(upstream.status),
                    contentLength = upstream.contentLength,
                ) { upstream.body.copyTo(this) }
            }
        }
    }

    private suspend fun serveStream(call: ApplicationCall, item: Item.Stream, isHead: Boolean) {
        val contentType = ContentType.parse(item.contentTypeValue)
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        val rangeHeader = call.request.header(HttpHeaders.Range)
        val range = rangeHeader?.let { parseRangesSpecifier(it)?.merge(item.length)?.singleOrNull() }
        if (rangeHeader != null && range == null) {
            call.response.header(HttpHeaders.ContentRange, "bytes */${item.length}")
            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return
        }
        val (status, first, count) = if (range == null) {
            Triple(HttpStatusCode.OK, 0L, item.length)
        } else {
            call.response.header(HttpHeaders.ContentRange, "bytes ${range.first}-${range.last}/${item.length}")
            Triple(HttpStatusCode.PartialContent, range.first, range.last - range.first + 1)
        }
        if (isHead) {
            // 见 FixedLengthNoContent
            call.respond(FixedLengthNoContent(status, count))
            return
        }
        call.respondBytesWriter(contentType = contentType, status = status, contentLength = count) {
            item.open().use { source ->
                source.seekTo(first)
                val buffer = ByteArray(64 * 1024)
                var remaining = count
                while (remaining > 0) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = runInterruptible(Dispatchers.IO) { source.read(buffer, 0, toRead) }
                    if (n == -1) break
                    writeFully(buffer, 0, n)
                    remaining -= n
                }
            }
        }
    }

    override fun close() {
        items.clear()
        engine?.stop(gracePeriodMillis = 0, timeoutMillis = 500)
        engine = null
    }

    /**
     * 用于 HEAD 响应: 一个声明了 [contentLength] 的空 body 内容.
     *
     * 不能用 `call.response.header(HttpHeaders.ContentLength, ..)` + `call.respond(status)`,
     * 因为 `call.respond(status)` 产生的 `HttpStatusCodeContent` 的 `contentLength` 为 null,
     * ktor 的 `BaseApplicationResponse.commitHeaders()` 会因此再无条件 append 一次
     * `Content-Length: 0`, 与手动设置的头重复, 客户端会读到后者(0). 显式声明 `contentLength`
     * 可以让 `commitHeaders()` 走"已知长度"分支, 只写入一次正确的值.
     *
     * [contentLength] 允许为 null (例如代理 HEAD 时上游未提供 Content-Length): ktor 此时不会写入
     * Content-Length 头, 是可接受的降级行为.
     */
    private class FixedLengthNoContent(
        override val status: HttpStatusCode,
        override val contentLength: Long?,
        override val contentType: ContentType? = null,
    ) : OutgoingContent.NoContent()

    private companion object {
        private val logger = logger<LanMediaServer>()
    }
}
