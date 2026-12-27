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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicBoolean

class ScreenOcrFallbackManager(
    private val context: Context,
    private val onNodesExtracted: suspend (List<ExtractedNode>, Bitmap) -> Unit,
    private val onSessionStopped: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null

    private val isProcessing = AtomicBoolean(false)
    private var lastFrameTimestampMs = 0L
    private var lastFrameHash = 0
    private val minFrameIntervalMs = 650L

    fun start(resultCode: Int, data: Intent) {
        stop()

        val projectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection

        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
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

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                handleCapturedImage(image, width, height)
            }, handler)
        }

        virtualDisplay = projection.createVirtualDisplay(
            "LiveTranslateOcrDisplay",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            handler
        )
    }

    private fun handleCapturedImage(image: Image, width: Int, height: Int) {
        val now = System.currentTimeMillis()
        if (now - lastFrameTimestampMs < minFrameIntervalMs || !isProcessing.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastFrameTimestampMs = now

        val bitmap = try {
            imageToBitmap(image, width, height)
        } finally {
            image.close()
        }

        scope.launch {
            try {
                val frameHash = computeQuickFrameHash(bitmap)
                if (frameHash == lastFrameHash) return@launch
                lastFrameHash = frameHash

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
                bitmap.recycle()
                isProcessing.set(false)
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

    private fun computeQuickFrameHash(bitmap: Bitmap): Int {
        var hash = 17
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        for (y in 0 until bitmap.height step stepY) {
            for (x in 0 until bitmap.width step stepX) {
                hash = 31 * hash + bitmap.getPixel(x, y)
            }
        }
        return hash
    }

    fun stop() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        lastFrameHash = 0
    }

    fun destroy() {
        stop()
        textRecognizer.close()
        scope.cancel()
    }
}
