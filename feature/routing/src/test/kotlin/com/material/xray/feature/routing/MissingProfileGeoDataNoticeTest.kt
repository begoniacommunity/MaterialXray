package com.material.xray.feature.routing

import org.junit.Assert.assertEquals
import org.junit.Test

class MissingProfileGeoDataNoticeTest {
    @Test
    fun `formats up to three distinct missing entries without truncation`() {
        assertEquals(
            "geosite:ru-blocked, geoip:ru-blocked",
            formatMissingGeoDataEntries(listOf("geosite:ru-blocked", "geoip:ru-blocked", "geosite:ru-blocked")),
        )
    }

    @Test
    fun `truncates additional missing entries with count suffix`() {
        assertEquals(
            "geosite:a, geosite:b, geosite:c (+2)",
            formatMissingGeoDataEntries(
                listOf("geosite:a", "geosite:b", "geosite:c", "geosite:d", "geoip:e"),
            ),
        )
    }
}
