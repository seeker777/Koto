#!/usr/bin/env python3
"""2.8.2 leftovers: dead references to subsystems the r35 chain removes.

Upstream 2.8.2 grew new call sites into the removed areas (its own translation
subsystem, video downloads/player, novel ambience, Cloudstream source type) that
the r35-era strips do not know about. Everything removed here is dead code after
the strips (no callers), verified by grep; the four leaf translation model files
are restored from upstream because AppSettings preferences are still typed by
them (invisible prefs, no UI, no behaviour).
"""
import os, shutil, subprocess, sys

K = 'app/src/main/kotlin/org/skepsun/kototoro/'

def rd(p): return open(p, encoding='utf-8').read()
def wr(p, s): open(p, 'w', encoding='utf-8').write(s)
def rep(p, old, new=''):
    s = rd(p)
    assert old in s, '%s: not found %r' % (p, old[:90])
    wr(p, s.replace(old, new, 1))
def rm(*paths):
    for p in paths:
        if os.path.isdir(p): shutil.rmtree(p); print('removed dir', p)
        elif os.path.exists(p): os.remove(p); print('removed', p)
        else: print('note: already gone', p)

# 1. leaf translation models AppSettings is still typed by (no UI reaches them)
sha = open('/tmp/upstream_sha', encoding='utf-8').read().strip()
for f in ('reader/translate/data/OfflineTranslationModel.kt',
          'reader/translate/data/OnnxModelSource.kt',
          'reader/translate/domain/GeminiModels.kt',
          'reader/translate/domain/ReaderOcrLanguageGroup.kt'):
    r = subprocess.run(['git', 'checkout', sha, '--', K + f], capture_output=True, text=True)
    assert r.returncode == 0, (f, r.stderr)
    print('restored leaf model', f)

# 2. dead upstream-translation UI (no callers after the strips)
rm(K + 'settings/OfflineTranslationModels.kt',
   K + 'settings/compose/TranslationLetteringPreference.kt',
   K + 'settings/compose/ModelDownloadPreference.kt',
   K + 'reader/ui/compose/NameReviewEntry.kt')

# 3. dead video/novel leftovers (no callers; their types went with the player/novel reader)
rm(K + 'video/domain/PlaybackVideoCatalog.kt',
   K + 'video/ui/compose/VideoPlaybackLayout.kt',
   K + 'reader/novel')

# 3a. ExternalDownloadApp/Helper in that file are still used by download settings/dialog;
# only the VideoCandidate conversion went with the player.
p = K + 'video/data/ExternalVideoDownload.kt'
for imp in ('import okhttp3.HttpUrl.Companion.toHttpUrlOrNull\n',
            'import org.skepsun.kototoro.aniyomi.AniyomiHostedStream\n',
            'import org.skepsun.kototoro.core.util.ext.toExportFileName\n',
            'import org.skepsun.kototoro.video.domain.VideoCandidate\n',
            'import org.skepsun.kototoro.video.player.PlaybackMediaKind\n'):
    rep(p, imp)
s = rd(p)
start = s.index('private const val HLS_EXTENSION')
end = s.index('object ExternalDownloadHelper')
wr(p, s[:start] + s[end:])
assert 'VideoCandidate' not in rd(p) and 'ExternalDownloadHelper' in rd(p)
# DownloadDialog calls a view-model method the merge dropped; external download is
# never available (isExternalDownloadAvailable is never set), so it returns null.
p = K + 'download/ui/compose/DownloadDialog.kt'
if 'import org.skepsun.kototoro.video.data.ExternalDownloadHelper' not in rd(p):
    s = rd(p)
    i = s.index('\n', s.index('package ')) + 1
    wr(p, s[:i] + '\nimport org.skepsun.kototoro.video.data.ExternalDownloadHelper\n' + s[i:])
p = K + 'download/ui/dialog/DownloadDialogViewModel.kt'
rep(p, '''    val externalDownloaderPackage: String?
        get() = settings.externalDownloaderPackage
''', '''    val externalDownloaderPackage: String?
        get() = settings.externalDownloaderPackage

    /** No video candidates in this build, so there is never an external download to offer. */
    fun externalDownload(preferredQuality: String?): org.skepsun.kototoro.video.data.ExternalVideoDownload? = null
''')

# 4. PureBrowseHomePolicy: Cloudstream source type no longer exists
rep(K + 'explore/domain/PureBrowseHomePolicy.kt',
    '            is org.skepsun.kototoro.cloudstream.model.CloudstreamSource,\n')

# 5. ContentDataRepository: legacy video-download upgrade has no index to upgrade
p = K + 'core/parser/ContentDataRepository.kt'
rep(p, 'import org.skepsun.kototoro.video.data.VideoDownloadIndex\n')
rep(p, 'import org.skepsun.kototoro.video.data.legacyVideoDownloadMoves\n')
rep(p, '    private val videoDownloadIndex: VideoDownloadIndex,\n')
rep(p, '        upgradeVideoDownloads(mangaId)\n')
s = rd(p)
start = s.index('    /**\n     * Keeps downloaded videos findable')
end = s.index('    fun hasPendingLegacyRecovery', start)
wr(p, s[:start] + s[end:])
rep(p, '        }.also { upgradeVideoDownloads(it.id) }\n', '        }\n')
rep(p, '        }.also { upgradeVideoDownloads(anchorMangaId) }\n', '        }\n')
assert 'upgradeVideoDownloads' not in rd(p) and 'VideoDownloadIndex' not in rd(p)

# 6. dead video-download preview + candidate field (VideoCandidate went with the player)
p = K + 'details/ui/pager/ChaptersPagesViewModel.kt'
s = rd(p)
start = s.index('/** Only the selected sample is resolved here.')
wr(p, s[:start].rstrip('\n') + '\n')
assert 'VideoCandidate' not in rd(p)
rep(K + 'download/ui/dialog/DownloadDialogViewModel.kt',
    '    private var videoCandidates: List<VideoCandidate> = emptyList()\n')

# 7. NovelMarkingDao: the manga-only merge (fork predates 2.8.2) dropped the two
# methods upstream ChapterSnapshot.kt rekeys novel markings through. Restore them
# verbatim from upstream; the table/entity are still in the schema, and no novel
# UI comes back with them.
p = 'core-db/src/commonMain/kotlin/org/skepsun/kototoro/reader/novel/annotation/NovelMarkingDao.kt'
rep(p, '''    @Insert
    suspend fun insert(marking: NovelMarkingEntity): Long
''', '''    @Query("SELECT * FROM novel_markings WHERE manga_id = :mangaId")
    suspend fun findAll(mangaId: Long): List<NovelMarkingEntity>

    @Query("UPDATE novel_markings SET chapter_id = :chapterId WHERE id = :id")
    suspend fun updateChapterId(id: Long, chapterId: Long): Int

    @Insert
    suspend fun insert(marking: NovelMarkingEntity): Long
''')

# 8. core-ui params the manga-only merge dropped (fork predates them) while
# 2.8.2 callers still pass them: BookGlossaryContent and PureReaderControlsBar
# pass subtitle= to ReaderOptionSwitchRow, PureReaderTopBar passes
# showSecondaryControls= to ReaderChromeTopBar, and the pure mode sheet passes
# collapseHeaderWhenExpanded=false to ReaderPanelHost. Restore the three
# upstream params with their upstream bodies/defaults, so existing callers
# that omit them keep today's behaviour exactly (subtitle null, secondary
# controls shown, header collapses exactly when it does now).
p = 'core-ui/src/commonMain/kotlin/org/skepsun/kototoro/reader/ui/compose/design/ReaderOptionControls.kt'
rep(p, '''    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = currentReaderPanelColors()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)''', '''    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitle: String? = null,
) {
    val colors = currentReaderPanelColors()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)''')
rep(p, '''        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = colors.content,
            modifier = Modifier.weight(1f),
        )
        Switch(''', '''        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.content,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.contentSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(''')
assert 'subtitle: String? = null' in rd(p)
p = 'core-ui/src/commonMain/kotlin/org/skepsun/kototoro/reader/ui/compose/design/ReaderChrome.kt'
rep(p, '''    contentColor: Color = readerChromeTextColor(),
) {
    Box(''', '''    contentColor: Color = readerChromeTextColor(),
    showSecondaryControls: Boolean = true,
) {
    Box(''')
rep(p, '        if (!chapterTitleAtBottom) {\n            ReaderChapterTitleChip(',
    '        if (showSecondaryControls && !chapterTitleAtBottom) {\n            ReaderChapterTitleChip(')
# the options capsule is the second top-bar surface; guard it like upstream
s = rd(p)
anchor = '''        ReaderTopControlSurface(
            shape = Capsule(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .size(48.dp),
        ) {'''
assert anchor in s, 'options capsule anchor missing'
s = s.replace(anchor, '        if (showSecondaryControls) {\n' + anchor, 1)
# close the guard after that surface's IconButton block: it ends right before
# the top bar's closing braces, ahead of ReaderChapterTitleChip's doc comment
tail = '''            }
        }
    }
}

/**
 * The work title + current chapter, opening the chapter list on tap.'''
assert tail in s, 'top bar tail anchor missing'
s = s.replace(tail, '''            }
        }
        }
    }
}

/**
 * The work title + current chapter, opening the chapter list on tap.''', 1)
wr(p, s)
assert s.count('showSecondaryControls') == 3
p = 'core-ui/src/commonMain/kotlin/org/skepsun/kototoro/reader/ui/compose/panel/ReaderOptionsPanelHost.kt'
rep(p, '''    usePeekAnchor: Boolean = false,
    header: @Composable ColumnScope.() -> Unit = {},''', '''    usePeekAnchor: Boolean = false,
    collapseHeaderWhenExpanded: Boolean = usePeekAnchor,
    header: @Composable ColumnScope.() -> Unit = {},''')
rep(p, '''        ) { scope ->
            // Collapsing back to the peek on TV''', '''        ) { scope ->
            val headerCollapsed = collapseHeaderWhenExpanded && scope.isExpandedPastPeek
            // Collapsing back to the peek on TV''')
rep(p, '            LaunchedEffect(scope.isExpandedPastPeek) {\n                val collapsing = wasExpanded && !scope.isExpandedPastPeek\n                wasExpanded = scope.isExpandedPastPeek',
    '            LaunchedEffect(headerCollapsed) {\n                val collapsing = wasExpanded && !headerCollapsed\n                wasExpanded = headerCollapsed')
rep(p, '                    sheetActions.isExpanded = { scope.isExpandedPastPeek }',
    '                    sheetActions.isExpanded = { headerCollapsed }')
rep(p, '                                    val visibleHeight = if (scope.isExpandedPastPeek) {',
    '                                    val visibleHeight = if (headerCollapsed) {')
rep(p, '                                    canFocus = !isTv || !scope.isExpandedPastPeek',
    '                                    canFocus = !isTv || !headerCollapsed')
assert 'collapseHeaderWhenExpanded: Boolean = usePeekAnchor' in rd(p)
print('restored subtitle/showSecondaryControls/collapseHeaderWhenExpanded params')

# 9. TvHomeScreen: a TV/video home surface (player isPlaying/currentPosition/
# duration state) that CI's tree carries under com/koto/app/ui/screens/tv/.
# No chain script generates it and it is in neither upstream v2.8.2 nor the
# manga-only fork tree locally, so it arrives with the CI merge/checkout.
# Video is removed in this build, and its player properties are ambiguous
# against the surviving player types (CI: isPlaying/currentPosition/duration
# and ambiguity at the following uses), so the dead surface goes, like the
# other video leftovers in section 3. rm() is tolerant when it is absent.
rm('app/src/main/java/com/koto/app/ui/screens/tv/TvHomeScreen.kt',
   'app/src/main/java/com/koto/app/ui/screens/tv')

# 10. CI run 52483206477 (run #4) plus a full audit of the same class.
# Kotlin caps the errors it reports for :app, so run #4's list was not the
# whole set: the audit (removed imports still used, removed declarations
# still referenced via import/FQ/member call, named args vs definitions,
# unresolved imports/FQ refs, R.* and manifest classes) found the rest
# below. Everything restored is verbatim upstream 2.8.2 or the exact
# upstream import; no r35 translation change.
#
# 10a. DetailsCover*: the types exist (details/data/DetailsCoverChoice.kt)
# but the merge dropped their three imports from DetailsViewModel.
p = K + 'details/ui/DetailsViewModel.kt'
rep(p, 'import org.skepsun.kototoro.details.data.ContentDetails\n',
    'import org.skepsun.kototoro.details.data.ContentDetails\n'
    'import org.skepsun.kototoro.details.data.DetailsCoverChoice\n'
    'import org.skepsun.kototoro.details.data.DetailsCoverImage\n'
    'import org.skepsun.kototoro.details.data.DetailsCoverOptions\n')
# 10b. DownloadDialog: Toast import dropped by the merge, usage kept.
p = K + 'download/ui/compose/DownloadDialog.kt'
rep(p, 'package org.skepsun.kototoro.download.ui.compose\n',
    'package org.skepsun.kototoro.download.ui.compose\n\nimport android.widget.Toast\n')
# 10c. LocalReaderChromeControlIndication: KototoroTheme provides it, the
# merge dropped the composition local from core-ui ReaderChrome. Restore
# it verbatim from upstream (default null, as upstream).
p = 'core-ui/src/commonMain/kotlin/org/skepsun/kototoro/reader/ui/compose/design/ReaderChrome.kt'
rep(p, 'import androidx.compose.foundation.ExperimentalFoundationApi\n',
    'import androidx.compose.foundation.ExperimentalFoundationApi\n'
    'import androidx.compose.foundation.Indication\n'
    'import androidx.compose.foundation.LocalIndication\n')
rep(p, 'val LocalReaderChromeSurfaces = staticCompositionLocalOf<ReaderChromeSurfaces?> { null }\n',
    'val LocalReaderChromeSurfaces = staticCompositionLocalOf<ReaderChromeSurfaces?> { null }\n\n'
    '/**\n'
    ' * Optional host press-indication resolver for interactive [ReaderTopControlSurface] buttons.\n'
    ' *\n'
    ' * Hosts that render liquid-glass pills (e.g. Android in iOS style) can return `null` on live glass\n'
    ' * so the glass surface\'s own press reaction runs without a double wash, a lightweight glass press\n'
    ' * tint on iOS fallback, or [LocalIndication.current] on Material / E-Ink styles. When not provided,\n'
    ' * controls keep [LocalIndication.current].\n'
    ' */\n'
    'val LocalReaderChromeControlIndication =\n'
    '    staticCompositionLocalOf<(@Composable (Color) -> Indication?)?> { null }\n')
assert 'LocalReaderChromeControlIndication' in rd(p)
# 10d. ComposeReaderImagePipeline: ReaderSliderPagePreview calls
# cachedDisplayUri/cachedPageFile on the interface; the merge kept only
# cachedState. Restore the two upstream interface defaults and the
# Default implementations (displayCache is this tree's images map;
# cachedPageFile goes through PageLoader.cachedPageUri, also restored).
p = K + 'reader/ui/compose/ComposeReaderImagePipeline.kt'
rep(p, '''    fun cachedState(pageKey: Long): ComposeReaderImageState? = null
''', '''    fun cachedState(pageKey: Long): ComposeReaderImageState? = null

    fun cachedDisplayUri(pageKey: Long?): Uri? = null

    suspend fun cachedPageFile(url: String): Uri? = null
''')
rep(p, '''    fun cachedDisplay(pageKey: Long?): Uri? = pageKey?.let(displayCache::get)
''', '''    fun cachedDisplay(pageKey: Long?): Uri? = cachedDisplayUri(pageKey)
    override fun cachedDisplayUri(pageKey: Long?): Uri? = pageKey?.let(displayCache::get)
    override suspend fun cachedPageFile(url: String): Uri? = pageLoader.cachedPageUri(url)
''')
p = K + 'reader/domain/PageLoader.kt'
rep(p, '''    suspend fun getPageUrl(page: ContentPage): String {
''', '''    internal suspend fun cachedPageUri(url: String): Uri? = cache.get(url)?.toUri()

    suspend fun getPageUrl(page: ContentPage): String {
''')
# 10e. LocalChapterStatsResolver.videoDurationMillis: ChapterItemCard
# calls it; durationReader/durationCache/durationPermit already survived
# the merge, only the method (and its isVideo helper) went. Restore both
# verbatim from upstream; supports()/stats() stay manga-only as in r35.
p = K + 'details/domain/LocalChapterStatsResolver.kt'
rep(p, '''    fun supports(chapter: ContentChapter): Boolean = chapter.source.getContentType().isManga()
''', '''    private fun ContentChapter.isVideo(): Boolean = source.getContentType().let {
        it == org.skepsun.kototoro.parsers.model.ContentType.VIDEO ||
            it == org.skepsun.kototoro.parsers.model.ContentType.HENTAI_VIDEO
    }

    fun supports(chapter: ContentChapter): Boolean = chapter.source.getContentType().isManga()
''')
rep(p, '''    /** Sums the files behind [pages]; one unreadable page (SAF, PDF) makes the whole size unknown rather than wrong. */
''', '''    /** Called independently after the existing row stats, so a slow/failed duration never delays size. */
    suspend fun videoDurationMillis(chapter: ContentChapter, videoStatsUri: String?): Long? {
        if (!chapter.isVideo()) return null
        val uri = (videoStatsUri ?: chapter.url).toUri()
        if (!isLocalVideoMetadataScheme(uri.scheme)) return null
        val key = "${chapter.id}:$uri"
        durationCache[key]?.let { return it }
        return durationPermit.withPermit {
            durationCache[key] ?: durationReader.read(uri)?.also { durationCache.put(key, it) }
        }
    }

    /** Sums the files behind [pages]; one unreadable page (SAF, PDF) makes the whole size unknown rather than wrong. */
''')
# 10f. SettingsActivity.newDestinationIntent: PureSettingsTabScreen calls
# it; the merge dropped it with its encode/decode helpers and the extra.
# Restore all verbatim from upstream and read the extra back in
# resolveDefaultComposeDestination exactly as upstream does.
p = K + 'settings/SettingsActivity.kt'
rep(p, '''        private const val EXTRA_UNIFIED_SOURCES_KIND = "extra_unified_sources_kind"
''', '''        private const val EXTRA_SETTINGS_DESTINATION = "extra_settings_destination"
        private const val EXTRA_UNIFIED_SOURCES_KIND = "extra_unified_sources_kind"
''')
rep(p, '''        fun newUnifiedSourcesIntent(
''', '''        fun newDestinationIntent(
            context: Context,
            destination: SettingsDestination,
        ): Intent {
            return when (destination) {
                is SettingsDestination.UnifiedSources -> newUnifiedSourcesIntent(
                    context = context,
                    initialRepositoryKind = destination.initialRepositoryKind,
                    initialRepositoryUrl = destination.initialRepositoryUrl,
                )
                is SettingsDestination.SourceSettings -> Intent(context, SettingsActivity::class.java)
                    .setAction(AppRouter.ACTION_SOURCE)
                    .putExtra(AppRouter.KEY_SOURCE, destination.sourceName)
                else -> Intent(context, SettingsActivity::class.java)
                    .putExtra(EXTRA_SETTINGS_DESTINATION, encodeSimpleComposeDestination(destination))
                    .putExtra(EXTRA_USE_HORIZONTAL_ROUTE_TRANSITION, true)
            }
        }

        private fun encodeSimpleComposeDestination(destination: SettingsDestination): String = when (destination) {
            SettingsDestination.Root -> COMPOSE_DESTINATION_ROOT
            SettingsDestination.UsersSettings -> COMPOSE_DESTINATION_USERS_SETTINGS
            SettingsDestination.SyncSettings -> COMPOSE_DESTINATION_SYNC_SETTINGS
            SettingsDestination.BackupsSettings -> COMPOSE_DESTINATION_BACKUPS_SETTINGS
            SettingsDestination.DataCleanupSettings -> COMPOSE_DESTINATION_DATA_CLEANUP_SETTINGS
            SettingsDestination.DownloadsSettings -> COMPOSE_DESTINATION_DOWNLOADS_SETTINGS
            SettingsDestination.ChangelogSettings -> COMPOSE_DESTINATION_CHANGELOG_SETTINGS
            SettingsDestination.AboutSettings -> COMPOSE_DESTINATION_ABOUT_SETTINGS
            else -> COMPOSE_DESTINATION_ROOT
        }

        private fun decodeSimpleComposeDestination(encoded: String): SettingsDestination? = when (encoded) {
            COMPOSE_DESTINATION_ROOT -> SettingsDestination.Root
            COMPOSE_DESTINATION_USERS_SETTINGS -> SettingsDestination.UsersSettings
            COMPOSE_DESTINATION_SYNC_SETTINGS -> SettingsDestination.SyncSettings
            COMPOSE_DESTINATION_BACKUPS_SETTINGS -> SettingsDestination.BackupsSettings
            COMPOSE_DESTINATION_DATA_CLEANUP_SETTINGS -> SettingsDestination.DataCleanupSettings
            COMPOSE_DESTINATION_DOWNLOADS_SETTINGS -> SettingsDestination.DownloadsSettings
            COMPOSE_DESTINATION_CHANGELOG_SETTINGS -> SettingsDestination.ChangelogSettings
            COMPOSE_DESTINATION_ABOUT_SETTINGS -> SettingsDestination.AboutSettings
            else -> null
        }

        fun newUnifiedSourcesIntent(
''')
rep(p, '''        return resolveInitialUnifiedSourcesDestination(intent) ?: when (intent?.action) {
''', '''        val explicitDestination = intent?.getStringExtra(EXTRA_SETTINGS_DESTINATION)
            ?.let(::decodeSimpleComposeDestination)
        return explicitDestination ?: resolveInitialUnifiedSourcesDestination(intent) ?: when (intent?.action) {
''')
# 10g. normalizeReaderTranslationLanguageTag: the restored leaf
# ReaderOcrLanguageGroup (section 1) calls it; upstream defines it in
# ReaderTranslationLanguageResolver, whose other members need the removed
# upstream translation subsystem. Restore just this function verbatim,
# appended to the leaf file in the same package.
p = K + 'reader/translate/domain/ReaderOcrLanguageGroup.kt'
s = rd(p)
assert 'normalizeReaderTranslationLanguageTag' in s
wr(p, s.rstrip('\n') + '''

fun String?.normalizeReaderTranslationLanguageTag(): String? {
    return this
        ?.trim()
        ?.lowercase()
        ?.replace('_', '-')
        ?.substringBefore('-')
        ?.ifBlank { null }
}
''')
print('run4 + audit fixes restored')

# 11. CI run #5: more of the same merge drops, this time declarations
# removed from a file whose remaining body still uses them (the section 10
# audit looked tree-wide, where these names exist in other files, so it
# missed them). A per-file audit (declarations removed from a file vs
# bare uses left in that same file) found exactly this set and nothing
# else real; the rest were receiver-lambda/BoxWithConstraints scope
# names, destructuring and same-file declarations verified by hand.
#
# 11a. ChaptersPagesViewModel: the merge dropped the pageStart
# constructor parameter (upstream, default null; subclasses omit it, so
# behaviour is the current no-holdback one) and the videoQualitySizeJob
# field cancelVideoQualityMeasurement() still clears. Restore both.
p = K + 'details/ui/pager/ChaptersPagesViewModel.kt'
rep(p, """    private val localStorageChanges: SharedFlow<LocalContent?>,
) : BaseViewModel() {""",
    """    private val localStorageChanges: SharedFlow<LocalContent?>,
    /** Given by a page that wants its first frame out before any of the work below begins. */
    pageStart: PageStart? = null,
) : BaseViewModel() {""")
rep(p, """    /** The quality dialog has closed, so sizes still being measured are no longer needed. */""",
    """    private var videoQualitySizeJob: Job? = null

    /** The quality dialog has closed, so sizes still being measured are no longer needed. */""")
# 11b. ChaptersScreenRoot: settings is nullable; upstream reads the
# resolved non-null copy here.
# (the fix itself is in r15's anchor, which rewrites that same line later
# in the chain; here it would break r15's expected occurrence)
# 11c. DownloadDialog: the merge dropped the two state declarations the
# dialog body still reads (upstream lines, verbatim). Video quality is
# never offered in this build, so selectedVideoQuality stays null, and
# isExternalDownloadAvailable is the view model's flow (never true).
p = K + 'download/ui/compose/DownloadDialog.kt'
rep(p, """    val availableDestinations by viewModel.availableDestinations.collectAsStateWithLifecycle()
""",
    """    val availableDestinations by viewModel.availableDestinations.collectAsStateWithLifecycle()
    val isExternalDownloadAvailable by viewModel.isExternalDownloadAvailable.collectAsStateWithLifecycle()
""")
rep(p, """    var selectedDestination by remember { mutableStateOf<DirectoryModel?>(null) }
""",
    """    var selectedDestination by remember { mutableStateOf<DirectoryModel?>(null) }
    var selectedVideoQuality by remember { mutableStateOf<String?>(null) }
""")
# 11d. DownloadWorker: a stray `return target` survived inside the
# cover block (upstream returns the output from its openOutput helper,
# which the merge inlined away), and the finish/merge calls still name
# that helper's standardOutput. Drop the stray return and name the
# created output standardOutput, as upstream does.
p = K + 'download/ui/worker/DownloadWorker.kt'
rep(p, """                    return target
""")
rep(p, """                val coverUrl = executionDetails.largeCoverUrl.ifNullOrEmpty { executionDetails.coverUrl }""",
    """                val standardOutput = output
                val coverUrl = executionDetails.largeCoverUrl.ifNullOrEmpty { executionDetails.coverUrl }""")
rep(p, 'output.addCover(file, getMediaType(coverUrl, file))',
    'standardOutput.addCover(file, getMediaType(coverUrl, file))')
rep(p, 'processStandardChapters(executionDetails, task, repo, destination, chaptersToSkip, output)',
    'processStandardChapters(executionDetails, task, repo, destination, chaptersToSkip, standardOutput)')
# 11e. PageLoader calls ContentZipArchive.entrySize, which upstream
# 2.8.2 does not have (the caller came with the fork merge). Add it to
# the companion in the same style as openEntry: random access when the
# archive is seekable, sequential scan otherwise, null when unknown.
p = K + 'core/util/ContentZipArchive.kt'
rep(p, """        /** Runs [block] with the stream of the entry a `zip+content` [uri] points at. */""",
    """        /** The uncompressed size of the entry a `zip+content` [uri] points at, or null when unknown. */
        @Blocking
        fun entrySize(resolver: ContentResolver, uri: Uri): Long? {
            val entryName = uri.fragment ?: return null
            open(resolver, uri.toUnderlyingZipUri())?.use { archive ->
                return archive.fileSystem.metadataOrNull(entryName.toZipEntryPath())?.size
            }
            val input = resolver.openInputStream(uri.toUnderlyingZipUri()) ?: return null
            ZipInputStream(input.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && entry.name != entryName) {
                    entry = zip.nextEntry
                }
                return entry?.size?.takeIf { it >= 0 }
            }
        }

        /** Runs [block] with the stream of the entry a `zip+content` [uri] points at. */""")
# 11f. OnnxModelSource: section 1 restored the whole upstream file, but
# only the enum is used (AppSettings.onnxModelSource); its extension
# functions are typed by OnnxOfficialModel/OnnxModelFile from the
# removed upstream translation subsystem. Keep the enum, drop the rest.
p = K + 'reader/translate/data/OnnxModelSource.kt'
s = rd(p)
wr(p, s[:s.index('\nprivate const val HUGGING_FACE_PREFIX')] + '\n')
assert 'OnnxOfficialModel' not in rd(p) and 'enum class OnnxModelSource' in rd(p)
print('run5 fixes restored')

# 12. CI run #6: the fork's own AppSettings preferences were dropped by
# the merge while their call sites survived (ReaderActivity/ReaderSettings
# read readerDoublePagesSensitivity/isPagesNumbersEnabled and the paddle
# model ids; PlaybackSettingsScreen reads/writes videoBackground and the
# two alphas, with their KEY_* constants). Restore them with the fork's
# keys/defaults so existing installs keep their values. The paddle ids
# delegate to the per-language selections 2.8.2 already has.
p = K + 'core/prefs/AppSettings.kt'
rep(p, '''    var isReaderSplitPagesEnabled: Boolean
        get() = prefs.getBoolean(KEY_READER_SPLIT_PAGES, false)
        set(value) = prefs.edit { putBoolean(KEY_READER_SPLIT_PAGES, value) }
''', '''    var isReaderSplitPagesEnabled: Boolean
        get() = prefs.getBoolean(KEY_READER_SPLIT_PAGES, false)
        set(value) = prefs.edit { putBoolean(KEY_READER_SPLIT_PAGES, value) }

    @get:FloatRange(from = 0.0, to = 1.0)
    var readerDoublePagesSensitivity: Float
        get() = prefs.getSafeFloat(KEY_READER_DOUBLE_PAGES_SENSITIVITY, 0.5f)
        set(@FloatRange(from = 0.0, to = 1.0) value) = prefs.edit {
            putFloat(KEY_READER_DOUBLE_PAGES_SENSITIVITY, value)
        }

    var isPagesNumbersEnabled: Boolean
        get() = prefs.getBoolean(KEY_PAGES_NUMBERS, false)
        set(value) = prefs.edit { putBoolean(KEY_PAGES_NUMBERS, value) }
''')
rep(p, '''    var readerBackground: ReaderBackground
        get() = prefs.getEnumValue(KEY_READER_BACKGROUND, ReaderBackground.AUTO)
        set(value) = prefs.edit { putEnumValue(KEY_READER_BACKGROUND, value) }
''', '''    var readerBackground: ReaderBackground
        get() = prefs.getEnumValue(KEY_READER_BACKGROUND, ReaderBackground.AUTO)
        set(value) = prefs.edit { putEnumValue(KEY_READER_BACKGROUND, value) }

    var videoBackground: ReaderBackground
        get() = prefs.getEnumValue(KEY_VIDEO_BACKGROUND, ReaderBackground.DEFAULT)
        set(value) = prefs.edit { putEnumValue(KEY_VIDEO_BACKGROUND, value) }

    @get:FloatRange(from = 0.3, to = 1.0)
    var videoControlsAlpha: Float
        get() = prefs.getSafeInt(KEY_VIDEO_CONTROLS_ALPHA, 90) / 100f
        set(@FloatRange(from = 0.3, to = 1.0) value) = prefs.edit {
            putInt(KEY_VIDEO_CONTROLS_ALPHA, (value * 100).toInt())
        }

    @get:FloatRange(from = 0.0, to = 1.0)
    var videoGradientAlpha: Float
        get() = prefs.getSafeInt(KEY_VIDEO_GRADIENT_ALPHA, 70) / 100f
        set(@FloatRange(from = 0.0, to = 1.0) value) = prefs.edit {
            putInt(KEY_VIDEO_GRADIENT_ALPHA, (value * 100).toInt())
        }

    val readerTranslationPaddleOfficialModelId: String
        get() = readerTranslationRecModelId(null)

    val readerTranslationPaddleDetModelId: String
        get() = readerTranslationDetModelId(null)
''')
rep(p, '''        const val KEY_READER_DOUBLE_PAGES = "reader_double_pages"
''', '''        const val KEY_READER_DOUBLE_PAGES = "reader_double_pages"
        const val KEY_READER_DOUBLE_PAGES_SENSITIVITY = "reader_double_pages_sensitivity_2"
        const val KEY_PAGES_NUMBERS = "pages_numbers"
''')
rep(p, '''        const val KEY_VIDEO_DECODER_MODE = "video_decoder_mode"
''', '''        const val KEY_VIDEO_DECODER_MODE = "video_decoder_mode"
        const val KEY_VIDEO_BACKGROUND = "video_background"
        const val KEY_VIDEO_CONTROLS_ALPHA = "video_controls_alpha"
        const val KEY_VIDEO_GRADIENT_ALPHA = "video_gradient_alpha"
''')
# SettingsSearchHelper and the reader options sheet name two strings the
# merge dropped with the fork's values; restore them next to their kin.
p = 'app/src/main/res/values/strings.xml'
rep(p, '''    <string name="video_background">Playback background</string>
''', '''    <string name="video_background">Playback background</string>
    <string name="video_renderer_mode">Video renderer</string>
''')
rep(p, '''    <string name="show_pages_numbers">Numbered pages</string>
''', '''    <string name="show_pages_numbers">Numbered pages</string>
    <string name="two_page_scroll_sensitivity">Two-Page Scroll Sensitivity</string>
''')
# SourcesCatalogScreen arrived with the merge but its view model, filter
# and item types did not, and nothing routes to it in 2.8.2 (unified
# sources replaced it): dead screen, remove like the TvHomeScreen in §9.
rm(K + 'settings/sources/catalog/SourcesCatalogScreen.kt')
print('run6 fixes restored')

# 13. CI run #7: dead video leftovers whose types went with the player
# (SubtitleAutoSelection reads SubtitleSessionState/PlaybackSubtitle from
# the trimmed ExternalVideoDownload; the Aniyomi DASH parser needs the
# removed media3 dash stack). Audit: nothing outside the video packages
# references any of these (only live video files are ExternalVideoDownload,
# VideoEpisodeTimingStore, VideoLocalCacheProxy and its dlna/NetworkUtils,
# kept). Remove the whole dead cluster so the next capped error list does
# not just move to the next file.
rm(K + 'video/domain',
   K + 'video/player',
   K + 'video/ui',
   K + 'video/data/AndroidOnlineSubtitleStore.kt',
   K + 'video/data/SubtitleCacheEviction.kt',
   'core-ui/src/commonMain/kotlin/org/skepsun/kototoro/video')
print('run7 dead video leftovers removed')


print('2.8.2 leftovers removed')
