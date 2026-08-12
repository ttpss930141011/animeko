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
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import me.him188.ani.utils.ktor.ScopedHttpClient

fun interface SoapCaller {
    suspend fun call(controlUrl: String, soapAction: String, body: String): String
}

class ScopedClientSoapCaller(private val client: ScopedHttpClient) : SoapCaller {
    override suspend fun call(controlUrl: String, soapAction: String, body: String): String =
        client.use {
            post(controlUrl) {
                header("SOAPAction", soapAction)
                contentType(ContentType.Text.Xml.withParameter("charset", "utf-8"))
                setBody(body)
            }.bodyAsText()
        }
}
