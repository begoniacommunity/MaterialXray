package com.material.xray.core.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileNameParsingTest {
    @Test
    fun `parses user names from pm list users output`() {
        val output = """
            Users:
                UserInfo{0:Owner:c13} running
                UserInfo{10:Work profile:1030} running
                UserInfo{11:Island:40001030} running
        """.trimIndent()

        assertEquals(
            mapOf(
                0 to "Owner",
                10 to "Work profile",
                11 to "Island",
            ),
            parseSystemUserNames(output),
        )
    }

    @Test
    fun `extracts badge name around sentinel and ignores unbadged labels`() {
        val sentinel = "__mxray_profile__"
        assertNull(extractBadgedProfileName(sentinel, sentinel))
        assertEquals("Work", extractBadgedProfileName("Work $sentinel", sentinel))
        assertEquals("Work profile", extractBadgedProfileName("$sentinel (Work profile)", sentinel))
        assertEquals("Рабочий", extractBadgedProfileName("Рабочий $sentinel", sentinel))
    }

    @Test
    fun `strips trailing profile postfix for work profiles only`() {
        assertEquals("Owner", normalizeProfileDisplayName("Owner", workProfile = false))
        assertEquals("Work", normalizeProfileDisplayName("Work profile", workProfile = true))
        assertEquals("Рабочий", normalizeProfileDisplayName("Рабочий профиль", workProfile = true))
        assertEquals("Island", normalizeProfileDisplayName("Island", workProfile = true))
        assertEquals("Shelter", normalizeProfileDisplayName("Shelter - profile", workProfile = true))
        assertEquals("Profile", normalizeProfileDisplayName("Profile", workProfile = true))
    }
}
