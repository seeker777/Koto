# r35 chain adaptations for Kototoro v2.8.2

Master scripts in `lite/` (copied into `tree/lite/` before each clean rerun via `rerun.sh`).
Rule: adapt only where upstream anchors moved; never change r35 translation semantics/behaviour.
No later features added (no CBZ r40+, no Korean, no font/Bold toggle, no r81).

Pre-existing state handed over: chain already passed manga-only merge, restore_upstream,
kotolite_261_fixes, manga_postfix, tracking strip, english_only on v2.8.2; first failure was
in strip_cloudstream.py (below). `manga_build_282.sh` already had the v2.6.7 checkout removed
(tree is v2.8.2, commit 31700bfb0) and was cut before the gradle Build section; it normalises
versionCode to 1287 so each r-script keeps its own anchor.

## Adaptations made in this session

1. `lite/strip_cloudstream.py` — BaseApp.kt anchor indentation 16 -> 20 spaces.
   Upstream 2.8.2 wrapped the two `setCloudstreamRuntimeManager`/`initialize()` lines in an
   `if (!EditionProfile.isPure) { try { ... } }` guard, indenting them further. Same two
   lines removed; the now-empty try/catch inside the guard is left as-is (valid Kotlin).
2. `lite/strip_cloudstream.py` — ContentSourcesRepository.kt (batch 3): upstream 2.8.2 added
   an EditionProfile "pure" edition and guards Cloudstream sites with `EditionProfile.isPure`.
   Adapted anchors, same removals: (a) init `combine(...)` third flow is now
   `if (EditionProfile.isPure) flowOf(emptyList()) else cloudstreamRuntimeManager.sources`;
   (b) `allContentSources` cloudstream add is wrapped in `if (!EditionProfile.isPure) { }` —
   whole block removed; (c) NEW 2.8.2 site in `observeRegisteredSources()` non-pure branch:
   `cloudstreamRuntimeManager.sources` flow removed from its combine (lambda arity fixed);
   (d) `shouldIncludeCloudstream` now `!EditionProfile.isPure && (...)` — whole block still
   removed; (e) `findSourceByName` call wrapped in `if (!EditionProfile.isPure) { }` —
   whole block removed. Comments mentioning Cloudstream left (harmless).
3. `lite/strip_r4.py` — community section vs 2.8.2 pure edition:
   - DetailsScreenScrollable.kt: `onMetaRatingClick` is now a `when{}` (pure sheet /
     community scroll / null) -> `null` as in r35; new `onOpenRatingAndCommentsSheet`
     pure entry -> `null`; `showPureRatingCommentsSheet` state removed (it keyed on the
     removed `communityContent`); DetailsRatingHost block moved one level deeper under
     `DetailsLowerPartHost` and pure-gated (`!isPureEdition`) — cut with new anchor;
     new pure-edition `DetailsRatingAndCommentsSheet(...)` block removed (community-fed,
     no r35 equivalent).
   - DetailsSheets.kt (new in 2.8.2 path): `DetailsRatingAndCommentsSheet` composable is
     community-typed and its only caller was removed above — truncated (it is the last
     function in the file) and its `org.skepsun.kototoro.community.*` imports dropped.
   - SuggestionsWorker.kt: community candidates guard is now
     `!EditionProfile.isPure && !append && appSettings.isCommunityEnabled`; `ratings` is
     now an if/else (emptyMap when pure) — whole block removed, quality stays
     `SuggestionQuality.of(item.rating, null, null)` as in r35.
5. `lite/strip_r4.py` — tolerant reps that silently missed on 2.8.2 and would have left
   dangling references (found by grepping the post-r5 tree):
   - MainShellScene community strip gained a `hasCommunity &&` guard — anchor updated,
     strip removed (it referenced deleted CommunitySuggestionsSection).
   - HistoryScreen stats arg is now conditional `if (inactive) ({}) else onStatsClick` —
     arg line removed (HistoryHeader param already removed by the script).
   - AppRouter `DuplicateAwareFavoriteDialog(single, dismiss, report)` gained a feedback
     arg — replaced with FavoriteCategoryDialogRoute(..., feedback = report, ...) matching
     the multi-select branch.
   - DetailsScreen duplicate flow is now a LaunchedEffect + separate DuplicateFavouriteSheet
     block — cut and replaced with the direct favourite flow (r4 intent); the new
     saved-elsewhere preview LaunchedEffect (duplicateViewModel.preview) removed so
     `savedElsewhere` stays null; DetailsScreenScrollable `duplicateSourceTitle` (deleted
     migration UI) replaced with `source.name` in the now-unpopulated notice.
   - openMigration call sites: AppContentListRoute form changed and a new MainShellScene
     history-selection site — both replaced with `Unit` (MIGRATE action becomes a no-op,
     selection still clears).
   - Sync: core-domain `.../sync` now also holds LAN sync plus backup/sync models and the
     merger used by core-library/BackupRepository, so it is kept (library code only; app
     Drive-sync UI/service still removed as in r35, R8 shrinks dead code); core-net Drive
     API still removed. ExtensionRemovalLog gained a site in ExtensionsBrowserViewModel —
     import and record lines dropped there too.
6. `lite/r18_translation_fix.py` — ChapterItemCard.kt translate button sits 4 spaces
   deeper in 2.8.2 (inside `onTranslate?.let`); badge block and progress-line anchors
   indented +4. Same filled-badge replacement.
7. `lite/r18_translation_fix.py` imports: 2.8.2 ChapterItemCard already imports
   background/Box, so r18 now adds only missing imports (background/Box/Alignment/clip)
   instead of duplicating them (duplicate broke r19's anchor count and is a Kotlin warning
   at best). `lite/r19_translation_fix.py` badge block anchors indented +4 like r18.
8. `lite/r22_translation_fix.py` — ChapterItemCard translate IconButton is 4 deeper in
   2.8.2 and its tvFocusable modifier is inside `.then(if (isTvPresentation) ...)`; the
   long-press pointerInput is inserted before that `.then`, same gesture.
9. `lite/r30_upstream_267.py` on 2.8.2: BackupRepository tracking-bindings restore gained
   a pure-edition `.filter { ... }` step — anchor updated, section still stubbed to
   CompositeResult.EMPTY (no Drive sync). Base check `DATABASE_VERSION = 93` -> `96`
   (2.8.2). All other r30 anchors (novel/video/cloudstream removals, pager duplicate,
   local-index duplicate body) still present verbatim.
10. `lite/r35_translation_fix.py` — DownloadSlowdownDispatcher.isSlowdownEnabled is
    already public in 2.8.2 (was private); anchor updated, `isEnabled` wrapper still
    added for TranslatePageFetcher.
11. `manga_build_282.sh` — 2.8.2 standard/pure flavors vs the manga-only merge: the fork
    predates upstream's product flavors, so the merge dropped the flavor block and the
    `lanPairingExperimental`/`lanSyncRelease`/`lanPairingNativeArtifact`/
    `pureLocaleFilters` definitions, while 2.8.2 main code references `EditionProfile`
    (defined only in `app/src/standard` / `app/src/pure`) in 43 files and build.gradle
    still references the dropped variables (Gradle configuration would fail). New chain
    step after the manga-only merge keeps the standard edition only, as r35 had:
    standard `EditionProfile` (isPure=false) copied into main, `app/src/standard` and
    `app/src/pure` removed, dropped variables defined off/empty
    (lan*=false/null, pureLocaleFilters=['en']). No pure-edition APK is produced;
    `assembleBenchmark` builds the single benchmark variant. The dead
    `variant.flavorName == 'pure'` block and `exportTachiyomiAbi`'s
    compileStandardDebugKotlin dependency remain but are never triggered by
    assembleBenchmark.
12. `lite/manga_postfix.py` — notes/ui restore used `git rev-parse HEAD^1` assuming HEAD
    was the manga-only merge commit; the standard-edition commit (11) shifted that.
    Now reads the recorded upstream SHA from `/tmp/upstream_sha` (same upstream tree).
13. New `lite/r35_282_leftovers.py` (chain step after strip_r5) + settings fix:
    - `strip_cloudstream.py` settings module list gains `:source-lnreader` (2.8.2 app
      depends on it; the hardcoded list dropped it, Gradle would fail).
    - Upstream 2.8.2 translation subsystem: `manga_postfix` deletes `reader/translate`
      wholesale, but AppSettings prefs are still typed by four leaf model files
      (OfflineTranslationModel, OnnxModelSource, GeminiModels, ReaderOcrLanguageGroup,
      all self-contained) — restored from upstream; invisible prefs, no UI/behaviour.
      Dead upstream-translation UI with no callers removed: OfflineTranslationModels,
      TranslationLetteringPreference, ModelDownloadPreference, NameReviewEntry.
    - Dead video/novel leftovers removed (no callers, types gone with player/novel
      reader): PlaybackVideoCatalog, ExternalVideoDownload, VideoPlaybackLayout,
      whole `reader/novel` remainder (ambience/font store).
    - PureBrowseHomePolicy CloudstreamSource branch removed (type deleted).
    - ContentDataRepository legacy video-download upgrade removed with its
      VideoDownloadIndex constructor param and three call sites.
    - Dead `videoDownloadPreview` function and DownloadDialogViewModel
      `videoCandidates` field removed (VideoCandidate went with the player).
    (r30's `rm()` made tolerant: the leftovers step already removed `reader/novel`,
    including the NovelBookStructure files r30 deletes.)
    Correction while auditing: ExternalDownloadApp/Helper (in ExternalVideoDownload.kt)
    are still used by download settings/dialog, so that file is kept with only the
    VideoCandidate conversion stripped; DownloadDialog's missing
    `viewModel.externalDownload(...)` (dropped by the merge, external download never
    available) stubbed to null and its helper import added.

## Verification (chain17, clean rerun from v2.8.2 31700bfb0)
- Chain completes through r35_translation_fix.py + locale step, exit 0.
  Tree HEAD b23730867 "a faster chapter queue"; only uncommitted change is the
  locale step in app/build.gradle (localeFilters ['en','zh','zh-rTW'] -> ['en']),
  as in the original chain cut before the gradle build.
- app/build.gradle: applicationId org.skepsun.kototoro, versionCode 1321,
  versionName 2.8.2, namespace org.skepsun.kototoro; app_name "KoTo Lite".
  Parent identity script anchor (benchmark block) verified present.
- Regression checker crashes before any verdict: it reads
  mangatranslate/TranslateTextCleanup.kt (r52, post-r35, absent by design).
  Manual markers: Gemini present in AiTranslator.kt; "Delete translation" label
  and offline order-$chapterId are later (r52/r55) markers, absent in r35 scope
  ("Clear translation" strings and r24 clear-translation UI are present).
- Leftover audit: no cloudstream/community/migration.ui/reader.translate imports
  left in app/src/main except core-db community entities (DB schema, kept) and
  string/enum mentions of Cloudstream source type; video/novel packages reduced
  to data helpers still referenced. Unresolved-import audit over included
  modules: only ReaderPanelIcons (generated by core-ui build task) and
  parsers.util.sizeOrZero (external parsers lib) remain, both expected.
- No gradle build run locally (no SDK, per task); compile risks above are
  grep-level only. Duplicate imports exist in 7 files (pre-existing upstream/
  merge, Kotlin warning not error).

14. CI run 52456928975 compile fix: `NovelMarkingDao.findAll/updateChapterId`
    unresolved in upstream `ChapterSnapshot.kt` — the manga-only merge (fork
    predates 2.8.2) had dropped those two DAO methods. `r35_282_leftovers.py`
    §7 restores them verbatim from upstream (table/entity already in schema;
    no novel UI returns). After the fix `core-db/` is byte-identical to
    upstream v2.8.2. All other DAO calls in ChapterSnapshot audited present.
    Clean rerun chain18 exit 0 through r35. No r35 translation change.
15. CI compile fix: `BookGlossaryContent` passes `subtitle=` to
    `ReaderOptionSwitchRow`, but the manga-only merge dropped that param (fork
    predates it). `r35_282_leftovers.py` §8 restores it verbatim from upstream
    (default null; ReaderOptionControls.kt is then byte-identical to v2.8.2).
    Audit of the same class (core-ui defs vs named-arg call sites in app +
    core-ui) found two more real cases in PureReaderControlsBar, fixed the
    same way with upstream defaults/bodies: `ReaderChromeTopBar`
    `showSecondaryControls` (default true) and `ReaderPanelHost`
    `collapseHeaderWhenExpanded` (default `usePeekAnchor`, headerCollapsed
    wired through focus/height/isExpanded as upstream). Live callers omit all
    three, so their behaviour is unchanged. Remaining audit flags are
    app-local overloads or nested-lambda args, verified by hand. Clean rerun
    chain19 exit 0 through r35. No r35 translation change.
16. CI compile fix: `app/src/main/java/com/koto/app/ui/screens/tv/TvHomeScreen.kt`
    player properties (`isPlaying` line 123, `currentPosition` 148, `duration`
    149, ambiguity at 153/164/168/172). No chain script generates this file:
    it is absent from upstream v2.8.2 (31700bfb0), from the manga-only fork
    tree, and from the local chain19 tree, so in CI it arrives with the
    merge/checkout. It is a TV/video home surface and video is removed in
    this build, so `r35_282_leftovers.py` §9 removes it (and its tv/ dir)
    post-merge, like the §3 video leftovers; `rm()` is tolerant when absent
    locally. No r35 translation change.
17. CI run 52483206477 (run #4) failed in `:app:compileReleaseKotlin`:
    `LocalReaderChromeControlIndication` unresolved in KototoroTheme and
    `DetailsCoverOptions/Choice/Image` unresolved in DetailsViewModel.
    Kotlin caps reported errors per module, so that list was incomplete;
    a full audit of the same class (removed imports still used, removed
    declarations still referenced via import/FQ/member call, named args
    vs definitions incl. secondary constructors, unresolved imports/FQ
    refs, R.* refs, manifest classes) found more of the same merge drops.
    `r35_282_leftovers.py` §10 restores, verbatim from upstream 2.8.2:
    the three DetailsCover imports; DownloadDialog's Toast import;
    `LocalReaderChromeControlIndication` in core-ui ReaderChrome;
    `ComposeReaderImagePipeline.cachedDisplayUri/cachedPageFile`
    (interface defaults + Default impls over displayCache and a restored
    `PageLoader.cachedPageUri`); `LocalChapterStatsResolver
    .videoDurationMillis` (+ its isVideo helper; supports/stats stay
    manga-only); `SettingsActivity.newDestinationIntent` with its
    encode/decode helpers, EXTRA_SETTINGS_DESTINATION, and reading the
    extra back in resolveDefaultComposeDestination; and
    `String?.normalizeReaderTranslationLanguageTag()` appended to the
    restored leaf ReaderOcrLanguageGroup (its upstream home file needs
    the removed translation subsystem). Remaining audit flags verified
    by hand as false positives (secondary constructors, nested copy/lambda
    named args, generated ReaderPanelIcons/R, external parsers lib,
    member/stdlib extension uses). No r35 translation change.
18. CI run #5 compile fixes: declarations the merge removed from a file
    whose remaining body still uses them (the §10 audit was tree-wide,
    where these names exist in other files, so it missed them). A
    per-file audit (declarations removed from a file vs bare uses left
    in that same file) found exactly this set; remaining flags were
    receiver-lambda/BoxWithConstraints scope names, destructuring and
    same-file declarations, verified by hand. `r35_282_leftovers.py`
    §11: ChaptersPagesViewModel regains the upstream `pageStart`
    constructor parameter (default null, subclasses omit it) and the
    `videoQualitySizeJob` field; ChaptersScreenRoot reads
    `resolvedSettings` (settings is nullable) as upstream, via r15's
    anchor which rewrites that same line later in the chain; DownloadDialog
    regains its `isExternalDownloadAvailable` delegate and
    `selectedVideoQuality` state (stays null, no video quality offered);
    DownloadWorker drops a stray `return target` left from upstream's
    inlined openOutput helper and names the created output
    `standardOutput` for the merge/finish calls; ContentZipArchive gains
    `entrySize` (PageLoader's fork-merged caller; upstream has no such
    method) in openEntry's style — seekable random access, sequential
    fallback, null when unknown; OnnxModelSource keeps only the enum
    AppSettings is typed by, dropping extensions typed by the removed
    OnnxOfficialModel/OnnxModelFile. No r35 translation change.
19. CI run #6 compile fixes: the fork's own AppSettings preferences were
    dropped by the merge while their call sites survived.
    `r35_282_leftovers.py` §12 restores, with the fork's keys/defaults:
    `readerDoublePagesSensitivity` and `isPagesNumbersEnabled`
    (ReaderActivity/ReaderSettings), `videoBackground`,
    `videoControlsAlpha`, `videoGradientAlpha` with their KEY_*
    constants (PlaybackSettingsScreen), and the paddle model ids
    ReaderSettings reads, delegating to 2.8.2's per-language
    selections. SettingsSearchHelper's `video_renderer_mode` and the
    reader options sheet's `two_page_scroll_sensitivity` strings are
    restored. SourcesCatalogScreen arrived without its view model,
    filter or item types and nothing routes to it in 2.8.2 (unified
    sources replaced it), so it is removed as dead. Audit: every
    `settings.*`/`appSettings.*` member used in app now resolves on
    AppSettings (remaining flags are package paths, WebView settings
    and local extensions, verified by hand); the only missing
    R.string values left are library/android ones. Clean rerun
    chain25 exit 0 through r35. No r35 translation change.
20. CI run #7 compile fixes: dead video leftovers whose types went
    with the player (SubtitleAutoSelection reads
    SubtitleSessionState/PlaybackSubtitle from the trimmed
    ExternalVideoDownload; AniyomiLoopbackDashManifestParser needs the
    removed media3 dash stack). Audit: nothing outside the video
    packages references the dead cluster; the only live video files
    are ExternalVideoDownload, VideoEpisodeTimingStore,
    VideoLocalCacheProxy and its dlna/NetworkUtils, kept.
    `r35_282_leftovers.py` §13 removes video/domain, video/player,
    video/ui, AndroidOnlineSubtitleStore, SubtitleCacheEviction and
    core-ui's video compose package. No r35 translation change.
