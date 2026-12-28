# Koto 1408 + r35 translation engine — port state (2026-12-28 22:20 EET)

Base: branch `koto` head `b1ebbe02` (versionCode 1408, versionName 2.7.4). Working branch: `r35engine` in /tmp/koto.

## Done
- `reader/mangatranslate/` (34 files) deleted.
- `reader/translate/` replaced with r35's package from
  /tmp/lite35/KoTo-Lite-kotolite-2.6.7-r35 (29 domain + 14 data) plus
  `AndroidRemoteTranslationConsent.kt` from /tmp/up267. 44 files total.

## Not compiling yet — the 10 files that still reference mangatranslate
Each needs its hook replaced with r35's equivalent, not just deleted:
1. reader/ui/ReaderActivity.kt (162 translateViewModel, 227, 502 ReaderPageListHolder,
   619, 1146 translateActive, 1311/1317 settings launch, 1332-1347 auto-pause block)
2. reader/domain/ChaptersLoader.kt (279, 289, 429, 443 logging only)
3. details/domain/DetailsLoadUseCase.kt (77 timing only)
4. details/ui/DetailsViewModel.kt (349, 717-735 chapter status + batch translate, 750
   translateChapters, 775-813 cache/rebuild)
5. details/ui/pager/chapters/compose/ChaptersScreenRoot.kt (261-356 status chips, cancel)
6. reader/ui/compose/ComposeReaderScreenRoot.kt (101-153 page list holder + runner)
7. reader/ui/compose/ComposeReaderPageComponents.kt (27-29 imports, 123-278 overlay)
8. reader/ui/compose/ComposeReaderImagePipeline.kt (130-192 translated URI hook)
9. settings/compose/ReaderSettingsScreen.kt (231 launch settings activity)
10. settings/compose/SettingsRootSections.kt (45 same)

## Missing classes Koto does not have (r35 does)
- reader/domain/ReaderPageEnhancementController.kt
- reader/domain/ReaderSuperResolutionManager.kt
Both are what r35's ReaderViewModel drives translation through. Port them and wire into
Koto's ReaderViewModel (Koto version is 2.7.4, 342 diff lines vs r35's 2.6.7 — port hunks,
do not copy whole files: DetailsViewModel diff 946 lines, DownloadWorker 1913).

## Settings
Keep Koto's card layout (settings/compose/ReaderSettingsScreen.kt). Point its translation
row at r35's settings route (settings/TranslationSettingsRoute.kt, OcrModelsRoute.kt,
compose/TranslationApiSettingsScreen.kt, support/TranslationApiSettingsSupport.kt,
support/AISettingsSummarySupport.kt) instead of our TranslateSettingsActivity.

## New setting
"الخلفية بلون البلونة": pref key + switch in the same card. On: in r35's
ReaderPageTranslationProcessor.drawBubbleBackground, paint the patch with
KotoBubbleFill.sample(source, bubble.rect) and give text KotoBubbleFill.textColorFor(fill).
Off: r35's fixed white patch, as it was.

## Build loop
Koto repo build workflow is workflow_dispatch; one build per change, publish=false, no tag,
delete the run after. Fix compile rounds until it builds, then deliver the APK.

## Separate track (do not mix)
KoTo Lite 2.8.2 in /tmp/lite282, branch lite282 on seeker777/KoTo-Lite, run 52377102507.
Sign outside the runner with /tmp/r72b/debug.p12 (apksig recipe in /tmp/r72b/RESIGN-NOTES.md).

## Reader wiring — the exact pieces (found 22:24)
r35's translation reaches the page through `ReaderPageEnhancementController`:
- `preparePage(page, sourceUri, convertZipBitmap) -> PreparedPage` (displayUri, state, shouldScheduleTranslation)
- `scheduleTranslation(page, sourceUri, scope, onRendered)`
- `resolveDisplayVariant(page, currentUri, showTranslated) -> Uri?`
- `observeTranslationUpdates()` / `observeTranslationStatusUpdates()` / `getTranslationDebugLog(pageId)`

Files Koto is missing that this needs:
- reader/domain/ReaderPageEnhancementState.kt (defines TranslationLayerState + TranslationLayerStateEvent)
- reader/domain/ReaderPageEnhancementController.kt (253 lines)
- reader/domain/ReaderSuperResolutionManager.kt (416 lines)
- reader/ui/compose/ComposeTranslationTaskPanel.kt (optional UI)

Hook in ComposeReaderImagePipeline.observe: replace the mangatranslate block (translatedUri / submit / TranslateStore collect) with
  enhancementController.preparePage(...) then, when shouldScheduleTranslation, scheduleTranslation(...),
  and show PreparedPage.displayUri; on translationUpdates for this page id, resolveDisplayVariant and re-emit.
Inject the controller into the pipeline's constructor (same Hilt scope as r35).
