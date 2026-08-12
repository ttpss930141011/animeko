/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

object M3u8UrlRewriter {
    private val uriAttr = Regex("URI=\"([^\"]+)\"")
    fun rewrite(manifest: String, baseUrl: String, mapUrl: (String) -> String): String =
        manifest.lineSequence().map { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> uriAttr.replace(line) { m ->
                    "URI=\"${mapUrl(resolve(baseUrl, m.groupValues[1]))}\""
                }
                else -> mapUrl(resolve(baseUrl, line.trim()))
            }
        }.joinToString("\n")
    // ponytail: commonMain 没有 java.net.URI, 手写只覆盖 http(s) 的三种情况, HLS manifest 实际只会出现这些
    internal fun resolve(base: String, ref: String): String = when {
        ref.startsWith("http://") || ref.startsWith("https://") -> ref
        ref.startsWith("/") -> {
            val schemeEnd = base.indexOf("://") + 3
            val hostEnd = base.indexOf('/', schemeEnd).let { if (it == -1) base.length else it }
            base.take(hostEnd) + ref
        }
        else -> base.substringBeforeLast('/') + "/" + ref
    }
}
