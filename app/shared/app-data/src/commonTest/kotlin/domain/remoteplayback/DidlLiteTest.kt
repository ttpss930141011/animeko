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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DidlLiteTest {
    @Test fun escapesXmlAndContainsUrl() {
        val didl = DidlLite.videoItem("A & B", "http://192.168.1.2:1234/tok", "video/mp4")
        assertTrue(didl.contains("A &amp;amp; B")) // 标题先在 raw DIDL 内转义一次, 整体再转义一次
        assertTrue(didl.contains("video/mp4"))
        assertFalse(didl.contains("<DIDL-Lite")) // 已整体转义, 不应有裸标签
    }
}
