/*
 * Copyright (C) 2024-2025 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.platform

interface PermissionManager {
    /**
     * 检查应用是否有通知权限
     */
    fun checkNotificationPermission(context: ContextMP): Boolean

    /**
     * 请求应用通知权限
     *
     * @return `true` 成功授权, `false` 拒绝授权或保持现状
     */
    suspend fun requestNotificationPermission(context: ContextMP): Boolean

    /**
     * Android 9 及以下请求写入公共外部存储空间的权限。
     */
    suspend fun requestWriteExternalStoragePermission(context: ContextMP): Boolean

    /**
     * 打开系统设置手动授权通知权限
     */
    fun openSystemNotificationSettings(context: ContextMP)

    /**
     * Android only. 请求一个完全授予可读写权限的外部共享空间路径，返回其 URL string
     */
    suspend fun requestExternalDocumentTree(context: ContextMP): String?

    /**
     * Android 17+ (targetSdk 37) 起, 访问局域网 (SSDP 组播、连接电视的 LAN IP、电视回连本机 server)
     * 需要运行时权限 `ACCESS_LOCAL_NETWORK`. 投屏发现设备前调用.
     *
     * @return `true` 已授权或该平台不需要, `false` 用户拒绝
     */
    suspend fun requestLocalNetworkPermission(context: ContextMP): Boolean = true
}

object GrantedPermissionManager : PermissionManager {
    override fun checkNotificationPermission(context: ContextMP): Boolean {
        return true
    }
    
    override suspend fun requestNotificationPermission(context: ContextMP): Boolean {
        return true
    }

    override suspend fun requestWriteExternalStoragePermission(context: ContextMP): Boolean {
        return true
    }

    override fun openSystemNotificationSettings(context: ContextMP) {

    }

    override suspend fun requestExternalDocumentTree(context: ContextMP): String? {
        return null
    }
}
