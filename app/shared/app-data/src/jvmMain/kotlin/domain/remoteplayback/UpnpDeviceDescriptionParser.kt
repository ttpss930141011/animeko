/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.remoteplayback

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

data class UpnpAvTransportDevice(
    val usn: String,
    val friendlyName: String,
    val controlUrl: String,
)

object UpnpDeviceDescriptionParser {
    fun parseOrNull(xml: String, locationUrl: String, usn: String): UpnpAvTransportDevice? = runCatching {
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            // 防 XXE
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        val friendlyName = doc.getElementsByTagName("friendlyName").item(0)?.textContent?.trim() ?: "Unknown"
        val urlBase = doc.getElementsByTagName("URLBase").item(0)?.textContent?.trim()
        val resolutionBase = if (!urlBase.isNullOrEmpty()) urlBase else locationUrl
        val services = doc.getElementsByTagName("service")
        for (i in 0 until services.length) {
            val service = services.item(i) as Element
            val type = service.getElementsByTagName("serviceType").item(0)?.textContent?.trim() ?: continue
            if (!type.startsWith("urn:schemas-upnp-org:service:AVTransport:")) continue
            val controlUrl = service.getElementsByTagName("controlURL").item(0)?.textContent?.trim() ?: continue
            return UpnpAvTransportDevice(usn, friendlyName, URI(resolutionBase).resolve(controlUrl).toString())
        }
        null
    }.getOrNull()
}
