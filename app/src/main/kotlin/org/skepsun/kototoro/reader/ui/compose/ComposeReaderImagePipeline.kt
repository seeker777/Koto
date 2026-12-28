package org.skepsun.kototoro.reader.ui.compose

import android.net.Uri
import androidx.compose.ui.unit.IntRect
import androidx.core.net.toFile
import dagger.hilt.android.scopes.ActivityRetainedScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.skepsun.kototoro.core.LocalizedAppContext
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.image.BitmapDecoderCompat
import org.skepsun.kototoro.core.util.ext.isFileUri
import org.skepsun.kototoro.reader.domain.PageLoader
import org.skepsun.kototoro.reader.ui.pager.ReaderPage
import org.skepsun.kototoro.reader.ui.pager.ReaderPageSplit
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** Compose-owned image pipeline. It intentionally does not expose the legacy reader page state. */
interface ComposeReaderImagePipeline {

    fun observe(page: ReaderPage, force: Boolean = false): Flow<ComposeReaderImageState>

    fun cachedState(pageKey: Long): ComposeReaderImageState? = null

    fun cachedDisplayUri(pageKey: Long?): Uri? = null

    suspend fun cachedPageFile(url: String): Uri? = null

    suspend fun getTrimmedBounds(uri: Uri): IntRect? = null

    /** Reports decoded dimensions so shared reader state can create wide-page splits. */
    fun onImageDecoded(page: ReaderPage, width: Int, height: Int) = Unit
}

sealed interface ComposeReaderImageState {
    data object LoadingOriginal : ComposeReaderImageState

    data class Downloading(
        val progress: Float?,
    ) : ComposeReaderImageState

    data class PreviewReady(
        val previewUrl: String,
    ) : ComposeReaderImageState

    data class OriginalReady(
        val original: Uri,
        val isAnimated: Boolean = false,
    ) : ComposeReaderImageState

    data class Enhancing(
        val original: Uri,
        val progress: Float?,
    ) : ComposeReaderImageState

    data class EnhancedReady(
        val original: Uri,
        val enhanced: Uri,
        val isAnimated: Boolean = false,
    ) : ComposeReaderImageState

    data class Failed(
        val original: Uri?,
        val cause: Throwable,
    ) : ComposeReaderImageState
}

/** A cancellable enhancement stage. Implementations are scoped to the Compose reader lifecycle. */
fun interface ComposeImageEnhancer {

    suspend fun enhance(request: ComposeImageEnhancementRequest): Uri?
}

data class ComposeImageEnhancementRequest(
    val pageKey: Long,
    val original: Uri,
    val engine: String,
    val model: String,
    val noiseLevel: Int,
)

@ActivityRetainedScoped
class DefaultComposeReaderImagePipeline @Inject constructor(
    @LocalizedAppContext private val context: android.content.Context,
    private val pageLoader: PageLoader,
    private val settings: AppSettings,
    private val enhancementController: org.skepsun.kototoro.reader.domain.ReaderPageEnhancementController,
) : ComposeReaderImagePipeline {

    val imageLoader get() = pageLoader.imageLoader
    private val metadataCache = ReaderImageMetadataCache()
    private val displayCache = ConcurrentHashMap<Long, Uri>()
    private val stateCache = ConcurrentHashMap<Long, ComposeReaderImageState>()
    fun cachedDisplay(pageKey: Long?): Uri? = cachedDisplayUri(pageKey)
    override fun cachedDisplayUri(pageKey: Long?): Uri? = pageKey?.let(displayCache::get)
    override suspend fun cachedPageFile(url: String): Uri? = pageLoader.cachedPageUri(url)
    override fun cachedState(pageKey: Long): ComposeReaderImageState? = stateCache[pageKey]
    override suspend fun getTrimmedBounds(uri: Uri): IntRect? = pageLoader.getTrimmedBounds(uri)?.let {
        IntRect(it.left, it.top, it.right, it.bottom)
    }

    override fun observe(page: ReaderPage, force: Boolean): Flow<ComposeReaderImageState> = channelFlow {
        val cachedState = stateCache[page.readerKey].takeUnless { force }
        if (cachedState != null) {
            send(cachedState)
        } else {
            send(ComposeReaderImageState.LoadingOriginal)
            resolveReaderPreviewUrl(page.preview, page.source.name)
                ?.let { send(ComposeReaderImageState.PreviewReady(it)) }
        }
        val task = pageLoader.loadPageAsync(page.toContentPage(), force)
        val progressJob = launch {
            task.progressAsFlow().collect { progress ->
                if (cachedState == null) {
                    send(ComposeReaderImageState.Downloading(progress.takeIf { it in 0f..1f }))
                }
            }
        }
        try {
            val display = task.await()
            val contentPage = page.toContentPage()
            val prepared = enhancementController.preparePage(
                page = contentPage,
                sourceUri = display,
                convertZipBitmap = { uri -> uri },
            )
            if (prepared.shouldScheduleTranslation) {
                enhancementController.scheduleTranslation(
                    page = contentPage,
                    sourceUri = prepared.translationSourceUri,
                    scope = this,
                    onRendered = { },
                )
            }
            val shown = enhancementController.resolveDisplayVariant(
                page = contentPage,
                currentUri = prepared.displayUri,
                showTranslated = true,
            ) ?: prepared.displayUri
            val isAnimated = shown == display && display.isFileUri() &&
                metadataCache.isAnimated(display.toString(), refresh = force) {
                    withContext(Dispatchers.IO) { BitmapDecoderCompat.isAnimated(display.toFile()) }
                }
            val ready = ComposeReaderImageState.OriginalReady(shown, isAnimated)
            displayCache[page.readerKey] = shown
            stateCache[page.readerKey] = ready
            send(ready)
            launch {
                enhancementController.observeTranslationUpdates().collect { updatedPageId ->
                    if (updatedPageId == page.id) {
                        val next = enhancementController.resolveDisplayVariant(
                            page = contentPage,
                            currentUri = display,
                            showTranslated = true,
                        ) ?: display
                        if (next != displayCache[page.readerKey]) {
                            val refreshed = ComposeReaderImageState.OriginalReady(next, false)
                            displayCache[page.readerKey] = next
                            stateCache[page.readerKey] = refreshed
                            send(refreshed)
                        }
                    }
                }
            }
        } finally {
            progressJob.cancel()
            pageLoader.releasePageTask(page.toContentPage(), task)
        }
    }.catch { error ->
        if (error is CancellationException) throw error
        emit(ComposeReaderImageState.Failed(original = null, cause = error))
    }

    override fun onImageDecoded(page: ReaderPage, width: Int, height: Int) {
        if (page.split == ReaderPageSplit.NONE && isWideReaderPage(width, height)) {
            pageLoader.widePageDetectedEvent.tryEmit(page.id)
        }
    }
}

internal class ReaderImageMetadataCache(
    private val maxEntries: Int = 512,
) {

    private val animated = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    suspend fun isAnimated(key: String, refresh: Boolean = false, probe: suspend () -> Boolean): Boolean {
        val candidate = CompletableDeferred<Boolean>()
        val existing = if (refresh) {
            animated.put(key, candidate)
            null
        } else {
            animated.putIfAbsent(key, candidate)
        }
        if (existing != null) return existing.await()
        return try {
            probe().also { result ->
                candidate.complete(result)
                trimCompletedEntries()
            }
        } catch (error: Throwable) {
            candidate.completeExceptionally(error)
            animated.remove(key, candidate)
            throw error
        }
    }

    private fun trimCompletedEntries() {
        if (animated.size <= maxEntries) return
        animated.entries.asSequence()
            .filter { it.value.isCompleted }
            .take(animated.size - maxEntries)
            .forEach { animated.remove(it.key, it.value) }
    }
}

internal fun isWideReaderPage(width: Int, height: Int): Boolean =
    width > 0 && height > 0 && width > height * WIDE_PAGE_RATIO

private const val WIDE_PAGE_RATIO = 1.15f

internal fun resolveReaderPreviewUrl(previewUrl: String?, sourceName: String): String? {
    return previewUrl?.takeUnless { it.isBlank() || sourceName.startsWith("JSON_") }
}
