package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One bubble the free engine left doubtful, with the scene around it. */
data class SuspiciousBubble(
    val pageId: Long,
    val source: String,
    val current: String,
    /** Effective badness: the quality score, raised for duplicate/blank answers. */
    val score: Int,
    val protectedArabic: List<String>,
    val previous: String?,
    val neighbours: List<String>,
    /** Kept so a bubble the free engine left blank can be drawn after review. */
    val block: TranslateBlock? = null,
)

/**
 * How doubtful one Arabic answer is. Pure text checks only, no network: this
 * decides what is worth a second look, and whether a second look actually
 * came back better. Weak signals (a lost negation, a lost question mark)
 * never reach the threshold alone, because "not bad" correctly becomes جيد;
 * blank, garbled, untranslated or name-dropping answers always do.
 */
object TranslateQuality {

    // r63: 4 never saw a fluent-but-wrong bubble. A dropped number or a
    // tripled word alone is worth the one capped review; clean bubbles
    // still score 0-2 and cost nothing.
    const val THRESHOLD = 3

    private val LATIN_WORD = Regex("[A-Za-z][A-Za-z']*")
    private val PLACEHOLDER = Regex("""\{\d+\}|\[\d+\]""")
    private val FOREIGN_SCRIPT = Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]")
    private val NUMBER = Regex("""\d{2,}""")
    private val LONE_LETTER = Regex("""(^|\s)[\u0627-\u064A](?=\s|[.،؟!]|$)""")
    private val TOKEN = Regex("[\\p{L}\\p{N}']+")

    /** Acronyms and stats that belong in Latin inside an Arabic bubble. */
    private val KEEP_LATIN = setOf("ok", "hp", "mp", "xp", "lv", "id", "vs", "tv", "pc", "ai", "ex", "ss")

    private val NEGATION_EN = setOf(
        "not", "never", "no", "none", "nothing", "nobody", "nowhere", "cannot",
        "don't", "doesn't", "didn't", "won't", "wouldn't", "can't", "couldn't",
        "isn't", "aren't", "wasn't", "weren't", "haven't", "hasn't", "shouldn't",
    )
    private val NEGATION_AR = listOf(
        "لا ", "لم ", "لن ", "ليس", "ليست", "ما ", "غير", "أبدا", "أبدًا",
        "دون", "مستحيل", "كلا", "ولا", "فلا",
    )
    private val STOPWORDS = setOf(
        "the", "and", "for", "with", "that", "this", "you", "your", "are", "was",
        "were", "have", "has", "had", "will", "would", "can", "could", "but",
        "from", "they", "them", "then", "than", "what", "when", "where", "who",
        "all", "any", "into", "out", "just", "like", "get", "got", "she", "her",
        "his", "him", "its", "our", "their", "there", "here", "been", "being",
    )

    // ---- r64: the errors a joined block used to hide --------------------

    /** Words that carry grammar, not meaning, on the source side. */
    private val EN_FUNCTION = setOf(
        "the", "a", "an", "i", "you", "he", "she", "it", "we", "they", "me", "him",
        "her", "us", "them", "my", "your", "his", "its", "our", "their", "mine",
        "yours", "this", "that", "these", "those", "is", "are", "was", "were", "be",
        "been", "being", "am", "do", "does", "did", "will", "would", "can", "could",
        "shall", "should", "may", "might", "must", "to", "of", "in", "on", "at",
        "for", "with", "from", "by", "and", "or", "but", "if", "so", "as", "than",
        "then", "there", "here", "what", "when", "where", "who", "why", "how",
        "which", "not", "no", "yes", "just", "very", "really", "too", "also", "now",
        "all", "any", "some", "up", "out", "off", "over", "again", "still", "even",
        "don't", "doesn't", "didn't", "won't", "can't", "couldn't", "isn't", "aren't",
        "wasn't", "weren't", "haven't", "hasn't", "i'm", "you're", "he's", "she's",
        "it's", "we're", "they're", "i've", "let's", "have", "has", "had", "get",
        "got", "oh", "ah", "huh", "hey", "well", "please", "one", "away", "back",
    )

    /** The same on the Arabic side, adverbs the engine adds for free included. */
    private val AR_FUNCTION = setOf(
        "هل", "هذا", "هذه", "ذلك", "تلك", "أنت", "أنا", "هو", "هي", "نحن", "هم",
        "أنتم", "ما", "ماذا", "من", "أين", "متى", "كيف", "لماذا", "لا", "لم", "لن",
        "ليس", "ليست", "لست", "في", "على", "إلى", "عن", "مع", "أن", "إن", "أنه",
        "أنها", "أنك", "إنني", "إنه", "إنها", "كان", "كانت", "يكون", "تكون", "قد",
        "لقد", "سوف", "لك", "له", "لها", "لي", "لنا", "لهم", "به", "بها", "بك",
        "بي", "فيه", "فيها", "عليه", "عليها", "عليك", "إليه", "إليها", "إليك",
        "يا", "أيها", "أيتها", "كل", "أي", "هنا", "هناك", "الآن", "جدا", "كثيرا",
        "قليلا", "تماما", "حقا", "فورا", "أيضا", "أبدا", "دائما", "أخيرا", "بالفعل",
        "بشدة", "بقوة", "بسرعة", "ببطء", "جيدا", "حسنا", "نعم", "كلا", "هيا",
        "بنا", "ثم", "أو", "لكن", "بل", "إذا", "لو", "عندما", "بعد", "قبل", "حتى",
        "دون", "غير", "نفس", "ذات", "زال", "يعد", "تعد", "أصبح", "بات", "ظل",
        "و", "ف", "إذن", "لذا", "ربما", "لعل", "بينما", "أما", "كذلك",
    )

    /** Past and participle shapes a suffix cannot see. */
    private val IRREGULAR_VERBS = setOf(
        "gone", "dead", "lost", "broken", "taken", "fallen", "left", "came", "went",
        "saw", "found", "alive", "awake", "asleep", "hurt", "sick", "ready", "done",
        "over", "free", "safe", "trapped", "caught", "born", "beaten", "hidden",
        "forgotten", "chosen", "written", "spoken", "stolen", "frozen", "drunk",
    )
    private val ING_NOUNS = setOf(
        "king", "thing", "ring", "string", "morning", "evening", "nothing",
        "something", "anything", "everything", "ceiling", "feeling", "meeting",
        "wedding", "building", "spring", "during", "young",
    )

    /** Arabic that negates, as whole tokens: لا inside لازم is not a negation. */
    private val AR_NEGATION = setOf(
        "لا", "لم", "لن", "ليس", "ليست", "لست", "لسنا", "غير", "دون", "بلا", "عدم",
        "عديم", "عديمة", "منعدم", "ما", "كلا", "ولا", "فلا", "ألا", "مستحيل",
        "مستحيلة", "أبدا", "خال", "خالية", "فاقد", "فاقدة", "عاجز", "عاجزة",
    )

    /**
     * Negated by their prefix, each with the positive Arabic that already
     * says it. Curated on purpose: a raw in-/un-/dis- rule flags inside,
     * united, universe, discover (اكتشف), independent (مستقل) and
     * inevitable (حتمي), and a list without the Arabic beside it flags
     * immortal -> خالد and unknown -> مجهول, which are simply correct.
     */
    private val PREFIX_NEGATED = mapOf(
        "inhuman" to listOf("وحشي", "همجي", "قاس", "فظيع"),
        "invisible" to listOf("خفي", "مخفي", "مستتر"),
        "impossible" to listOf("محال", "متعذر"),
        "impossibly" to listOf("محال"),
        "immortal" to listOf("خالد", "أبدي", "سرمدي"),
        "invincible" to listOf("منيع", "قاهر", "حصين"),
        "invulnerable" to listOf("منيع", "حصين"),
        "incomplete" to listOf("ناقص"),
        "incorrect" to listOf("خاطئ", "خطأ", "غلط"),
        "incurable" to listOf("عضال", "ميؤوس"),
        "indestructible" to listOf("صلب", "متين"),
        "insensitive" to listOf("بليد", "جلف"),
        "insignificant" to listOf("تافه", "ضئيل", "طفيف"),
        "insincere" to listOf("منافق", "مراء"),
        "intangible" to listOf("معنوي"),
        "intolerable" to listOf("فظيع"),
        "invalid" to listOf("باطل", "لاغ"),
        "incapable" to listOf("عاجز"),
        "incomprehensible" to listOf("غامض", "مبهم"),
        "inconceivable" to listOf("محال"),
        "inconsistent" to listOf("متناقض", "متذبذب"),
        "inadequate" to listOf("ناقص", "قاصر"),
        "inappropriate" to listOf("مخز", "فاضح"),
        "inexplicable" to listOf("غامض"),
        "inaccurate" to listOf("خاطئ"),
        "unable" to listOf("عاجز"),
        "unarmed" to listOf("أعزل", "مجرد"),
        "unbearable" to listOf("فظيع"),
        "unbelievable" to listOf("مذهل", "مدهش", "عجيب"),
        "uncertain" to listOf("متردد", "شاك", "مريب"),
        "uncomfortable" to listOf("متوتر", "منزعج", "محرج"),
        "unconscious" to listOf("مغمي", "فاقد", "غائب"),
        "undefeated" to listOf("منتصر"),
        "unexpected" to listOf("مفاجئ", "مباغت"),
        "unfair" to listOf("ظالم", "جائر", "مجحف"),
        "unfinished" to listOf("ناقص"),
        "unfortunate" to listOf("مؤسف", "تعيس", "منحوس"),
        "unhappy" to listOf("تعيس", "حزين", "بائس"),
        "unharmed" to listOf("سليم", "سالم", "معافى"),
        "unimportant" to listOf("تافه", "طفيف"),
        "unknown" to listOf("مجهول", "مجهولة", "غريب"),
        "unlikely" to listOf("مستبعد", "بعيد"),
        "unlimited" to listOf("مطلق", "لانهائي", "واسع"),
        "unnecessary" to listOf("زائد", "فائض"),
        "unprepared" to listOf("غافل", "مباغت"),
        "unqualified" to listOf("قاصر"),
        "unreal" to listOf("وهمي", "خيالي", "زائف"),
        "unsafe" to listOf("خطر", "خطير"),
        "unseen" to listOf("خفي", "مخفي"),
        "unstable" to listOf("متذبذب", "مضطرب", "متقلب"),
        "unwilling" to listOf("رافض", "ممانع", "كاره"),
        "unworthy" to listOf("حقير", "وضيع"),
        "unwise" to listOf("أحمق", "غبي"),
        "ungrateful" to listOf("جاحد", "ناكر"),
        "unforgivable" to listOf("فظيع", "شنيع"),
        "unforgettable" to listOf("خالد", "راسخ"),
        "unstoppable" to listOf("كاسح", "جارف"),
        "untouchable" to listOf("منيع", "مقدس"),
        "unreachable" to listOf("بعيد", "منيع"),
        "unreasonable" to listOf("مفرط", "مبالغ"),
        "unreliable" to listOf("متذبذب"),
        "unaware" to listOf("غافل", "جاهل"),
        "uneasy" to listOf("قلق", "متوتر", "مضطرب"),
        "unfamiliar" to listOf("غريب", "مجهول"),
        "unhealthy" to listOf("مريض", "سقيم", "ضار"),
        "unlucky" to listOf("منحوس", "تعيس"),
        "unpleasant" to listOf("بغيض", "مقيت", "مزعج"),
        "unpopular" to listOf("مكروه"),
        "unusual" to listOf("غريب", "نادر", "شاذ"),
        "dishonest" to listOf("كاذب", "مخادع", "غشاش"),
        "disloyal" to listOf("خائن", "غادر"),
        "dissatisfied" to listOf("ساخط", "مستاء"),
        "disabled" to listOf("معاق", "عاجز", "معطل"),
        "disrespectful" to listOf("وقح", "فج"),
        "nonhuman" to listOf("وحش", "مخلوق"),
        "nonexistent" to listOf("معدوم", "وهمي"),
        "nonstop" to listOf("متواصل", "مستمر", "دائم"),
        "nonsense" to listOf("هراء", "عبث", "سخافة", "ترهات"),
        "helpless" to listOf("عاجز", "ضعيف"),
        "hopeless" to listOf("يائس", "ميؤوس"),
        "useless" to listOf("عديم", "تافه", "فاشل"),
        "worthless" to listOf("حقير", "تافه", "عديم"),
        "powerless" to listOf("عاجز", "ضعيف"),
        "lifeless" to listOf("ميت", "جامد", "هامد"),
        "soulless" to listOf("جامد", "بارد"),
        "heartless" to listOf("قاس", "بارد", "فظ"),
        "merciless" to listOf("قاس", "وحشي", "فظ"),
        "ruthless" to listOf("قاس", "وحشي", "شرس"),
        "fearless" to listOf("شجاع", "جسور", "باسل"),
        "endless" to listOf("أبدي", "لانهائي", "سرمدي", "دائم"),
        "nameless" to listOf("مجهول"),
        "faceless" to listOf("مجهول"),
        "careless" to listOf("مهمل", "مستهتر"),
        "restless" to listOf("قلق", "مضطرب"),
        "sleepless" to listOf("أرق", "ساهر"),
        "breathless" to listOf("لاهث", "مختنق"),
        "speechless" to listOf("صامت", "مذهول", "أخرس"),
        "meaningless" to listOf("عبث", "فارغ", "تافه"),
        "defenseless" to listOf("أعزل", "ضعيف", "مكشوف"),
    )

    /** Tokens with the vowel marks off, or مُستنزف would read as three words. */
    private fun qualityTokens(text: String): List<String> =
        TOKEN.findAll(text.filter { it !in '\u064B'..'\u0652' && it != '\u0670' })
            .map { it.value }.toList()

    private fun arabicTokens(text: String): List<String> =
        qualityTokens(text).filter { token -> token.any { it in '؀'..'ۿ' } }
            .map { token ->
                // والآن and فلا are a conjunction wearing the word.
                val bare = token.drop(1)
                if (token.length > 2 && (token[0] == 'و' || token[0] == 'ف') &&
                    (bare in AR_FUNCTION || bare in AR_NEGATION)
                ) {
                    bare
                } else {
                    token
                }
            }

    private fun isVerbShaped(word: String): Boolean =
        word in IRREGULAR_VERBS ||
            (word.length >= 5 && word.endsWith("ed")) ||
            (word.length >= 6 && word.endsWith("ing") && word !in ING_NOUNS)

    /**
     * A bubble of one or two content words coming back with meaning it
     * never carried. The old check needed 20+ source chars at 3x, so
     * "DISAPPEARED?" -> "مات اختفى؟" was clean by every rule there was.
     * Counted in content words on both sides, and narrow: one content
     * word returning three, a verb-shaped one returning two indefinite
     * ones (مات اختفى, but not وجبة الإفطار, whose ال gives the compound
     * away, and not انتظر قليلا or هل أنت جاد؟), or two returning four.
     * A sound effect that grows an adjective pays one retry and keeps
     * its text unless the retry is shorter and sane.
     */
    fun hasShortBubbleElongation(source: String, answer: String): Boolean {
        if (answer.none { it in '؀'..'ۿ' }) return false
        val words = qualityTokens(source).map { it.lowercase().trim('\'') }
            .filter { word -> word.any { it.isLetter() } && word !in EN_FUNCTION }
        if (words.size !in 1..2) return false
        val arabic = arabicTokens(answer).filter { it !in AR_FUNCTION }
        return when (words.size) {
            1 -> arabic.size >= 3 ||
                (arabic.size == 2 && isVerbShaped(words[0]) &&
                    arabic.none { it.startsWith("ال") })
            else -> arabic.size >= 4
        }
    }

    /**
     * A listed in-/un-/dis-/non-/-less word whose answer carries neither
     * an Arabic negation nor one of the positive lexemes that already
     * say it: "inhuman" -> "إنسان", "invisible" -> "مرئي". A negation
     * anywhere in the bubble settles it, related or not -- missing one
     * doubtful bubble is cheaper than doubting clean pages.
     */
    fun hasLostPrefixNegation(source: String, answer: String): Boolean {
        if (answer.none { it in '؀'..'ۿ' }) return false
        val words = qualityTokens(source).map { it.lowercase().trim('\'') }
        val listed = words.mapNotNull { word ->
            PREFIX_NEGATED.entries.firstOrNull { (key, _) ->
                word == key || (word.startsWith(key) &&
                    word.removePrefix(key) in listOf("s", "es", "ed", "ing", "ly", "ness", "er", "est"))
            }
        }
        if (listed.isEmpty()) return false
        if (arabicTokens(answer).any { it in AR_NEGATION }) return false
        return listed.any { (_, accepted) -> accepted.none { it in answer } }
    }

    /**
     * The bubble as a second opinion should hear it. Lettering is all
     * caps; the engine was trained on sentences, and a shouted bubble
     * asked again in sentence case is a different question, where the
     * same string again is the same answer. Anything with a lowercase
     * letter, or no case at all (Korean), goes back as it is.
     */
    fun retryVariant(source: String): String {
        val letters = source.filter { it.isLetter() }
        if (letters.length < 3 || letters.any { it.isLowerCase() } ||
            letters.none { it.isUpperCase() }
        ) {
            return source
        }
        val lower = source.lowercase()
        val first = lower.indexOfFirst { it.isLetter() }
        if (first < 0) return source
        return lower.replaceRange(first, first + 1, lower[first].uppercase())
            .replace(" i ", " I ").replace(" i'", " I'")
    }

    fun score(source: String, answer: String, protectedArabic: List<String> = emptyList()): Int {
        val src = source.trim()
        val out = answer.trim()
        if (src.none { it.isLetter() }) return 0
        if (out.isBlank()) return 10
        // A stat line handed back unchanged (HP: 500 / 500) is the translation.
        if (out == src && src.count { it.isLetter() } <= 6) return 0
        // A lone word handed back unchanged is a sound effect, a stat or a
        // name the output guard already knows how to draw, not a failure.
        if (src.split(Regex("\\s+")).size == 1 &&
            out.trim('.', '!', '?', '…') == src.trim('.', '!', '?', '…')
        ) {
            return 0
        }
        var points = 0
        if (PLACEHOLDER.containsMatchIn(out)) points += 6
        if (FOREIGN_SCRIPT.containsMatchIn(out)) points += 5
        if (out.none { it in '؀'..'ۿ' }) points += 6
        if (TranslateTextCleanup.hasGarbledLatin(out)) points += 5
        // Sounded-out common words (وونت/جوينج/بوسيير) and the known
        // inversions, and a clause the answer carries twice.
        if (TranslateTextCleanup.hasSemanticError(src, out)) points += 5
        if (TranslateTextCleanup.hasDuplicateClause(out)) points += 5
        val latin = LATIN_WORD.findAll(out).map { it.value }.filter { token ->
            token.length > 1 && token.lowercase() !in KEEP_LATIN &&
                !(token.length <= 3 && token.all { it.isUpperCase() })
        }.toList()
        points += when {
            latin.size >= 3 -> 5
            latin.size == 2 -> 4
            latin.size == 1 && latin[0].length >= 5 -> 2
            else -> 0
        }
        if (protectedArabic.any { it.isNotBlank() && it !in out }) points += 4
        // Arabic is terser than English, but a long bubble coming back at a
        // third of its length has lost a clause, not found a shorter phrasing.
        if (src.length >= 50 && out.length * 100 < src.length * 30) {
            points += 4
        } else if (src.length >= 40 && out.length * 100 < src.length * 38) {
            points += 2
        }
        // r69: Hangul at 5x only, no short-bubble 6x clause -- a short
        // Korean line correctly becomes a much longer Arabic sentence.
        val hangul = src.any { it in '\uAC00'..'\uD7A3' }
        val overlong = if (hangul) {
            src.length >= 20 && out.length > src.length * 5
        } else {
            (src.length >= 20 && out.length > src.length * 3) ||
                (out.length >= 30 && out.length > src.length * 6)
        }
        if (overlong) points += 4
        val digits = out.map { ch ->
            when (ch) {
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                else -> ch
            }
        }.joinToString("").replace(",", "")
        if (NUMBER.findAll(src.replace(",", "")).any { it.value !in digits }) points += 3
        val words = out.split(Regex("\\s+"))
        if (words.size >= 3 && (2 until words.size).any {
                words[it].length > 1 && words[it] == words[it - 1] && words[it] == words[it - 2]
            }
        ) {
            points += 3
        }
        val sourceWords = TOKEN.findAll(src.lowercase()).map { it.value }.toSet()
        val negated = sourceWords.any { it in NEGATION_EN } ||
            listOf("않", "못하", "없", "안 ").any { it in src }
        if (negated && NEGATION_AR.none { it in out }) points += 2
        // A short bubble that grew a verb, and a prefix negation that
        // came back positive: fluent, wrong, and invisible before r64.
        if (hasShortBubbleElongation(src, out)) points += 3
        if (hasLostPrefixNegation(src, out)) points += 3
        if (LONE_LETTER.containsMatchIn(out)) points += 2
        if (src.endsWith("?") && !out.endsWith("؟") && !out.endsWith("?")) points += 1
        return points
    }

    /** A reviewed answer is taken only when it is plainly better than what it replaces. */
    fun acceptable(
        source: String,
        candidate: String,
        protectedArabic: List<String>,
        effectiveScore: Int,
    ): Boolean {
        val out = candidate.trim()
        if (out.isBlank()) return false
        if (source.count { it.isLetter() } >= 3 && out.none { it in '؀'..'ۿ' }) return false
        // r69: the same Hangul allowance, or a correct Korean review
        // candidate was refused for being the length Arabic needs.
        val limit = if (source.any { it in '\uAC00'..'\uD7A3' }) {
            source.length * 5
        } else {
            source.length * 7 / 2
        }
        if (source.length >= 20 && out.length > limit) return false
        return score(source, out, protectedArabic) < effectiveScore
    }

    /** Share of the source's content words a back-translation still carries. */
    fun overlap(source: String, backTranslation: String): Double {
        fun content(text: String): Set<String> = TOKEN.findAll(text.lowercase())
            .map { it.value.trim('\'') }
            .filter { it.length >= 3 && it !in STOPWORDS }
            .toSet()
        val wanted = content(source)
        if (wanted.isEmpty()) return 0.0
        val carried = content(backTranslation)
        return wanted.count { it in carried }.toDouble() / wanted.size
    }
}

/**
 * One translation run's memory: the title's learned names, the bubbles of
 * the pages read so far (for scene context), and the doubtful bubbles a
 * chapter collects for its single review at the end.
 *
 * The title is the mangaId the caller already had: explicit in a chapter
 * queue, the reader's current title on a reader page. Zero means unknown,
 * and unknown titles learn and reuse nothing, so one series can never
 * poison another. Names live in one small JSON file per title and source
 * language in the app's own folder, never in the folder he picked.
 */
/** One remembered name, for the per-series editor. */
data class RememberedName(val name: String, val arabic: String, val locked: Boolean)

class TranslateSession(
    context: Context,
    private val mangaId: Long,
    private val sourceLanguage: String,
    private val title: String? = null,
    private val chapterId: Long = 0L,
    private val pageOrder: List<Long> = emptyList(),
    private val fixedPrevious: List<String> = emptyList(),
    /** Chapter run: collect doubtful bubbles and review them once at the end. */
    val deferReview: Boolean = false,
    /** The configured AI may do that one chapter review. Never a whole chapter. */
    private val allowAiReview: Boolean = false,
    /** Reader page with no AI page coming: the free check may run in place. */
    val immediateReview: Boolean = false,
) {

    private val appContext = context.applicationContext
    private val pagesRead = ConcurrentHashMap<Long, List<String>>()
    private val collected = ConcurrentHashMap<Long, List<SuspiciousBubble>>()

    private class Entry(
        var arabic: String,
        var seen: Int,
        var updated: Long,
        var lastPage: Long,
        /** Typed in by the user: extraction and learning never change it. */
        var locked: Boolean = false,
    )

    // ---- per-title name memory -------------------------------------------

    // r84: the name memory used to be English-only, which is why a Korean
    // series never had a glossary. One file per series and source language.
    private fun memoryKey(): String? =
        if (mangaId == 0L || sourceLanguage.isBlank()) null else "$mangaId|$sourceLanguage"

    private fun entries(): MutableMap<String, Entry>? {
        val key = memoryKey() ?: return null
        synchronized(MEMORY_LOCK) {
            return MEMORY_CACHE.getOrPut(key) { loadEntries() }
        }
    }

    private fun loadEntries(): MutableMap<String, Entry> = load(appContext, mangaId, sourceLanguage)

    private fun saveEntries(entries: Map<String, Entry>) = save(appContext, mangaId, sourceLanguage, entries)

    /**
     * Names protected on at least two distinct pages of this title. One
     * page is a signal, two are a character; that gap is what keeps a rare
     * ordinary word or an OCR misread from becoming a name for ever.
     */
    fun knownNames(): Map<String, String> {
        val entries = entries() ?: return emptyMap()
        synchronized(MEMORY_LOCK) {
            return entries.filterValues { it.seen >= 2 }.mapValues { it.value.arabic }
        }
    }

    /** The learned names that actually occur in [texts], for the AI prompt. */
    fun glossaryFor(texts: List<String>): Map<String, String> {
        val known = knownNames()
        if (known.isEmpty()) return emptyMap()
        val present = HashSet<String>()
        for (text in texts) {
            Regex("[A-Za-z][A-Za-z']*").findAll(text)
                .forEach { present.add(it.value.lowercase().trim('\'')) }
            // r84: a Hangul name has no case and no word boundary the Latin
            // regex could see, so it is matched as a run of syllables.
            HANGUL_RUN.findAll(text).forEach { present.add(it.value) }
        }
        // A two-syllable name sits inside a longer run ("서지안이"), so a
        // Hangul name also counts when it appears anywhere in the page text.
        val joined = texts.joinToString("\n")
        return known.filterKeys { name ->
            name in present || (HANGUL_NAME.matches(name) && joined.contains(name))
        }
    }

    /**
     * Remembers the names the strong signals protected on one page. The
     * first Arabic spelling wins for ever: consistency is the whole point.
     */
    fun learn(pageId: Long, names: Map<String, String>) {
        if (names.isEmpty()) return
        val entries = entries() ?: return
        synchronized(MEMORY_LOCK) {
            var changed = false
            for ((name, arabic) in names) {
                if (!isName(name) || arabic.length !in 2..32 ||
                    arabic.none { it in '؀'..'ۿ' }
                ) {
                    continue
                }
                if (entries[name]?.locked == true) continue
                val entry = entries[name]
                if (entry == null) {
                    entries[name] = Entry(arabic, 1, System.currentTimeMillis(), pageId)
                    changed = true
                } else if (pageId == 0L || entry.lastPage != pageId) {
                    entry.seen = (entry.seen + 1).coerceAtMost(999)
                    entry.updated = System.currentTimeMillis()
                    entry.lastPage = pageId
                    changed = true
                }
            }
            if (!changed) return
            while (entries.size > MAX_NAMES) {
                val weakest = entries.entries
                    .sortedWith(compareBy({ it.value.seen }, { it.value.updated }))
                    .firstOrNull() ?: break
                entries.remove(weakest.key)
            }
            saveEntries(entries)
        }
    }

    // ---- scene context ----------------------------------------------------

    fun notePage(pageId: Long, texts: List<String>) {
        if (pageId != 0L && texts.isNotEmpty()) pagesRead[pageId] = texts
    }

    /**
     * The last bubbles before this page, source text only. Chapter pages
     * run three at a time, so the page before may not have been read yet;
     * then the one before it speaks, or nobody does. Nothing ever waits.
     */
    fun previousBubbles(pageId: Long): List<String> {
        val index = pageOrder.indexOf(pageId)
        if (index <= 0) return if (index < 0) fixedPrevious else emptyList()
        for (back in 1..2) {
            val earlier = pageOrder.getOrNull(index - back) ?: break
            pagesRead[earlier]?.takeIf { it.isNotEmpty() }?.let { return it.takeLast(4) }
        }
        return emptyList()
    }

    // ---- suspicious-only review ------------------------------------------

    fun collect(items: List<SuspiciousBubble>) {
        // One entry per page: a retried page replaces its own doubts.
        items.groupBy { it.pageId }.forEach { (pageId, pageItems) ->
            collected[pageId] = pageItems
        }
    }

    /**
     * The chapter's one review, after the last page and before packing.
     * Returns pageId -> (doubtful bubble, better Arabic). Every failure path
     * returns less, never throws: the Google chapter is already finished.
     */
    suspend fun reviewCollected(source: String, target: String): Map<Long, List<Pair<SuspiciousBubble, String>>> {
        // r69: blank bubbles first, then worst score, inside the same cap.
        val items = collected.values.flatten()
            .sortedWith(
                compareByDescending<SuspiciousBubble> { it.current.isBlank() }
                    .thenByDescending { it.score },
            )
            .take(MAX_REVIEW_BUBBLES)
        if (items.isEmpty()) return emptyMap()
        val fixes = LinkedHashMap<SuspiciousBubble, String>()
        var aiFixed = 0
        if (allowAiReview) {
            val reviewed = runReview { aiReview(items) }
            fixes.putAll(reviewed)
            aiFixed = reviewed.size
        }
        val left = items.filter { it !in fixes }.take(MAX_GOOGLE_BUBBLES)
        var googleFixed = 0
        if (left.isNotEmpty()) {
            val reviewed = runReview { googleReview(left, source, target) }
            fixes.putAll(reviewed)
            googleFixed = reviewed.size
        }
        TranslateStore.record(
            "r62 review chapter=$chapterId suspicious=${items.size} " +
                "blanks=${items.count { it.current.isBlank() }} " +
                "ai=$aiFixed google=$googleFixed",
        )
        return fixes.entries.groupBy { it.key.pageId }
            .mapValues { (_, pageFixes) -> pageFixes.map { it.key to it.value } }
    }

    /** Reader page, free engine only, small and time-boxed. */
    suspend fun reviewNow(
        items: List<SuspiciousBubble>,
        source: String,
        target: String,
    ): Map<String, String> {
        val reviewed = runReview(IMMEDIATE_TIMEOUT_MS) {
            googleReview(items.take(MAX_IMMEDIATE_BUBBLES), source, target)
        }
        return reviewed.entries.associate { it.key.source to it.value }
    }

    private suspend fun runReview(
        timeoutMs: Long = REVIEW_TIMEOUT_MS,
        block: suspend () -> Map<SuspiciousBubble, String>,
    ): Map<SuspiciousBubble, String> = try {
        withTimeoutOrNull(timeoutMs) { block() } ?: emptyMap()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        TranslateStore.record("r62 review skipped: ${e.message ?: e::class.java.simpleName}")
        emptyMap()
    }

    /**
     * ONE call to the AI the user configured, doubtful bubbles only, each
     * with its neighbours and the title's name glossary. No key, or the
     * engine set to FAST, means no call at all. This is the only AI a
     * chapter ever sees; the chapter itself stays on the free engine.
     */
    private suspend fun aiReview(items: List<SuspiciousBubble>): Map<SuspiciousBubble, String> {
        if (TranslateSettings.engine(appContext) == TranslateEngine.FAST) return emptyMap()
        val key = TranslateSettings.aiKey(appContext)
        if (key.isBlank()) return emptyMap()
        val config = AiConfig(
            provider = TranslateSettings.aiProvider(appContext),
            model = TranslateSettings.aiModel(appContext),
            endpoint = TranslateSettings.aiEndpoint(appContext),
            apiKey = key,
        )
        val answers = AI.translate(
            config,
            items.map { it.source },
            emptyList(),
            title,
            glossary = glossaryFor(items.flatMap { listOf(it.source) + it.neighbours }),
            lineContext = items.map { it.neighbours },
        )
        val out = LinkedHashMap<SuspiciousBubble, String>()
        items.forEachIndexed { index, item ->
            val candidate = answers.getOrNull(index)?.trim().orEmpty()
            if (TranslateQuality.acceptable(item.source, candidate, item.protectedArabic, item.score)) {
                out[item] = candidate
            }
        }
        return out
    }

    /**
     * The free second opinion. Asking the same engine the same question
     * returns its cached answer, so the retry is shaped differently: a
     * multi-sentence bubble sentence by sentence (dropped clauses come
     * back), a single sentence alone and in sentence case -- never behind
     * its previous bubble, which is the leak r64 removed. A retry is
     * kept only when it scores better and its back-translation carries
     * the source's words at least about as well as the answer it replaces.
     */
    private suspend fun googleReview(
        items: List<SuspiciousBubble>,
        source: String,
        target: String,
    ): Map<SuspiciousBubble, String> {
        if (items.isEmpty()) return emptyMap()
        val plans = items.map { item ->
            val sentences = item.source.split(Regex("(?<=[.!?…])\\s+"))
                .map { it.trim() }.filter { it.isNotEmpty() }
            if (sentences.size >= 2) {
                sentences
            } else {
                listOf(TranslateQuality.retryVariant(item.source))
            }
        }
        val wanted = plans.flatten().distinct()
        if (wanted.isEmpty()) return emptyMap()
        // Fresh: these bubbles were already answered once, isolated, so
        // the session cache holds the very Arabic under doubt.
        val answers = GoogleTranslateClient.translateBatch(
            CLIENT, wanted, source, target, fresh = true,
        )
        val candidates = LinkedHashMap<SuspiciousBubble, String>()
        items.forEachIndexed { index, item ->
            val pieces = plans[index].map { answers[it].orEmpty() }
            val candidate = if (pieces.any { it.isBlank() }) "" else pieces.joinToString(" ")
            if (candidate.isNotBlank() && candidate != item.current &&
                TranslateQuality.acceptable(item.source, candidate, item.protectedArabic, item.score)
            ) {
                candidates[item] = candidate
            }
        }
        if (candidates.isEmpty()) return emptyMap()
        // Back-translation check, doubtful bubbles only, one batch.
        val backs = GoogleTranslateClient.translateBatch(
            CLIENT,
            (candidates.keys.map { it.current } + candidates.values)
                .filter { it.isNotBlank() }.distinct(),
            target,
            source,
        )
        return candidates.filter { (item, candidate) ->
            val candidateBack = backs[candidate]
            val currentBack = backs[item.current]
            if (candidateBack == null || currentBack == null || item.current.isBlank()) {
                true
            } else {
                TranslateQuality.overlap(item.source, candidateBack) + 0.15 >=
                    TranslateQuality.overlap(item.source, currentBack)
            }
        }
    }

    // r84: the name dictionary is reachable from the editor screen and from
    // the extractor, so the companion is no longer private.
    companion object {
        const val MAX_NAMES = 300

        /** Doubtful bubbles one chapter may review, worst first. */
        const val MAX_REVIEW_BUBBLES = 40
        const val MAX_GOOGLE_BUBBLES = 24
        const val MAX_IMMEDIATE_BUBBLES = 8
        const val REVIEW_TIMEOUT_MS = 40_000L
        const val IMMEDIATE_TIMEOUT_MS = 15_000L

        fun fileFor(context: Context, mangaId: Long, sourceLanguage: String): File =
            File(File(context.filesDir, "translate_memory"), "${mangaId}_$sourceLanguage.json")

        private fun load(context: Context, mangaId: Long, sourceLanguage: String): MutableMap<String, Entry> {
            val out = LinkedHashMap<String, Entry>()
            val text = runCatching { fileFor(context, mangaId, sourceLanguage).readText() }.getOrNull()
                ?: return out
            val names = runCatching { JSONObject(text).optJSONObject("names") }.getOrNull() ?: return out
            for (name in names.keys()) {
                val item = names.optJSONObject(name) ?: continue
                val arabic = item.optString("ar").trim()
                if (!isName(name) || arabic.length !in 2..32 || arabic.none { it in '؀'..'ۿ' }) continue
                out[name] = Entry(
                    arabic,
                    item.optInt("seen", 1).coerceIn(1, 999),
                    item.optLong("t", 0L),
                    item.optLong("p", 0L),
                    item.optBoolean("locked", false),
                )
                if (out.size >= MAX_NAMES) break
            }
            return out
        }

        private fun save(context: Context, mangaId: Long, sourceLanguage: String, entries: Map<String, Entry>) {
            runCatching {
                val names = JSONObject()
                for ((name, entry) in entries) {
                    names.put(
                        name,
                        JSONObject().put("ar", entry.arabic).put("seen", entry.seen)
                            .put("t", entry.updated).put("p", entry.lastPage)
                            .put("locked", entry.locked),
                    )
                }
                val file = fileFor(context, mangaId, sourceLanguage)
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(JSONObject().put("v", 1).put("names", names).toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }

        private fun entriesFor(context: Context, mangaId: Long, sourceLanguage: String): MutableMap<String, Entry>? {
            if (mangaId == 0L || sourceLanguage.isBlank()) return null
            val key = "$mangaId|$sourceLanguage"
            synchronized(MEMORY_LOCK) {
                return MEMORY_CACHE.getOrPut(key) { load(context, mangaId, sourceLanguage) }
            }
        }

        /** The series dictionary, for the editor screen. */
        fun rememberedNames(context: Context, mangaId: Long, sourceLanguage: String): List<RememberedName> {
            val entries = entriesFor(context, mangaId, sourceLanguage) ?: return emptyList()
            synchronized(MEMORY_LOCK) {
                return entries.map { (name, entry) -> RememberedName(name, entry.arabic, entry.locked) }
                    .sortedBy { it.name }
            }
        }

        /**
         * Stores a name. [locked] marks a name the user typed: nothing else
         * ever changes it. Extraction-confirmed names arrive with seen=2 so
         * the two-page rule still holds and they are used immediately.
         */
        fun rememberName(
            context: Context,
            mangaId: Long,
            sourceLanguage: String,
            name: String,
            arabic: String,
            locked: Boolean,
        ) {
            val clean = name.trim()
            val translation = arabic.trim()
            if (!isName(clean) || translation.length !in 2..32) return
            if (translation.none { it in '؀'..'ۿ' }) return
            val entries = entriesFor(context, mangaId, sourceLanguage) ?: return
            synchronized(MEMORY_LOCK) {
                val existing = entries[clean]
                if (existing != null && existing.locked && !locked) return
                entries[clean] = Entry(
                    translation,
                    existing?.seen?.coerceAtLeast(2) ?: 2,
                    System.currentTimeMillis(),
                    existing?.lastPage ?: 0L,
                    locked || existing?.locked == true,
                )
                save(context, mangaId, sourceLanguage, entries)
            }
        }

        fun forgetName(context: Context, mangaId: Long, sourceLanguage: String, name: String) {
            val entries = entriesFor(context, mangaId, sourceLanguage) ?: return
            synchronized(MEMORY_LOCK) {
                entries.remove(name)
                save(context, mangaId, sourceLanguage, entries)
            }
        }

        /** Drops every name the app learned, keeping the ones the user typed. */
        fun forgetLearned(context: Context, mangaId: Long, sourceLanguage: String) {
            val entries = entriesFor(context, mangaId, sourceLanguage) ?: return
            synchronized(MEMORY_LOCK) {
                entries.entries.removeAll { !it.value.locked }
                save(context, mangaId, sourceLanguage, entries)
            }
        }

        private const val MAX_NAME_ATTEMPTS = 3
        private const val NAME_SAMPLE_LINES = 60

        // r86: a counter, not a flag. The v2 key also leaves the boolean an older build
        // wrote alone, so a series that build locked can be tried again.
        private fun extractKey(mangaId: Long, sourceLanguage: String) =
            "name_extract_v2_${mangaId}_$sourceLanguage"

        private fun legacyExtractKey(mangaId: Long, sourceLanguage: String) =
            "name_extract_${mangaId}_$sourceLanguage"

        /** How many extraction calls this series has spent already. */
        fun extractionAttempts(context: Context, mangaId: Long, sourceLanguage: String): Int =
            TranslateSettings.init(context).getInt(extractKey(mangaId, sourceLanguage), 0)

        fun extractionExhausted(context: Context, mangaId: Long, sourceLanguage: String): Boolean =
            extractionAttempts(context, mangaId, sourceLanguage) >= MAX_NAME_ATTEMPTS

        /**
         * Counted after the call, never before it: a failed or empty answer costs one
         * attempt instead of locking the series for ever.
         */
        fun markExtractionAttempt(context: Context, mangaId: Long, sourceLanguage: String) {
            val next = extractionAttempts(context, mangaId, sourceLanguage) + 1
            TranslateSettings.init(context).edit()
                .putInt(extractKey(mangaId, sourceLanguage), next).apply()
        }

        fun clearExtractionAttempt(context: Context, mangaId: Long, sourceLanguage: String) {
            TranslateSettings.init(context).edit()
                .remove(extractKey(mangaId, sourceLanguage))
                .remove(legacyExtractKey(mangaId, sourceLanguage)).apply()
        }

        /**
         * The last lines this series translated, kept so the name list can be rebuilt
         * without waiting for a new page: the pages he already read are the ones that
         * carry the cast.
         */
        private fun sampleKey(mangaId: Long, sourceLanguage: String) =
            "name_sample_${mangaId}_$sourceLanguage"

        fun rememberNameSample(
            context: Context,
            mangaId: Long,
            sourceLanguage: String,
            texts: List<String>,
        ) {
            val clean = texts.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) return
            val prefs = TranslateSettings.init(context)
            val merged = ArrayList<String>()
            runCatching {
                val old = org.json.JSONArray(prefs.getString(sampleKey(mangaId, sourceLanguage), "[]"))
                for (index in 0 until old.length()) {
                    val line = old.optString(index).trim()
                    if (line.isNotEmpty()) merged.add(line)
                }
            }
            merged.addAll(clean)
            val kept = if (merged.size > NAME_SAMPLE_LINES) {
                merged.subList(merged.size - NAME_SAMPLE_LINES, merged.size)
            } else {
                merged
            }
            prefs.edit()
                .putString(sampleKey(mangaId, sourceLanguage), org.json.JSONArray(kept).toString())
                .apply()
        }

        fun nameSample(context: Context, mangaId: Long, sourceLanguage: String): List<String> =
            runCatching {
                val array = org.json.JSONArray(
                    TranslateSettings.init(context)
                        .getString(sampleKey(mangaId, sourceLanguage), "[]"),
                )
                (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
            }.getOrElse { emptyList() }

        /** The same AI config the runner builds, so a screen can ask the model too. */
        fun aiConfig(context: Context): AiConfig? {
            if (TranslateSettings.engine(context) == TranslateEngine.FAST) return null
            val key = TranslateSettings.aiKey(context)
            if (key.isBlank()) return null
            return AiConfig(
                provider = TranslateSettings.aiProvider(context),
                model = TranslateSettings.aiModel(context),
                endpoint = TranslateSettings.aiEndpoint(context),
                apiKey = key,
            )
        }

        /** The cache tag an AI page is stored under, shared by the runner and the screens. */
        fun aiTag(config: AiConfig): String = "ai8:${config.provider.name.lowercase()}:${config.model}"

        val NAME_SHAPE = Regex("[a-z][a-z'-]{2,23}")
        /** A Korean name: two to four syllables, which is what a name looks like. */
        val HANGUL_NAME = Regex("[가-힣]{2,4}")
        val HANGUL_RUN = Regex("[가-힣]{2,4}")

        fun isName(name: String): Boolean =
            NAME_SHAPE.matches(name) || HANGUL_NAME.matches(name)
        val MEMORY_LOCK = Any()
        private val MEMORY_CACHE = HashMap<String, MutableMap<String, Entry>>()
        val AI = AiTranslator()
        val CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
