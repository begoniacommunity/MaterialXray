package com.material.xray.feature.home

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer

internal class QrFrameDecoder(
    private val luminanceBuffers: QrLuminanceBuffers = QrLuminanceBuffers(),
) {
    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    fun copyLuminance(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): ByteArray = luminanceBuffers.copyLuminance(
        source = source,
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
    )

    fun decodeLuminance(
        luminance: ByteArray,
        width: Int,
        height: Int,
        isCancelled: () -> Boolean = { false },
    ): String? {
        if (isCancelled()) return null
        decode(luminanceSource(luminance, width, height))?.let { return it }
        if (isCancelled()) return null

        val inverted = luminanceBuffers.invert(luminance)
        return decode(luminanceSource(inverted, width, height))
    }

    private fun luminanceSource(bytes: ByteArray, width: Int, height: Int) = PlanarYUVLuminanceSource(
        bytes,
        width,
        height,
        0,
        0,
        width,
        height,
        false,
    )

    private fun decode(source: PlanarYUVLuminanceSource): String? = try {
        qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: NotFoundException) {
        null
    } finally {
        qrReader.reset()
    }
}
