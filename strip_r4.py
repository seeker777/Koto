#!/usr/bin/env python3
"""kotolite r4: drop the screens he never opens (stats, migration, community, Google Drive sync)."""
import os, re, shutil, sys

R = sys.argv[1] if len(sys.argv) > 1 else '.'
APP = R + '/app/src/main/kotlin/org/skepsun/kototoro'
SECTIONS = os.environ.get('R4_SECTIONS', 'community,stats,migration,sync').split(',')

def rd(p):
    with open(p) as f: return f.read()

def wr(p, s):
    with open(p, 'w') as f: f.write(s)

def rep(p, old, new='', count=1):
    s = rd(p)
    if old not in s:
        print('  !! missing in %s: %r' % (os.path.basename(p), old[:80]))
        return False
    wr(p, s.replace(old, new, count))
    return True

def rep_all(p, old, new=''):
    s = rd(p)
    if old not in s:
        print('  !! missing(all) in %s: %r' % (os.path.basename(p), old[:80]))
        return False
    wr(p, s.replace(old, new))
    return True

def cut(p, start, end, keep_end=False):
    """Delete from the line containing `start` through the line containing `end` (inclusive)."""
    s = rd(p)
    i = s.find(start)
    assert i >= 0, '%s: start not found %r' % (os.path.basename(p), start[:100])
    j = s.find(end, i)
    assert j >= 0, '%s: end not found %r' % (os.path.basename(p), end[:100])
    j = j + len(end)
    if keep_end: j -= len(end)
    # extend to full lines
    ls = s.rfind('\n', 0, i) + 1
    le = s.find('\n', j)
    le = len(s) if le < 0 else le + 1
    wr(p, s[:ls] + s[le:])
    return True

def rm(*paths):
    for p in paths:
        if os.path.isdir(p): shutil.rmtree(p)
        elif os.path.exists(p): os.remove(p)
        else: print('  !! no such path %s' % p)

def drop_lines(path, pattern):
    s = rd(path)
    out = [l for l in s.split('\n') if not re.search(pattern, l)]
    if len(out) == len(s.split('\n')):
        print('  !! no line matched %r in %s' % (pattern, os.path.basename(path)))
    wr(path, '\n'.join(out))

MANIFEST = R + '/app/src/main/AndroidManifest.xml'

# ---------------------------------------------------------------- community
if 'community' in SECTIONS:
    print('== community')
    rm(APP + '/community')
    for m in ['core-ui', 'core-domain', 'core-net']:
        rm(R + '/%s/src/commonMain/kotlin/org/skepsun/kototoro/community' % m,
           R + '/%s/src/androidMain/kotlin/org/skepsun/kototoro/community' % m,
           R + '/%s/src/jvmMain/kotlin/org/skepsun/kototoro/community' % m)
    rm(R + '/core-library/src/commonMain/kotlin/org/skepsun/kototoro/core/library/community',
       R + '/core-library/src/jvmMain/kotlin/org/skepsun/kototoro/core/library/community')

    # details: the rating section came from the community UI
    rm(APP + '/details/ui/compose/DetailsRating.kt')
    p = APP + '/details/ui/compose/DetailsScreenScrollable.kt'
    drop_lines(p, r'^import org\.skepsun\.kototoro\.community\.')
    cut(p, 'val communityContent = remember(mangaDetails)', 'val communityState = communityViewModel.state.collectAsStateWithLifecycle().value')
    rep(p, 'metaRatingValue = communityState?.rating?.let { formatCommunityScore(it.mean) } ?: sourceScore,', 'metaRatingValue = sourceScore,')
    # 2.8.2: onMetaRatingClick is a when{} with a pure-edition sheet branch; r35 had no
    # community/pure rating UI, so it stays null and the pure sheet entry points go too.
    rep(p, '''            onMetaRatingClick = when {
                isPureEdition -> { { showPureRatingCommentsSheet = true } }
                communityContent != null && !preferLightweightFirstFrame -> {
                    { ratingScope.launch { ratingBringIntoView.bringIntoView() } }
                }
                else -> null
            },''', '            onMetaRatingClick = null,')
    rep(p, '''            onOpenRatingAndCommentsSheet = if (isPureEdition) {
                { showPureRatingCommentsSheet = true }
            } else {
                null
            },''', '            onOpenRatingAndCommentsSheet = null,')
    rep(p, '''        var showPureRatingCommentsSheet by rememberSaveable(communityContent?.id ?: content?.id) {
            mutableStateOf(false)
        }
''', '')
    # 2.8.2: rating host sits one level deeper (DetailsLowerPartHost) and is pure-gated;
    # the pure-edition rating/comments sheet below it is new and community-fed, so both go.
    cut(p, 'if (!preferLightweightFirstFrame && !isPureEdition && communityContent != null) {',
        'modifier = Modifier.bringIntoViewRequester(ratingBringIntoView),')
    # cut() removed through the modifier line; drop the two closing lines it left behind
    rep(p, '''                    )
                }
                if (isPureEdition && showPureRatingCommentsSheet) {''',
        '''                if (isPureEdition && showPureRatingCommentsSheet) {''')
    cut(p, 'if (isPureEdition && showPureRatingCommentsSheet) {',
        'onDismissRequest = { showPureRatingCommentsSheet = false },')
    rep(p, '''                        onOpenExternal = { url ->
                            showPureRatingCommentsSheet = false
                            onActionClick(DetailsAction.OpenWebUrl(url))
                        },
                    )
                }
''', '')
    # DetailsSheets.kt: the sheet composable itself (last function in the file) is
    # community-typed; truncate it and its imports.
    p2 = APP + '/details/ui/compose/DetailsSheets.kt'
    drop_lines(p2, r'^import org\.skepsun\.kototoro\.community\.')
    s2 = rd(p2)
    i = s2.find('/**\n * Unified draggable-to-dismiss rating & comments sheet')
    assert i > 0, 'DetailsRatingAndCommentsSheet doc not found'
    wr(p2, s2[:i].rstrip('\n') + '\n')
    rep(p, '''        val sourceScore = remember(communityContent?.hasRating, communityContent?.rating) {
            communityContent?.takeIf { it.hasRating }
                ?.let { String.format(java.util.Locale.getDefault(), "%.1f", it.rating * 10f) }
        }''', '''        val sourceContent = remember(mangaDetails) { mangaDetails?.toContent() }
        val sourceScore = remember(sourceContent?.hasRating, sourceContent?.rating) {
            sourceContent?.takeIf { it.hasRating }
                ?.let { String.format(java.util.Locale.getDefault(), "%.1f", it.rating * 10f) }
        }''')
    rep(p, '        val ratingBringIntoView = remember { BringIntoViewRequester() }\n', '')
    rep(p, '        val ratingScope = rememberCoroutineScope()\n', '')

    # suggestions worker: community candidates are gone
    p = APP + '/suggestions/ui/SuggestionsWorker.kt'
    drop_lines(p, r'^import org\.skepsun\.kototoro\.community\.')
    rep(p, '    private val communitySuggestions: CommunitySuggestionsRepository,\n', '')
    cut(p, 'val community = if (!EditionProfile.isPure && !append && appSettings.isCommunityEnabled) {', '} else emptyList()')  # 2.8.2 pure guard
    rep(p, 'val allCandidates = candidates + community', 'val allCandidates = candidates')
    # 2.8.2: ratings is an if/else (emptyMap in pure edition); remove the whole block.
    rep(p, '''        val ratings = if (EditionProfile.isPure || !appSettings.isCommunityEnabled) {
            emptyMap()
        } else {
            communitySuggestions.cachedRatings(allCandidates.map { it.item })
        }
''', '')
    rep(p, '''            quality = { item ->
                val rating = ratings[item.id]
                SuggestionQuality.of(item.rating, rating?.score, rating?.weight)
            },''', '''            quality = { item ->
                SuggestionQuality.of(item.rating, null, null)
            },''')
    # the whole communityCandidates helper
    s = rd(p)
    i = s.find('    private suspend fun communityCandidates(')
    if i > 0:
        j = s.find('\n    }\n', i)
        wr(p, s[:i] + s[j + len('\n    }\n'):])
    else:
        print('  !! communityCandidates not found')

    # services settings: the community rows and their dialogs
    p = APP + '/settings/ServicesSettingsRoute.kt'
    drop_lines(p, r'^import org\.skepsun\.kototoro\.community\.|^import androidx\.compose\.ui\.platform\.LocalClipboardManager|^import androidx\.compose\.ui\.text\.AnnotatedString|^import org\.skepsun\.kototoro\.core\.ui\.settings\.CommunityServicesState')
    rep(p, '    val isCommunityEnabled = settings.observeAsState(AppSettings.KEY_COMMUNITY_ENABLED) { isCommunityEnabled }.value\n', '')
    rep(p, '''    val isCommunityNsfwEnabled =
        settings.observeAsState(AppSettings.KEY_COMMUNITY_NSFW) { isCommunityNsfwRatingEnabled }.value
''', '')
    rep(p, '''    val isCommunityShareSources =
        settings.observeAsState(AppSettings.KEY_COMMUNITY_SHARE_SOURCES) { isCommunityShareSourcesEnabled }.value
''', '')
    rep(p, '    val communityViewModel = hiltViewModel<CommunitySettingsViewModel>()\n', '')
    rep(p, '    val communityDialog = communityViewModel.dialog.collectAsStateWithLifecycle().value\n', '')
    rep(p, '            community = CommunityServicesState(isCommunityEnabled, isCommunityNsfwEnabled, isCommunityShareSources),\n', '')
    rep(p, '''        onCommunityChange = communityViewModel::setEnabled,
        onCommunityNsfwChange = { settings.isCommunityNsfwRatingEnabled = it },
        onCommunityShareSourcesChange = { settings.isCommunityShareSourcesEnabled = it },
        onCommunityRecoveryKeyClick = communityViewModel::showRecoveryKey,
        onCommunityNicknameClick = communityViewModel::showNickname,
''', '')
    cut(p, 'val clipboard = LocalClipboardManager.current', '    )')
    if not rd(p).rstrip().endswith('}'):
        wr(p, rd(p).rstrip('\n') + '\n}\n')

    # main shell: the community strip in the suggestions header
    p = APP + '/main/ui/compose/MainShellScene.kt'
    rep(p, '''                    // The community's ratings belong with everything and with its own tab, not the source directions.
                    if (hasCommunity && (
                        suggestionDirection == null ||
                            suggestionDirection == org.skepsun.kototoro.suggestions.domain.SuggestionDirection.COMMUNITY
                        )
                    ) {
                        org.skepsun.kototoro.community.ui.CommunitySuggestionsSection(
                            onSearchTitle = { title -> appRouter.openSearch(title) },
                            onOpenContent = { content -> appRouter.openDetails(content) },
                            horizontalPadding = 12.dp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
''', '')  # 2.8.2: hasCommunity guard

    # core-library: the ratings a suggestion is scored with
    p = R + '/core-library/src/commonMain/kotlin/org/skepsun/kototoro/core/library/SourceSuggestions.kt'
    rep(p, '''data class SourceSuggestionCommunity(
    val candidates: List<SuggestionCandidate<SourceContent>>,
    val ratings: Map<Long, org.skepsun.kototoro.community.domain.CommunityRatingSummary>,
)

''', '')
    rep(p, '''            quality = { item ->
                val rating = extra?.ratings?.get(item.id)
                SuggestionQuality.of(item.rating, rating?.score, rating?.weight)
            },''', '''            quality = { item ->
                SuggestionQuality.of(item.rating, null, null)
            },''')
    rep(p, '        community: (suspend (List<SourceContent>) -> SourceSuggestionCommunity)? = null,\n', '')
    rep(p, '        val extra = if (successful > 0) community?.invoke(raw.map { it.item }) else null\n', '')
    rep(p, 'candidates = raw + extra?.candidates.orEmpty(),', 'candidates = raw,')

# ---------------------------------------------------------------- stats screen
if 'stats' in SECTIONS:
    print('== stats screen')
    rm(APP + '/stats/ui/StatsActivity.kt', APP + '/stats/ui/StatsScreen.kt', APP + '/stats/ui/StatsViewModel.kt')
    p = APP + '/core/nav/AppRouter.kt'
    drop_lines(p, r'^import org\.skepsun\.kototoro\.stats\.ui\.StatsActivity$')
    rep(p, '    fun openStatistic() = startActivity(StatsActivity::class.java)\n', '')
    p = APP + '/main/ui/compose/MainShellScene.kt'
    rep(p, '            onStatsClick = { appRouter.openStatistic() },\n', '')
    p = APP + '/settings/SettingsActivity.kt'
    rep(p, '                    onStatsClick = { router.openStatistic() },', '                    onStatsClick = {},')
    p = APP + '/history/ui/compose/HistoryScreen.kt'
    rep(p, '    onStatsClick: () -> Unit,\n', '')
    rep(p, '                    onStatsClick = if (inactive) ({}) else onStatsClick,\n', '')  # 2.8.2 conditional arg
    rep(p, '    onStatsClick: () -> Unit,\n', '')
    rep(p, '                onClick = onStatsClick,\n', '                onClick = {},\n')
    rep(p, '                onClick = onStatsClick,\n', '                onClick = {},\n')
    s = rd(MANIFEST)
    s = re.sub(r'\n\t\t<activity[^>]*?org\.skepsun\.kototoro\.stats\.ui\.StatsActivity.*?/>', '', s, flags=re.S)
    wr(MANIFEST, s)

# ---------------------------------------------------------------- migration
if 'migration' in SECTIONS:
    print('== migration')
    # the migration screens go; the planner underneath stays because the alternatives sheet migrates
    # a title through MigrateUseCase, and the library builds on the same rules
    rm(APP + '/migration/ui', APP + '/migration/work')
    p = APP + '/core/nav/AppRouter.kt'
    cut(p, '/** Opens the migration config sheet; starting it launches the migration list. */', 'startActivity(org.skepsun.kototoro.migration.ui.sources.MigrationSourcesActivity::class.java)')
    rep(p, '''                } else {
                    DuplicateAwareFavoriteDialog(single, dismiss, report)
                }''', '''                } else {
                    FavoriteCategoryDialogRoute(
                        manga = listOf(single),
                        feedback = report,
                        onManageCategories = ::openFavoriteCategories,
                        onDismiss = dismiss,
                    )
                }''')  # 2.8.2: feedback/report arg
    cut(p, '    @androidx.compose.runtime.Composable\n    private fun DuplicateAwareFavoriteDialog(', '    fun showTagDialog(tag: ContentTag) {', keep_end=True)
    rep(p, '''    }

        val context = contextOrNull() ?: return
        val composeActivity = activity as? BaseComposeActivity
        if (composeActivity != null) {
            composeActivity.showComposeModal {
                AppRouterChoiceDialog(''', '''    }

    fun showTagDialog(tag: ContentTag) {
        val context = contextOrNull() ?: return
        val composeActivity = activity as? BaseComposeActivity
        if (composeActivity != null) {
            composeActivity.showComposeModal {
                AppRouterChoiceDialog(''')
    p = APP + '/favourites/ui/compose/FavoritesHostScreen.kt'
    rep(p, '''        org.skepsun.kototoro.migration.ui.health.SourceHealthBanner(
            onOpen = appRouter::openMigrationSources,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = contentPadding.calculateBottomPadding())
                .onSizeChanged { healthBannerHeightPx = it.height },
        )
''', '')
    p = APP + '/details/ui/compose/DetailsScreen.kt'
    cut(p, 'org.skepsun.kototoro.migration.domain.SourceHealthStatus.FAILING -> DetailsSourceNoticeKind.FAILING', 'org.skepsun.kototoro.migration.domain.SourceHealthStatus.HEALTHY -> DetailsSourceNoticeKind.NONE')
    rep(p, '''    val onMigrateSource: () -> Unit = {
        content?.let { appRouter.openMigration(longArrayOf(it.id)) }
        Unit
    }
''', '')
    rep_all(p, 'onMigrateSource = onMigrateSource,\n', '')
    rep(p, '    val duplicateViewModel: org.skepsun.kototoro.migration.ui.duplicate.DuplicateFavouriteViewModel = hiltViewModel()\n', '')
    rep(p, '    val duplicateResult by duplicateViewModel.duplicates.collectAsStateWithLifecycle()\n', '')
    rep(p, '    var skipDuplicateSheet by remember { mutableStateOf(false) }\n', '')
    rep(p, '            skipDuplicateSheet = false\n', '')
    rep(p, '            duplicateViewModel.check(current)\n', '')
    rep(p, '''    val sourceHealth by duplicateViewModel.health.collectAsStateWithLifecycle()
''', '')
    rep(p, '''    LaunchedEffect(content?.id, isFavourite) {
        val current = content ?: return@LaunchedEffect
        if (isFavourite) duplicateViewModel.loadHealth(current)
    }
''', '')
    rep(p, '''    val healthKind = when (sourceHealth) {
        org.skepsun.kototoro.migration.domain.SourceHealthStatus.UNINSTALLED -> DetailsSourceNoticeKind.UNINSTALLED
        org.skepsun.kototoro.migration.domain.SourceHealthStatus.BROKEN -> DetailsSourceNoticeKind.BROKEN
    }''', '    val healthKind = DetailsSourceNoticeKind.NONE')
    # 2.8.2: the duplicate check is a LaunchedEffect + separate sheet block; with the
    # migration UI gone the favourite flow proceeds directly, as the r4 replacement did.
    cut(p, 'val pendingDuplicateResult = if (pendingDuplicateCheck && content != null) duplicateResult else null',
        'onDismiss = { pendingDuplicateCheck = false },')
    rep(p, '''                )
            }

            if (isWorkActionEnabled && coverOptions != null && coverOptions.workId == coverChooserWorkId) {''', '''            if (pendingDuplicateCheck && content != null) {
                pendingDuplicateCheck = false
                if (saveToDefaultCategory) {
                    favouriteScope.launch {
                        if (!viewModel.saveToDefaultFavouriteCategory()) {
                            detailsScreenState.setShowFavoriteDialog(true)
                        }
                    }
                } else {
                    detailsScreenState.setShowFavoriteDialog(true)
                }
            }

            if (isWorkActionEnabled && coverOptions != null && coverOptions.workId == coverChooserWorkId) {''', count=1)
    # 2.8.2: saved-elsewhere preview came from the duplicate view model; never populated now.
    rep(p, '''    LaunchedEffect(lifecycleOwner, previewContent?.id, previewContent?.source?.name,
        previewContent?.title, previewContent?.altTitles) {
        val current = previewContent ?: return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            savedElsewhere = duplicateViewModel.preview(current)
        }
    }
''', '')
    # DetailsScreenScrollable: duplicateSourceTitle lived in the deleted migration UI;
    # the notice it fed is never populated now, so show the source name.
    p2 = APP + '/details/ui/compose/DetailsScreenScrollable.kt'
    rep(p2, 'import org.skepsun.kototoro.migration.ui.duplicate.duplicateSourceTitle\n', '')
    rep(p2, 'text = duplicateSourceTitle(source),', 'text = source.name,')
    p = APP + '/list/ui/compose/AppContentListRoute.kt'
    rep(p, 'if (targets.isNotEmpty()) appRouter.openMigration(targets.toLongArray())', 'Unit')  # 2.8.2 form
    p = APP + '/main/ui/compose/MainShellScene.kt'
    rep(p, 'if (targets.isNotEmpty()) appRouter.openMigration(targets)', 'Unit')  # 2.8.2 new site
    p = APP + '/main/ui/compose/MainShellScene.kt'
    rep(p, '''                            KototoroTopBarMenuAction(
                                org.skepsun.kototoro.R.string.migration_sources_title,
                                org.skepsun.kototoro.R.drawable.ic_swap_vert,
                            ) {
                                appRouter.openMigrationSources()
                            },
                            KototoroTopBarMenuAction(
                                org.skepsun.kototoro.R.string.library_duplicates_title,
                                org.skepsun.kototoro.R.drawable.ic_search,
                            ) {
                                appRouter.openLibraryDuplicates()
                            },
''', '')
    p = APP + '/alternatives/ui/compose/AlternativesSheetRoute.kt'
    s = rd(p)
    if 'migrationTarget' in s:
        pass
    s = rd(MANIFEST)
    s = re.sub(r'\n\t\t<activity[^>]*?org\.skepsun\.kototoro\.migration\.[^>]*?/>', '', s, flags=re.S)
    wr(MANIFEST, s)

# ---------------------------------------------------------------- google drive sync
if 'sync' in SECTIONS:
    print('== google drive sync')
    rm(APP + '/sync')
    # 2.8.2: core-domain/.../sync also holds LAN sync and the backup/sync models +
    # merger that core-library and BackupRepository still use; only the app Drive-sync
    # UI/service and the core-net Drive API go, as in r35. Dead library code is shrunk by R8.
    rm(R + '/core-net/src/commonMain/kotlin/org/skepsun/kototoro/sync',
       R + '/core-net/src/jvmMain/kotlin/org/skepsun/kototoro/sync',
       R + '/core-net/src/jvmTest/kotlin/org/skepsun/kototoro/sync')
    rm(R + '/core-library/src/commonMain/kotlin/org/skepsun/kototoro/core/library/GoogleDriveSyncCoordinator.kt',
       R + '/core-library/src/commonMain/kotlin/org/skepsun/kototoro/core/library/LibraryDriveSync.kt',
       R + '/core-library/src/jvmTest/kotlin/org/skepsun/kototoro/core/library/GoogleDriveSyncCoordinatorTest.kt')
    p = APP + '/explore/data/ContentSourcesRepository.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.domain.SourceStateModifiedStore\n', '')
    rep(p, '    private val sourceStateModifiedStore: SourceStateModifiedStore,\n', '')
    rep_all(p, 'sourceStateModifiedStore.withLocalChanges(db, nativeLocks.keys) {', 'run {')
    rep_all(p, 'sourceStateModifiedStore.withLocalChanges(db) {', 'run {')
    rep_all(p, 'sourceStateModifiedStore.withLocalChanges(db, setOf(source)) {', 'run {')
    rep_all(p, 'sourceStateModifiedStore.withLocalChanges(db, nativeSources.toSet()) {', 'run {')
    p = APP + '/core/BaseApp.kt'
    rep(p, '        fun settingsSyncStore(): org.skepsun.kototoro.sync.google.domain.SettingsSyncStore\n\n', '')
    rep(p, '        entryPoint.settingsSyncStore()\n', '')
    rep(p, '        fun sourceStateModifiedStore(): org.skepsun.kototoro.sync.google.domain.SourceStateModifiedStore\n', '')
    p = APP + '/core/AppModule.kt'
    rep(p, 'import org.skepsun.kototoro.sync.domain.SyncController\n', '')
    rep(p, '            syncController: SyncController,\n', '')
    s = rd(p)
    s = s.replace('            syncController,\n', '')
    wr(p, s)
    p = APP + '/settings/work/WorkScheduleManager.kt'
    drop_lines(p, r'^import org\.skepsun\.kototoro\.sync\.google\.')
    rep(p, '    private val googleDriveSyncSettings: GoogleDriveSyncSettings,\n', '')
    rep(p, '    private val googleDriveSyncScheduler: GoogleDriveSyncWorker.Scheduler,\n', '')
    rep(p, '''            if (settings.isBackupWebDavUploadEnabled && googleDriveSyncSettings.isSyncEnabled) {
                googleDriveSyncSettings.isSyncEnabled = false
            }
''', '')
    rep(p, '''            updateWorkerImpl(
                scheduler = googleDriveSyncScheduler,
                isEnabled = googleDriveSyncSettings.isSyncEnabled &&
                    googleDriveSyncSettings.isSignedIn &&
                    googleDriveSyncSettings.intervalMinutes > 0,
                force = false,
            )
            googleDriveSyncScheduler.enqueueStartSyncIfAllowed()
''', '')
    s = rd(p)
    if 'googleDrive' in s: print('  !! work schedule manager still mentions drive')
    p = APP + '/settings/SettingsActivity.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.data.GoogleDriveSyncSettings\n', '')
    rep(p, '    @Inject\n    lateinit var googleDriveSyncSettings: GoogleDriveSyncSettings\n', '')
    rep(p, '                    googleDriveSyncSettings = googleDriveSyncSettings,\n', '')
    rep(p, '    @Inject\n\n    private val isMasterDetails', '    private val isMasterDetails')
    p = APP + '/settings/sources/unified/UnifiedSourcesViewModel.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.domain.ExtensionRemovalLog\n', '')
    drop_lines(p, r'^\s+ExtensionRemovalLog\.record\(')
    # 2.8.2 new site: same log in the extensions browser
    p = APP + '/settings/sources/extensions/ExtensionsBrowserViewModel.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.domain.ExtensionRemovalLog\n', '')
    drop_lines(p, r'^\s+ExtensionRemovalLog\.record\(')
    p = APP + '/backups/ui/restore/RestoreService.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.data.GoogleDriveSyncSettings\n', '')
    rep(p, '    @Inject\n    lateinit var googleDriveSyncSettings: GoogleDriveSyncSettings\n', '')
    rep(p, '            val wasGoogleDriveSyncEnabled = googleDriveSyncSettings.isSignedIn && googleDriveSyncSettings.isSyncEnabled\n', '')
    rep(p, '''                if (wasGoogleDriveSyncEnabled) {
                    disableWebDavSync()
                }
''', '')
    p = APP + '/backups/ui/periodical/PeriodicalBackupSettingsViewModel.kt'
    rep(p, '''        if (value) {
            googleDriveSyncSettings.isSyncEnabled = false
            launchJob(Dispatchers.Default) {
                googleDriveSyncScheduler.unschedule()
            }
        }
''', '')
    rep(p, 'import org.skepsun.kototoro.sync.google.data.GoogleDriveSyncSettings\n', '')
    rep(p, 'import org.skepsun.kototoro.sync.google.work.GoogleDriveSyncWorker\n', '')
    rep(p, '    private val googleDriveSyncSettings: GoogleDriveSyncSettings,\n', '')
    rep(p, '    private val googleDriveSyncScheduler: GoogleDriveSyncWorker.Scheduler,\n', '')
    p = APP + '/backups/data/BackupRepository.kt'
    rep(p, '    private val sourceStateModifiedStore: org.skepsun.kototoro.sync.google.domain.SourceStateModifiedStore,\n', '')
    rep(p, 'sourceStateModifiedStore.withLocalChanges(database, block = restoreBatch)', 'restoreBatch()')
    p = APP + '/backups/domain/AppBackupAgent.kt'
    drop_lines(p, r'sourceStateModifiedStore = entryPoint\.sourceStateModifiedStore\(\),')
    # the Drive sync settings screen
    rm(APP + '/settings/SyncSettingsRoute.kt', APP + '/settings/compose/SyncSettingsScreen.kt')
    p = APP + '/settings/SettingsActivity.kt'
    rep(p, '''            SettingsDestination.SyncSettings -> RenderComposeSection(title = getString(R.string.sync_settings)) {
                SyncSettingsRoute(
                    settings = kototoroAppSettings,
                    modifier = Modifier.fillMaxSize(),
                )
            }
''', '''            SettingsDestination.SyncSettings -> Unit
''')
    p = APP + '/settings/compose/SettingsRootSections.kt'
    rep(p, '''            settingsRootItem(
                key = "sync",
                iconRes = R.drawable.ic_sync,
                iosIconColor = SettingsRootIconColor.GREEN,
                title = context.getString(R.string.sync_settings),
                summary = context.getString(R.string.sync_settings_summary),
                onClick = { onOpenDestination(SettingsDestination.SyncSettings) },
            ),
''', '')
    p = APP + '/settings/search/SettingsSearchHelper.kt'
    s = rd(p)
    i = s.find('val syncKeys = listOf(')
    if i > 0:
        j = s.find('        }\n', s.find('syncKeys.forEach', i)) + len('        }\n')
        s = s[:i] + s[j:]
        wr(p, s)
    else:
        print('  !! sync search block not found')
    # backups: the Drive sync gate on WebDAV is gone with Drive sync
    p = APP + '/settings/userdata/BackupsSettingsRoute.kt'
    rep(p, 'import org.skepsun.kototoro.sync.google.data.GoogleDriveSyncSettings\n', '')
    rep(p, '    googleDriveSyncSettings: GoogleDriveSyncSettings,\n', '')
    rep(p, '''    var isGoogleDriveSyncEnabled by remember {
        mutableStateOf(googleDriveSyncSettings.isSignedIn && googleDriveSyncSettings.isSyncEnabled)
    }
''', '    var isGoogleDriveSyncEnabled = false\n')
    # external import: the duplicates review screen went with migration
    p = APP + '/backups/ui/restore/ExternalImportResultActivity.kt'
    rep(p, 'import org.skepsun.kototoro.migration.ui.duplicates.LibraryDuplicatesActivity\n', '')
    rep(p, '''        if (duplicateKeys.isNotEmpty()) {
            dialog.setNeutralButton(R.string.external_import_result_review_duplicates) { _, _ ->
                startActivity(LibraryDuplicatesActivity.newIntent(this, duplicateKeys))
            }
        }
''', '')
    s = rd(MANIFEST)
    blocks = [
        '''\t\t<service
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.SyncAuthenticatorService"
\t\t\tandroid:exported="true"
\t\t\ttools:ignore="ExportedService">
\t\t\t<intent-filter>
\t\t\t\t<action android:name="android.accounts.AccountAuthenticator" />
\t\t\t</intent-filter>
\t\t\t<meta-data
\t\t\t\tandroid:name="android.accounts.AccountAuthenticator"
\t\t\t\tandroid:resource="@xml/authenticator_sync" />
\t\t</service>
''',
        '''\t\t<service
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.favourites.FavouritesSyncService"
\t\t\tandroid:exported="false"
\t\t\tandroid:label="@string/favourites">
\t\t\t<intent-filter>
\t\t\t\t<action android:name="android.content.SyncAdapter" />
\t\t\t</intent-filter>
\t\t\t<meta-data
\t\t\t\tandroid:name="android.content.SyncAdapter"
\t\t\t\tandroid:resource="@xml/sync_favourites" />
\t\t</service>
''',
        '''\t\t<service
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.history.HistorySyncService"
\t\t\tandroid:exported="false"
\t\t\tandroid:label="@string/history">
\t\t\t<intent-filter>
\t\t\t\t<action android:name="android.content.SyncAdapter" />
\t\t\t</intent-filter>
\t\t\t<meta-data
\t\t\t\tandroid:name="android.content.SyncAdapter"
\t\t\t\tandroid:resource="@xml/sync_history" />
\t\t</service>
''',
        '''\t\t<activity
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.SyncAuthActivity"
\t\t\tandroid:exported="true"
\t\t\tandroid:label="@string/sync" />
''',
        '''\t\t<provider
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.favourites.FavouritesSyncProvider"
\t\t\tandroid:authorities="@string/sync_authority_favourites"
\t\t\tandroid:exported="false"
\t\t\tandroid:label="@string/favourites"
\t\t\tandroid:syncable="true" />
''',
        '''\t\t<provider
\t\t\tandroid:name="org.skepsun.kototoro.sync.ui.history.HistorySyncProvider"
\t\t\tandroid:authorities="@string/sync_authority_history"
\t\t\tandroid:exported="false"
\t\t\tandroid:label="@string/history"
\t\t\tandroid:syncable="true" />
''',
    ]
    for b in blocks:
        assert b in s, 'manifest block not found: %r' % b[:60]
        s = s.replace(b, '')
    wr(MANIFEST, s)

# versionCode 1289 (r3) -> 1290
p = R + '/app/build.gradle'
rep(p, '\t\tversionCode = 1289', '\t\tversionCode = 1290')

# safety net: an @Inject left dangling above an override / annotation is a Dagger member-injection site
dangling = 0
for root, _, files in os.walk(APP):
    for fn in files:
        if not fn.endswith('.kt'):
            continue
        fp = os.path.join(root, fn)
        lines = rd(fp).split('\n')
        out = []
        i = 0
        while i < len(lines):
            line = lines[i]
            if line.strip() == '@Inject':
                j = i + 1
                while j < len(lines) and lines[j].strip() == '':
                    j += 1
                nxt = lines[j].strip() if j < len(lines) else ''
                if not any(k in nxt for k in ('lateinit ', 'val ', 'var ', 'fun ', 'constructor')) and not nxt.startswith('@'):
                    print('  ~~ dropping dangling @Inject in %s before %r' % (os.path.relpath(fp, R), nxt[:60]))
                    dangling += 1
                    i += 1
                    continue
            out.append(line)
            i += 1
        wr(fp, '\n'.join(out))
print('r4 strip done (dangling @Inject dropped: %d)' % dangling)
