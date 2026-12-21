package com.material.xray

import com.material.xray.core.navigation.ConfigViewerKey
import com.material.xray.core.navigation.ConfigViewerTarget
import com.material.xray.core.navigation.DetailKey
import com.material.xray.core.navigation.DnsSettingsKey
import com.material.xray.core.navigation.LocalProxySettingsKey
import com.material.xray.core.navigation.RoutingRuleEditorKey
import com.material.xray.core.navigation.RoutingRuleViewerKey
import com.material.xray.core.navigation.XrayCoreSettingsKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailActivityTest {

    @Test
    fun `every DetailKey round-trips through DetailActivity encoding`() {
        val keys: List<DetailKey> = listOf(
            DnsSettingsKey,
            LocalProxySettingsKey,
            XrayCoreSettingsKey,
            ConfigViewerKey(ConfigViewerTarget.Running),
            ConfigViewerKey(ConfigViewerTarget.Server(serverId = 7L, name = "DE #1")),
            RoutingRuleViewerKey(payload = """{"name":"Direct"}"""),
            RoutingRuleEditorKey(payload = """{"rule":{"id":"1"}}"""),
        )

        keys.forEach { key ->
            val encoded = DetailActivity.encodeDetailKey(key)
            assertEquals(key, DetailActivity.decodeDetailKey(encoded))
        }
    }

    @Test
    fun `decodeDetailKey returns null for missing or invalid payloads`() {
        assertNull(DetailActivity.decodeDetailKey(null))
        assertNull(DetailActivity.decodeDetailKey(""))
        assertNull(DetailActivity.decodeDetailKey("{not-valid"))
    }
}
