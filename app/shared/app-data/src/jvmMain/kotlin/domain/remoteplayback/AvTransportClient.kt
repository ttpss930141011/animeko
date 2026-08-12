/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

class AvTransportClient(private val soap: SoapCaller) {
    data class PositionInfo(val positionMillis: Long, val durationMillis: Long)

    suspend fun setAvTransportUri(controlUrl: String, mediaUrl: String, metadataDidl: String) {
        invoke(
            controlUrl, "SetAVTransportURI",
            "<CurrentURI>${DidlLite.escapeXml(mediaUrl)}</CurrentURI><CurrentURIMetaData>$metadataDidl</CurrentURIMetaData>",
        )
    }
    suspend fun play(controlUrl: String) = invoke(controlUrl, "Play", "<Speed>1</Speed>").let {}
    suspend fun pause(controlUrl: String) = invoke(controlUrl, "Pause", "").let {}
    suspend fun stop(controlUrl: String) = invoke(controlUrl, "Stop", "").let {}
    suspend fun seek(controlUrl: String, positionMillis: Long) =
        invoke(controlUrl, "Seek", "<Unit>REL_TIME</Unit><Target>${UpnpTime.format(positionMillis)}</Target>").let {}

    suspend fun getPositionInfo(controlUrl: String): PositionInfo? {
        val resp = invoke(controlUrl, "GetPositionInfo", "")
        val rel = UpnpTime.parseOrNull(tag(resp, "RelTime") ?: return null) ?: return null
        val duration = tag(resp, "TrackDuration")?.let { UpnpTime.parseOrNull(it) } ?: 0
        return PositionInfo(rel, duration)
    }
    suspend fun getTransportState(controlUrl: String): String? =
        tag(invoke(controlUrl, "GetTransportInfo", ""), "CurrentTransportState")

    private suspend fun invoke(controlUrl: String, action: String, args: String): String = soap.call(
        controlUrl,
        "\"$SERVICE#$action\"",
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"$SERVICE\"><InstanceID>0</InstanceID>$args</u:$action>" +
            "</s:Body></s:Envelope>",
    )

    // ponytail: 响应字段用正则取标签文本, 各家电视 XML 声明五花八门, DOM 解析反而脆
    private fun tag(xml: String, name: String): String? =
        Regex("<$name>([^<]*)</$name>").find(xml)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        private const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
    }
}
