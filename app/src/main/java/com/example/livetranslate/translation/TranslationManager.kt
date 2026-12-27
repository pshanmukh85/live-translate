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

interface TranslationProvider {
    suspend fun prepare(sourceLang: String, targetLang: String)
    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String
    ): Map<String, String>
    fun close()
}

class MlKitTranslationProvider : TranslationProvider {
    private val mutex = Mutex()
    private var activeTranslator: Translator? = null
    private var activePair: Pair<String, String>? = null

    override suspend fun prepare(sourceLang: String, targetLang: String) {
        mutex.withLock {
            val requestedPair = sourceLang to targetLang
            if (activePair == requestedPair && activeTranslator != null) return

            activeTranslator?.close()
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceLang)
                .setTargetLanguage(targetLang)
                .build()

            val translator = Translation.getClient(options)
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()

            activeTranslator = translator
            activePair = requestedPair
        }
    }

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String
    ): Map<String, String> = coroutineScope {
        prepare(sourceLang, targetLang)
        val translator = activeTranslator ?: return@coroutineScope emptyMap()

        texts.map { text ->
            async(Dispatchers.Default) {
                val result = runCatching { translator.translate(text).await() }
                    .getOrDefault(text)
                text to result
            }
        }.awaitAll().toMap()
    }

    override fun close() {
        activeTranslator?.close()
        activeTranslator = null
        activePair = null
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
        targetLang: String
    ): List<TranslatedBlock> = withContext(Dispatchers.Default) {
        if (nodes.isEmpty() || sourceLang == targetLang) return@withContext emptyList()

        val resolvedMap = mutableMapOf<String, String>()
        val cacheMisses = linkedSetOf<String>()

        for (node in nodes) {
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
                targetLang = targetLang
            )
            synchronized(lruCache) {
                freshlyTranslated.forEach { (original, translated) ->
                    lruCache.put(cacheKey(sourceLang, targetLang, original), translated)
                    resolvedMap[original] = translated
                }
            }
        }

        nodes.mapNotNull { node ->
            val translated = resolvedMap[node.originalText] ?: return@mapNotNull null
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
