package org.skepsun.kototoro.reader.mangatranslate

import org.json.JSONArray
import org.json.JSONObject

/**
 * r84: the series name list, asked for once per series instead of guessed from
 * Latin capital letters. Korean gives no case and no word boundary to guess
 * from, so the model that reads the pages is the one that names the cast, and
 * the Arabic spelling it chooses becomes the one every later page reuses.
 */
object NameExtraction {

    private const val MAX_NAMES = 40

    /**
     * Returns name -> Arabic spelling for the names that really occur in
     * [texts]. Anything the model invents, or any ordinary word it offers, is
     * dropped here: a wrong name would be reused for ever.
     */
    suspend fun extract(
        translator: AiTranslator,
        config: AiConfig,
        texts: List<String>,
    ): Map<String, String> {
        val sample = texts.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_NAMES)
        if (sample.isEmpty()) return emptyMap()
        val raw = try {
            translator.complete(config, prompt(sample))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            TranslateStore.record("names extraction failed: ${e.message ?: e::class.java.simpleName}")
            return emptyMap()
        }
        val parsed = parse(raw, sample.joinToString(" "))
        if (parsed.isEmpty()) {
            // r87: what the model actually answered, so a shape we cannot read is seen
            // in the trail instead of guessed at next time.
            TranslateStore.record("names raw=" + raw.replace('\n', ' ').take(200))
        }
        return parsed
    }

    private fun prompt(lines: List<String>): String = buildString {
        append("You are building the character name list for one Korean comic series ")
        append("that is being translated into Arabic.\n")
        append("From the Korean lines below, list every PERSON, PLACE, ORGANISATION or ")
        append("TECHNIQUE name that a reader would need spelled the same way from page to ")
        append("page, and give the Arabic spelling you would use for it.\n")
        append("Rules:\n")
        append("- Only real names. Never an ordinary word, a greeting, a sound effect, a ")
        append("pronoun or a common noun.\n")
        append("- The Korean name exactly as it appears in the line, without the particles ")
        append("은/는/이/가/을/를/의/에/도/와/과/로/으로.\n")
        append("- The Arabic spelling transliterated, never translated by meaning.\n")
        append("- Skip anything you are not sure about. An empty list is a fine answer.\n")
        append("Answer with a JSON array only, like ")
        append("[{\"n\":\"강현우\",\"a\":\"كانغ هيون-وو\"}], where n is the Korean name and ")
        append("a its Arabic spelling.\n")
        append("Lines:\n")
        lines.forEachIndexed { index, line ->
            append(index + 1).append(". ").append(JSONObject.quote(line)).append('\n')
        }
    }

    private fun parse(raw: String, source: String): Map<String, String> {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyMap()
        val array = runCatching { JSONArray(raw.substring(start, end + 1)) }.getOrNull()
            ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            var name = ""
            for (key in listOf("n", "name", "ko", "source")) {
                val value = item.optString(key).trim()
                if (value.isNotEmpty()) {
                    name = value
                    break
                }
            }
            var arabic = ""
            for (key in listOf("a", "ar", "arabic", "target")) {
                val value = item.optString(key).trim()
                if (value.isNotEmpty()) {
                    arabic = value
                    break
                }
            }
            if (!TranslateSession.isName(name)) continue
            // The name has to be in the text the model was given, or it invented it.
            if (!source.contains(name)) continue
            if (arabic.length !in 2..32 || arabic.none { it in '\u0600'..'\u06FF' }) continue
            if (name in out) continue
            out[name] = arabic
            if (out.size >= MAX_NAMES) break
        }
        // r86: what the model offered and what survived the filter, so a series that
        // stays empty can be read back instead of guessed at.
        TranslateStore.record("names offered=${array.length()} kept=${out.size}")
        return out
    }
}
