package com.example.livetranslate.ocr

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import com.example.livetranslate.android.toTextBounds
import com.example.livetranslate.core.ExtractedNode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

class ScreenOcrFallbackManager(
    private val context: Context,
    private val setOverlayVisible: suspend (Boolean) -> Unit,
    private val onNodesExtracted: suspend (List<ExtractedNode>, Bitmap) -> Unit,
    private val onSessionStopped: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null

    private val isScanning = AtomicBoolean(false)
    @Volatile private var pendingFrameDeferred: CompletableDeferred<Bitmap?>? = null
    @Volatile private var latestBitmap: Bitmap? = null
    private val bitmapLock = Any()

    private var captureWidth = 0
    private var captureHeight = 0

    fun start(resultCode: Int, data: Intent) {
        stop()

        val projectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection

        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            captureWidth = bounds.width()
            captureHeight = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            captureWidth = metrics.widthPixels
            captureHeight = metrics.heightPixels
        }
        val densityDpi = context.resources.displayMetrics.densityDpi

        captureThread = HandlerThread("ScreenOcrCapture").apply { start() }
        val handler = Handler(captureThread!!.looper)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
                onSessionStopped()
            }
        }, handler)

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val bmp = try {
                    imageToBitmap(image, captureWidth, captureHeight)
                } catch (_: Exception) {
                    null
                } finally {
                    image.close()
                }
                if (bmp != null) {
                    synchronized(bitmapLock) {
                        latestBitmap?.recycle()
                        latestBitmap = bmp
                    }
                    pendingFrameDeferred?.let { deferred ->
                        if (!deferred.isCompleted) {
                            pendingFrameDeferred = null
                            deferred.complete(bmp.copy(Bitmap.Config.ARGB_8888, false))
                        }
                    }
                }
            }, handler)
        }

        virtualDisplay = projection.createVirtualDisplay(
            "LiveTranslateOcrDisplay",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            handler
        )
    }

    fun triggerCleanScan() {
        if (mediaProjection == null || !isScanning.compareAndSet(false, true)) return

        scope.launch {
            var cleanBitmap: Bitmap? = null
            try {
                // Arm capture BEFORE hiding the overlay so we catch the clean redraw frame
                val frameRequest = CompletableDeferred<Bitmap?>()
                pendingFrameDeferred = frameRequest

                setOverlayVisible(false)
                delay(80L)

                // Wait briefly for a fresh frame; fall back to cached frame on static screens
                cleanBitmap = withTimeoutOrNull(250L) { frameRequest.await() }
                    ?: synchronized(bitmapLock) {
                        latestBitmap?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
                    }
                pendingFrameDeferred = null
            } finally {
                setOverlayVisible(true)
            }

            try {
                val bitmap = cleanBitmap ?: return@launch
                val inputImage = InputImage.fromBitmap(bitmap, 0)
                val visionText = textRecognizer.process(inputImage).await()

                val nodes = visionText.textBlocks.flatMap { block ->
                    block.lines.mapNotNull { line ->
                        val box = line.boundingBox ?: return@mapNotNull null
                        val text = line.text.trim()
                        if (text.length < 2) return@mapNotNull null
                        ExtractedNode(
                            id = "${box.left}_${box.top}_${text.hashCode()}",
                            originalText = text,
                            bounds = box.toTextBounds()
                        )
                    }
                }
                onNodesExtracted(nodes, bitmap)
            } finally {
                cleanBitmap?.recycle()
                isScanning.set(false)
            }
        }
    }

    private fun imageToBitmap(image: Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width

        val paddedBitmap = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        paddedBitmap.copyPixelsFromBuffer(buffer)

        return if (rowPadding == 0) {
            paddedBitmap
        } else {
            val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
            paddedBitmap.recycle()
            cropped
        }
    }

    fun stop() {
        pendingFrameDeferred?.cancel()
        pendingFrameDeferred = null
        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
    }

    fun destroy() {
        stop()
        textRecognizer.close()
        scope.cancel()
    }
}
