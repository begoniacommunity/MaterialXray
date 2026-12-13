package com.material.xray.feature.home

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrFrameDecoderTest {

    @Test
    fun `decodes standard dark-on-light QR code`() {
        val decoder = QrFrameDecoder()
        val payload = "vless://example-uuid@example.com:443#Demo"
        val (luminance, width, height) = encodeQrLuminance(payload, inverted = false)

        val decoded = decoder.decodeLuminance(luminance, width, height)

        assertEquals(payload, decoded)
    }

    @Test
    fun `decodes inverted light-on-dark QR code on second pass`() {
        val decoder = QrFrameDecoder()
        val payload = "https://example.com/sub/inverted"
        val (luminance, width, height) = encodeQrLuminance(payload, inverted = true)

        val decoded = decoder.decodeLuminance(luminance, width, height)

        assertEquals(payload, decoded)
    }

    @Test
    fun `skips inverted second pass when cancelled after first pass`() {
        val decoder = QrFrameDecoder()
        val (luminance, width, height) = encodeQrLuminance("https://example.com/sub/cancelled", inverted = true)
        var checks = 0

        val decoded = decoder.decodeLuminance(
            luminance = luminance,
            width = width,
            height = height,
            isCancelled = { ++checks >= 2 },
        )

        assertNull(decoded)
        assertEquals(2, checks)
    }

    @Test
    fun `skips decoding immediately when already cancelled`() {
        val decoder = QrFrameDecoder()
        val (luminance, width, height) = encodeQrLuminance("https://example.com/sub/immediate", inverted = false)

        val decoded = decoder.decodeLuminance(
            luminance = luminance,
            width = width,
            height = height,
            isCancelled = { true },
        )

        assertNull(decoded)
    }

    @Test
    fun `copies luminance rows and decodes independently of source buffer`() {
        val decoder = QrFrameDecoder()
        val payload = "vless://copied@example.com:443#Copied"
        val (raw, width, height) = encodeQrLuminance(payload, inverted = false)
        val source = ByteBuffer.wrap(raw.copyOf())

        val luminance = decoder.copyLuminance(
            source = source,
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
        )
        // Corrupt the source buffer after copying to verify decode no longer depends on it.
        source.array().fill(0)

        assertEquals(payload, decoder.decodeLuminance(luminance, width, height))
    }

    private fun encodeQrLuminance(payload: String, inverted: Boolean): Triple<ByteArray, Int, Int> {
        val size = 160
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val luminance = ByteArray(size * size)
        val dark: Byte = if (inverted) 240.toByte() else 16.toByte()
        val light: Byte = if (inverted) 16.toByte() else 240.toByte()
        for (y in 0 until size) {
            for (x in 0 until size) {
                luminance[y * size + x] = if (matrix[x, y]) dark else light
            }
        }
        return Triple(luminance, size, size)
    }
}
