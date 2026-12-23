# Koto — repository guidelines

Private manga/manhwa-only Android reader based on Kototoro v2.7.4.
Video, novels, and upstream translation/OCR/super-resolution are removed;
our Arabic translation lives in
`app/src/main/kotlin/org/skepsun/kototoro/reader/mangatranslate/`.

- Build: `./gradlew :app:assembleBenchmark` (arm64-v8a). JDK 17+.
- `app/build.gradle` is Groovy DSL, not Kotlin DSL.
- applicationId `org.skepsun.kototoro.koto` — installs beside KoTo Lite.
  Do not change it; updates must keep package + signing + higher versionCode.
- Translation defaults are behaviour, not decoration: font size 50 is the
  original size, Bold off by default, bubble patch matches bubble colour,
  whole chapters use Google (stored as one CBZ per chapter), Gemini is
  reader-pages only.
- Extension management/types stay; the app presents manga/manhwa only.
- No patch-script chains: changes land as ordinary source commits.
- Builds are manual, private, artifact-only. Never publish a release.
