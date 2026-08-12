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
import kotlin.test.assertNull

class UpnpTimeTest {
    @Test fun format() { assertEquals("1:02:03", UpnpTime.format(3_723_000)) }
    @Test fun formatZero() { assertEquals("0:00:00", UpnpTime.format(0)) }
    @Test fun parse() { assertEquals(3_723_000L, UpnpTime.parseOrNull("1:02:03")) }
    @Test fun parseWithFraction() { assertEquals(3_723_500L, UpnpTime.parseOrNull("01:02:03.500")) }
    @Test fun parseInvalid() { assertNull(UpnpTime.parseOrNull("NOT_IMPLEMENTED")) }
}
