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

print('2.8.2 leftovers removed')
