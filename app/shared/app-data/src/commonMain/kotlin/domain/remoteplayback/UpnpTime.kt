/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

object UpnpTime {
    fun format(millis: Long): String {
        val total = millis / 1000
        return "${total / 3600}:${(total / 60 % 60).toString().padStart(2, '0')}:${(total % 60).toString().padStart(2, '0')}"
    }
    fun parseOrNull(value: String): Long? {
        val parts = value.trim().split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secParts = parts[2].split('.')
        val s = secParts[0].toLongOrNull() ?: return null
        val frac = secParts.getOrNull(1)?.let { ("0.$it").toDoubleOrNull() ?: return null } ?: 0.0
        return (h * 3600 + m * 60 + s) * 1000 + (frac * 1000).toLong()
    }
}
