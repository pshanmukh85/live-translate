package com.example.livetranslate.extraction

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.livetranslate.android.toTextBounds
import com.example.livetranslate.core.BoundingBoxParagraphMerger
import com.example.livetranslate.core.ExtractedNode
import com.example.livetranslate.core.TranslationSessionController
import com.example.livetranslate.translation.TranslationManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class LiveTranslateAccessibilityService : AccessibilityService() {

    @Inject lateinit var sessionController: TranslationSessionController
    @Inject lateinit var translationManager: TranslationManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var debounceJob: Job? = null
    private var lastContentPackage: String? = null

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val MIN_BOX_WIDTH_PX = 24
        private const val MIN_BOX_HEIGHT_PX = 18
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        // CRITICAL FIX:
        // Our own floating overlay & SystemUI (status bar, screen recorder, notifications)
        // constantly emit TYPE_WINDOW_STATE_CHANGED. Ignoring them WITHOUT calling clearOverlays()
        // prevents translated text from disappearing after 0.5 seconds.
        if (pkg == SYSTEM_UI_PACKAGE) return
        if (pkg == applicationContext.packageName) {
            val className = event.className?.toString() ?: ""
            // Only clear overlays if the user explicitly opened MainActivity
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                className.contains("MainActivity")
            ) {
                debounceJob?.cancel()
                sessionController.clearOverlays()
            }
            return
        }

        // Excluded apps: clear overlays and skip
        if (pkg in sessionController.excludedPackages.value) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                debounceJob?.cancel()
                sessionController.clearOverlays()
                lastContentPackage = pkg
            }
            return
        }

        val appSwitched = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != lastContentPackage
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastContentPackage = pkg
            sessionController.updateForegroundPackage(pkg)
        }

        if (!sessionController.isActive.value) return

        // OCR Mode: keep scanned translations pinned on screen until the user genuinely scrolls
        // or switches to a different app. Do NOT clear on minor window animations/popups.
        if (sessionController.isOcrFallbackEnabled.value) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED || appSwitched) {
                sessionController.clearOverlays()
                scheduleDebouncedOcrTrigger(debounceMs = 700L)
            }
            return
        }

        // Primary Mode: Native Accessibility extraction
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                sessionController.clearOverlays()
                scheduleAccessibilityExtraction(debounceMs = 250L)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (appSwitched) sessionController.clearOverlays()
                scheduleAccessibilityExtraction(debounceMs = 250L)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                scheduleAccessibilityExtraction(debounceMs = 350L)
            }
        }
    }

    private fun scheduleDebouncedOcrTrigger(debounceMs: Long) {
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(debounceMs)
            sessionController.requestOcrScan()
        }
    }

    private fun scheduleAccessibilityExtraction(debounceMs: Long) {
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(debounceMs)
            val root = rootInActiveWindow ?: return@launch

            val rootPkg = root.packageName?.toString()
            if (rootPkg == applicationContext.packageName ||
                rootPkg == SYSTEM_UI_PACKAGE ||
                rootPkg in sessionController.excludedPackages.value
            ) {
                return@launch
            }

            val screenWidth = resources.displayMetrics.widthPixels
            val screenHeight = resources.displayMetrics.heightPixels
            val extracted = mutableListOf<ExtractedNode>()

            try {
                traverseLeafNodes(root, extracted, screenWidth, screenHeight)
            } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }

            if (extracted.isEmpty()) return@launch

            val mergedNodes = BoundingBoxParagraphMerger.merge(extracted)
            val translated = translationManager.translateNodes(
                nodes = mergedNodes,
                sourceLang = sessionController.sourceLang.value,
                targetLang = sessionController.targetLang.value,
                onDownloadStateChanged = { sessionController.setDownloadingModel(it) }
            )

            sessionController.updateTranslatedBlocks(translated)
            sessionController.setStatus(if (translated.isNotEmpty()) null else "No translatable text")
        }
    }

    private fun traverseLeafNodes(
        node: AccessibilityNodeInfo,
        outList: MutableList<ExtractedNode>,
        screenWidth: Int,
        screenHeight: Int,
        depth: Int = 0
    ) {
        if (depth > 40 || !node.isVisibleToUser || node.isPassword) return

        val rawText = node.text?.toString()?.trim()
        val isLeafOrTextNode = node.childCount == 0 || !rawText.isNullOrBlank()

        if (isLeafOrTextNode && !rawText.isNullOrBlank()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)

            val isOnScreen = rect.right > 0 && rect.bottom > 0 &&
                rect.left < screenWidth && rect.top < screenHeight
            if (!rect.isEmpty &&
                isOnScreen &&
                rect.width() >= MIN_BOX_WIDTH_PX &&
                rect.height() >= MIN_BOX_HEIGHT_PX
            ) {
                val stableId = "${rect.left}_${rect.top}_${rawText.hashCode()}"
                outList.add(ExtractedNode(stableId, rawText, rect.toTextBounds()))
            }
            if (node.childCount == 0) return
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            traverseLeafNodes(child, outList, screenWidth, screenHeight, depth + 1)
        }
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
        sessionController.clearOverlays()
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
