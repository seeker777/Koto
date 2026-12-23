package org.skepsun.kototoro.reader.mangatranslate

import android.text.Html
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keyless text translation with fallbacks, the same ladder Manga Flow uses: Google's gtx
 * endpoint first, then the mobile web page, then MyMemory. One endpoint going bad or getting
 * rate limited does not take the feature down with it.
 *
 * A page's bubbles go out together instead of one request each, but never in the same text:
 * one `q` per bubble, because the engine translates a joined block as a document and meaning
 * leaks across the seams ("DISAPPEARED?" after a death came back with the dying in it). The
 * batch endpoint answers one entry per `q`; its answer is taken only when the shape is exactly
 * that, and behind it stands the single endpoint, its segments mapped back bubble by bubble.
 * Only what neither can prove runs the ladder. Answers are remembered by text across the whole
 * queue, because the same short lines come back page after page.
 */
internal object GoogleTranslateClient {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"

    private const val BASE = "https://translate.googleapis.com/translate_a/single"

    /** The batch shape: one `q` per bubble in a form POST, one answer per `q`. */
    private const val BATCH_BASE = "https://translate.googleapis.com/translate_a/t"

    /**
     * How many bubbles, and how much text, one request may carry. A page
     * was one numbered block of 24 bubbles plus a context prefix, so 32 /
     * 5000 keeps a page at the same request count or fewer, with less
     * text in it. The single endpoint is a GET, so its fallback splits a
     * long chunk before the URL can grow into a refusal.
     */
    private const val TEXTS_PER_REQUEST = 32
    private const val CHARS_PER_REQUEST = 5000
    private const val CHARS_PER_GET = 3000

    private const val CACHE_LIMIT = 4000
    private const val GTX_COOLDOWN_MS = 120_000L

    private val translations = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > CACHE_LIMIT
    }
    private val cacheLock = Any()

    /** While gtx is refusing, a page does not pay for it bubble by bubble: it is skipped entirely. */
    @Volatile
    private var gtxBlockedUntil = 0L

    /**
     * The batch endpoint answered another shape, or refused the shape
     * itself: latched for the session, so no later page pays for the
     * probe again and every chunk goes straight to the single endpoint.
     */
    @Volatile
    private var batchRefused = false

    /**
     * One page's bubbles, as few requests as the endpoint allows.
     * [fresh] is a second opinion on bubbles already answered once: it
     * skips the session cache both ways, or the retry would be handed
     * the very answer it is doubting, and a rejected retry would
     * overwrite the answer that was kept.
     */
    suspend fun translateBatch(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
        fresh: Boolean = false,
    ): Map<String, String> {
        val wanted = texts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val missing = ArrayList<String>()
        for (text in wanted) {
            val hit = if (fresh) null else cached(source, target, text)
            if (hit != null) result[text] = hit else missing.add(text)
        }
        var pending: List<String> = missing
        if (pending.isNotEmpty() && System.currentTimeMillis() >= gtxBlockedUntil) {
            val fromGtx = withContext(Dispatchers.IO) {
                runCatching { gtxBatches(client, pending, source, target) }
                    .getOrElse { error ->
                        val message = error.message.orEmpty()
                        if (message.contains("HTTP 4") || message.contains("HTTP 5")) {
                            gtxBlockedUntil = System.currentTimeMillis() + GTX_COOLDOWN_MS
                            TranslateStore.record("translate: gtx set aside after $message")
                        }
                        emptyMap()
                    }
            }
            rememberAll(source, target, fromGtx, result, store = !fresh)
            pending = pending.filter { it !in result }
        }
        if (pending.isNotEmpty()) {
            // The other two endpoints take one text per request, so they run side by side.
            rememberAll(
                source, target, fallback(client, pending, source, target), result,
                store = !fresh,
            )
        }
        return result
    }

    suspend fun translate(client: OkHttpClient, text: String, source: String, target: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        return translateBatch(client, listOf(trimmed), source, target)[trimmed].orEmpty()
    }

    private fun gtxBatches(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var index = 0
        while (index < texts.size) {
            val chunk = ArrayList<String>()
            var chars = 0
            while (index < texts.size && chunk.size < TEXTS_PER_REQUEST) {
                val text = texts[index]
                if (chunk.isNotEmpty() && chars + text.length > CHARS_PER_REQUEST) break
                chunk.add(text)
                chars += text.length
                index++
            }
            val batch = viaGtx(client, chunk, source, target)
            if (batch.isEmpty() && chunk.size > 1) {
                TranslateStore.record("translate: gtx matched none of ${chunk.size}")
            }
            out.putAll(batch)
        }
        return out
    }

    private fun viaGtx(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
    ): Map<String, String> {
        if (texts.size > 1 && !batchRefused) {
            val batch = viaGtxBatch(client, texts, source, target)
            if (batch.isNotEmpty()) return batch
        }
        return viaGtxSingle(client, texts, source, target)
    }

    /**
     * One `q` per bubble, one answer per `q`. Taken only when the answer
     * is an array of exactly as many entries as bubbles sent, each a
     * string or a [string, ...] pair (the pair carries the detected
     * language when the source is auto). Any other shape -- a joined
     * string, a short array, a refusal of the shape itself -- latches
     * this endpoint off for the session and the chunk goes to the single
     * endpoint instead: a shape change at Google can cost a probe, never
     * a page. Rate limiting and server errors are not a shape problem,
     * so they still throw and set gtx aside, exactly as before.
     */
    private fun viaGtxBatch(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
    ): Map<String, String> {
        val url = BATCH_BASE.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", source.ifBlank { "auto" })
            .addQueryParameter("tl", target.ifBlank { "en" })
            .build()
        val form = FormBody.Builder()
        for (text in texts) form.add("q", text)
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            .post(form.build()).build()
        val body = client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 429 || response.code >= 500) {
                    throw IllegalStateException("gtx HTTP ${response.code}")
                }
                batchRefused = true
                TranslateStore.record("translate: batch endpoint HTTP ${response.code}, single only")
                return emptyMap()
            }
            text
        }
        val answers = runCatching { JSONArray(body) }.getOrNull()
        if (answers == null || answers.length() != texts.size) {
            batchRefused = true
            TranslateStore.record(
                "translate: batch endpoint answered ${answers?.length() ?: -1} " +
                    "for ${texts.size} bubbles, single only",
            )
            return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        texts.forEachIndexed { index, text ->
            val entry = answers.opt(index)
            val translated = when (entry) {
                is String -> entry
                is JSONArray -> entry.opt(0) as? String
                else -> null
            }?.trim().orEmpty()
            // A blank entry is one bubble's problem, not the shape's: it
            // falls through to the ladder and the rest of the page stands.
            if (translated.isNotEmpty()) out[text] = translated
        }
        return out
    }

    private fun viaGtxSingle(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
    ): Map<String, String> {
        // A GET: a long chunk (Korean above all, nine encoded bytes a
        // syllable) is split before the URL can grow into a refusal.
        if (texts.size > 1 && texts.sumOf { it.length } > CHARS_PER_GET) {
            val middle = texts.size / 2
            return viaGtxSingle(client, texts.subList(0, middle), source, target) +
                viaGtxSingle(client, texts.subList(middle, texts.size), source, target)
        }
        val url = BASE.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("dt", "t")
            .addQueryParameter("sl", source.ifBlank { "auto" })
            .addQueryParameter("tl", target.ifBlank { "en" })
        for (text in texts) url.addQueryParameter("q", text)
        val request = Request.Builder().url(url.build()).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("gtx HTTP ${response.code}")
            val segments = JSONArray(body).optJSONArray(0) ?: return emptyMap()
            val pieces = ArrayList<Pair<String, String>>()
            for (i in 0 until segments.length()) {
                val segment = segments.optJSONArray(i) ?: continue
                val piece = segment.opt(0) as? String ?: continue
                pieces.add(piece to (segment.opt(1) as? String).orEmpty())
            }
            if (texts.size == 1) {
                // One text comes back split into its sentences: join them in
                // order. Keying them by original text concatenated a sentence
                // that occurs twice under its first key.
                val joined = pieces.joinToString("") { it.first }.trim()
                return if (joined.isEmpty()) emptyMap() else mapOf(texts[0] to joined)
            }
            return mapSegments(texts, pieces)
        }
    }

    /**
     * Segments back to bubbles, in order and by proof: a bubble's
     * segment originals are consumed until they spell the bubble that
     * was sent (whitespace aside, the engine re-spaces its seams). The
     * old mapping was keyed by segment text, so a bubble of two
     * sentences never matched its own key and quietly fell to the
     * ladder. The first bubble the segments cannot spell stops the
     * mapping -- there is no honest way to resync -- and it and the rest
     * fall through to the ladder rather than be guessed at.
     */
    private fun mapSegments(
        texts: List<String>,
        pieces: List<Pair<String, String>>,
    ): Map<String, String> {
        fun bare(text: String): String = text.filter { !it.isWhitespace() }
        val out = LinkedHashMap<String, String>()
        var index = 0
        for (text in texts) {
            val wanted = bare(text)
            if (wanted.isEmpty()) break
            var spelled = ""
            val translated = StringBuilder()
            while (index < pieces.size && spelled.length < wanted.length) {
                spelled += bare(pieces[index].second)
                translated.append(pieces[index].first)
                index++
            }
            if (spelled != wanted) break
            val answer = translated.toString().trim()
            if (answer.isNotEmpty()) out[text] = answer
        }
        return out
    }

    private suspend fun fallback(
        client: OkHttpClient,
        texts: List<String>,
        source: String,
        target: String,
    ): Map<String, String> = coroutineScope {
        val gtxAvailable = System.currentTimeMillis() >= gtxBlockedUntil
        texts.map { text ->
            async(Dispatchers.IO) {
                val single = if (gtxAvailable) {
                    runCatching { viaGtx(client, listOf(text), source, target)[text].orEmpty() }
                        .getOrNull().orEmpty()
                } else {
                    ""
                }
                val translated = single.ifEmpty {
                    runCatching { viaMobileWeb(client, text, source, target) }.getOrNull().orEmpty()
                }.ifEmpty {
                    runCatching { viaMyMemory(client, text, source, target) }.getOrNull().orEmpty()
                }
                text to translated
            }
        }.awaitAll().toMap()
    }

    private fun viaMobileWeb(client: OkHttpClient, text: String, source: String, target: String): String {
        val url = "https://translate.google.com/m".toHttpUrl().newBuilder()
            .addQueryParameter("sl", source.ifBlank { "auto" })
            .addQueryParameter("tl", target.ifBlank { "en" })
            .addQueryParameter("q", text)
            .build()
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("mobile web HTTP ${response.code}")
            val match = RESULT_CONTAINER.find(body) ?: return ""
            val raw = match.groupValues[1]
            return Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().trim()
        }
    }

    private fun viaMyMemory(client: OkHttpClient, text: String, source: String, target: String): String {
        val url = "https://api.mymemory.translated.net/get".toHttpUrl().newBuilder()
            .addQueryParameter("q", text)
            .addQueryParameter("langpair", "${source.ifBlank { "en" }}|${target.ifBlank { "en" }}")
            .build()
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("mymemory HTTP ${response.code}")
            val root = JSONObject(body)
            val translated = root.optJSONObject("responseData")?.optString("translatedText").orEmpty()
            if (translated.contains("MYMEMORY WARNING", ignoreCase = true)) return ""
            if (translated.contains("QUOTA", ignoreCase = true)) return ""
            return translated.trim()
        }
    }

    private fun rememberAll(
        source: String,
        target: String,
        from: Map<String, String>,
        into: MutableMap<String, String>,
        store: Boolean = true,
    ) {
        for ((text, translated) in from) {
            val cleaned = translated.trim()
            if (cleaned.isEmpty()) continue
            // A name, "OK", a number or an SFX that comes back unchanged is the translation;
            // dropping it dropped the bubble. A whole unchanged sentence is a failure and
            // stays dropped. Identity answers are not cached, so a transient failure cannot
            // poison the session cache for that word.
            if (cleaned == text && text.split(Regex("\\s+")).size > 3) continue
            into[text] = cleaned
            if (store && cleaned != text) {
                synchronized(cacheLock) { translations[cacheKey(source, target, text)] = cleaned }
            }
        }
    }

    private fun cached(source: String, target: String, text: String): String? =
        synchronized(cacheLock) { translations[cacheKey(source, target, text)] }

    private fun cacheKey(source: String, target: String, text: String): String = "$source|$target|$text"

    private val RESULT_CONTAINER = Regex(
        "<div[^>]*class=\"result-container\"[^>]*>(.*?)</div>",
        RegexOption.DOT_MATCHES_ALL,
    )
}
