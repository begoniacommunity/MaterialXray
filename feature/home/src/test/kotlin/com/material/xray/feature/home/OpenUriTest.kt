package com.material.xray.feature.home

import androidx.compose.ui.platform.UriHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenUriTest {
    @Test
    fun `returns true when uri handler opens link`() {
        var openedUri: String? = null
        val handler = uriHandler { openedUri = it }

        assertTrue(handler.tryOpenUri("https://example.com/support"))
        assertEquals("https://example.com/support", openedUri)
    }

    @Test
    fun `returns false when uri handler throws illegal argument exception`() {
        val handler = uriHandler { uri ->
            throw IllegalArgumentException("Can't open $uri.")
        }

        assertFalse(handler.tryOpenUri("tg://resolve?domain=example"))
    }

    @Test
    fun `returns false when uri handler throws security exception`() {
        val handler = uriHandler {
            throw SecurityException("Permission denied")
        }

        assertFalse(handler.tryOpenUri("content://example/private"))
    }

    @Test
    fun `propagates unrelated exceptions`() {
        val handler = uriHandler {
            error("Unexpected failure")
        }

        assertThrows(IllegalStateException::class.java) {
            handler.tryOpenUri("https://example.com")
        }
    }

    private fun uriHandler(onOpen: (String) -> Unit): UriHandler = object : UriHandler {
        override fun openUri(uri: String) {
            onOpen(uri)
        }
    }
}
