/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import me.him188.ani.utils.ktor.ScopedHttpClient

class UpstreamResponse(
    val status: Int,
    val contentType: String?,
    val contentLength: Long?,
    val contentRange: String?,
    val body: ByteReadChannel,
)

/** ponytail: 包一层以便测试, 生产实现包 ScopedHttpClient */
fun interface UpstreamFetcher {
    suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        consumer: suspend (UpstreamResponse) -> Unit,
    )
}

class ScopedClientUpstreamFetcher(private val client: ScopedHttpClient) : UpstreamFetcher {
    override suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        consumer: suspend (UpstreamResponse) -> Unit,
    ) {
        client.use {
            prepareGet(url) {
                headers.forEach { (k, v) -> header(k, v) }
                rangeHeader?.let { header(HttpHeaders.Range, it) }
            }.execute { resp ->
                consumer(
                    UpstreamResponse(
                        status = resp.status.value,
                        contentType = resp.contentType()?.toString(),
                        contentLength = resp.contentLength(),
                        contentRange = resp.headers[HttpHeaders.ContentRange],
                        body = resp.bodyAsChannel(),
                    ),
                )
            }
        }
    }
}
