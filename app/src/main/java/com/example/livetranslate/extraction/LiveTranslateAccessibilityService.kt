package com.example.livetranslate.extraction

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.livetranslate.android.toTextBounds
import com.example.livetranslate.core.BoundingBoxParagraphMerger
import com.example.livetranslate.core.ExtractedNode
import com.example.livetranslate.core.TranslationSessionController
import com.example.livetranslate.overlay.BoundingBoxColorSampler
import com.example.livetranslate.translation.TranslationManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlin.coroutines.resume

@AndroidEntryPoint
class LiveTranslateAccessibilityService : AccessibilityService() {

    @Inject lateinit var sessionController: TranslationSessionController
    @Inject lateinit var translationManager: TranslationManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private var debounceJob: Job? = null
    private var lastScreenshotMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !sessionController.isActive.value) return
        if (sessionController.isOcrFallbackEnabled.value) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg in sessionController.excludedPackages.value) {
            sessionController.clearOverlays()
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                sessionController.clearOverlays()
                scheduleExtraction(debounceMs = 200L)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                scheduleExtraction(debounceMs = 250L)
            }
        }
    }

    private fun scheduleExtraction(debounceMs: Long) {
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(debounceMs)
            val root = rootInActiveWindow ?: return@launch
            val extracted = mutableListOf<ExtractedNode>()
            try {
                traverseNodeTree(root, extracted)
            } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }

            if (extracted.isEmpty()) return@launch

            val mergedNodes = BoundingBoxParagraphMerger.merge(extracted)
            val translated = translationManager.translateNodes(
                nodes = mergedNodes,
                sourceLang = sessionController.sourceLang.value,
                targetLang = sessionController.targetLang.value
            )

            val screenshot = captureAccessibilityScreenshot()
            val enriched = if (screenshot != null) {
                try {
                    translated.map { block ->
                        val colors = BoundingBoxColorSampler.sample(screenshot, block.bounds)
                        block.copy(
                            backgroundColor = colors.backgroundColor,
                            textColor = colors.textColor
                        )
                    }
                } finally {
                    screenshot.recycle()
                }
            } else {
                translated
            }

            sessionController.updateTranslatedBlocks(enriched)
        }
    }

    private fun traverseNodeTree(
        node: AccessibilityNodeInfo,
        outList: MutableList<ExtractedNode>,
        depth: Int = 0
    ) {
        if (depth > 40 || !node.isVisibleToUser || node.isPassword) return

        val rawText = node.text?.toString()?.trim()
        if (!rawText.isNullOrEmpty() && rawText.length >= 2) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.width() > 10 && rect.height() > 10) {
                val stableId = "${rect.left}_${rect.top}_${rawText.hashCode()}"
                outList.add(ExtractedNode(stableId, rawText, rect.toTextBounds()))
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            traverseNodeTree(child, outList, depth + 1)
        }
    }

    private suspend fun captureAccessibilityScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val now = System.currentTimeMillis()
        if (now - lastScreenshotMs < 1_100L) return null
        lastScreenshotMs = now

        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val bitmap = try {
                            val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            val copy = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            copy
                        } catch (_: Exception) {
                            null
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) cont.resume(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
        sessionController.clearOverlays()
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        screenshotExecutor.shutdown()
    }
}
