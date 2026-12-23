package org.skepsun.kototoro.details.data

import org.skepsun.kototoro.BuildConfig
import org.skepsun.kototoro.core.model.getLocale
import org.skepsun.kototoro.core.model.isLocal
import org.skepsun.kototoro.core.model.withOverride
import org.skepsun.kototoro.core.ui.model.ContentOverride
import org.skepsun.kototoro.core.util.ext.takeIfUsableImageUri
import org.skepsun.kototoro.local.domain.model.LocalContent
import org.skepsun.kototoro.local.domain.model.isLocalChapterUrl
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.util.ifNullOrEmpty
import org.skepsun.kototoro.parsers.util.nullIfEmpty
import org.skepsun.kototoro.reader.data.filterChapters
import java.util.Locale

data class ContentDetails(
    private val manga: Content,
    private val localContent: LocalContent?,
    val override: ContentOverride?,
    val description: CharSequence?,
    val isLoaded: Boolean,
) {

    constructor(manga: Content) : this(
        manga = manga,
        localContent = null,
        override = null,
        description = null,
        isLoaded = false,
    )

    val id: Long
        get() = manga.id

    val allChapters: List<ContentChapter> by lazy { mergeChapters() }

    val chapters: Map<String?, List<ContentChapter>> by lazy {
        allChapters.groupBy { it.branch }
    }

    val isLocal
        get() = manga.isLocal

    val local: LocalContent?
        get() = localContent ?: if (manga.isLocal) LocalContent(manga) else null

    val coverUrl: String?
        get() = override?.coverUrl
            .ifNullOrEmpty { manga.largeCoverUrl }
            .ifNullOrEmpty { manga.coverUrl }
            .ifNullOrEmpty { localContent?.manga?.coverUrl }
            ?.takeIfUsableImageUri()

    /** Raw source art, before applying a user-supplied cover. */
    internal val readingSourceCover: DetailsCoverImage?
        get() = DetailsCoverImage.from(
            manga.largeCoverUrl?.takeIfUsableImageUri(),
            manga.coverUrl?.takeIfUsableImageUri(),
        )

    val isRestricted: Boolean
        get() = manga.state == ContentState.RESTRICTED

    private val mergedContent by lazy {
        if (localContent == null) {
            // 对于非本地漫画，也需要包含 chapters 信息
            manga.withOverride(override).copy(
                chapters = allChapters,
            )
        } else {
            val resolvedCoverUrl = override?.coverUrl.ifNullOrEmpty { manga.coverUrl }
            val resolvedLargeCoverUrl = override?.coverUrl.ifNullOrEmpty { manga.largeCoverUrl }
            manga.copy(
                title = override?.title.ifNullOrEmpty { manga.title },
                coverUrl = resolvedCoverUrl?.takeIfUsableImageUri().orEmpty(),
                largeCoverUrl = resolvedLargeCoverUrl?.takeIfUsableImageUri(),
                contentRating = override?.contentRating ?: manga.contentRating,
                chapters = allChapters,
            )
        }
    }

    fun toContent() = mergedContent

    fun getLocale(): Locale? {
        findAppropriateLocale(chapters.keys.singleOrNull())?.let {
            return it
        }
        return manga.source.getLocale()
    }

    internal fun withLocalContent(content: LocalContent?): ContentDetails = if (isLocal) {
        copy(
            manga = (content?.manga ?: manga.copy(chapters = emptyList())).copy(id = id),
            localContent = null,
        )
    } else {
        copy(localContent = content)
    }

    /**
     * The same details with [ids] no longer downloaded, for showing a deletion the
     * moment it is asked for instead of after the folder has been re-parsed. Only the
     * local chapter list is trimmed: the local root and its storage uri stay, so the
     * disk can always be re-read from this state, and [mergeChapters] puts a deleted
     * chapter back as its plain source row. Unknown ids, no local copy and a local
     * copy without a chapter list all return this unchanged.
     */
    internal fun withoutLocalChapters(ids: Set<Long>): ContentDetails {
        val current = local ?: return this
        val chapters = current.manga.chapters ?: return this
        val remaining = chapters.filterNot { it.id in ids }
        if (remaining.size == chapters.size) return this
        return withLocalContent(current.copy(manga = current.manga.copy(chapters = remaining)))
    }

    /**
     * The chapter as its source knows it, before a downloaded copy replaced it in
     * [allChapters]. The reader needs this to load the chapter online again when the
     * downloaded files were deleted outside the app.
     */
    fun remoteChapter(chapterId: Long): ContentChapter? =
        manga.chapters?.firstOrNull { it.id == chapterId && !it.url.isLocalChapterUrl() }

    /** The manga as its source knows it, or null for a purely local title. */
    fun remoteManga(): Content? = manga.takeIf { !it.isLocal }

    /**
     * The remote twin of a downloaded chapter. A downloaded chapter's id is a hash of
     * its local file path, never the source's chapter id, so matching by id alone (r53)
     * finds nothing and the reader cannot fall back to the source when the files were
     * deleted. Match the way [mergeChapters] does, strongest signal first.
     */
    fun remoteChapterFor(chapter: ContentChapter): ContentChapter? =
        matchRemoteChapter(chapter, manga.chapters.orEmpty())

    companion object {

        /** [local]'s twin among [candidates], or null when nothing matches safely. */
        fun matchRemoteChapter(
            local: ContentChapter,
            candidates: List<ContentChapter>,
        ): ContentChapter? {
            val remote = candidates.filter { !it.url.isLocalChapterUrl() }
            if (remote.isEmpty()) return null
            remote.firstOrNull { it.id == local.id }?.let { return it }
            // The number in the downloaded file's name/title ("Chapter 171", "171.cbz")
            // is the chapter number; the local number field is only its order in the
            // folder, so the parsed number wins over it.
            for (number in parsedChapterNumbers(local)) {
                val byNumber = remote.filter { it.number == number }
                byNumber.firstOrNull { it.branch == local.branch }?.let { return it }
                if (byNumber.size == 1) return byNumber[0]
            }
            if (local.number > 0f) {
                val byNumber = remote.filter { it.number == local.number }
                byNumber.firstOrNull {
                    it.branch == local.branch && sameChapterTitle(it, local)
                }?.let { return it }
                byNumber.firstOrNull { it.branch == local.branch }?.let { return it }
                if (byNumber.size == 1) return byNumber[0]
            }
            val title = normalisedTitle(local.title)
            if (title.isNotEmpty()) {
                val byTitle = remote.filter { normalisedTitle(it.title) == title }
                byTitle.firstOrNull { it.branch == local.branch }?.let { return it }
                if (byTitle.size == 1) return byTitle[0]
            }
            return null
        }

        private fun sameChapterTitle(a: ContentChapter, b: ContentChapter): Boolean {
            val ta = normalisedTitle(a.title)
            return ta.isNotEmpty() && ta == normalisedTitle(b.title)
        }

        private fun normalisedTitle(title: String?): String = title.orEmpty()
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

        /**
         * Chapter numbers named in the local title / file name, most explicit first:
         * "chapter 171", "ch. 171.5", "#171", then any bare number in the name.
         */
        private fun parsedChapterNumbers(chapter: ContentChapter): List<Float> {
            val name = runCatching {
                java.net.URLDecoder.decode(chapter.url, "UTF-8")
            }.getOrDefault(chapter.url)
                .substringAfterLast('/')
                .substringBefore('#')
                .replace(Regex("(?i)\\.(cbz|zip|rar|7z|pdf|epub)$"), "")
            val text = listOfNotNull(chapter.title, name).joinToString(" ")
            val explicit = Regex(
                "(?i)(?:chapter|chap|ch|episode|ep|#)\\s*\\.?\\s*(\\d+(?:\\.\\d+)?)",
            ).findAll(text).mapNotNull { it.groupValues[1].toFloatOrNull() }.toList()
            if (explicit.isNotEmpty()) return explicit.distinct()
            return Regex("(\\d+(?:\\.\\d+)?)").findAll(text)
                .mapNotNull { it.groupValues[1].toFloatOrNull() }
                .filter { it > 0f }
                .toList()
                .distinct()
        }
    }

    fun filterChapters(branch: String?) = copy(
        manga = manga.filterChapters(branch),
        localContent = localContent?.run {
            copy(manga = manga.filterChapters(branch))
        },
    )

    private fun mergeChapters(): List<ContentChapter> {
        val chapters = manga.chapters
        val localChapters = local?.manga?.chapters.orEmpty()
        if (chapters.isNullOrEmpty()) {
            android.util.Log.d(
                "ContentDetails",
                "mergeChapters: remote empty, localCount=${localChapters.size}, branches=${localChapters.groupBy { it.branch }.mapValues { it.value.size }}",
            )
            return localChapters
        }
        android.util.Log.d(
            "ContentDetails",
            "mergeChapters: remoteCount=${chapters.size}, localCount=${localChapters.size}, remoteBranches=${chapters.groupBy { it.branch }.mapValues { it.value.size }}, localBranches=${localChapters.groupBy { it.branch }.mapValues { it.value.size }}",
        )
        val localMap = localChapters.asSequence()
            .filter { it.url.isLocalChapterUrl() }
            .associateByTo(LinkedHashMap(), ContentChapter::id)
        val remainingLocalChapters = localMap.values.toMutableList()
        val result = ArrayList<ContentChapter>(chapters.size)

        for (chapter in chapters) {
            var local = localMap.remove(chapter.id)
            if (local != null) {
                remainingLocalChapters.remove(local)
            } else {
                // Fallback: match by number and title
                val match = remainingLocalChapters.find {
                    it.number == chapter.number && it.title == chapter.title
                } ?: remainingLocalChapters.find {
                    it.number == chapter.number && chapter.number > 0f
                } ?: remainingLocalChapters.find {
                    it.title == chapter.title && !it.title.isNullOrBlank()
                }

                if (match != null) {
                    local = match
                    remainingLocalChapters.remove(match)
                    localMap.remove(match.id)
                }
            }
            result += if (local != null) {
                local.copy(branch = chapter.branch)
            } else {
                chapter
            }
        }

        result.addAll(remainingLocalChapters)
        val visibleIds = result.mapTo(HashSet(), ContentChapter::id)
        localChapters.filterTo(result) { !it.url.isLocalChapterUrl() && visibleIds.add(it.id) }
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "ContentDetails",
                "mergeChapters: resultCount=${result.size}, resultBranches=${result.groupBy { it.branch }.mapValues { it.value.size }}, first=${result.take(3).map { "${it.id}|${it.branch}|${it.title}" }}",
            )
        }
        return result
    }

    private fun findAppropriateLocale(name: String?): Locale? {
        if (name.isNullOrEmpty()) {
            return null
        }
        return Locale.getAvailableLocales().find { lc ->
            name.contains(lc.getDisplayName(lc), ignoreCase = true) ||
                name.contains(lc.getDisplayName(Locale.ENGLISH), ignoreCase = true) ||
                name.contains(lc.getDisplayLanguage(lc), ignoreCase = true) ||
                name.contains(lc.getDisplayLanguage(Locale.ENGLISH), ignoreCase = true)
        }
    }
}
