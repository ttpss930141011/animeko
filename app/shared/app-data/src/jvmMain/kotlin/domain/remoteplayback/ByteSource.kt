/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.openani.mediamp.io.SeekableInput

/** ponytail: 隔离 mediamp 的 SeekableInput, server 与测试只依赖这个窄接口 */
interface ByteSource : AutoCloseable {
    suspend fun seekTo(offset: Long)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

fun SeekableInput.asByteSource(): ByteSource = object : ByteSource {
    // mediamp 的 SeekableInput.seekTo 是阻塞函数 (BT 场景可能等待 piece 下载), 切到 IO
    override suspend fun seekTo(offset: Long) =
        runInterruptible(Dispatchers.IO) { this@asByteSource.seekTo(offset) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        this@asByteSource.read(buffer, offset, length)

    override fun close() = this@asByteSource.close()
}
