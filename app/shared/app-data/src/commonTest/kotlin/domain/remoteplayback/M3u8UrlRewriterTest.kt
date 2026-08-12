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

class M3u8UrlRewriterTest {
    private val base = "https://cdn.example.com/hls/index.m3u8"
    @Test fun rewritesRelativeUriLines() {
        val out = M3u8UrlRewriter.rewrite("#EXTM3U\nseg1.ts\n", base) { "P($it)" }
        assertEquals("#EXTM3U\nP(https://cdn.example.com/hls/seg1.ts)\n", out)
    }
    @Test fun rewritesAbsoluteAndRootRelative() {
        val out = M3u8UrlRewriter.rewrite("http://a/b.ts\n/c.ts\n", base) { "P($it)" }
        assertEquals("P(http://a/b.ts)\nP(https://cdn.example.com/c.ts)\n", out)
    }
    @Test fun rewritesUriAttributeInTags() {
        val src = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0x1\n"
        val out = M3u8UrlRewriter.rewrite(src, base) { "P($it)" }
        assertEquals("#EXT-X-KEY:METHOD=AES-128,URI=\"P(https://cdn.example.com/hls/key.bin)\",IV=0x1\n", out)
    }
    @Test fun keepsCommentsAndBlankLines() {
        assertEquals("#EXTM3U\n\n", M3u8UrlRewriter.rewrite("#EXTM3U\n\n", base) { "P($it)" })
    }
}
