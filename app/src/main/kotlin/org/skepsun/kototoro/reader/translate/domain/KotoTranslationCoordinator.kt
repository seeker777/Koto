package org.skepsun.kototoro.reader.translate.domain

import android.content.Context

/**
 * r93: the one step of the ported page path that is ours.
 *
 * Everything around it - the bubble detector, the per-box OCR, the merge rules, the bubble
 * geometry, the text fitting and the paint - is the pipeline the build he liked runs. This is
 * where a list of source strings becomes Arabic: the reader installs [KotoTranslationBridge.translate]
 * and the ported processor asks it, exactly where it used to ask its own translation engine.
 */
internal object KotoTranslationBridge {

    /** Installed by the translation runner: source texts in, translated texts out. */
    @Volatile
    var translate: (suspend (texts: List<String>, sourceLang: String, targetLang: String) -> Map<String, String>)? = null

    /** The last page's answers, so the runner can keep its own record of what was drawn. */
    @Volatile
    var lastTranslations: Map<String, String> = emptyMap()
}

internal class KotoTranslationCoordinator(
    @Suppress("unused") private val context: Context,
) {

    suspend fun translateBlocksCached(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        if (texts.isEmpty()) return emptyMap()
        val translate = KotoTranslationBridge.translate ?: return emptyMap()
        val answers = runCatching { translate(texts, sourceLang, targetLang) }.getOrDefault(emptyMap())
        if (answers.isNotEmpty()) {
            KotoTranslationBridge.lastTranslations = answers
        }
        return answers
    }
}
