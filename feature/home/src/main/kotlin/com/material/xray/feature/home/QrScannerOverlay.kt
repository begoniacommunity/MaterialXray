package com.material.xray.feature.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size as AndroidSize
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.material.xray.core.ui.R
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun QrScannerOverlay(
    onScanQrCode: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnScanQrCode by rememberUpdatedState(onScanQrCode)
    var scanner by remember { mutableStateOf<Camera2QrScanner?>(null) }
    var cameraUnavailable by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            scanner?.stop()
            scanner = null
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { viewContext ->
                ScannerTextureView(viewContext).also { textureView ->
                    scanner = Camera2QrScanner(
                        context = viewContext.applicationContext,
                        textureView = textureView,
                        onScanQrCode = { result ->
                            textureView.post { currentOnScanQrCode(result) }
                        },
                        onCameraUnavailable = {
                            textureView.post { cameraUnavailable = true }
                        },
                    ).also { it.start() }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        ScannerMask(modifier = Modifier.fillMaxSize())

        Text(
            text = stringResource(R.string.home_scan_qr_code),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 52.dp),
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
        )

        if (cameraUnavailable) {
            Text(
                text = stringResource(R.string.home_camera_unavailable),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 48.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
        }

        TextButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 42.dp),
        ) {
            Text(stringResource(R.string.home_action_close), color = Color.White)
        }
    }
}

@Composable
private fun ScannerMask(modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier.graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
        },
    ) {
        drawRect(Color.Black.copy(alpha = 0.66f))

        val scanSize = size.minDimension * 0.72f
        val topLeft = Offset(
            x = (size.width - scanSize) / 2f,
            y = (size.height - scanSize) / 2f,
        )
        drawRect(
            color = Color.Transparent,
            topLeft = topLeft,
            size = Size(scanSize, scanSize),
            blendMode = BlendMode.Clear,
        )
        drawRect(
            color = Color.White,
            topLeft = topLeft,
            size = Size(scanSize, scanSize),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

private class ScannerTextureView(context: Context) : TextureView(context) {
    private var focusPoint: Pair<Float, Float>? = null
    var onFocusRequested: ((Float, Float) -> Unit)? = null

    init {
        isClickable = true
        contentDescription = context.getString(R.string.home_scan_qr_code)
    }

    fun prepareFocus(x: Float, y: Float) {
        focusPoint = x to y
    }

    override fun performClick(): Boolean {
        super.performClick()
        val point = focusPoint
        focusPoint = null
        onFocusRequested?.invoke(point?.first ?: width / 2f, point?.second ?: height / 2f)
        return true
    }
}

private class Camera2QrScanner(
    private val context: Context,
    private val textureView: ScannerTextureView,
    private val onScanQrCode: (String) -> Unit,
    private val onCameraUnavailable: () -> Unit,
) {
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val stopped = AtomicBoolean(false)
    private val qrDecoder = QrFrameDecoder()

    // Accessed only on the main thread.
    private var backgroundHandler: Handler? = null

    // Accessed only on the QrScannerCamera thread once started.
    private var cameraHandler: Handler? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var focusResetRunnable: Runnable? = null
    private var pendingShutdownTimeout: Runnable? = null
    private var cameraStarted = false
    private var cameraOpening = false
    private var resourcesClosed = false
    private var looperQuitScheduled = false
    private var resultDelivered = false

    fun start() {
        if (stopped.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        startBackgroundThread()
        textureView.surfaceTextureListener = surfaceTextureListener
        if (textureView.isAvailable) {
            textureView.surfaceTexture?.let(::postOpenCamera)
        }
        textureView.onFocusRequested = ::focusAt
        textureView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                textureView.prepareFocus(event.x, event.y)
                view.performClick()
            }
            true
        }
    }

    fun stop() {
        textureView.setOnTouchListener(null)
        textureView.onFocusRequested = null
        textureView.surfaceTextureListener = null
        if (!stopped.compareAndSet(false, true)) return
        val handler = backgroundHandler
        backgroundHandler = null
        handler?.post(::stopOnCameraThread)
    }

    private fun postOpenCamera(surfaceTexture: SurfaceTexture) {
        if (stopped.get()) return
        backgroundHandler?.post { openCamera(surfaceTexture) }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(surfaceTexture: SurfaceTexture) {
        if (stopped.get() || cameraStarted) return
        val handler = cameraHandler ?: return
        val selection = runCatching { selectBackCamera() }
            .onFailure { Log.e(TAG, "Failed to enumerate cameras", it) }
            .getOrNull()
        if (selection == null) {
            notifyCameraUnavailable()
            return
        }
        if (stopped.get()) return

        cameraStarted = true
        cameraCharacteristics = selection.characteristics
        imageReader = ImageReader.newInstance(
            selection.scanSize.width,
            selection.scanSize.height,
            ImageFormat.YUV_420_888,
            2,
        ).apply {
            setOnImageAvailableListener({ reader -> onImageAvailable(reader) }, handler)
        }

        val surface = runCatching {
            surfaceTexture.setDefaultBufferSize(selection.previewSize.width, selection.previewSize.height)
            Surface(surfaceTexture)
        }.onFailure { error ->
            Log.e(TAG, "Failed to create preview surface", error)
            releaseCameraHandles()
            notifyCameraUnavailable()
        }.getOrNull() ?: return
        previewSurface = surface

        cameraOpening = true
        runCatching { cameraManager.openCamera(selection.id, cameraStateCallback, handler) }
            .onFailure { error ->
                cameraOpening = false
                Log.e(TAG, "Failed to open camera", error)
                releaseCameraHandles()
                notifyCameraUnavailable()
            }
    }

    private fun createCaptureSession(device: CameraDevice) {
        if (stopped.get()) return
        val surface = previewSurface ?: return
        val readerSurface = imageReader?.surface ?: return
        val handler = cameraHandler ?: return
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (stopped.get() || cameraDevice == null) {
                    closeQuietly(session)
                    return
                }
                captureSession = session
                val request = previewRequestBuilder?.build() ?: return
                val activeHandler = cameraHandler ?: return
                runCatching { session.setRepeatingRequest(request, null, activeHandler) }
                    .onFailure { error ->
                        Log.e(TAG, "Failed to start camera preview", error)
                        releaseCameraHandles()
                        notifyCameraUnavailable()
                    }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Failed to configure camera session")
                closeQuietly(session)
                releaseCameraHandles()
                notifyCameraUnavailable()
            }
        }
        runCatching {
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configuration = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface), OutputConfiguration(readerSurface)),
                    { command -> handler.post(command) },
                    callback,
                )
                device.createCaptureSession(configuration)
            } else {
                createLegacyCaptureSession(device, listOf(surface, readerSurface), callback, handler)
            }
        }.onFailure { error ->
            Log.e(TAG, "Failed to create capture session", error)
            releaseCameraHandles()
            notifyCameraUnavailable()
        }
    }

    @Suppress("DEPRECATION")
    private fun createLegacyCaptureSession(
        device: CameraDevice,
        surfaces: List<Surface>,
        callback: CameraCaptureSession.StateCallback,
        handler: Handler,
    ) {
        device.createCaptureSession(surfaces, callback, handler)
    }

    private fun focusAt(viewX: Float, viewY: Float) {
        if (stopped.get()) return
        val normalizedX = viewX / textureView.width.coerceAtLeast(1)
        val normalizedY = viewY / textureView.height.coerceAtLeast(1)
        backgroundHandler?.post { focusOnCameraThread(normalizedX, normalizedY) }
    }

    private fun focusOnCameraThread(normalizedX: Float, normalizedY: Float) {
        if (stopped.get()) return
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val characteristics = cameraCharacteristics ?: return
        val handler = cameraHandler ?: return
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAfRegions <= 0 && maxAeRegions <= 0) return

        val sensorX = (normalizedX * activeArray.width()).roundToInt() + activeArray.left
        val sensorY = (normalizedY * activeArray.height()).roundToInt() + activeArray.top
        val focusRect = meteringRectangle(activeArray, sensorX, sensorY)

        runCatching {
            focusResetRunnable?.let(handler::removeCallbacks)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, handler)

            if (maxAfRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRect))
            }
            if (maxAeRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(focusRect))
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, handler)

            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            val reset = Runnable {
                if (stopped.get() || captureSession !== session) return@Runnable
                val activeHandler = cameraHandler ?: return@Runnable
                runCatching {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), null, activeHandler)
                }.onFailure { error ->
                    Log.w(TAG, "Failed to restore continuous autofocus", error)
                }
            }
            focusResetRunnable = reset
            handler.postDelayed(reset, FOCUS_LOCK_MS)
        }.onFailure { error ->
            Log.w(TAG, "Failed to focus camera", error)
        }
    }

    private fun meteringRectangle(activeArray: Rect, x: Int, y: Int): MeteringRectangle {
        val side = (activeArray.width().coerceAtMost(activeArray.height()) * 0.12f).roundToInt()
        val half = side / 2
        val left = (x - half).coerceIn(activeArray.left, activeArray.right - side)
        val top = (y - half).coerceIn(activeArray.top, activeArray.bottom - side)
        return MeteringRectangle(Rect(left, top, left + side, top + side), MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (stopped.get()) return
        val image = runCatching { reader.acquireLatestImage() }
            .onFailure { Log.w(TAG, "Failed to acquire camera frame", it) }
            .getOrNull()
            ?: return
        if (resultDelivered) {
            closeQuietly(image)
            return
        }

        val width: Int
        val height: Int
        val luminance: ByteArray
        try {
            width = image.width
            height = image.height
            val plane = image.planes[0]
            luminance = qrDecoder.copyLuminance(
                source = plane.buffer,
                width = width,
                height = height,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
            )
        } catch (error: RuntimeException) {
            Log.w(TAG, "Failed to read camera frame", error)
            return
        } finally {
            closeQuietly(image)
        }

        val result = qrDecoder.decodeLuminance(
            luminance = luminance,
            width = width,
            height = height,
            isCancelled = stopped::get,
        ) ?: return
        if (stopped.get() || resultDelivered) return
        resultDelivered = true
        onScanQrCode(result)
    }

    private fun releaseCameraHandles() {
        focusResetRunnable?.let { cameraHandler?.removeCallbacks(it) }
        focusResetRunnable = null
        closeQuietly(captureSession)
        captureSession = null
        closeQuietly(cameraDevice)
        cameraDevice = null
        imageReader?.setOnImageAvailableListener(null, null)
        closeQuietly(imageReader)
        imageReader = null
        previewSurface?.release()
        previewSurface = null
        previewRequestBuilder = null
    }

    private fun closeQuietly(resource: AutoCloseable?) {
        if (resource == null) return
        try {
            resource.close()
        } catch (error: Exception) {
            Log.w(TAG, "Failed to close camera resource", error)
        }
    }

    private fun stopOnCameraThread() {
        releaseCameraHandles()
        resourcesClosed = true
        if (!cameraOpening) {
            quitCameraLooper()
            return
        }
        val handler = cameraHandler ?: return
        val timeout = Runnable { quitCameraLooper() }
        pendingShutdownTimeout = timeout
        handler.postDelayed(timeout, CAMERA_CLOSE_TIMEOUT_MS)
    }

    private fun quitCameraLooper() {
        if (looperQuitScheduled) return
        looperQuitScheduled = true
        pendingShutdownTimeout?.let { cameraHandler?.removeCallbacks(it) }
        pendingShutdownTimeout = null
        cameraHandler = null
        Looper.myLooper()?.quitSafely()
    }

    private fun notifyCameraUnavailable() {
        if (!stopped.get()) onCameraUnavailable()
    }

    private fun selectBackCamera(): CameraSelection? {
        cameraManager.cameraIdList.forEach { id ->
            val characteristics = cameraManager.getCameraCharacteristics(id)
            val lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
            if (lensFacing != CameraCharacteristics.LENS_FACING_BACK) return@forEach
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@forEach
            val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                ?.chooseBestSize(targetWidth = 1280, targetHeight = 720)
                ?: return@forEach
            val scanSize = map.getOutputSizes(ImageFormat.YUV_420_888)
                ?.chooseBestSize(targetWidth = 1280, targetHeight = 720)
                ?: return@forEach
            return CameraSelection(id, characteristics, previewSize, scanSize)
        }
        return null
    }

    private fun Array<AndroidSize>.chooseBestSize(targetWidth: Int, targetHeight: Int): AndroidSize? = minByOrNull { size ->
        abs(size.width - targetWidth) + abs(size.height - targetHeight)
    }

    private fun startBackgroundThread() {
        if (backgroundHandler != null) return
        val thread = HandlerThread("QrScannerCamera").apply { start() }
        val handler = Handler(thread.looper)
        cameraHandler = handler
        backgroundHandler = handler
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            postOpenCamera(surface)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            stop()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private val cameraStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraOpening = false
            if (stopped.get()) {
                closeQuietly(camera)
                if (resourcesClosed) quitCameraLooper()
                return
            }
            cameraDevice = camera
            createCaptureSession(camera)
        }

        override fun onDisconnected(camera: CameraDevice) {
            cameraOpening = false
            Log.w(TAG, "Camera disconnected")
            closeQuietly(camera)
            if (cameraDevice === camera) cameraDevice = null
            if (stopped.get()) {
                if (resourcesClosed) quitCameraLooper()
                return
            }
            releaseCameraHandles()
            notifyCameraUnavailable()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            cameraOpening = false
            Log.e(TAG, "Camera error: $error")
            closeQuietly(camera)
            if (cameraDevice === camera) cameraDevice = null
            if (stopped.get()) {
                if (resourcesClosed) quitCameraLooper()
                return
            }
            releaseCameraHandles()
            notifyCameraUnavailable()
        }
    }

    private data class CameraSelection(
        val id: String,
        val characteristics: CameraCharacteristics,
        val previewSize: AndroidSize,
        val scanSize: AndroidSize,
    )

    private companion object {
        const val TAG = "QrScanner"
        const val FOCUS_LOCK_MS = 1_500L
        const val CAMERA_CLOSE_TIMEOUT_MS = 5_000L
    }
}
