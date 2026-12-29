package com.example.livetranslate.translation

import android.util.LruCache
import com.example.livetranslate.core.ExtractedNode
import com.example.livetranslate.core.TranslatedBlock
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

object TextNoiseFilter {
    private val TIMESTAMP_REGEX = Regex("""^\d{1,2}:\d{2}(:\d{2})?(\s?[aApP][mM])?$""")
    private val NUMERIC_ONLY_REGEX = Regex("""^[\d\s.,:/%+\-()₹$€£]+$""")

    private fun isCjkOrHangul(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
            block == Character.UnicodeBlock.HANGUL_JAMO
    }

    fun isTranslatable(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (TIMESTAMP_REGEX.matches(text)) return false
        if (NUMERIC_ONLY_REGEX.matches(text)) return false

        val nonWhitespace = text.filter { !it.isWhitespace() }
        if (nonWhitespace.isEmpty()) return false

        // Allow single CJK/Hangul characters (common in manhwa/manga SFX & short words)
        if (nonWhitespace.length == 1) {
            return isCjkOrHangul(nonWhitespace[0])
        }

        val letterCount = nonWhitespace.count { it.isLetter() }
        return letterCount >= 2 && (letterCount.toFloat() / nonWhitespace.length) >= 0.45f
    }
}

interface TranslationProvider {
    suspend fun prepare(
        sourceLang: String,
        targetLang: String,
        onDownloadStateChanged: (Boolean) -> Unit = {}
    ): Boolean

    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
        onDownloadStateChanged: (Boolean) -> Unit = {}
    ): Map<String, String>

    fun close()
}

class MlKitTranslationProvider : TranslationProvider {
    private val mutex = Mutex()
    private var activeTranslator: Translator? = null
    private var activePair: Pair<String, String>? = null
    private var isModelReady = false

    override suspend fun prepare(
        sourceLang: String,
        targetLang: String,
        onDownloadStateChanged: (Boolean) -> Unit
    ): Boolean = mutex.withLock {
        val requestedPair = sourceLang to targetLang
        if (activePair == requestedPair && activeTranslator != null && isModelReady) {
            return@withLock true
        }

        activeTranslator?.close()
        isModelReady = false

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(targetLang)
            .build()
        val translator = Translation.getClient(options)

        onDownloadStateChanged(true)
        val success = try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()
            true
        } catch (_: Exception) {
            translator.close()
            false
        } finally {
            onDownloadStateChanged(false)
        }

        if (success) {
            activeTranslator = translator
            activePair = requestedPair
            isModelReady = true
        } else {
            activeTranslator = null
            activePair = null
        }
        success
    }

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
        onDownloadStateChanged: (Boolean) -> Unit
    ): Map<String, String> = coroutineScope {
        val ready = prepare(sourceLang, targetLang, onDownloadStateChanged)
        val translator = activeTranslator
        if (!ready || translator == null) return@coroutineScope emptyMap()

        texts.map { text ->
            async(Dispatchers.Default) {
                val translated = runCatching { translator.translate(text).await() }.getOrNull()
                text to translated
            }
        }.awaitAll()
            .mapNotNull { (orig, tr) -> if (tr != null) orig to tr else null }
            .toMap()
    }

    override fun close() {
        activeTranslator?.close()
        activeTranslator = null
        activePair = null
        isModelReady = false
    }
}

class TranslationManager(
    private var provider: TranslationProvider = MlKitTranslationProvider(),
    maxCacheEntries: Int = 3_000
) {
    private val lruCache = LruCache<String, String>(maxCacheEntries)

    fun swapProvider(newProvider: TranslationProvider) {
        provider.close()
        provider = newProvider
    }

    suspend fun translateNodes(
        nodes: List<ExtractedNode>,
        sourceLang: String,
        targetLang: String,
        onDownloadStateChanged: (Boolean) -> Unit = {}
    ): List<TranslatedBlock> = withContext(Dispatchers.Default) {
        if (nodes.isEmpty() || sourceLang == targetLang) return@withContext emptyList()

        val validNodes = nodes.filter { TextNoiseFilter.isTranslatable(it.originalText) }
        if (validNodes.isEmpty()) return@withContext emptyList()

        val resolvedMap = mutableMapOf<String, String>()
        val cacheMisses = linkedSetOf<String>()

        for (node in validNodes) {
            val key = cacheKey(sourceLang, targetLang, node.originalText)
            val cached = synchronized(lruCache) { lruCache.get(key) }
            if (cached != null) {
                resolvedMap[node.originalText] = cached
            } else {
                cacheMisses.add(node.originalText)
            }
        }

        if (cacheMisses.isNotEmpty()) {
            val freshlyTranslated = provider.translateBatch(
                texts = cacheMisses.toList(),
                sourceLang = sourceLang,
                targetLang = targetLang,
                onDownloadStateChanged = onDownloadStateChanged
            )
            synchronized(lruCache) {
                freshlyTranslated.forEach { (original, translated) ->
                    lruCache.put(cacheKey(sourceLang, targetLang, original), translated)
                    resolvedMap[original] = translated
                }
            }
        }

        validNodes.mapNotNull { node ->
            val translated = resolvedMap[node.originalText] ?: return@mapNotNull null
            if (translated.equals(node.originalText, ignoreCase = true)) return@mapNotNull null

            TranslatedBlock(
                id = node.id,
                originalText = node.originalText,
                translatedText = translated,
                bounds = node.bounds
            )
        }
    }

    private fun cacheKey(source: String, target: String, text: String) =
        "$source:$target:$text"

    fun clearCache() {
        synchronized(lruCache) { lruCache.evictAll() }
    }
}
