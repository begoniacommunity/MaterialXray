package com.material.xray.core.xray

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Migrates legacy Xray outbound schemas removed in Xray-core v26.12 (`settings.vnext`,
 * `settings.servers`, VMess `alterId`, and outbound `proxySettings`) into flat `settings` and
 * `streamSettings.sockopt.dialerProxy`.
 */
internal fun migrateLegacyOutbounds(outbounds: JsonArray): JsonArray = JsonArray(
    outbounds.map { element ->
        (element as? JsonObject)?.let(::migrateLegacyOutbound) ?: element
    },
)

internal fun migrateLegacyOutbound(outbound: JsonObject): JsonObject {
    val protocol = (outbound["protocol"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
    val updated = outbound.toMutableMap()
    if (protocol == "ss") {
        updated["protocol"] = JsonPrimitive("shadowsocks")
    }

    val legacyProxyTag = extractLegacyProxySettingsTag(updated.remove("proxySettings"))
    if (legacyProxyTag != null) {
        val stream = (updated["streamSettings"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        val sockopt = (stream["sockopt"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        val existingDialer = (sockopt["dialerProxy"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        if (existingDialer == null) {
            sockopt["dialerProxy"] = JsonPrimitive(legacyProxyTag)
            stream["sockopt"] = JsonObject(sockopt)
            updated["streamSettings"] = JsonObject(stream)
        }
    }

    val settings = updated["settings"] as? JsonObject
    if (settings != null) {
        val migratedSettings = when (protocol) {
            "vless" -> flattenVnextSettings(settings, defaultEncryption = "none", stripAlterId = false)
            "vmess" -> flattenVnextSettings(settings, defaultEncryption = null, stripAlterId = true)
            "trojan", "shadowsocks", "ss" -> flattenServersSettings(settings, extractUsers = false)
            "socks", "http" -> flattenServersSettings(settings, extractUsers = true)
            else -> settings
        }
        if (migratedSettings !== settings) {
            updated["settings"] = migratedSettings
        }
    }

    return if (updated == outbound) outbound else JsonObject(updated)
}

private fun extractLegacyProxySettingsTag(proxySettings: JsonElement?): String? {
    val obj = proxySettings as? JsonObject ?: return null
    val tagElement = obj["tag"] ?: obj.entries.firstOrNull { it.key.equals("tag", ignoreCase = true) }?.value
    return (tagElement as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
}

private fun flattenVnextSettings(
    settings: JsonObject,
    defaultEncryption: String?,
    stripAlterId: Boolean,
): JsonObject {
    val vnextEntry = (settings["vnext"] as? JsonArray)?.firstOrNull { it is JsonObject } as? JsonObject
    if (vnextEntry == null && "vnext" !in settings) {
        return if (stripAlterId && "alterId" in settings) {
            JsonObject(settings.filterKeys { it != "alterId" })
        } else {
            settings
        }
    }
    val flat = LinkedHashMap<String, JsonElement>()
    settings.forEach { (key, value) ->
        if (key != "vnext" && (!stripAlterId || key != "alterId")) {
            flat[key] = value
        }
    }
    vnextEntry?.forEach { (key, value) ->
        if (key != "users" && (!stripAlterId || key != "alterId")) {
            flat[key] = value
        }
    }
    val user = (vnextEntry?.get("users") as? JsonArray)?.firstOrNull { it is JsonObject } as? JsonObject
    user?.forEach { (key, value) ->
        if (!stripAlterId || key != "alterId") {
            flat[key] = value
        }
    }
    if (defaultEncryption != null && user != null) {
        val currentEncryption = (flat["encryption"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (currentEncryption.isNullOrEmpty()) {
            flat["encryption"] = JsonPrimitive(defaultEncryption)
        }
    }
    return JsonObject(flat)
}

private fun flattenServersSettings(
    settings: JsonObject,
    extractUsers: Boolean,
): JsonObject {
    val serverEntry = (settings["servers"] as? JsonArray)?.firstOrNull { it is JsonObject } as? JsonObject
    if (serverEntry == null && "servers" !in settings) return settings

    val flat = LinkedHashMap<String, JsonElement>()
    settings.forEach { (key, value) ->
        if (key != "servers") {
            flat[key] = value
        }
    }
    serverEntry?.forEach { (key, value) ->
        if (!extractUsers || key != "users") {
            flat[key] = value
        }
    }
    if (extractUsers) {
        val user = (serverEntry?.get("users") as? JsonArray)?.firstOrNull { it is JsonObject } as? JsonObject
        user?.forEach { (key, value) ->
            flat[key] = value
        }
    }
    return JsonObject(flat)
}
