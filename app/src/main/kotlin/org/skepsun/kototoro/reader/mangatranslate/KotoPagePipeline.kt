package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.reader.translate.domain.ReaderPageTranslationProcessor

/**
 * r93: the pieces the runner needs from the app graph: the ported page processor and the
 * settings object its pipeline reads.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface KotoPagePipelineEntryPoint {
    fun pageTranslationProcessor(): ReaderPageTranslationProcessor
    fun appSettings(): AppSettings
}

/**
 * r93: gives the runner the ported page processor, which is a singleton in the app graph.
 *
 * The processor is built by Hilt (its engines, caches and settings all come from there), so the
 * runner reaches it through an entry point rather than constructing a second copy.
 */
internal object KotoPagePipeline {

    @Volatile
    private var cachedProcessor: ReaderPageTranslationProcessor? = null

    @Volatile
    private var cachedSettings: AppSettings? = null

    fun processor(context: Context): ReaderPageTranslationProcessor? = cachedProcessor ?: runCatching {
        entryPoint(context).pageTranslationProcessor()
    }.getOrNull()?.also { cachedProcessor = it }

    fun settings(context: Context): AppSettings? = cachedSettings ?: runCatching {
        entryPoint(context).appSettings()
    }.getOrNull()?.also { cachedSettings = it }

    private fun entryPoint(context: Context): KotoPagePipelineEntryPoint = EntryPointAccessors.fromApplication(
        context.applicationContext,
        KotoPagePipelineEntryPoint::class.java,
    )
}
