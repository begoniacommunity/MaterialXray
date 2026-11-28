package com.material.xray.core.navigation

import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.serialization.NavKeySerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class AppNavKeySerializationTest {
    private val keys: List<AppNavKey> = TopLevelKeys + listOf(
        DnsSettingsKey,
        LocalProxySettingsKey,
        XrayCoreSettingsKey,
        ConfigViewerKey(ConfigViewerTarget.Running),
        ConfigViewerKey(ConfigViewerTarget.Server(serverId = 42, name = "Tokyo \"edge\"")),
        RoutingRuleViewerKey(payload = """{"ruleId":7,"title":"Block ads"}"""),
        RoutingRuleEditorKey(payload = """{"id":null,"domains":["example.com"]}"""),
    )

    @Test
    fun `every key round-trips through the serializer the back stack uses`() {
        val serializer = NavKeySerializer<NavKey>()
        keys.forEach { key ->
            assertEquals(key, Json.decodeFromString(serializer, Json.encodeToString(serializer, key)))
        }
    }
}
