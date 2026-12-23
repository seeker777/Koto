package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Preferences for the English to Arabic page translator. Kept in their own file so the keys
 * can never collide with the translation preferences the manga-only fork stripped.
 */
enum class TranslateEngine {
    FAST,
    AI,
    HYBRID,
}

object TranslateSettings {

    private const val FILE = "manga_translate"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_AUTO = "auto"
    private const val KEY_PREFETCH = "prefetch"
    private const val KEY_OVERLAY = "overlay"
    private const val KEY_ENGINE = "engine"
    private const val KEY_AI_PROVIDER = "ai_provider"
    private const val KEY_AI_KEY = "ai_key"
    private const val KEY_AI_MODEL = "ai_model"
    private const val KEY_AI_ENDPOINT = "ai_endpoint"
    private const val KEY_PENDING_CHAPTERS = "pending_chapters"

    const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
    const val DEFAULT_OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"

    const val SOURCE_LANGUAGE = "en"
    private const val KEY_SOURCE_LANGUAGE = "source_language"

    /** Selected source: "en" or "ko". */
    fun sourceLanguage(context: Context): String =
        init(context).getString(KEY_SOURCE_LANGUAGE, "en")?.takeIf { it == "ko" } ?: "en"

    fun sourceLanguage(): String =
        prefs?.getString(KEY_SOURCE_LANGUAGE, "en")?.takeIf { it == "ko" } ?: "en"

    fun setSourceLanguage(context: Context, language: String) {
        init(context).edit().putString(KEY_SOURCE_LANGUAGE, if (language == "ko") "ko" else "en").apply()
    }
    const val TARGET_LANGUAGE = "ar"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val enabledState = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = enabledState

    private const val KEY_REBUILD_DONE = "translate_marks_rebuilt_v1"
    private const val KEY_FONT_URI = "translate_font_uri"
    private const val KEY_CURRENT_MANGA = "translate_current_manga"
    private const val KEY_EXCLUDED_MANGA = "translate_excluded_manga"
    // Opt-in per title: translation is OFF when a title is opened until the
    // reader button turns it on for that title (Ahmed, 2026-12-23).
    private const val KEY_ENABLED_MANGA = "translate_enabled_manga"
    private const val KEY_FONT = "translate_font"
    private const val KEY_SIZE = "translate_size"
    // r80: a fresh key. r72-r79 stored 1-100 under translate_size_value with a
    // different mapping (0.30-2.50), so that value must never be read here.
    private const val KEY_SIZE_VALUE = "translate_size_value_r80"
    private const val KEY_BOLD = "translate_bold_r80"

    /** The slider the user sets: 1 (smallest) to 100 (largest), 50 = the original size. */
    const val SIZE_VALUE_MIN = 1
    const val SIZE_VALUE_MAX = 100
    const val SIZE_VALUE_DEFAULT = 50
    private const val KEY_STORAGE = "translate_storage_path"

    fun init(context: Context): SharedPreferences {
        prefs?.let { return it }
        synchronized(this) {
            prefs?.let { return it }
            val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            enabledState.value = p.getBoolean(KEY_ENABLED, false)
            p.registerOnSharedPreferenceChangeListener { sp, key ->
                if (key == KEY_ENABLED) {
                    enabledState.value = sp.getBoolean(KEY_ENABLED, false)
                }
            }
            prefs = p
            return p
        }
    }

    /** The global switch, without looking at the title. */
    fun isEnabledGlobally(context: Context): Boolean = init(context).getBoolean(KEY_ENABLED, false)

    /** Translation on, and this title is not excluded from it. */
    fun isEnabled(context: Context): Boolean = isEnabledGlobally(context) && !isMangaExcluded(context)

    /** The title the reader last opened, so the per-title switch knows what it refers to. */
    fun currentMangaId(context: Context): Long = init(context).getLong(KEY_CURRENT_MANGA, 0L)

    fun setCurrentMangaId(context: Context, mangaId: Long) {
        init(context).edit().putLong(KEY_CURRENT_MANGA, mangaId).apply()
    }

    fun isMangaExcluded(context: Context): Boolean {
        val id = currentMangaId(context)
        if (id == 0L) return false
        return isMangaExcluded(context, id)
    }

    fun isMangaExcluded(context: Context, mangaId: Long): Boolean =
        init(context).getStringSet(KEY_ENABLED_MANGA, emptySet())?.contains(mangaId.toString()) != true

    fun setMangaExcluded(context: Context, mangaId: Long, excluded: Boolean) {
        val prefs = init(context)
        val current = prefs.getStringSet(KEY_ENABLED_MANGA, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (excluded) current.remove(mangaId.toString()) else current.add(mangaId.toString())
        prefs.edit().putStringSet(KEY_ENABLED_MANGA, current).apply()
    }

    fun setEnabledGlobally(context: Context, enabled: Boolean) {
        init(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    enum class Font { SYSTEM, ALMARAI, AMIRI, NOTO_NASKH, SCHEHERAZADE, USER }

    enum class Size(val scale: Float) {
        SMALL(0.85f),
        NORMAL(1f),
        LARGE(1.15f),
    }

    fun font(context: Context): Font = runCatching {
        Font.valueOf(init(context).getString(KEY_FONT, Font.SYSTEM.name) ?: Font.SYSTEM.name)
    }.getOrDefault(Font.SYSTEM).let {
        if (it == Font.USER && !hasUserFont(context)) Font.SYSTEM else it
    }

    fun setFont(context: Context, font: Font) {
        init(context).edit().putString(KEY_FONT, font.name).apply()
    }

    fun size(context: Context): Size = runCatching {
        Size.valueOf(init(context).getString(KEY_SIZE, Size.NORMAL.name) ?: Size.NORMAL.name)
    }.getOrDefault(Size.NORMAL)

    fun setSize(context: Context, size: Size) {
        init(context).edit().putString(KEY_SIZE, size.name).apply()
    }

    /**
     * The font size the user set, 1 to 100. The only migration is from r71's three
     * choices, at exactly their old scales (صغير 35 = 0.85, عادي 50 = 1.0,
     * كبير 65 = 1.15), so an r71 install keeps the size it had.
     */
    fun sizeValue(context: Context): Int {
        val prefs = init(context)
        if (!prefs.contains(KEY_SIZE_VALUE)) {
            val migrated = when (size(context)) {
                Size.SMALL -> 35
                Size.NORMAL -> SIZE_VALUE_DEFAULT
                Size.LARGE -> 65
            }
            prefs.edit().putInt(KEY_SIZE_VALUE, migrated).apply()
            return migrated
        }
        return prefs.getInt(KEY_SIZE_VALUE, SIZE_VALUE_DEFAULT)
            .coerceIn(SIZE_VALUE_MIN, SIZE_VALUE_MAX)
    }

    fun setSizeValue(context: Context, value: Int) {
        init(context).edit()
            .putInt(KEY_SIZE_VALUE, value.coerceIn(SIZE_VALUE_MIN, SIZE_VALUE_MAX))
            .apply()
    }

    /**
     * The multiplier the renderer applies: 50 -> 1.0 (r71 exactly), 1 -> 0.51,
     * 100 -> 1.50. It is a target, not a promise: r71's containment cap stays in
     * the renderer, so above 50 the text grows only as far as the bubble allows
     * and the box never grows past it.
     */
    fun sizeScaleFor(value: Int): Float =
        0.5f + value.coerceIn(SIZE_VALUE_MIN, SIZE_VALUE_MAX) / 100f

    fun sizeScale(context: Context): Float = sizeScaleFor(sizeValue(context))

    /**
     * Bold translated text, on or off. The renderer asks the platform for synthetic
     * bold, so this works with every font: the bundled ones, the system font and a
     * font he imported all have no real bold face. Off by default, so a first r80
     * install draws exactly r71.
     */
    fun isBold(context: Context): Boolean = init(context).getBoolean(KEY_BOLD, false)

    fun setBold(context: Context, bold: Boolean) {
        init(context).edit().putBoolean(KEY_BOLD, bold).apply()
    }

    fun renderStyle(context: Context): String {
        val chosen = font(context)
        val fontRevision = if (chosen == Font.USER) {
            init(context).getString("user_font_revision", "legacy") ?: "legacy"
        } else "built-in"
        // r80: the size number and the bold flag are part of the style, so changing
        // either re-renders cached pages instead of serving the old drawing.
        val boldMark = if (isBold(context)) "b" else "n"
        return "${chosen.name}:r80-${sizeValue(context)}:$boldMark:$fontRevision"
    }

    /** The typeface for the chosen font, loaded once per process. */
    fun typeface(context: Context): android.graphics.Typeface {
        val chosen = font(context)
        cachedTypeface?.let { if (cachedFont == chosen) return it }
        val loaded = when (chosen) {
            Font.SYSTEM -> android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            Font.ALMARAI -> loadTypeface(context, "fonts/almarai_bold.ttf")
            Font.AMIRI -> loadTypeface(context, "fonts/amiri_bold.ttf")
            Font.NOTO_NASKH -> loadTypeface(context, "fonts/noto_naskh_bold.ttf")
            Font.SCHEHERAZADE -> loadTypeface(context, "fonts/scheherazade_bold.ttf")
            Font.USER -> userFontFile(context).takeIf { it.isFile }?.let { file ->
                runCatching { android.graphics.Typeface.createFromFile(file) }.getOrNull()
            } ?: android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        }
        cachedFont = chosen
        cachedTypeface = loaded
        return loaded
    }

    /** Where a font he picked from his own storage is kept, in the app's own folder. */
    fun userFontFile(context: Context): java.io.File = java.io.File(context.filesDir, "translate_font.ttf")

    fun hasUserFont(context: Context): Boolean = userFontFile(context).isFile

    private fun releaseFontPermission(context: Context, uri: android.net.Uri) {
        runCatching {
            context.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Synchronized
    fun importUserFont(context: Context, uri: android.net.Uri) {
        val prefs = init(context)
        val previousUri = prefs.getString(KEY_FONT_URI, null)
        val resolver = context.contentResolver
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        val tmp = java.io.File.createTempFile("translate-font-", ".font", context.filesDir)
        var grantTaken = false
        try {
            resolver.takePersistableUriPermission(uri, flags)
            grantTaken = true
            (resolver.openInputStream(uri) ?: error("Cannot read font")).use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= 64L * 1024 * 1024) { "Font is too large" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            requireNotNull(android.graphics.Typeface.Builder(tmp).build())
            android.graphics.Typeface.createFromFile(tmp)
            java.nio.file.Files.move(
                tmp.toPath(), userFontFile(context).toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            prefs.edit().putString(KEY_FONT_URI, uri.toString()).putString(KEY_FONT, Font.USER.name)
                .putString("user_font_revision", java.util.UUID.randomUUID().toString()).apply()
            invalidateTypeface()
            if (previousUri != null && previousUri != uri.toString()) {
                releaseFontPermission(context, android.net.Uri.parse(previousUri))
            }
        } catch (e: Exception) {
            if (grantTaken && previousUri != uri.toString()) releaseFontPermission(context, uri)
            throw e
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun clearUserFont(context: Context) {
        val prefs = init(context)
        val file = userFontFile(context)
        if (file.exists() && !file.delete()) return
        prefs.getString(KEY_FONT_URI, null)?.let { releaseFontPermission(context, android.net.Uri.parse(it)) }
        val editor = prefs.edit().remove(KEY_FONT_URI)
        if (prefs.getString(KEY_FONT, null) == Font.USER.name) editor.putString(KEY_FONT, Font.SYSTEM.name)
        editor.apply()
        invalidateTypeface()
    }

    /** Forgets the cached typeface so the next render picks up a new choice. */
    fun invalidateTypeface() {
        cachedTypeface = null
        cachedFont = null
    }

    private fun loadTypeface(context: Context, path: String): android.graphics.Typeface = runCatching {
        android.graphics.Typeface.createFromAsset(context.assets, path)
    }.getOrElse {
        android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
    }

    @Volatile
    private var cachedTypeface: android.graphics.Typeface? = null

    @Volatile
    private var cachedFont: Font? = null

    /** Whether the one-off rebuild of chapter marks from the stored pages already ran. */
    fun isRebuildDone(context: Context): Boolean =
        init(context).getBoolean(KEY_REBUILD_DONE, false)

    fun setRebuildDone(context: Context) {
        init(context).edit().putBoolean(KEY_REBUILD_DONE, true).apply()
    }

    fun setEnabled(context: Context, value: Boolean) {
        init(context).edit().putBoolean(KEY_ENABLED, value).apply()
        enabledState.value = value
    }

    fun isAuto(context: Context): Boolean = init(context).getBoolean(KEY_AUTO, true)

    fun setAuto(context: Context, value: Boolean) {
        init(context).edit().putBoolean(KEY_AUTO, value).apply()
    }

    fun prefetchCount(context: Context): Int = init(context).getInt(KEY_PREFETCH, 2).coerceIn(0, 4)

    fun setPrefetchCount(context: Context, value: Int) {
        init(context).edit().putInt(KEY_PREFETCH, value.coerceIn(0, 4)).apply()
    }

    fun isOverlayBackground(context: Context): Boolean = init(context).getBoolean(KEY_OVERLAY, true)

    /** Fast keyless translation, the AI engine alone, or fast first and AI on top when it lands. */
    fun engine(context: Context): TranslateEngine {
        val raw = init(context).getString(KEY_ENGINE, TranslateEngine.HYBRID.name) ?: TranslateEngine.HYBRID.name
        return runCatching { TranslateEngine.valueOf(raw) }.getOrDefault(TranslateEngine.HYBRID)
    }

    fun setEngine(context: Context, engine: TranslateEngine) {
        init(context).edit().putString(KEY_ENGINE, engine.name).apply()
    }

    fun aiProvider(context: Context): AiProvider {
        val raw = init(context).getString(KEY_AI_PROVIDER, AiProvider.GEMINI.name) ?: AiProvider.GEMINI.name
        return runCatching { AiProvider.valueOf(raw) }.getOrDefault(AiProvider.GEMINI)
    }

    fun setAiProvider(context: Context, provider: AiProvider) {
        init(context).edit().putString(KEY_AI_PROVIDER, provider.name).apply()
    }

    /** The key the user typed. It lives in this app's own private preferences and nowhere else. */
    fun aiKey(context: Context): String = init(context).getString(KEY_AI_KEY, "").orEmpty()

    fun setAiKey(context: Context, key: String) {
        init(context).edit().putString(KEY_AI_KEY, key.trim()).apply()
    }

    fun aiModel(context: Context): String {
        val stored = init(context).getString(KEY_AI_MODEL, "").orEmpty()
        if (stored.isNotBlank()) return stored
        return if (aiProvider(context) == AiProvider.GEMINI) DEFAULT_GEMINI_MODEL else DEFAULT_OPENAI_MODEL
    }

    fun setAiModel(context: Context, model: String) {
        init(context).edit().putString(KEY_AI_MODEL, model.trim()).apply()
    }

    fun aiEndpoint(context: Context): String {
        val stored = init(context).getString(KEY_AI_ENDPOINT, "").orEmpty()
        return stored.ifBlank { DEFAULT_OPENAI_ENDPOINT }
    }

    fun setAiEndpoint(context: Context, endpoint: String) {
        init(context).edit().putString(KEY_AI_ENDPOINT, endpoint.trim()).apply()
    }

    fun hasAiKey(context: Context): Boolean = aiKey(context).isNotBlank()

    /** Chapters whose translation was started and not finished, so a killed job can resume. */
    fun pendingChapters(context: Context): Set<Long> =
        init(context).getStringSet(KEY_PENDING_CHAPTERS, emptySet())
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
            ?: emptySet()

    fun addPendingChapter(context: Context, chapterId: Long) {
        val current = pendingChapters(context).toMutableSet()
        if (current.add(chapterId)) {
            init(context).edit().putStringSet(KEY_PENDING_CHAPTERS, current.map { it.toString() }.toSet()).apply()
        }
    }

    fun removePendingChapter(context: Context, chapterId: Long) {
        val current = pendingChapters(context).toMutableSet()
        if (current.remove(chapterId)) {
            init(context).edit().putStringSet(KEY_PENDING_CHAPTERS, current.map { it.toString() }.toSet()).apply()
        }
    }

    fun setOverlayBackground(context: Context, value: Boolean) {
        init(context).edit().putBoolean(KEY_OVERLAY, value).apply()
    }

    /** The app's own folder, used until he picks somewhere else. */
    fun defaultStorageRoot(context: Context): java.io.File =
        java.io.File(context.applicationContext.filesDir, "manga-translate")

    /** Where translated pages are kept: his chosen folder, or the app's own one. */
    fun storageRoot(context: Context): java.io.File {
        val stored = init(context).getString(KEY_STORAGE, null)
        return if (stored.isNullOrBlank()) defaultStorageRoot(context) else java.io.File(stored)
    }

    fun isDefaultStorage(context: Context): Boolean =
        storageRoot(context).absolutePath == defaultStorageRoot(context).absolutePath

    fun setStorageRoot(context: Context, dir: java.io.File?) {
        if (dir == null || dir.absolutePath == defaultStorageRoot(context).absolutePath) {
            init(context).edit().remove(KEY_STORAGE).apply()
        } else {
            init(context).edit().putString(KEY_STORAGE, dir.absolutePath).apply()
        }
    }

    /**
     * Writes and removes a probe file, so a folder that only looks writable is refused before the
     * app starts saving translations into it.
     */
    fun isUsableStorageRoot(dir: java.io.File): Boolean = runCatching {
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val probe = java.io.File(dir, ".kotolite-write-test")
        probe.writeText("ok")
        val ok = probe.readText() == "ok"
        probe.delete()
        ok
    }.getOrDefault(false)
}
