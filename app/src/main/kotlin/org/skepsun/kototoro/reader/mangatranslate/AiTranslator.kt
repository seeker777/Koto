package org.skepsun.kototoro.reader.mangatranslate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class AiProvider {
    GEMINI,
    OPENAI,
}

data class AiConfig(
    val provider: AiProvider,
    val model: String,
    val endpoint: String,
    val apiKey: String,
)

/**
 * Translates a whole page through the model the user brought a key for. One request per page, so a
 * page of ten bubbles is one call instead of ten, and the model sees the whole page for context.
 */
class AiTranslator {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Set when the chosen model rejects a response schema; plain JSON from then on. */
    @Volatile
    private var schemaRejected = false

    /**
     * r88: one pace for every call this process makes, so the key is asked at the rate
     * it allows instead of being refused. Shared across pages by being held here.
     */
    private val limiter = aiPace

    /** Returns one translation per input, in the same order. Throws on a failure the caller can report. */
    suspend fun translate(
        config: AiConfig,
        texts: List<String>,
        context: List<Pair<String, String>> = emptyList(),
        title: String? = null,
        glossary: Map<String, String> = emptyMap(),
        lineContext: List<List<String>> = emptyList(),
        positions: List<String> = emptyList(),
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        if (config.apiKey.isBlank()) throw IllegalStateException("no api key")
        // The same line twice in one prompt is what makes a model echo it back: ask once, map back.
        val unique = LinkedHashSet(texts).toList()
        val contextByText = HashMap<String, List<String>>()
        val positionByText = HashMap<String, String>()
        texts.forEachIndexed { index, text ->
            if (text !in contextByText) {
                contextByText[text] = lineContext.getOrNull(index).orEmpty()
                positionByText[text] = positions.getOrNull(index).orEmpty()
            }
        }
        val prompt = buildPrompt(
            unique,
            context,
            title,
            glossary,
            unique.map { contextByText[it].orEmpty() },
            unique.map { positionByText[it].orEmpty() },
        )
        val raw = when (config.provider) {
            AiProvider.GEMINI -> callGemini(config, prompt)
            AiProvider.OPENAI -> callOpenAi(config, prompt)
        }
        val answers = parse(raw, unique.size, unique)
        val byText = HashMap<String, String>(unique.size)
        unique.forEachIndexed { index, text -> byText[text] = answers[index] }
        texts.map { text -> byText[text].orEmpty() }
    }

    suspend fun translateOne(config: AiConfig, text: String): String =
        translate(config, listOf(text)).firstOrNull().orEmpty()

    /**
     * One raw answer to one prompt, for work that is not a line translation.
     *
     * r87: this path carries no translation schema and no translation system message.
     * The translation call forces every answer into [{"i":number,"t":string}] (Gemini
     * through responseJsonSchema, OpenAI through the system message), so a caller that
     * asks for any other shape - the name list, which answers [{"n":..,"a":..}] - was
     * answered in the translation shape and could never parse. The prompt alone owns
     * the answer here.
     */
    suspend fun complete(config: AiConfig, prompt: String): String = withContext(Dispatchers.IO) {
        if (config.apiKey.isBlank()) throw IllegalStateException("no api key")
        when (config.provider) {
            AiProvider.GEMINI -> geminiText(config, prompt, withSchema = false)
            AiProvider.OPENAI -> callOpenAi(config, prompt, system = FREE_FORM_SYSTEM)
        }
    }

    private fun buildPrompt(
        texts: List<String>,
        context: List<Pair<String, String>>,
        title: String?,
        glossary: Map<String, String> = emptyMap(),
        lineContext: List<List<String>> = emptyList(),
        positions: List<String> = emptyList(),
    ): String {
        val body = texts.mapIndexed { index, text ->
            val place = positions.getOrNull(index).orEmpty().trim()
            val label = if (place.isEmpty()) "" else "[$place] "
            val head = "${index + 1}. " + label + JSONObject.quote(text.trim())
            // A reviewed bubble arrives without its page: its neighbours are
            // what say who is speaking and what a pronoun points at.
            val neighbours = lineContext.getOrNull(index).orEmpty()
                .filter { it.isNotBlank() }.take(2)
            if (neighbours.isEmpty()) {
                head
            } else {
                head + "\n   (neighbouring bubbles, context only, do not translate: " +
                    neighbours.joinToString(" | ") { JSONObject.quote(it.trim().take(220)) } + ")"
            }
        }.joinToString("\n")
        val glossaryBlock = if (glossary.isEmpty()) "" else buildString {
            append("\nNames already established in this series (use exactly these ")
            append("Arabic spellings):\n")
            for ((name, arabic) in glossary.entries.take(40)) {
                append("- ").append(name).append(" = ").append(arabic).append('\n')
            }
        }
        val titleBlock = title?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
            ?.let { "\nSeries title (context only): ${JSONObject.quote(it)}\n" } ?: ""
        val contextBlock = if (context.isEmpty()) "" else buildString {
            append("\nPrevious page (context only: do not translate or output it; reuse its ")
            append("Arabic spellings for names and terms):\n")
            for ((source, translated) in context.takeLast(8)) {
                append("- ").append(JSONObject.quote(source.trim().take(300)))
                if (translated.isNotBlank()) {
                    append(" => ").append(JSONObject.quote(translated.trim().take(300)))
                }
                append('\n')
            }
        }
        return "You translate one page of a manhwa/manga from ${if (TranslateSettings.sourceLanguage() == "ko") "Korean" else "English"} into Arabic for an " +
            "Arabic reader. The numbered lines are speech bubbles, narration and sound " +
            "effects in reading order; use neighbouring lines and any previous-page context " +
            "to work out who speaks, to whom, their gender and tone, and what pronouns " +
            "refer to.\n" +
            "Rules:\n" +
            "- Translate meaning and intent, not word for word. Dialogue, narration and " +
            "system text all in clear, natural Modern Standard Arabic (fusha): no dialect, " +
            "no Egyptian colloquial words, not stiff or classical either. Keep each " +
            "character's voice: formal, crude, childish, cold.\n" +
            "- Transliterate names of people, places, techniques, ranks and titles into " +
            "Arabic and spell each one the same way every time, reusing the previous page's " +
            "spelling when given. Do not translate what a name means. Keep numbers, levels, " +
            "stats and percentages exactly.\n" +
            "- Get Arabic gender and verb agreement right for speaker and listener; if it is " +
            "genuinely unknown, phrase it neutrally instead of guessing.\n" +
            "- Idioms, slang and swearing: use an Arabic equivalent of the same force; do " +
            "not soften, strengthen or add any.\n" +
            "- Keep ellipses, stutters, cut-off lines, ?! and stretched sounds (Aaaah, hmm, " +
            "tsk). Translate or transliterate sound effects and laughter naturally (BOOM " +
            "becomes بوم). ALL-CAPS is shouting or emphasis, not an acronym, unless it " +
            "really is one.\n" +
            "- The source text is OCR: silently read through small errors (rn/m, l/I, dropped " +
            "punctuation) using context, but never invent facts, names or lines that are " +
            "not implied.\n" +
            "- A sentence may continue into the next bubble: translate each bubble as its " +
            "own fragment, in place. Do not merge or split bubbles, move words between " +
            "them, or add speaker names, notes, brackets or quotation marks.\n" +
            "- Short replies (Yes, No, What?, Hmm) must fit the exchange they answer.\n" +
            "- The bracketed word before a line is where that bubble sits on the page " +
            "(top-right, centre, bottom-left). Use it only to follow the order of the " +
            "exchange; never translate it and never output it.\n" +
            "- Ranks, tiers and levels: the Arabic word plus the designation exactly as " +
            "written, unchanged and in Latin. SSS, SS, S, A, B, C, D and any other tier " +
            "become رتبة SSS, رتبة SS, رتبة S, رتبة A and so on. A label that is only a " +
            "designation and nothing else is a rank: answer رتبة plus that designation. " +
            "Names, codes and serials keep their Latin form too; everything else is Arabic.\n" +
            "- Arabic script only, except numbers, symbols and the designations above. No " +
            "line breaks inside an " +
            "item. Never return an empty item.\n" +
            "Answer with a JSON array only: exactly ${texts.size} objects, one per line, " +
            "like [{\"i\":1,\"t\":\"...\"}], where i is the line number and t its " +
            "translation.\n" +
            titleBlock + glossaryBlock + contextBlock + "\nLines:\n" + body
    }

    private suspend fun callGemini(config: AiConfig, prompt: String): String {
        if (schemaRejected) return geminiText(config, prompt, withSchema = false)
        return try {
            geminiText(config, prompt, withSchema = true)
        } catch (e: IllegalStateException) {
            // A model that does not take a schema rejects the whole request. Remember that
            // for this process and ask again in plain JSON, rather than losing the AI page.
            if (e.message?.startsWith("http 400") != true) throw e
            schemaRejected = true
            TranslateStore.record("ai schema rejected, plain json from now on")
            geminiText(config, prompt, withSchema = false)
        }
    }

    private suspend fun geminiText(config: AiConfig, prompt: String, withSchema: Boolean): String {
        val generation = JSONObject().put("temperature", 0.2)
            .put("responseMimeType", "application/json")
        if (withSchema) {
            generation.put(
                "responseJsonSchema",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("i", JSONObject().put("type", "integer"))
                                    .put("t", JSONObject().put("type", "string")),
                            )
                            .put("required", JSONArray().put("i").put("t")),
                    ),
            )
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", generation)
            .toString()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${config.model}:generateContent"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", config.apiKey)
            .post(body.toRequestBody(JSON))
            .build()
        val text = execute(request, retries = 2)
        val root = JSONObject(text)
        val candidates = root.optJSONArray("candidates") ?: throw IllegalStateException("no candidates")
        val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: throw IllegalStateException("no content")
        val parts = content.optJSONArray("parts") ?: throw IllegalStateException("no parts")
        return buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
    }

    private suspend fun callOpenAi(
        config: AiConfig,
        prompt: String,
        system: String = TRANSLATION_SYSTEM,
    ): String {
        val body = JSONObject()
            .put("model", config.model)
            .put("temperature", 0.2)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", prompt)),
            )
            .toString()
        val request = Request.Builder()
            .url(config.endpoint)
            .addHeader("Authorization", "Bearer ${config.apiKey}")
            .post(body.toRequestBody(JSON))
            .build()
        val text = execute(request, retries = 2)
        val root = JSONObject(text)
        val choices = root.optJSONArray("choices") ?: throw IllegalStateException("no choices")
        val message = choices.optJSONObject(0)?.optJSONObject("message") ?: throw IllegalStateException("no message")
        return message.optString("content")
    }

    private suspend fun execute(request: Request, retries: Int): String {
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt <= retries) {
            currentCoroutineContext().ensureActive()
            attempt++
            // r88: take a slot before the call, so a page waits its turn in the queue
            // instead of the endpoint refusing it. The wait is cancellable with the page.
            val slotWait = limiter.reserve(System.currentTimeMillis())
            if (slotWait > 0) delay(slotWait)
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) return body
                    if (response.code == 429 || response.code == 503) {
                        lastError = IllegalStateException("rate limited (${response.code})")
                        if (attempt <= retries) {
                            // r88: the endpoint says how long to wait; wait that, and hold
                            // the whole queue back with it, instead of a fixed timer that
                            // comes back too early and is refused again.
                            val wait = (retryAfterMs(response, body) ?: (1500L * attempt))
                                .coerceIn(0L, AI_MAX_WAIT_MS)
                            limiter.holdUntil(System.currentTimeMillis(), wait)
                            TranslateStore.record(
                                "ai rate limited (${response.code}) page call, waiting ${wait}ms",
                            )
                            delay(wait)
                        }
                        continue
                    }
                    throw IllegalStateException("http ${response.code}: ${body.take(180)}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                throw e
            } catch (e: IllegalStateException) {
                // A 4xx other than 429 (handled above) fails the same way three times:
                // do not spend the quota proving it.
                if (e.message?.startsWith("http 4") == true &&
                    e.message?.startsWith("http 408") != true
                ) throw e
                lastError = e
                if (attempt > retries) break
                delay(600L * attempt)
            } catch (e: Throwable) {
                lastError = e
                if (attempt > retries) break
                delay(600L * attempt)
            }
        }
        throw lastError ?: IllegalStateException("translation failed")
    }

    /** How long the endpoint asked us to wait: its header, or the delay it puts in the body. */
    private fun retryAfterMs(response: Response, body: String): Long? {
        response.header("Retry-After")?.trim()?.toLongOrNull()?.let { return it * 1000L }
        RETRY_DELAY.find(body)?.let { match ->
            return match.groupValues[1].toLongOrNull()?.times(1000L)
        }
        return null
    }

    private fun parse(raw: String, expected: Int, originals: List<String>): List<String> {
        val out = arrayOfNulls<String>(expected)
        fun put(index: Int, value: String) {
            if (index !in 0 until expected) return
            if (!out[index].isNullOrBlank()) return
            val cleaned = cleanAnswer(value, index, originals.getOrNull(index).orEmpty())
            if (cleaned.isNotBlank()) out[index] = cleaned
        }
        fun salvaged(): List<String>? {
            val filled = out.count { !it.isNullOrBlank() }
            // Half a page in the right bubbles beats throwing the whole answer away; less
            // than that is a shape we do not understand, and the fast page is safer.
            return if (filled * 2 >= expected) out.map { it.orEmpty() } else null
        }

        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start >= 0 && end > start) {
            val array = runCatching { JSONArray(raw.substring(start, end + 1)) }.getOrNull()
            if (array != null) {
                val indexed = ArrayList<Pair<Int, String>>()
                val sequential = ArrayList<String>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i)
                    if (obj == null) {
                        sequential.add(array.optString(i))
                        continue
                    }
                    var number = -1
                    for (key in listOf("i", "index", "id", "n")) {
                        if (obj.has(key)) {
                            number = obj.optInt(key, -1)
                            break
                        }
                    }
                    var text = ""
                    for (key in listOf("t", "translation", "text", "arabic", "value")) {
                        val candidate = obj.optString(key)
                        if (candidate.isNotBlank()) {
                            text = candidate
                            break
                        }
                    }
                    if (number > 0) indexed.add(number - 1 to text) else sequential.add(text)
                }
                if (indexed.isNotEmpty()) {
                    for ((index, text) in indexed) put(index, text)
                } else if (sequential.size == expected) {
                    sequential.forEachIndexed { index, text -> put(index, text) }
                } else if (sequential.count { it.isNotBlank() } == expected) {
                    // Extra blank items are padding, not a shift: the non-blank sequence
                    // is still one per bubble, in order.
                    sequential.filter { it.isNotBlank() }
                        .forEachIndexed { index, text -> put(index, text) }
                }
                // An unindexed array of the wrong length means bubbles were merged or
                // dropped somewhere unknown; alignment cannot be trusted, so it is not
                // salvaged (the caller keeps the fast page instead).
                salvaged()?.let { return it }
            }
        }

        // Plain numbered lines: the shape a model falls back to when it ignores the JSON ask.
        val numbered = ArrayList<Pair<Int, String>>()
        val plain = ArrayList<String>()
        for (line in raw.lines()) {
            val trimmed = line.trim().trim('`').trim()
            if (trimmed.isEmpty() || trimmed == "[" || trimmed == "]") continue
            if (trimmed.startsWith("{") || trimmed.startsWith("\"")) continue
            val match = NUMBERED_LINE.matchEntire(trimmed)
            if (match != null) {
                numbered.add(match.groupValues[1].toInt() - 1 to match.groupValues[2])
            } else {
                plain.add(trimmed.removePrefix("- ").removePrefix("* ").trim())
            }
        }
        if (numbered.isNotEmpty() && plain.isEmpty()) {
            for ((index, text) in numbered) put(index, text)
        } else if (plain.size == expected && numbered.isEmpty()) {
            plain.forEachIndexed { index, text -> put(index, text) }
        }
        return salvaged() ?: throw IllegalStateException("unexpected answer shape")
    }

    private fun cleanAnswer(value: String, index: Int, original: String): String {
        var text = value.trim().replace(Regex("\\s+"), " ")
        if (text.startsWith("{") || text.startsWith("[")) return ""
        if (text.length > 4 && text.startsWith("**") && text.endsWith("**")) {
            text = text.substring(2, text.length - 2).trim()
        }
        if (text.length > 2 && ((text.first() == '"' && text.last() == '"') ||
                (text.first() == '«' && text.last() == '»'))
        ) {
            text = text.substring(1, text.length - 1).trim()
        }
        text = text.replace(Regex("^${index + 1}\\s*[.)\\-:]\\s+"), "")
        val source = original.trim()
        if (source.isNotEmpty() && text.equals(source, ignoreCase = true) &&
            source.split(Regex("\\s+")).size > 3
        ) return ""
        // English prose back is not a translation; numbers and symbols alone are fine.
        if (source.any { it.isLetter() } && text.any { it.isLetter() } &&
            text.none { it in '؀'..'ۿ' }
        ) return ""
        return text
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val NUMBERED_LINE = Regex("""^(\d{1,3})\s*[.)\-:]\s+(.*)$""")

        /** The longest one wait may be: past this the page is better off left for later. */
        const val AI_MAX_WAIT_MS = 60_000L

        /** The delay Gemini puts in a 429 body when there is no Retry-After header. */
        val RETRY_DELAY = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)s\"")

        // r87: the line translation always answers {"i","t"}; a caller that needs any
        // other shape (the name list) goes through complete() and these two.
        const val TRANSLATION_SYSTEM =
            "You translate manga dialogue into Arabic. Answer with a JSON array of " +
                "{\"i\":number,\"t\":string} objects only."
        const val FREE_FORM_SYSTEM =
            "Follow the user's instructions exactly. Answer with JSON only, in the shape " +
                "the instructions ask for."
    }
}
