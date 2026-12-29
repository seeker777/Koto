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

print('2.8.2 leftovers removed')
