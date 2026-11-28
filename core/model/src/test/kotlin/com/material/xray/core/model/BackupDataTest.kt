package com.material.xray.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class BackupDataTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `old backup leaves subscription JSON preference unset`() {
        val backup = json.decodeFromString<BackupData>(
            """
            {
              "subscriptions": [{"name": "Provider", "url": "https://example.com/sub"}],
              "bypassedApps": [],
              "settings": {"subscription_prefer_json": "false"}
            }
            """.trimIndent(),
        )

        assertNull(backup.subscriptions.single().preferJson)
        assertFalse(backup.subscriptions.single().allowInsecureUpdates)
    }
}
