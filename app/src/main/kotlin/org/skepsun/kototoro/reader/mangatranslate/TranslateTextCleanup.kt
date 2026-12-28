package org.skepsun.kototoro.reader.mangatranslate

/**
 * Cleans OCR text before translation and guards the translator's output.
 *
 * Stylised display lettering (big white text on dark art) makes ML Kit merge
 * and mangle words: "THE DEMON KING" comes back "THEDEMON KNG", "HUMAN
 * HEARTS" comes back "UIIMAN ... UCDTC". Sent raw to the free translator,
 * those fragments survive untranslated inside the Arabic. So the source is
 * repaired first (merged words split, one-edit slips fixed against a small
 * dictionary, ALL-CAPS display text sentence-cased, scanlator watermarks
 * stripped) and the output is checked afterwards (garbled Latin stripped,
 * known mistranslations corrected, trailing punctuation preserved).
 * Legitimate Latin — names, acronyms like HP/MP — is kept.
 */
internal object TranslateTextCleanup {

    private val DOMAIN = Regex("""(?i)\b[a-z0-9][a-z0-9-]*\.(com|net|org|io|gg|me)\b""")
    private val LATIN_TOKEN = Regex("""[A-Za-z][A-Za-z0-9']*""")
    private val KEEP_LATIN = setOf(
        "hp", "mp", "xp", "ok", "id", "vs", "sfx", "npc", "ui", "ai", "tv", "pc",
    )

    /** Repairs OCR text so the translator sees real words. */
    fun cleanSource(raw: String): String {
        var text = DOMAIN.replace(raw, " ")
        text = text.replace(Regex("""\s+"""), " ").trim()
        if (text.isEmpty()) return text
        // A lone scanlator watermark is not dialogue.
        if (text.split(' ').size <= 2 &&
            Regex("""(?i).*(scans|scanlation|mangadex|webtoon).*""").matches(text)
        ) {
            return ""
        }
        text = text.replace(Regex("""(\w)-\s+(\w)"""), "$1-$2")
        // A bubble on a tile seam can carry its last lines twice in one
        // block ("...the evidence I got from Bonta. I got from Bonta."):
        // the translator must never see the tail twice.
        val repaired = dedupeClauses(
            contextCorrections(text.split(' ').joinToString(" ") { repairToken(it) }),
        )
        // A lone common word ("HERO?") sentence-cased to "Hero?" reads as a
        // name and comes back transliterated; lowercase it so it translates.
        val lone = LATIN_TOKEN.findAll(repaired).map { it.value.lowercase() }.toList()
        if (lone.size == 1 && lone[0] in GLOSSARY) return repaired.lowercase()
        return sentenceCase(repaired)
    }

    /** True when a block is only a watermark/domain and should not be drawn at all. */
    fun isWatermarkOnly(raw: String): Boolean =
        raw.isNotBlank() && cleanSource(raw).isBlank()

    /**
     * How readable an OCR result is, 0..1: dictionary words score full, unknown
     * pronounceable words half, vowelless fragments ("KNG", "UCDTC") nothing.
     * Used to decide whether a tile deserves a second OCR pass and which pass wins.
     */
    fun quality(text: String): Double {
        val tokens = LATIN_TOKEN.findAll(text).map { it.value.lowercase().trim('\'') }
            .filter { it.length >= 2 }.toList()
        if (tokens.isEmpty()) return 1.0
        var score = 0.0
        for (token in tokens) {
            score += when {
                token.any { it.isDigit() } -> 0.0
                isCommonWord(token) -> 1.0
                token.length >= 3 && token.none { it in "aeiouy" } -> 0.0
                consonantRun(token) >= 3 -> 0.0
                token.length >= 6 && splitMerged(token) != null -> 0.3
                else -> 0.25
            }
        }
        return score / tokens.size
    }

    fun qualityOf(blocks: List<TranslateBlock>): Double =
        quality(blocks.joinToString(" ") { it.original })

    /**
     * r69: which OCR read of a tile to keep, without ever losing bubbles.
     * [quality] only sees Latin tokens and returns 1.0 when there are none,
     * so a Korean tile whose one Latin sound effect came back garbled
     * scored near 0, and an inverted read that had lost most of its
     * bubbles but carried no Latin scored a perfect 1.0 and replaced the
     * whole tile. Now a second read wins only on quality as before, for
     * Korean only when it still carries at least 85% of the baseline's
     * Hangul syllables, and even then every baseline bubble it does not
     * cover -- under 30% overlap with any of its blocks, and its centre
     * outside every block grown by 10% -- is kept beside it. An empty
     * baseline accepts a non-empty retry; an empty retry changes nothing.
     */
    fun chooseRetryRead(
        first: List<TranslateBlock>,
        second: List<TranslateBlock>,
        language: String,
        label: String,
    ): List<TranslateBlock> {
        if (second.isEmpty()) return first
        if (first.isEmpty()) {
            TranslateStore.record("r69 ocr $label: empty tile, retry found ${second.size}")
            return second
        }
        if (qualityOf(second) <= qualityOf(first)) return first
        if (language == "ko") {
            val before = first.sumOf { b -> b.original.count { it in '\uAC00'..'\uD7A3' } }
            val after = second.sumOf { b -> b.original.count { it in '\uAC00'..'\uD7A3' } }
            if (before > 0 && after * 100 < before * 85) {
                TranslateStore.record(
                    "r69 ocr $label rejected: hangul $before->$after " +
                        "blocks ${first.size}->${second.size}",
                )
                return first
            }
        }
        val orphans = first.filter { baseline ->
            val maxOverlap = second.maxOfOrNull { overlapShare(baseline, it) } ?: 0f
            val centreX = (baseline.left + baseline.right) / 2f
            val centreY = (baseline.top + baseline.bottom) / 2f
            maxOverlap < 0.30f && second.none { block ->
                val padX = block.width * 0.10f
                val padY = block.height * 0.10f
                centreX in (block.left - padX)..(block.right + padX) &&
                    centreY in (block.top - padY)..(block.bottom + padY)
            }
        }
        TranslateStore.record(
            "r69 ocr $label won: blocks ${first.size}->${second.size} " +
                "orphans kept=${orphans.size}",
        )
        return MangaReadingOrder.order(second + orphans)
    }

    /**
     * Whether an OCR read shows the fingerprints of stylised-lettering garble:
     * a vowelless fragment ("KNG", "UCDTC"), a merged pair of words
     * ("THEDEMON"), or an impossible vowel doubling ("UIIMAN"). Ordinary
     * unknown names do not trip this, so clean tiles never pay for a retry.
     */
    fun needsOcrRetry(blocks: List<TranslateBlock>): Boolean =
        blocks.any { block ->
            LATIN_TOKEN.findAll(block.original).any { match ->
                val token = match.value.lowercase().trim('\'')
                token.length >= 3 && !isCommonWord(token) && token !in SFX && (
                    token.any { it.isDigit() } ||
                        token.none { it in "aeiouy" } ||
                        consonantRun(token) >= 3 ||
                        vowelRatio(token) < 0.34 ||
                        splitMerged(token) != null ||
                        "ii" in token || "uu" in token || "aa" in token
                    )
            }
        }

    private fun consonantRun(token: String): Int {
        var best = 0
        var run = 0
        for (ch in token) {
            if (ch.isLetter() && ch !in "aeiouy") {
                run++
                if (run > best) best = run
            } else {
                run = 0
            }
        }
        return best
    }

    private fun vowelRatio(token: String): Double {
        val letters = token.filter { it.isLetter() }
        if (letters.isEmpty()) return 0.0
        return letters.count { it in "aeiouy" }.toDouble() / letters.length
    }

    /** Garbled Latin still sitting in a translation: the page must not be drawn like that. */
    fun hasGarbledLatin(translated: String): Boolean =
        LATIN_TOKEN.findAll(translated).any { isGarbledLatin(it.value) }

    /** A stored page whose text is garbled is stale: retranslate it instead of hydrating. */
    fun isStale(blocks: List<TranslateBlock>): Boolean = blocks.any { block ->
        hasGarbledLatin(block.translated) ||
            LATIN_TOKEN.findAll(block.translated).any { it.value.lowercase() in SFX } ||
            hasStrayFragments(block.original, block.translated) ||
            hasSemanticError(block.original, block.translated) ||
            leadingNameMismatch(block.original, block.translated) ||
            isTransliteratedCommonWord(block.original, block.translated) ||
            (block.original.count { it.isLetter() } >= 12 && quality(block.original) < 0.35)
    }

    /** Arabic fragments with no source: lone letters, آيس/الجليد without ice. */
    private fun hasStrayFragments(source: String, translated: String): Boolean {
        if (Regex("""(^|\s)[\u0627-\u064A](?=\s|[.،؟!]|$)""").containsMatchIn(translated)) {
            return true
        }
        val words = LATIN_TOKEN.findAll(source).map { it.value.lowercase() }.toSet()
        return "ice" !in words && "snow" !in words &&
            ("آيس" in translated || "الجليد" in translated)
    }

    /** "Zahara. ..." stored opening with a different name (زهراء). */
    private fun leadingNameMismatch(source: String, translated: String): Boolean {
        val name = leadingName(source) ?: return false
        val expected = transliterateName(name)
        if (expected in translated) return false
        return Regex("""^([\u0600-\u06FF]+)[.!…]""").containsMatchIn(translated.trim())
    }

    /**
     * A lone capitalised unknown word opening the block ("Zahara. So that's
     * her real name...") is a name being addressed/introduced, not dialogue.
     */
    private fun leadingName(source: String): String? {
        val match = Regex("""^([A-Z][a-z]{2,})[.!…]\s""").find(source.trim()) ?: return null
        val name = match.groupValues[1]
        val lower = name.lowercase()
        return name.takeIf { !isCommonWord(lower) && lower !in GLOSSARY && lower !in SFX }
    }

    /** Rough English-name transliteration: Zahara -> زاهارا, Naruto -> ناروتو. */
    private fun transliterateName(name: String): String {
        val lower = name.lowercase()
        NAME_TRANSLIT[lower]?.let { return it }
        val out = StringBuilder()
        var i = 0
        while (i < lower.length) {
            val pair = lower.substring(i, minOf(i + 2, lower.length))
            val digraph = when (pair) {
                "sh" -> "ش"; "ch" -> "تش"; "kh" -> "خ"; "th" -> "ث"
                "dh" -> "ذ"; "gh" -> "غ"; "ph" -> "ف"; "ck" -> "ك"
                "oo" -> "و"; "ee" -> "ي"; "ea" -> "ي"; "ou" -> "و"
                else -> null
            }
            if (digraph != null) {
                out.append(digraph)
                i += 2
                continue
            }
            val ch = lower[i]
            // Silent final e ("Luke" -> لوك), doubled consonants collapse.
            if (ch == 'e' && i == lower.length - 1 && i > 0) break
            if (i > 0 && ch == lower[i - 1] && ch !in "aeiou") {
                i++
                continue
            }
            out.append(
                when (ch) {
                    'a' -> if (i == 0) "أ" else "ا"
                    'e' -> if (i == 0) "إ" else "ي"
                    'i' -> if (i == 0) "إ" else "ي"
                    'o', 'u' -> "و"
                    'y' -> "ي"
                    'b' -> "ب"; 'c', 'k', 'q' -> "ك"; 'd' -> "د"; 'f' -> "ف"
                    'g', 'j' -> "ج"; 'h' -> "ه"; 'l' -> "ل"; 'm' -> "م"
                    'n' -> "ن"; 'p' -> "ب"; 'r' -> "ر"; 's' -> "س"
                    't' -> "ت"; 'v' -> "ف"; 'w' -> "و"; 'x' -> "كس"
                    'z' -> "ز"
                    else -> ""
                },
            )
            i++
        }
        return out.toString()
    }

    /** "HERO?" stored as هيرور: a common word that was sounded out, not translated. */
    private fun isTransliteratedCommonWord(source: String, translated: String): Boolean {
        val words = LATIN_TOKEN.findAll(source).map { digitRepair(it.value.lowercase()) }.toList()
        if (words.size != 1 || words[0] !in GLOSSARY) return false
        val arabic = translated.filter { it in '؀'..'ۿ' || it == ' ' }.trim()
        return arabic.isNotEmpty() && GLOSSARY.getValue(words[0]) !in arabic
    }

    /**
     * Confusable OCR reads repaired by context. Each rule needs its
     * neighbours, so a correctly read word is never "fixed" into a wrong
     * one: "mouth shout" can only be shut, "hell protect" only he'll,
     * "thin dogs" in a gang only twin dogs, "in the part" at the end
     * only the past.
     */
    private fun contextCorrections(text: String): String {
        var out = text
        val rules: List<Pair<Regex, String>> = listOf(
            Regex("(?i)\\bmouth\\s+shouts?\\b") to "mouth shut",
            Regex("(?i)\\bmouth\\s+shouting\\b") to "mouth shut",
            Regex("(?i)\\bshout\\s+up\\b") to "shut up",
            Regex("(?i)\\bhell\\s+(protect|be|come|kill|save|help|do|get|make|take|give|find|see|know|die)\\b")
                to "he'll $1",
            Regex("(?i)\\byou\\s+close\\s+the\\b") to "you chose the",
            Regex("(?i)\\bclose\\s+the\\s+(\\w+\\s+)?side\\b") to "chose the $1side",
            Regex("(?i)\\bnot\\s+to\\s+blade\\b") to "not to blame",
            Regex("(?i)\\bto\\s+blade\\s+for\\b") to "to blame for",
            Regex("(?i)\\b(lead|bullet|bullets)\\s+in\\s+your\\s+skill\\b")
                to "$1 in your skull",
            Regex("(?i)\\barmy\\s+folded\\b") to "arms folded",
            Regex("(?i)\\bi\\s+ice\\s+(seen|saw|heard)\\b") to "i've $1",
            Regex("(?i)\\bthink\\s+ice\\b") to "think i've",
            Regex("(?i)\\bthin\\s+(dogs?|gang)\\b") to "twin $1",
            Regex("(?i)\\bin\\s+the\\s+part(?=\\s*[.!?']?\\s*$)") to "in the past",
            Regex("(?i)\\b(fucking|damn|damned)\\s+dead\\b") to "$1 deaf",
            Regex("(?i)\\byou\\s+dead\\s+or\\s+what\\b") to "you deaf or what",
            Regex("(?i)\\bdamnit\\b") to "damn it",
            Regex("(?i)\\bkeep\\s+your\\s+mouth\\s+shut\\b") to "keep your mouth shut",
            Regex("(?i)\\bwont\\b") to "won't",
            Regex("(?i)\\bdont\\b") to "don't",
            Regex("(?i)\\bcant\\b") to "can't",
            Regex("(?i)\\bisnt\\b") to "isn't",
            Regex("(?i)\\barent\\b") to "aren't",
            Regex("(?i)\\bwasnt\\b") to "wasn't",
            Regex("(?i)\\bwerent\\b") to "weren't",
            Regex("(?i)\\bhavent\\b") to "haven't",
            Regex("(?i)\\bhasnt\\b") to "hasn't",
            Regex("(?i)\\bwouldnt\\b") to "wouldn't",
            Regex("(?i)\\bcouldnt\\b") to "couldn't",
            Regex("(?i)\\bshouldnt\\b") to "shouldn't",
            Regex("(?i)\\bdidnt\\b") to "didn't",
            Regex("(?i)\\bdoesnt\\b") to "doesn't",
            // Idioms the free engine sounds out or reads literally
            // (heebie-jeebies -> الهيبي الجيبي): plain English first.
            Regex("(?i)\\bthe\\s+heebie[-\\s]+jeebies\\b") to "a creepy feeling",
            Regex("(?i)\\bheebie[-\\s]+jeebies\\b") to "a creepy feeling",
            Regex("(?i)\\ba\\s+piece\\s+of\\s+cake\\b") to "very easy",
            Regex("(?i)\\bbreak\\s+a\\s+leg\\b") to "good luck",
            Regex("(?i)\\bunder\\s+the\\s+weather\\b") to "feeling sick",
            Regex("(?i)\\bspilled\\s+the\\s+beans\\b") to "revealed the secret",
            Regex("(?i)\\bspill(s)?\\s+the\\s+beans\\b") to "reveal$1 the secret",
            Regex("(?i)\\bonce\\s+in\\s+a\\s+blue\\s+moon\\b") to "very rarely",
            Regex("(?i)\\brain(ing)?\\s+cats\\s+and\\s+dogs\\b") to "rain$1 heavily",
            Regex("(?i)\\bcost(s)?\\s+an\\s+arm\\s+and\\s+a\\s+leg\\b") to "cost$1 a fortune",
            Regex("(?i)\\bgot\\s+cold\\s+feet\\b") to "lost courage",
            Regex("(?i)\\bget(s)?\\s+cold\\s+feet\\b") to "lose$1 courage",
            Regex("(?i)\\bon\\s+cloud\\s+nine\\b") to "extremely happy",
            Regex("(?i)\\bmain\\s+duck\\b") to "main deck",
            Regex("(?i)\\bduck\\s+(level|was|had|is)\\b") to "deck $1",
        )
        for ((pattern, replacement) in rules) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    /**
     * Names are placeholder-protected through translation so Franken is
     * not translated as صريح and Immorte is not dropped. But r51 protected
     * every unknown word and ordinary dialogue got sounded out instead of
     * translated (guarantee -> جوارانتي, evacuation -> إفاكواتيون,
     * won't -> وونت). So a word is protected only when it is not common
     * English (a ~10,000-word list, stems included), not morphologically
     * English (-ing/-ed/-ly/-tion/-ness...), and carries a strong name
     * signal: a known name, quoted, vocative ("Franken, ..."), capitalised
     * mid-sentence, a sentence-initial subject, a leading lone name, after
     * a preposition, or repeated across the page.
     * Returns the protected text and (placeholder, transliteration) pairs.
     */
    fun protectNames(
        text: String,
        repeated: Set<String> = emptySet(),
        known: Map<String, String> = emptyMap(),
    ): Pair<String, List<Pair<String, String>>> {
        val detailed = protectNamesDetailed(text, repeated, known)
        return detailed.first to detailed.second
    }

    /**
     * [protectNames], plus the (source name -> Arabic) pairs it protected,
     * which is what per-title memory learns from. [known] is that memory:
     * a name this title already established keeps its first spelling and
     * needs no fresh capital or vocative, but it must still be name-shaped
     * and not ordinary English, so a poisoned entry protects nothing.
     */
    fun protectNamesDetailed(
        text: String,
        repeated: Set<String> = emptySet(),
        known: Map<String, String> = emptyMap(),
    ): Triple<String, List<Pair<String, String>>, Map<String, String>> {
        val tokens = LATIN_TOKEN.findAll(text).toList()
        val lowers = tokens.map { it.value.lowercase().trim('\'') }
        val names = LinkedHashMap<String, String>()
        var index = -1
        val protectedText = LATIN_TOKEN.replace(text) { match ->
            index++
            val token = match.value
            val lower = lowers[index]
            if (!hasNameSignal(text, match, token, lower, lowers, index, repeated, known)) {
                token
            } else {
                val placeholder = names.entries.firstOrNull { it.value == lower }?.key
                    ?: "{${names.size + 1}}".also { names[it] = lower }
                placeholder
            }
        }
        val arabicByName = names.values.distinct().associateWith { name ->
            known[name]?.takeIf { it.isNotBlank() } ?: transliterateName(name)
        }
        return Triple(
            protectedText,
            names.map { (placeholder, name) -> placeholder to arabicByName.getValue(name) },
            arabicByName,
        )
    }

    /**
     * Unknown name-shaped words used in more than one bubble on the page.
     * Bubbles, not occurrences: "busier and busier" in one bubble is a
     * comparative said twice, and counting occurrences made it a
     * "repeated name" that came back بوسيير.
     */
    fun repeatedNameCandidates(texts: List<String>): Set<String> {
        val counts = HashMap<String, Int>()
        for (text in texts) {
            val seen = LATIN_TOKEN.findAll(text)
                .map { it.value.lowercase().trim('\'') }.toSet()
            for (lower in seen) {
                if (isNameCandidate(lower)) {
                    counts[lower] = (counts[lower] ?: 0) + 1
                }
            }
        }
        return counts.filterValues { it >= 2 }.keys
    }

    private fun hasNameSignal(
        text: String,
        match: MatchResult,
        token: String,
        lower: String,
        lowers: List<String>,
        index: Int,
        repeated: Set<String>,
        known: Map<String, String> = emptyMap(),
    ): Boolean {
        if (lower in NAME_TRANSLIT) return true
        if (!isNameCandidate(lower)) return false
        // Established in this title on earlier pages: that is the signal.
        if (lower in known) return true
        val before = text.substring(0, match.range.first).trimEnd()
        val after = text.substring(match.range.last + 1)
        val previous = lowers.getOrNull(index - 1)
        val next = lowers.getOrNull(index + 1)
        val sentenceStart = before.isEmpty() || before.last() in ".!?…"
        val quoted = (before.endsWith("'") || before.endsWith("‘") ||
            before.endsWith("\"") || before.endsWith("«")) &&
            after.take(3).any { it == '\'' || it == '’' || it == '"' || it == '»' }
        val vocative = (sentenceStart && after.startsWith(",")) ||
            (previous ?: "") in setOf("hey", "oh", "oi", "listen", "wait", "hello") ||
            (after.startsWith(",") && (previous ?: "") in setOf("sorry", "thanks", "please")) ||
            (previous == "sorry" && (after.startsWith(".") || after.startsWith("!")))
        val capitalisedMid = !sentenceStart && token.firstOrNull()?.isUpperCase() == true &&
            token.drop(1).all { it.isLowerCase() }
        val subject = sentenceStart && (next ?: "") in setOf(
            "is", "was", "has", "had", "will", "would", "can", "could",
            "should", "did", "does", "seems", "looks", "stands", "comes",
            "goes", "said", "says",
        )
        val leadingLone = sentenceStart &&
            (after.startsWith(".") || after.startsWith("!") || after.startsWith("…"))
        val afterPreposition = (previous ?: "") in setOf(
            "with", "to", "from", "for", "beside", "behind", "about",
        ) && (next == null || (next ?: "") in setOf(
            "and", "is", "was", "has", "will", "would", "here", "there",
        ) || after.startsWith(".") || after.startsWith(",") || after.startsWith("!"))
        return quoted || vocative || capitalisedMid || subject ||
            leadingLone || afterPreposition || lower in repeated
    }

    /**
     * Name-shaped and not ordinary English: not in the common-word list
     * (stems included), not morphologically English, pronounceable.
     */
    private fun isNameCandidate(lower: String): Boolean =
        lower.length >= 3 &&
            !isCommonWord(lower) &&
            lower !in GLOSSARY && lower !in SFX && lower !in KEEP_LATIN &&
            lower.none { it.isDigit() } &&
            !hasEnglishMorphology(lower) &&
            consonantRun(lower) < 3 &&
            vowelRatio(lower) >= 0.25 &&
            splitMerged(lower) == null

    /** fleeing/cleared/quickly/evacuation are English, never names. */
    private fun hasEnglishMorphology(lower: String): Boolean =
        listOf(
            "ing", "ed", "ly", "tion", "sion", "ness", "ment", "ments",
            "able", "ible", "ful", "less", "ous", "ity", "ities", "ies",
            "est", "ist", "ism", "ized", "izing", "ised", "ising",
        ).any { suffix -> lower.length > suffix.length + 2 && lower.endsWith(suffix) }

    /**
     * Ordinary English, from the embedded frequent-word list or a stem of
     * one: guarantee, evacuation, fleeing, cleared, won't, yourselves.
     * Such words are translated, never protected or sounded out.
     */
    private fun isCommonWord(lower: String, allowPrefix: Boolean = true): Boolean {
        if (lower in COMMON_WORDS || lower in WORDS || lower in GLOSSARY ||
            lower in SFX || lower in KEEP_LATIN
        ) {
            return true
        }
        val base = lower.removeSuffix("'s")
        if (base != lower && (base in COMMON_WORDS || base in WORDS)) return true
        // Every stem English morphology can hide a frequent word under,
        // checked against the list rather than banned by suffix: a blanket
        // -er/-ier ban would lose Xavier and Vander, while busier (busi,
        // never busy) was name-protected and sounded out بوسيير because
        // y -> i was only restored for -ies.
        val stems = LinkedHashSet<String>()
        fun addStem(stem: String) {
            if (stem.length < 2) return
            stems.add(stem)
            // nicer/gentler/closing: the silent e the suffix ate.
            stems.add(stem + "e")
            // bigger/hotter/running/stopped: doubled final consonant.
            if (stem.length >= 3 && stem.last() == stem[stem.length - 2] &&
                stem.last() !in "aeiou"
            ) {
                stems.add(stem.dropLast(1))
            }
            // A y that turned i in front of the suffix.
            if (stem.endsWith("i")) stems.add(stem.dropLast(1) + "y")
        }
        // busier/busiest/happily/happiness/studied/tries: y -> i first.
        for (suffix in listOf("iest", "ier", "ily", "iness", "ied", "ies")) {
            if (lower.endsWith(suffix) && lower.length > suffix.length + 1) {
                stems.add(lower.dropLast(suffix.length) + "y")
            }
        }
        for (suffix in listOf(
            "ing", "ed", "est", "er", "ly", "ness", "ment", "ments", "es", "s",
        )) {
            if (lower.endsWith(suffix) && lower.length > suffix.length + 2) {
                addStem(lower.dropLast(suffix.length))
            }
        }
        // lying/dying hide lie/die.
        if (lower.endsWith("ying") && lower.length > 5) {
            stems.add(lower.dropLast(4) + "ie")
        }
        // The glossary too: goblins/guilds/dungeons were unknown words
        // sitting next to a known singular, because stems were only ever
        // checked against the two frequency lists.
        if (stems.any { it in COMMON_WORDS || it in WORDS || it in GLOSSARY }) {
            return true
        }
        // A prefix on a known word is ordinary English, however rare the
        // whole is: unbound, distrust, misfortune, irregular, unholy,
        // prehistoric. Unknown and pronounceable, they were name
        // candidates, and one capital got them sounded out instead of
        // translated -- the r51 failure in a new shape. Six letters and a
        // listed remainder of three or more, and never a second prefix:
        // Reinhard is not re+in+hard, Immorte is not im+morte. Ingrid
        // (in+grid) does stop being a name candidate; unprotected, the
        // engine still renders a real name as a name, while a protected
        // ordinary word is guaranteed wrong.
        if (!allowPrefix || lower.length < 6) return false
        return WORD_PREFIXES.any { prefix ->
            lower.startsWith(prefix) && lower.length - prefix.length >= 3 &&
                isCommonWord(lower.substring(prefix.length), allowPrefix = false)
        }
    }

    /** Puts protected names back, as their transliteration, after translation. */
    fun restoreNames(text: String, names: List<Pair<String, String>>): String {
        if (names.isEmpty()) return text
        var out = text.map { ch ->
            when (ch) {
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                else -> ch
            }
        }.joinToString("")
        for ((placeholder, arabic) in names) {
            val number = placeholder.trim('{', '}')
            out = Regex("""\{\s*$number\s*\}""").replace(out, arabic)
        }
        return out
    }

    /**
     * Reversed or nonsense answers the review pass must retry: a mouth
     * that shouts, ice that saw you, a deaf man rendered dead, a name
     * rendered as an adjective.
     */
    fun hasSemanticError(source: String, answer: String): Boolean {
        val lower = source.lowercase()
        return ("mouth shut" in lower && "يصرخ" in answer) ||
            ("shut up" in lower && ("الصراخ" in answer || "اصرخ" in answer)) ||
            ("deaf" in lower && "ميت" in answer) ||
            ("i've seen" in lower && "الجليد" in answer) ||
            ("franken" in lower && "صريح" in answer) ||
            ("twin" in lower && "رقيقة" in answer) ||
            ("in the past" in lower && "الجزء" in answer) ||
            ("stop this now" in lower && "أوقف" !in answer) ||
            ("he'll" in lower && "الجحيم" in answer) ||
            ("chose" in lower && "تغلق" in answer) ||
            ("blame" in lower && "شفرة" in answer) ||
            ("skull" in lower && "مهارتك" in answer) ||
            hasTransliteratedCommonWord(lower, answer) ||
            hasSoundedOutCommonWord(lower, answer)
    }

    /**
     * Idiom and phrase corrections, source-aware: the free engine is
     * literal where manhwa dialogue is idiomatic, and a confusable read
     * that slipped through is repaired here from the Arabic side.
     */
    private fun phraseCorrections(source: String, words: List<String>, translated: String): String {
        var out = translated
        if ("هيبي" in out && "جيبي" in out) {
            out = out.replace(Regex("الهيبي\\s+الجيبي|هيبي\\s+جيبي|الهيبي|الجيبي"), "شعور مزعج")
        }
        if ("stop this now" in source && "أوقف" !in out) {
            return "أوقف هذا الآن" + trailingPunctuation(source)
        }
        if ("shut up" in source) {
            out = out.replace("الصراخ", "اصمت").replace("اصرخ", "اصمت")
                .replace("صراخ", "اصمت")
        }
        if ("mouth shut" in source) {
            out = out.replace("فمك يصرخ", "فمك مغلقًا")
                .replace("فمك صارخًا", "فمك مغلقًا")
                .replace("فمك صارخا", "فمك مغلقًا")
        }
        if ("damn it" in source || "damnit" in source) {
            out = out.replace("يا اللعنة", "اللعنة")
        }
        if ("greyhound" in words) {
            out = out.replace("أيها السلوقي", "أيها الكلب السلوقي")
        }
        if (source.trim().lowercase().startsWith("sigh")) {
            out = out.replace(Regex("^تنهد\\."), "آه.")
        }
        if ("sentenced" in words) {
            out = out.replace("تحكمون على أنفسكم بالموت", "حكمتم على أنفسكم بالهلاك")
                .replace("تحكمون", "حكمتم")
        }
        if ("blame" in words) {
            out = out.replace("لا شفرة لهذا", "لست الملام على هذا")
                .replace("شفرة", "ملام")
        }
        if ("chose" in words && "side" in words) {
            out = out.replace("تغلق الجانب", "اخترت الجانب")
                .replace("أغلق الجانب", "اخترت الجانب")
        }
        if ("louise" in words) {
            out = out.replace("لوين", "لويز")
        }
        if ("arms" in words && "folded" in words) {
            out = out.replace(
                Regex("لقد قمت دائمًا بطي جيشك اللعين"),
                "ذراعاك اللعينتان مطويتان دائمًا",
            ).replace("بطي جيشك", "بذراعيك مطويتين")
                .replace("جيشك", "ذراعيك")
        }
        if ("skull" in words) {
            out = out.replace("مهارتك", "جمجمتك")
                .replace("بعض الرصاص في جمجمتك", "رصاصة في جمجمتك")
        }
        if ("yeah" in words) {
            out = out.replace("سنة؟", "حقًا؟")
        }
        if ("support" in words && "stupid" in words) {
            out = out.replace("دعم غبي", "أيها الدعم الغبي")
        }
        if ("oil" in words && "rig" in words) {
            out = out.replace("التي نتعرض لها", "التي نهاجمها")
        }
        if ("took over" in source) {
            out = out.replace("للاعتقاد بأنهم انتهوا أيضًا", "أن يستولوا عليها")
                .replace("بأنهم انتهوا", "بأنهم استولوا عليها")
        }
        if ("undetected" in words) {
            out = out.replace("اكتشافه لأسابيع", "اكتشاف ذلك لأسابيع")
                .replace("اكتشافها من قبل", "اكتشافها")
        }
        // A stray الله the engine inserted with no god in the source.
        if ("god" !in words && "allah" !in words) {
            out = out.replace(" من قبل الله", "").replace(" الله ", " ")
        }
        if ("he'll" in source && "hell" !in words) {
            out = out.replace("الجحيم يحمي", "سيحمي")
                .replace("الجحيم ", "سوف ")
        }
        if ("franken" in words) {
            out = out.replace("صريحًا", "فرانكن").replace("صريحا", "فرانكن")
                .replace("صريح", "فرانكن")
                .replace(Regex("فرانكن(\\.\\.\\.!|…!)\\s*فرانكن"), "فرانكن$1")
        }
        if ("twin" in words && "dogs" in words) {
            out = out.replace("للعصابة الرقيقة", "لعصابة الكلاب التوأم")
                .replace("العصابة الرقيقة", "عصابة الكلاب التوأم")
                .replace("رقيقة", "التوأم")
            if ("كلاب" !in out && "العصابة السابقة" in out) {
                out = out.replace("العصابة السابقة", "عصابة «الكلاب التوأم» السابقة")
            }
        }
        if ("mere" in words && "dog" in words) {
            out = out.replace("من خلال المزيد من العمل", "على يد مجرد كلب")
                .replace("المزيد من العمل", "مجرد كلب")
        }
        if ("in the past" in source && "part" !in words) {
            out = out.replace("في الجزء", "في الماضي")
        }
        if ("deaf" in words && "dead" !in words) {
            out = out.replace("أنت ميت", "أنت أصم")
        }
        if ("i've seen" in source) {
            out = out.replace("أن الجليد قد رآك", "أنني رأيتك")
                .replace("الجليد قد رآك", "رأيتك")
        }
        if ("trigger" in words) {
            out = out.replace("حتى لا أميل إلى الضغط", "حتى لا أُغرى بالضغط")
        }
        // Sounded-out common words (r51 over-protection) become real Arabic
        // even when the retry could not fix the bubble.
        if ("won't" in words || "wont" in words) {
            out = out.replace("وونت", "لن")
        }
        if ("going" in words) {
            out = out.replace("كيف الحال جوينج هناك", "كيف تسير الأمور هناك")
                .replace("جوينج", "يذهب").replace("غوينغ", "يذهب")
        }
        if ("yourselves" in words) {
            out = out.replace("يورسيلفيس", "أنفسكم").replace("يورسيلفز", "أنفسكم")
            if ("demise" in words) out = out.replace("بزوالكم", "بالهلاك")
        }
        if ("excellent" in words) {
            out = out.replace("إكسكيلنت", "ممتاز").replace("إكسلنت", "ممتاز")
        }
        if ("evacuation" in words) {
            out = out.replace("فريق إفاكواتيون", "فريق الإخلاء")
                .replace("إفاكواتيون", "إخلاء").replace("إيفاكويشن", "إخلاء")
        }
        if ("fleeing" in words) {
            out = out.replace("أن يكونوا موجودين في فليينج", "أنهم يفرّون")
                .replace("في فليينج", "يفرّون")
                .replace("فليينج", "الفرار").replace("فلينج", "الفرار")
        }
        if ("pirate" in words && "scum" in words) {
            out = out.replace("بيرات سكوم", "حثالة القراصنة")
        }
        if ("pirate" in words) out = out.replace("بيرات", "قرصان")
        if ("scum" in words) out = out.replace("سكوم", "حثالة")
        if ("hundred" in words || "hundreds" in words) {
            out = out.replace("هانديد", "مئة").replace("هاندرد", "مئة")
        }
        if ("taking" in words) {
            out = out.replace("تم توفير تاكينج", "كانوا يأخذون")
                .replace("تاكينج", "يأخذون").replace("تيكينج", "يأخذون")
        }
        if ("cleared" in words) {
            out = out.replace("نجحنا في كليريد", "نجحنا في تطهير")
                .replace("كليريد", "تطهير").replace("كليرت", "تطهير")
        }
        if ("amount" in words) {
            out = out.replace("أمونت", "مقدار").replace("أماونت", "مقدار")
        }
        if ("aboard" in words) {
            out = out.replace("على بوارد", "على متنها")
                .replace("بوارد", "على متنها").replace("أبورد", "على متنها")
        }
        if ("guarantee" in words) {
            out = out.replace("جوارانتي", "ضمان").replace("غارانتي", "ضمان")
        }
        if ("safety" in words) {
            val whose = when {
                "her" in words -> "سلامتها"
                "their" in words || "them" in words -> "سلامتهم"
                "his" in words -> "سلامته"
                "your" in words -> "سلامتك"
                else -> "السلامة"
            }
            out = out.replace("سافتيي", whose).replace("سافتي", whose)
                .replace("سيفتي", whose)
        }
        if ("yukiko" in words) {
            out = out.replace("يوكيكو سيكون", "يوكيكو ستكون")
                .replace("يوكيكو سوف يكون", "يوكيكو ستكون")
        }
        if ("louise" in words) {
            out = out.replace("لويس", "لويز")
        }
        if ("deck" in words) {
            out = out.replace("البطة الرئيسية", "السطح الرئيسي")
                .replace("البطة", "السطح")
        }
        if ("footmen" in words || "footman" in words) {
            out = out.replace("رجل القدم", "المشاة").replace("رجال القدم", "المشاة")
        }
        if ("signal" in words) {
            out = out.replace("سيجنال", "إشارة").replace("سيغنال", "إشارة")
        }
        if ("center" in words || "centre" in words) {
            out = out.replace("المركز سنتر", "المركز").replace("سنتر", "مركز")
        }
        if ("sorry" in words) out = out.replace("سوري", "آسف")
        if ("team" in words) out = out.replace("تيم", "فريق")
        if ("support" in words) out = out.replace("سبورت", "دعم")
        if ("stupid" in words) out = out.replace("ستوبيد", "غبي")
        if ("brother" in words) out = out.replace("براذر", "أخ")
        if ("protect" in words) out = out.replace("بروتيكت", "يحمي")
        if ("chance" in words) out = out.replace("تشانس", "فرصة")
        if ("details" in words) out = out.replace("ديتيلز", "تفاصيل")
        if ("current" in words) out = out.replace("كارنت", "الحالي")
        if ("status" in words) out = out.replace("ستاتوس", "وضع")
        if ("supplies" in words) {
            out = out.replace("سبلايز", "إمدادات").replace("سوبلايز", "إمدادات")
        }
        return out
    }

    /**
     * Repairs a translation: a lone common word is answered from the glossary
     * (HERO? -> بطل؟, never a transliteration), known mistranslations are
     * corrected from the source, leftover/garbled Latin is replaced from the
     * glossary where it fuzzy-matches common vocabulary (r00t -> root ->
     * جذوراً) and stripped otherwise (any case, digit tokens included), the
     * duplicated prepositions stripping can leave behind are cleaned, and the
     * source's trailing punctuation is kept (a sentence continuing next page
     * ends with a comma, not a full stop). Legitimate names and acronyms stay.
     */
    fun guardOutput(source: String, translated: String): String {
        var out = translated.trim()
        // A bubble that is only a sound is answered here, whatever the
        // engine made of it: HM- came back جلالة, an abbreviation read
        // as His Majesty. Local and authoritative, blank answer included.
        localInterjection(source)?.let { return it }
        if (out.isEmpty()) return out
        val sourceWords = LATIN_TOKEN.findAll(source)
            .map { digitRepair(it.value.lowercase().trim('\'')) }.toList()
        // Lone common word or known phrase: glossary answer, punctuation kept.
        val loneArabic = when {
            sourceWords.size == 1 -> GLOSSARY[sourceWords[0]]
            sourceWords == listOf("demon", "king") -> "ملك الشياطين"
            else -> null
        }
        if (loneArabic != null) return loneArabic + trailingPunctuation(source)
        val lowerSource = source.lowercase()
        out = phraseCorrections(lowerSource, sourceWords, out)
        // A leading lone name keeps its own transliteration: the free
        // translator must not substitute a different Arabic name for it.
        leadingName(source)?.let { name ->
            val expected = transliterateName(name)
            if (expected !in out) {
                out = Regex("""^([\u0600-\u06FF]+)([.!…])""")
                    .replace(out) { m -> expected + m.groupValues[2] }
            }
        }
        if ("real name" in lowerSource || "true name" in lowerSource) {
            out = out.replace("اسمها المقروء", "اسمها الحقيقي")
                .replace("اسمه المقروء", "اسمه الحقيقي")
                .replace("الاسم المقروء", "الاسم الحقيقي")
                .replace("اسمها المقروءة", "اسمها الحقيقي")
        }
        if ("consistent" in lowerSource) {
            out = out.replace("واحدة متسقة", "واحدة ثابتة")
                .replace("شخص متسق", "شخص ثابت")
        }
        if ("submitted" in lowerSource) {
            out = out.replace("قدمته لك", "خضعت لك")
                .replace("قدمت نفسها لك", "خضعت لك")
                .replace("قدم نفسه لك", "خضع لك")
        }
        if ("marvel" in lowerSource) {
            out = out.replace("أتعجب من الوجه الذي", "يعجبني أنها")
                .replace("أتعجب من الوجه", "يعجبني")
                .replace("أتعجب من حقيقة أن", "يعجبني أن")
                .replace("أتعجب من الجزء الذي", "يعجبني أنها")
            // Garble-remnant duplicate of the marvel clause.
            out = out.replace(Regex("""هذا تعجب من الجزء الذي [^.]*\."""), "")
        }
        if ("feast" in lowerSource) {
            out = out.replace("عيد", "وليمة").replace("مأدبة", "وليمة")
        }
        if ("demon king" in lowerSource) {
            out = Regex("""(?i)\b(the\s*)?demon\s*king\b""").replace(out, "ملك الشياطين")
            out = Regex("""(?i)\bthe\s*demon\b""").replace(out, "الشيطان")
        }
        // Arabic-shaped OCR garble of a word already translated correctly.
        if ("hearts" in sourceWords && "قلوب" in out) {
            out = out.replace("آينكس", "").replace("أينكس", "")
        }
        // Transliterations of common words become the real translation.
        for ((translit, pair) in TRANSLITERATIONS) {
            if (pair.first in sourceWords) out = out.replace(translit, pair.second)
        }
        val hasArabic = out.any { it in '؀'..'ۿ' }
        if (hasArabic) {
            out = LATIN_TOKEN.replace(out) { match ->
                val token = match.value
                val lower = digitRepair(token.lowercase().trim('\''))
                when {
                    lower in KEEP_LATIN -> token
                    lower in SFX -> SFX.getValue(lower)
                    lower in GLOSSARY -> GLOSSARY.getValue(lower)
                    fuzzyGlossary(lower) != null -> fuzzyGlossary(lower)!!
                    // r92/r94: a rank or tier designation the source itself carries
                    // (S, SS, SSS, A, B, C, D, F, or a short code like A1) is the author's
                    // lettering, not a garble the model invented. The rule used to keep ANY
                    // Latin token found in the source, which let OCR garbage through
                    // ("JKANK. kiont ne kballt"); only designations survive now.
                    lower in sourceWords && isRankDesignation(token) -> token
                    isGarbledLatin(token) -> ""
                    else -> token
                }
            }
        }
        if ("madness" in sourceWords && "root" in sourceWords) {
            out = out.replace("يأخذ جذوراً", "يتجذر").replace("يأخذ جذور", "يتجذر")
                .replace("يأخذ جذراً", "يتجذر")
        }
        // Stray fragments with no source: آيس/الجليد without ice, lone
        // letters, and clauses duplicated by garble stripping.
        if ("ice" !in sourceWords && "snow" !in sourceWords) {
            out = out.replace(Regex("""\s*سمعت الجليد\.?"""), "")
                .replace("آيس ", "").replace(" آيس", "")
                .replace("الجليد ", "").replace(" الجليد", "")
        }
        out = out.replace(Regex("""(^|\s)[\u0627-\u064A](?=\s|[.،؟!])"""), "$1")
        out = dedupeClauses(out)
        out = out.replace(Regex("""\s+"""), " ")
            .replace(Regex("""(^|\s)(في|من|إلى|على|عن)\s+\2(?=\s|$)"""), "$1$2")
            .replace(Regex("""\s+([،؟.!…])"""), "$1")
            .trim()
        // Fusha everywhere (Ahmed): dialect leftovers the free engine or an
        // older cached answer produced are normalised to MSA equivalents.
        out = normaliseMsa(out)
        val tail = source.trim().lastOrNull()
        out = when (tail) {
            ',' -> out.trimEnd('.', '۔', '،') + "،"
            '?' -> if (out.endsWith('؟') || out.endsWith('?')) out else out.trimEnd('.') + "؟"
            '!' -> if (out.endsWith('!')) out else out.trimEnd('.') + "!"
            '.' -> if (out.endsWith('.')) out else out + "."
            else -> out
        }
        return out.trim()
    }

    /**
     * r94: a designation worth keeping in Latin: a tier letter (S, SS, SSS, A, B, C, D, F) or a
     * short alphanumeric code, never a word. Everything longer than four characters, or made of
     * letters alone that are not a tier, is OCR garble and is dropped as before.
     */
    private val RANK_TIERS = setOf("s", "ss", "sss", "a", "b", "c", "d", "f")

    private fun isRankDesignation(token: String): Boolean {
        val t = token.trim().trim('\'', '"', '.', ',', '!', '?', ':', ';', '(', ')', '\u2019')
        if (t.isEmpty() || t.length > 4) return false
        val lower = t.lowercase()
        if (lower in RANK_TIERS) return true
        if (t.any { it.isDigit() } && t.all { it.isLetterOrDigit() || it == '-' }) return true
        return false
    }

    /** Egyptian colloquial -> MSA, whole words only, grammar-safe pairs. */
    private fun normaliseMsa(text: String): String {
        var out = text
        for ((dialect, msa) in DIALECT_TO_MSA) {
            out = Regex("(?<![\\u0627-\\u064A])" + Regex.escape(dialect) + "(?![\\u0627-\\u064A])")
                .replace(out, msa)
        }
        return out
    }

    private val DIALECT_TO_MSA: Map<String, String> = mapOf(
        "دلوقتي" to "الآن", "دلوقت" to "الآن", "كده" to "هكذا",
        "كدة" to "هكذا", "عشان" to "لأن", "علشان" to "لأن",
        "أوي" to "جداً", "خالص" to "تماماً",
        "برضه" to "أيضاً", "برضو" to "أيضاً", "كمان" to "أيضاً",
        "لسه" to "ما زال", "لسا" to "ما زال", "هيك" to "هكذا",
        "شو" to "ماذا", "ليش" to "لماذا", "وين" to "أين",
        "عايز" to "يريد", "عاوز" to "يريد", "عايزة" to "تريد",
        "مفيش" to "لا يوجد",
        "إزاي" to "كيف", "ازاي" to "كيف", "امتى" to "متى",
        "إمتى" to "متى", "فين" to "أين", "مين" to "من",
    )

    /**
     * Sounds a bubble can consist of, glossed in [SFX]. Interjections and
     * the onomatopoeia that is not also an ordinary verb: crash, snap and
     * scream stay with the translator, which knows a verb from a sound
     * better than a table does.
     */
    private val LONE_INTERJECTIONS = setOf(
        "hm", "hmm", "hmph", "mm", "mmm", "um", "uh", "ah", "oh", "eh",
        "huh", "heh", "ha", "hah", "haha", "hehe", "aha", "pfft", "pff",
        "tch", "tsh", "tsk", "whoa", "woah", "wow", "ouch", "ow", "yay",
        "ahem", "phew", "whew", "meh", "eek", "yikes", "oi", "hey",
        "alas", "yeah", "yep", "nope", "nah", "shh", "grr", "argh",
        "ugh", "psht", "boom", "bang", "thud", "whoosh",
    )

    /** One interjection's Arabic, elongations collapsed (HMMM, AAAH, HAHAHA). */
    private fun interjectionGloss(lower: String): String? {
        val key = when {
            lower in LONE_INTERJECTIONS -> lower
            Regex("(ha){2,}").matches(lower) -> "haha"
            Regex("(he){2,}").matches(lower) -> "hehe"
            Regex("hm+").matches(lower) -> "hmm"
            Regex("m{2,}").matches(lower) -> "mmm"
            Regex("a+h+").matches(lower) -> "ah"
            Regex("o+h+").matches(lower) -> "oh"
            Regex("u+h+").matches(lower) -> "uh"
            Regex("sh{2,}").matches(lower) -> "shh"
            Regex("gr{2,}").matches(lower) -> "grr"
            else -> return null
        }
        // "huh" is glossed ها؟ in SFX; the bubble's own punctuation wins.
        return SFX[key]?.trimEnd('؟')
    }

    /**
     * A bubble that is only a sound, in Arabic, or null. One to four
     * tokens and every one of them an interjection, no digits, no letter
     * that is not Latin -- so a word inside a sentence, a stat panel and a
     * Korean bubble are never touched. Punctuation is the author's and is
     * kept exactly: a cut-off HM- stays cut off (همم-), HM...? keeps its
     * ellipsis, AH!!! keeps its three marks.
     */
    private fun localInterjection(source: String): String? {
        val matches = LATIN_TOKEN.findAll(source).toList()
        if (matches.isEmpty() || matches.size > 4) return null
        if (source.any {
                it.isDigit() ||
                    (it.isLetter() && it !in 'a'..'z' && it !in 'A'..'Z')
            }
        ) {
            return null
        }
        val lowers = matches.map { it.value.lowercase().trim('\'') }
        val glosses = lowers.map { interjectionGloss(it) ?: return null }
        val text = source.trim()
        // Phrases, not two sounds in a row.
        val phrase = when (lowers) {
            listOf("uh", "oh") -> "يا للهول"
            listOf("ah", "ha") -> "آها"
            else -> null
        }
        if (phrase != null) {
            val tail = text.takeLastWhile { it in "!?….-" }.replace('?', '؟')
            return phrase + tail
        }
        var index = 0
        return LATIN_TOKEN.replace(text) { glosses[index++] }
            .replace('?', '؟').replace(',', '،').replace(';', '؛').trim()
    }

    private fun trailingPunctuation(source: String): String = when (source.trim().lastOrNull()) {
        '?' -> "؟"
        '!' -> "!"
        ',' -> "،"
        '.' -> "."
        '…' -> "…"
        else -> ""
    }

    /** "r00t" -> "root": digit-for-letter OCR slips in display lettering. */
    private fun digitRepair(token: String): String =
        token.map { ch ->
            when (ch) {
                '0' -> 'o'
                '1' -> 'l'
                '5' -> 's'
                '8' -> 'b'
                else -> ch
            }
        }.joinToString("")

    /** A garbled token one edit from a glossary word takes that word's Arabic. */
    private fun fuzzyGlossary(token: String): String? {
        if (token.length < 3 || token in WORDS) return null
        val candidates = GLOSSARY.keys.filter { candidate ->
            candidate[0] == token[0] &&
                kotlin.math.abs(candidate.length - token.length) <= 1 &&
                editDistanceAtMostOne(token, candidate)
        }
        return candidates.singleOrNull()?.let { GLOSSARY[it] }
    }

    /**
     * Garbled or leftover Latin, any case: digit tokens ("r00t"), unknown
     * lowercase fragments ("uiiman", "ucdtc"), consonant runs ("Ancs"),
     * impossible vowel doublings, and common English words the translator
     * left behind. A pronounceable capitalised name and acronyms are kept.
     */
    private fun isGarbledLatin(token: String): Boolean {
        val lower = token.lowercase().trim('\'')
        if (lower in KEEP_LATIN) return false
        if (token.any { it.isDigit() }) return true
        if ("ii" in lower || "uu" in lower || "aa" in lower) return true
        if (consonantRun(lower) >= 3) return true
        val nameLike = token.length >= 2 && token[0].isUpperCase() &&
            token.drop(1).all { it.isLowerCase() } && vowelRatio(lower) >= 0.25
        if (nameLike && lower !in WORDS) return false
        if (lower in WORDS) return true
        return lower.length >= 2
    }

    /**
     * A common English word sounded out in Arabic, whoever did it: our own
     * name protection (busier -> بوسيير) or the engine. The spelling to
     * look for is the one [transliterateName] itself produces, so a word
     * we protected by mistake is always caught. Five letters and a whole
     * answer token (و/ف/ال prefixes allowed) keep real Arabic out of it,
     * and a loanword false positive (camera/كاميرا) only costs a retry:
     * a candidate answer is kept only when it scores better.
     */
    private fun hasSoundedOutCommonWord(source: String, answer: String): Boolean {
        val answerTokens = clauseTokens(answer)
        if (answerTokens.isEmpty()) return false
        return LATIN_TOKEN.findAll(source)
            .map { it.value.lowercase().trim('\'') }.distinct()
            .any { word ->
                if (word.length < 5 || word in NAME_TRANSLIT || !isCommonWord(word)) {
                    false
                } else {
                    val sounded = normaliseToken(transliterateName(word))
                    sounded.length >= 4 && answerTokens.any { token ->
                        token == sounded ||
                            token.removePrefix("ال") == sounded ||
                            token.removePrefix("و").removePrefix("ال") == sounded ||
                            token.removePrefix("ف").removePrefix("ال") == sounded
                    }
                }
            }
    }

    /** Words for comparison only: no case, diacritics or hamza shapes. */
    private fun normaliseToken(token: String): String = token.lowercase().trim('\'')
        .filter { it !in 'ً'..'ْ' && it != 'ٰ' }
        .map { ch ->
            when (ch) {
                'أ', 'إ', 'آ' -> 'ا'
                'ى' -> 'ي'
                'ة' -> 'ه'
                else -> ch
            }
        }.joinToString("")

    private fun clauseTokens(text: String): List<String> =
        Regex("[\\p{L}\\p{M}\\p{N}']+").findAll(text)
            .map { normaliseToken(it.value) }
            .filter { it.isNotEmpty() }.toList()

    /**
     * The candidate's words in order inside the earlier text, within a
     * window only two tokens wider than the candidate: the pronoun or glue
     * word a fragment lost, not a short sentence whose common words happen
     * to occur somewhere in a long one ("He is here." after a paragraph
     * that contains he, is and here far apart).
     */
    private fun isSubsequence(candidate: List<String>, earlier: List<String>): Boolean {
        for (start in earlier.indices) {
            if (earlier[start] != candidate.first()) continue
            var index = 0
            var end = start
            while (end < earlier.size && index < candidate.size) {
                if (earlier[end] == candidate[index]) index++
                end++
            }
            if (index == candidate.size && end - start <= candidate.size + 2) return true
        }
        return false
    }

    /**
     * Whether [candidate] only says again what [earlier] already said: an
     * exact repeat, a fragment whose words run in order inside the earlier
     * text ("حصلت من بونتا" inside "الدليل الذي حصلت عليه من بونتا" --
     * the pronoun عليه is exactly why exact containment never saw it), or
     * a near-repeat sharing at least four content words and the same
     * ending. A sentence carrying a new content word is none of these, so
     * "...from the king. ...from the queen." and "أنا ملك الشياطين. أنت
     * ملك الشياطين." stay whole.
     */
    private fun isDuplicateOf(
        candidate: List<String>,
        earlier: List<String>,
        exactFloor: Int = 4,
    ): Boolean {
        if (candidate.size < 3 || earlier.size < 3) return false
        val content = candidate.filter { it.length >= 3 }.toSet()
        if (content.size < 2) return false
        if (candidate == earlier) return candidate.size >= exactFloor
        if (candidate.size < earlier.size && isSubsequence(candidate, earlier)) {
            return true
        }
        val earlierContent = earlier.filter { it.length >= 3 }.toSet()
        if (content.size >= 3 && content.all { it in earlierContent } &&
            candidate.last() == earlier.last()
        ) {
            return true
        }
        val shared = content.count { it in earlierContent }
        return shared >= 4 && shared * 3 >= content.size * 2 &&
            candidate.last() == earlier.last()
    }

    /** A tail hanging off one of these is style ("and faster"), not a seam. */
    private val CONNECTORS = setOf(
        "and", "but", "or", "then", "so", "while", "when", "because",
        "و", "ثم", "لكن", "او", "بل", "ف",
    )

    /**
     * One sentence whose last lines were read twice, with no period between
     * the reads. The tail must be at most as long as what it repeats and
     * must not hang off a connector, so "busier and busier", "faster and
     * faster and faster" and "أكثر انشغالا وأكثر انشغالا" stay whole.
     */
    private fun dropRepeatedTail(sentence: String): String {
        val matches = Regex("[\\p{L}\\p{M}\\p{N}']+").findAll(sentence).toList()
        val tokens = matches.map { normaliseToken(it.value) }
        if (tokens.size < 6) return sentence
        for (start in 3..tokens.size - 3) {
            val suffix = tokens.subList(start, tokens.size)
            if (suffix.size > start) continue
            if (tokens[start - 1] in CONNECTORS || suffix.first() in CONNECTORS) continue
            if (!isDuplicateOf(suffix, tokens.subList(0, start), exactFloor = 3)) continue
            val head = sentence.substring(0, matches[start].range.first)
                .trim().trimEnd(',', '،', ';', ':').trim()
            val terminator = sentence.trim().lastOrNull()
                ?.takeIf { it == '.' || it == '…' }
            return if (terminator != null && head.lastOrNull() != terminator) {
                head + terminator
            } else {
                head
            }
        }
        return sentence
    }

    /**
     * Drops a clause that only repeats an earlier one -- a tile seam read
     * twice, garble stripping's leftovers, an engine echo. Exclamatory and
     * question sentences are never touched: "أسرع، أسرع!!!", "سأقتلك!
     * سأقتلك!" and an echoed "من بونتا؟" are the author repeating himself,
     * and repeats of two tokens or fewer stay for the same reason.
     */
    private fun dedupeClauses(text: String): String {
        val sentences = text.split(Regex("""(?<=[.!؟…])\s+""")).filter { it.isNotBlank() }
        if (sentences.isEmpty()) return text
        val kept = ArrayList<String>()
        for (raw in sentences) {
            val emphatic = raw.trim().lastOrNull()?.let { it in "!?؟" } == true
            val sentence = if (emphatic) raw else dropRepeatedTail(raw)
            val tokens = clauseTokens(sentence)
            val duplicate = !emphatic && kept.any { isDuplicateOf(tokens, clauseTokens(it)) }
            // The seam tail at its smallest: one word ("...emotionally
            // drained. Drained."), which r63 could not see at any level --
            // isDuplicateOf starts at three tokens. It has to go on the
            // English side, in cleanSource: by the Arabic the stray word
            // is استنزفت next to مستنزف, not even the same token.
            val seamWord = !emphatic && tokens.size == 1 &&
                isSeamWordRepeat(tokens[0], sentence, kept.lastOrNull())
            if (!duplicate && !seamWord) kept.add(sentence)
        }
        return kept.joinToString(" ")
    }

    /**
     * A single content word that is exactly the last word of the sentence
     * before it: the last line of a bubble, read by two tiles. Period
     * only, and every intentional shape is outside it. A comma repeat is
     * one sentence and never arrives here (أسرع أسرع, no no no, die die),
     * exclamatory and question sentences are not deduped at all
     * ("faster, faster!!!", an echoed "Dead?"), an ellipsis is drama
     * ("drained... Drained." stays), a sentence under four tokens keeps
     * its punch ("He was dead. Dead."), and a word that is not the
     * previous LAST word is new information, however short.
     */
    private fun isSeamWordRepeat(word: String, sentence: String, previous: String?): Boolean {
        if (previous == null || word.length < 4) return false
        if (word in CONNECTORS || word in FUNCTION_WORDS) return false
        val current = sentence.trim()
        val earlier = previous.trim()
        if (!earlier.endsWith(".") || earlier.endsWith("...")) return false
        if (current.endsWith("...") || current.endsWith("…")) return false
        if (!current.endsWith(".") && current.lastOrNull()?.isLetter() != true) return false
        val earlierTokens = clauseTokens(earlier)
        return earlierTokens.size >= 4 && earlierTokens.last() == word
    }

    /** Whether an answer still carries a clause twice: worth a second look. */
    fun hasDuplicateClause(text: String): Boolean =
        clauseTokens(dedupeClauses(text)) != clauseTokens(text)

    /**
     * The seam tail as its own block: one tile read the bubble whole, the
     * next read only its last lines, and containment at 55% never called a
     * one-line tail a duplicate -- so the renderer merged the overlapping
     * boxes and appended the fragment. Text level only: a block goes when
     * at least half of the smaller box overlaps a longer block and its
     * words only repeat that block. A neighbouring bubble, however near,
     * carries new words and stays.
     */
    fun dropDuplicateBlocks(blocks: List<TranslateBlock>): List<TranslateBlock> {
        if (blocks.size <= 1) return blocks
        val order = blocks.sortedWith(
            compareByDescending<TranslateBlock> { clauseTokens(it.original).size }
                .thenByDescending { it.width * it.height },
        )
        val kept = ArrayList<TranslateBlock>(blocks.size)
        for (block in order) {
            val tokens = clauseTokens(block.original)
            val duplicate = kept.any { other ->
                overlapShare(block, other) >= 0.5f &&
                    isDuplicateOf(tokens, clauseTokens(other.original), exactFloor = 3)
            }
            if (!duplicate) kept.add(block)
        }
        return MangaReadingOrder.order(kept)
    }

    /** Intersection as a share of the smaller box. */
    private fun overlapShare(a: TranslateBlock, b: TranslateBlock): Float {
        val width = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val height = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (width <= 0f || height <= 0f) return 0f
        val smaller = minOf(a.width * a.height, b.width * b.height)
        return if (smaller > 0f) width * height / smaller else 0f
    }

    /**
     * A common English word sounded out in Arabic instead of translated
     * (won't -> وونت, going -> جوينج, guarantee -> جوارانتي): the bubble
     * is bad and must retry unprotected.
     */
    private fun hasTransliteratedCommonWord(source: String, answer: String): Boolean {
        val words = LATIN_TOKEN.findAll(source)
            .map { it.value.lowercase().trim('\'') }.toSet()
        return TRANSLITERATED_COMMON.any { (word, soundOuts) ->
            (word in words || word + "s" in words || word + "es" in words) &&
                soundOuts.any { it in answer }
        }
    }

    private val TRANSLITERATED_COMMON: Map<String, List<String>> = mapOf(
        "won't" to listOf("وونت"), "wont" to listOf("وونت"),
        "going" to listOf("جوينج", "غوينغ", "جوينغ"),
        "yourselves" to listOf("يورسيلفيس", "يورسيلفز"),
        "excellent" to listOf("إكسكيلنت", "إكسلنت", "اكسيلنت"),
        "hundred" to listOf("هانديد", "هاندرد"),
        "taking" to listOf("تاكينج", "تيكينج", "تاكينغ"),
        "pirate" to listOf("بيرات", "بايرت"),
        "scum" to listOf("سكوم"),
        "evacuation" to listOf("إفاكواتيون", "إيفاكويشن", "افاكواتيون"),
        "fleeing" to listOf("فليينج", "فلينج", "فليينغ"),
        "cleared" to listOf("كليريد", "كليرت"),
        "amount" to listOf("أمونت", "أماونت", "امونت"),
        "aboard" to listOf("بوارد", "أبورد"),
        "guarantee" to listOf("جوارانتي", "غارانتي", "جارانتي"),
        "safety" to listOf("سافتي", "سيفتي", "سافتيي"),
        "details" to listOf("ديتيلز"),
        "current" to listOf("كارنت"),
        "status" to listOf("ستاتوس", "ستاتس"),
        "signal" to listOf("سيجنال", "سيغنال"),
        "team" to listOf("تيم"),
        "support" to listOf("سبورت"),
        "stupid" to listOf("ستوبيد"),
        "brother" to listOf("براذر"),
        "protect" to listOf("بروتيكت"),
        "sorry" to listOf("سوري"),
        "chance" to listOf("تشانس"),
        "center" to listOf("سنتر"),
        "centre" to listOf("سنتر"),
        "level" to listOf("ليفل"),
        "supplies" to listOf("سبلايز", "سوبلايز"),
        "gentlemen" to listOf("جنتلمان", "جينتلمن"),
    )

    /** Names whose conventional Arabic spelling beats letter-by-letter. */
    private val NAME_TRANSLIT: Map<String, String> = mapOf(
        "louise" to "لويز", "franken" to "فرانكن", "immorte" to "إيمورتي",
        "kimyos" to "كيميوس", "yukiko" to "يوكيكو", "azam" to "عزام",
        "zahara" to "زاهارا", "naruto" to "ناروتو",
    )

    /** Sound effects: transliterated, never left in Latin or stripped. */
    private val SFX: Map<String, String> = mapOf(
        "psht" to "بشت", "tsh" to "تش", "hmph" to "همف", "hmm" to "همم",
        "sigh" to "تنهيدة", "gasp" to "شهقة", "gulp" to "بلع", "thud" to "دوي",
        "boom" to "بوم", "bang" to "بانج", "crash" to "تحطم", "whoosh" to "هفيف",
        "rustle" to "حفيف", "crack" to "طقطقة", "snap" to "فرقعة",
        "drip" to "تنقيط", "splash" to "رشقة", "roar" to "زئير",
        "growl" to "هدير", "pant" to "لهاث", "cough" to "سعال",
        "haha" to "هاها", "heh" to "هيه", "tch" to "تش", "argh" to "آرغ",
        "ugh" to "أوف", "huh" to "ها؟", "wow" to "واو", "hey" to "هيه",
        "shh" to "ششش", "tsk" to "تسك", "grr" to "غرر", "sob" to "نشيج",
        "sniff" to "شهيق", "yawn" to "تثاؤب", "chuckle" to "ضحكة",
        "giggle" to "قهقهة", "scream" to "صرخة", "shout" to "صيحة",
        // Interjections. hm was missing next to hmm, which is the whole
        // reason a lone HM- could be read as an abbreviation. In SFX, not
        // only in the lone-bubble table, so a leftover Latin "uh" inside a
        // sentence is repaired by the code that already repaired "hmm".
        "hm" to "همم", "mm" to "ممم", "mmm" to "ممم", "um" to "إمم",
        "uh" to "أه", "ah" to "آه", "oh" to "أوه", "eh" to "إه",
        "ha" to "ها", "hah" to "هاه", "hehe" to "هيهي", "aha" to "آها",
        "pfft" to "بفت", "pff" to "بف", "whoa" to "واو", "woah" to "واو",
        "ouch" to "آخ", "ow" to "آخ", "yay" to "مرحى", "ahem" to "أحم",
        "phew" to "أوف", "whew" to "أوف", "meh" to "مه", "eek" to "إييك",
        "yikes" to "يا للهول", "oi" to "هيه", "alas" to "واحسرتاه",
        "yeah" to "أجل", "yep" to "أجل", "nope" to "كلا", "nah" to "كلا",
    )

    /** Recurring display-lettering misreads, repaired before translation. */
    private val OCR_GARBLE: Map<String, String> = mapOf(
        "uiiman" to "human", "ucdtc" to "hearts", "ancs" to "hearts",
        "thedemon" to "the demon", "kng" to "king",
        "wpressve" to "impressive", "impressve" to "impressive",
        "impresive" to "impressive",
        // Merged lettering no segmentation rule may guess at. inthe and
        // onthe are five letters, under splitMerged's floor, so they never
        // split; indanger and inlove are the preposition phrases the
        // prefix guard in splitMerged now keeps whole, because in+human
        // and in+danger are the same shape and only one of them is a word.
        // Exact tokens, and not one of them is English.
        "inthe" to "in the", "onthe" to "on the", "tothe" to "to the",
        "ofthe" to "of the", "atthe" to "at the", "forthe" to "for the",
        "bythe" to "by the", "sheis" to "she is", "itis" to "it is",
        "weare" to "we are", "indanger" to "in danger",
        "inlove" to "in love", "introuble" to "in trouble",
        "inbattle" to "in battle", "inpain" to "in pain",
        "inshock" to "in shock", "inhell" to "in hell",
        "intown" to "in town", "infact" to "in fact",
        "intime" to "in time", "infront" to "in front",
        "incharge" to "in charge", "incontrol" to "in control",
        "insecret" to "in secret", "inpeace" to "in peace",
        "invain" to "in vain", "underattack" to "under attack",
        "underfire" to "under fire", "overthetop" to "over the top",
    )

    /** Common manhwa vocabulary: translated, never transliterated or left raw. */
    private val GLOSSARY: Map<String, String> = mapOf(
        "hero" to "بطل", "king" to "ملك", "queen" to "ملكة", "prince" to "أمير",
        "demon" to "شيطان", "feast" to "وليمة", "madness" to "الجنون",
        "root" to "جذوراً", "human" to "بشر", "heart" to "قلب", "hearts" to "قلوب",
        "sword" to "سيف", "blade" to "نصل", "magic" to "سحر", "guild" to "نقابة",
        "hunter" to "صياد", "warrior" to "محارب", "master" to "سيد", "lord" to "لورد",
        "god" to "إله", "dragon" to "تنين", "monster" to "وحش", "dungeon" to "زنزانة",
        "mana" to "مانا", "skill" to "مهارة", "level" to "مستوى", "quest" to "مهمة",
        "sect" to "طائفة", "clan" to "عشيرة", "emperor" to "إمبراطور",
        "battle" to "معركة", "war" to "حرب", "death" to "الموت", "blood" to "دم",
        "soul" to "روح", "spirit" to "روح", "shadow" to "ظل", "darkness" to "الظلام",
        "light" to "النور", "fate" to "القدر", "revenge" to "الانتقام",
        "victory" to "النصر", "defeat" to "الهزيمة", "power" to "القوة",
        "strength" to "القوة", "weak" to "ضعيف", "strong" to "قوي",
        // General manhwa terms, Solo Leveling pair as terminology reference.
        "gate" to "بوابة", "gates" to "بوابات", "system" to "النظام",
        "monarch" to "الملك", "rank" to "رتبة", "class" to "فئة",
        "raid" to "غارة", "awakened" to "مستيقظ", "player" to "اللاعب",
        "title" to "لقب", "ability" to "قدرة", "stat" to "إحصائية",
        "stats" to "إحصائيات", "item" to "عنصر", "weapon" to "سلاح",
        "armor" to "درع", "potion" to "جرعة", "elixir" to "إكسير",
        "boss" to "زعيم", "beast" to "وحش", "creature" to "مخلوق",
        "undead" to "غير ميت", "necromancer" to "مستحضر الأموات",
        "assassin" to "قاتل", "healer" to "معالج", "tank" to "دبابة",
        "mage" to "ساحر", "archer" to "رامي سهام", "knight" to "فارس",
        "soldier" to "جندي", "army" to "جيش", "kingdom" to "مملكة",
        "empire" to "إمبراطورية", "palace" to "قصر", "throne" to "عرش",
        "crown" to "تاج", "curse" to "لعنة", "blessing" to "بركة",
        "prophecy" to "نبوءة", "legend" to "أسطورة", "ancient" to "قديم",
        "sacred" to "مقدس", "divine" to "إلهي", "abyss" to "هاوية",
        "void" to "فراغ", "chaos" to "فوضى", "eternal" to "أبدي",
        "immortal" to "خالد", "mortal" to "فانٍ",
        // Murim / martial arts (Heavenly Demon pair as reference).
        "murim" to "الموريم", "jianghu" to "جيانغهو", "qi" to "تشي",
        "chi" to "تشي", "cultivation" to "الزراعة", "disciple" to "تلميذ",
        "elder" to "شيخ", "dantian" to "دانتيان", "meridian" to "خط طاقة",
        "meridians" to "خطوط الطاقة", "breakthrough" to "اختراق",
        "orthodox" to "الأرثوذكسية", "unorthodox" to "غير الأرثوذكسية",
        // Engineering / estate (Greatest Estate Developer pair).
        "estate" to "مقاطعة", "engineer" to "مهندس", "construction" to "بناء",
        "blueprint" to "مخطط", "territory" to "إقليم", "fief" to "إقطاعية",
        "baron" to "بارون", "count" to "كونت", "duke" to "دوق",
        "debt" to "دين", "loan" to "قرض", "interest" to "فائدة",
        "swordmaster" to "سيد السيف",
        // Sports / school (Wind Breaker pair).
        "cycling" to "ركوب الدراجات", "race" to "سباق", "bike" to "دراجة",
        "bicycle" to "دراجة", "gear" to "ترس", "school" to "مدرسة",
        "student" to "طالب", "teacher" to "معلم", "crew" to "فريق",
        "captain" to "قائد", "training" to "تدريب",
        "competition" to "منافسة", "team" to "فريق",
        // Everyday dialogue vocabulary (r51 confusable/idiom cases).
        "stop" to "توقف", "die" to "مت", "deaf" to "أصم", "skull" to "جمجمة",
        "mouth" to "فم", "shut" to "مغلق", "gang" to "عصابة", "twin" to "توأم",
        "mere" to "مجرد", "blame" to "لوم", "wicked" to "شرير",
        "support" to "دعم", "stupid" to "غبي", "trigger" to "زناد",
        "noise" to "ضوضاء", "protect" to "يحمي", "brother" to "أخ",
        "alright" to "بخير", "damn" to "لعين", "hell" to "جحيم",
        "dog" to "كلب", "dogs" to "كلاب", "oil" to "نفط",
        "week" to "أسبوع", "weeks" to "أسابيع", "silent" to "صامت",
        "arms" to "ذراعان", "folded" to "مطوي", "past" to "الماضي",
        "demise" to "هلاك", "sigh" to "تنهيدة", "move" to "تحرك",
        // Genre stock the frequency lists do not carry (r64). Here, never
        // in WORDS: a word in the split dictionary creates segmentations,
        // and "humans" there is exactly what would make inhumans split.
        // A glossary word is common -- never name-protected, never split,
        // full OCR quality -- and a lone bubble is answered locally, which
        // is what these glosses are for; in a sentence the translator
        // still does the grammar. Name-or-creature words (phoenix, titan)
        // get no local gloss: context beats a table there.
        "inhuman" to "غير بشري", "inhumans" to "غير البشر",
        "nonhuman" to "غير بشري", "demihuman" to "نصف بشري",
        "superhuman" to "فوق بشري", "inhumane" to "لا إنساني",
        "invincible" to "لا يُقهر", "invisible" to "غير مرئي",
        "impossible" to "مستحيل", "immortals" to "الخالدون",
        "reborn" to "بُعث من جديد", "overpowered" to "قوي بشكل مفرط",
        "underworld" to "العالم السفلي", "antihero" to "بطل مضاد",
        "unkillable" to "لا يمكن قتله", "unbreakable" to "لا ينكسر",
        "unstoppable" to "لا يمكن إيقافه", "unbeatable" to "لا يُهزم",
        "unmatched" to "لا نظير له", "unrivaled" to "لا منافس له",
        "undying" to "لا يموت", "unholy" to "مدنّس",
        "supernatural" to "خارق للطبيعة", "demonic" to "شيطاني",
        "celestial" to "سماوي", "apocalypse" to "نهاية العالم",
        "calamity" to "كارثة", "otherworldly" to "من عالم آخر",
        "arcane" to "غامض", "eldritch" to "مفزع",
        "goblin" to "غوبلن", "orc" to "أورك", "elf" to "إلف",
        "elves" to "الإلف", "dwarf" to "قزم", "dwarves" to "أقزام",
        "vampire" to "مصاص دماء", "zombie" to "زومبي",
        "werewolf" to "مستذئب", "skeleton" to "هيكل عظمي",
        "lich" to "ليتش", "wraith" to "شبح", "ghoul" to "غول",
        "slime" to "سلايم", "ogre" to "أوغر", "troll" to "ترول",
        "hellhound" to "كلب الجحيم", "deity" to "إله",
        "goddess" to "إلهة", "mutant" to "متحول",
        "sorcerer" to "ساحر", "warlock" to "مشعوذ",
        "paladin" to "فارس مقدس", "summoner" to "مستدعٍ",
        "berserker" to "محارب هائج", "alchemist" to "خيميائي",
        "blacksmith" to "حداد", "mercenary" to "مرتزق",
        "swordsman" to "سيّاف", "spearman" to "رمّاح",
        "cultivator" to "مزارع", "regressor" to "العائد بالزمن",
        "reincarnated" to "متجسد من جديد", "reincarnation" to "التناسخ",
        "villainess" to "الشريرة", "heroine" to "البطلة",
        "protagonist" to "البطل", "antagonist" to "الخصم",
        "necromancy" to "استحضار الأموات", "bandit" to "قاطع طريق",
        "outcast" to "منبوذ", "outlaw" to "خارج عن القانون",
        "heir" to "وريث", "nobility" to "النبلاء",
        "aristocrat" to "أرستقراطي", "commoner" to "عامّي",
        "peasant" to "فلاح", "vassal" to "تابع", "exile" to "نفي",
        "banished" to "منفيّ", "patriarch" to "كبير العشيرة",
        "matriarch" to "كبيرة العشيرة",
        "dungeons" to "زنزانات", "guilds" to "نقابات",
        "hunters" to "صيادون", "constellation" to "كوكبة",
        "incarnation" to "تجسيد", "bloodline" to "سلالة الدم",
        "bloodlust" to "شهوة الدم", "lineage" to "نسب",
        "faction" to "فصيل", "oath" to "قسم", "pact" to "ميثاق",
        "talisman" to "تعويذة", "amulet" to "تميمة", "rune" to "رون",
        "runes" to "رونات", "sigil" to "ختم", "grimoire" to "كتاب تعاويذ",
        "artifact" to "قطعة أثرية", "relic" to "أثر",
        "enchanted" to "مسحور", "cursed" to "ملعون", "hex" to "لعنة",
        "incantation" to "تعويذة", "aura" to "هالة",
        "stamina" to "قدرة التحمل", "agility" to "رشاقة",
        "endurance" to "تحمل", "vitality" to "حيوية",
        "enlightenment" to "التنوير", "fireball" to "كرة نار",
        "fortress" to "قلعة", "citadel" to "قلعة", "stronghold" to "معقل",
        "battlefield" to "ساحة المعركة", "graveyard" to "مقبرة",
        "crypt" to "سرداب", "catacomb" to "سراديب الموتى",
        "shrine" to "مزار", "altar" to "مذبح", "sanctuary" to "ملاذ",
        "garrison" to "حامية", "barracks" to "ثكنات", "siege" to "حصار",
        "plunder" to "نهب", "loot" to "غنائم", "ransom" to "فدية",
        "hostage" to "رهينة", "captive" to "أسير", "rift" to "صدع",
        "omen" to "نذير", "inventory" to "المخزون",
        "cooldown" to "فترة الانتظار", "respawn" to "إعادة الإحياء",
        "underdog" to "الطرف الأضعف", "overthrow" to "إطاحة",
        "distrust" to "انعدام الثقة", "disbelief" to "عدم تصديق",
        "misfortune" to "محنة", "irregular" to "غير منتظم",
    )

    /** Arabic sound-outs of common words, corrected when the source has the word. */
    private val TRANSLITERATIONS: Map<String, Pair<String, String>> = mapOf(
        "هيرور" to ("hero" to "بطل"), "هيرو" to ("hero" to "بطل"),
        "كينج" to ("king" to "ملك"), "ديمون" to ("demon" to "شيطان"),
        "مادنس" to ("madness" to "الجنون"), "هيومان" to ("human" to "بشر"),
        "هارت" to ("heart" to "قلب"), "فيست" to ("feast" to "وليمة"),
        "سورد" to ("sword" to "سيف"), "ماجيك" to ("magic" to "سحر"),
        "هانتر" to ("hunter" to "صياد"), "جيلد" to ("guild" to "نقابة"),
    )

    private fun repairToken(token: String): String {
        val match = Regex("""^([^A-Za-z']*)([A-Za-z][A-Za-z0-9']*)([^A-Za-z0-9']*)$""").matchEntire(token)
            ?: return token
        val (prefix, core, suffix) = match.destructured
        val lower = digitRepair(core.lowercase().trim('\''))
        OCR_GARBLE[lower]?.let { return prefix + it + suffix }
        // Elongated shout lettering: DIEEE, STOPPP, NOOO.
        val collapsed = lower.replace(Regex("(.)\\1{2,}"), "$1")
        if (collapsed != lower && isCommonWord(collapsed)) {
            return prefix + collapsed + suffix
        }
        if (isCommonWord(lower) || lower.length < 3) return token
        val split = splitMerged(lower)
        if (split != null) return prefix + split.joinToString(" ") + suffix
        val fixed = fuzzyFix(lower)
        if (fixed != null) return prefix + fixed + suffix
        return token
    }

    /**
     * Prefixes that carry the meaning. Only in/over/under/super are in
     * WORDS today, so only those can be a first segment; the rest are
     * listed so growing the dictionary cannot quietly reopen the bug,
     * and so [isCommonWord] can recognise unbound and misfortune.
     */
    private val WORD_PREFIXES = listOf(
        "under", "super", "over", "anti", "non", "dis", "mis", "pre",
        "un", "in", "im", "ir", "re",
    )

    /**
     * Words that can actually follow a preposition, and Arabic glue of the
     * same kind. Auxiliaries are not here: "in will" never occurs, and
     * overdo is a verb, not a merge.
     */
    private val FUNCTION_WORDS = setOf(
        "the", "an", "this", "that", "these", "those", "my", "his", "her",
        "our", "their", "your", "its", "it", "him", "them", "us", "me",
        "you", "here", "there", "what", "which", "whose",
        "هذا", "ذلك", "هذه", "تلك", "هنا", "هناك", "الذي", "التي",
        "عليه", "عليها", "منهم", "منها", "فيه", "فيها",
    )

    /** "thedemon" -> [the, demon]: full-cover segmentation into dictionary words. */
    private fun splitMerged(word: String): List<String>? {
        if (word.length < 6 || word in WORDS) return null
        // Fewest parts wins; ties prefer the longest first word.
        val best = arrayOfNulls<List<String>>(word.length + 1)
        best[0] = emptyList()
        for (i in 1..word.length) {
            for (j in 0 until i) {
                val head = best[j] ?: continue
                val piece = word.substring(j, i)
                if (piece.length < 2 || piece !in WORDS) continue
                val candidate = head + piece
                val current = best[i]
                if (current == null || candidate.size < current.size ||
                    (candidate.size == current.size &&
                        candidate.first().length > current.first().length)
                ) {
                    best[i] = candidate
                }
            }
        }
        val result = best[word.length] ?: return null
        if (result.size < 2) return null
        // A prefix plus a content word is a word, not a merge. inhuman
        // segmented into in+human and the translator was handed "in human"
        // -- the negation gone, البشر for a race that is not human at all;
        // underworld, superhuman, overtake, undermine and underdog were
        // the same shape. It goes out whole, which the engine reads
        // correctly and a lost prefix never does. Two doors stay open,
        // because display lettering really does merge words: a function
        // word after the prefix (inhere, overthere, underit -- no English
        // word is prefix+determiner), and three pieces or more
        // (inthedemon, inhumanking), which is lettering, not a word
        // missing from a ten-thousand-word list. The preposition phrases
        // this keeps whole, indanger and inlove, are exact OCR_GARBLE
        // entries. No suffix rule: hopeless split into hope+less is read
        // correctly, unlike a lost negation.
        if (result.size == 2 && result[0] in WORD_PREFIXES &&
            result[1] !in FUNCTION_WORDS
        ) {
            return null
        }
        return result
    }

    /** "kng" -> "king": a unique one-edit dictionary word with the same first letter. */
    private fun fuzzyFix(word: String): String? {
        if (word.length < 3) return null
        val candidates = WORDS.filter { candidate ->
            candidate[0] == word[0] &&
                kotlin.math.abs(candidate.length - word.length) <= 1 &&
                editDistanceAtMostOne(word, candidate)
        }
        return candidates.singleOrNull()
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length == b.length) {
            return a.indices.count { a[it] != b[it] } <= 1
        }
        val (shorter, longer) = if (a.length < b.length) a to b else b to a
        var i = 0
        var j = 0
        var skipped = false
        while (i < shorter.length && j < longer.length) {
            if (shorter[i] == longer[j]) {
                i++
                j++
            } else {
                if (skipped) return false
                skipped = true
                j++
            }
        }
        return true
    }

    /** Display lettering is ALL CAPS; translators handle sentence case far better. */
    private fun sentenceCase(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.length < 4) {
            // HM- went out uppercase and came back جلالة, an abbreviation.
            // But a short bubble is also a stat panel, so only a bubble
            // whose every token is a known word is cased, and never a kept
            // acronym or anything with a number: HM/OH/DIE/RUN are cased,
            // HP/MP/NPC/STR/AGI/EXP and "INT: 50" stay exactly as read.
            val tokens = LATIN_TOKEN.findAll(text)
                .map { it.value.lowercase().trim('\'') }.toList()
            if (tokens.isEmpty() || text.any { it.isDigit() } ||
                tokens.any { it in KEEP_LATIN || !isCommonWord(it) }
            ) {
                return text
            }
        }
        val upper = letters.count { it.isUpperCase() }
        if (upper * 100 < letters.length * 70) return text
        val lowered = text.lowercase()
        val out = StringBuilder(lowered.length)
        var capitaliseNext = true
        for (ch in lowered) {
            when {
                capitaliseNext && ch.isLetter() -> {
                    out.append(ch.uppercaseChar())
                    capitaliseNext = false
                }
                else -> {
                    out.append(ch)
                    if (ch == '.' || ch == '!' || ch == '?') capitaliseNext = true
                }
            }
        }
        return out.toString().replace(Regex("""\bi\b"""), "I")
    }

    /**
     * The most frequent English words, contractions included, in chunks
     * (a single literal would exceed the class-file string limit). A word
     * in here is ordinary dialogue: translated, never name-protected.
     */
    private val COMMON_WORDS: Set<String> = (
        "the to and of in is for that you it on with this was be as are have at he not by but from my or we an your all so his they me if one can will just like about up out what has when more do no were who had it's their there her which time get been would she new people how don't some also them now other i'm its our than good only after first him into know see two make over think any then could back these us want because go well said way most much very where even should may here need really did right work year years being day too going before off why made still take got many never those life say world down great through you're last that's while best such love man home long look something use can't same used both every am come part state three around between always better find help high little old since another does own things under during game i've thing give house place school again next each mr without against didn't end found must show big feel sure team ever family keep might please put money free second someone away left number city days lot name night play until company doing few he's let real called different having set thought done however getting god government group looking public top women business care start system times week already anything case nothing person today change enough everything full live making point read there's told yet bad doesn't four hard mean once support tell including music power seen states stop water based believe call head men national small took white came far job side though try went yes actually american later less line order party run says service country open season shit thank children everyone general they're trying united using area black following law makes together war whole car face five kind maybe per president story working course games health hope important least means news within able book early friends i'll information local oh post thanks video young ago others social talk court fact given guys half hand isn't level mind often single become body coming control death food guy hours office pay problem south true we're almost fuck history known large lost research room several started taking university win wrong along anyone else girl john matter pretty remember air bit friend hit needs nice playing probably saying understand yeah york class close comes i'd idea international looks past possible wanted cause due happy human members months move question series wait woman ask community data late leave north saw special watch won't either fucking future light low million morning police short stay taken age buy deal rather reason red report soon third turn whether among check development form further heart minutes myself services yourself act although asked child fire fun living major media phone players art behind building easy gonna market near non plan political quite six talking west works according available education final former front kids list ready sometimes son street wasn't bring college current example experience heard london meet program type baby chance father march process she's song study word across action clear gave gets himself month outside self students words board cost cut dr field held instead main moment mother road seems thinking town wants de department energy fight fine force hear issue played points price re rest results running shows space summer term wife america beautiful date goes killed land miss project sex shot site strong you'll account co especially eyes " +
            "include june parents period position record similar total above club common died film happened knew lead likely military perfect personal security share st tv what's won april center county couple dead english happen hold industry inside issues online player private problems return rights sense star test view weeks break british companies event higher hour member middle needed present result sorry takes training wish wouldn't answer boy design finally girls gold gone guess interest july king learn policy society added al alone average bank brought certain church east hands hot let's longer medical movie original park performance press received role sent themselves tried worked worth areas became bill books cool director exactly giving ground meeting provide questions relationship september sound source usually value evidence follow lives official ok production rate reading round save stand stuff tax whatever amount blue countries david drive eat fall fast federal feeling felt green league management match model picture size step trust you've central changes england forward groups hey key mom page paid range review science trade uk upon various attention brother cannot character chief cup football hate haven't james led looked lower natural october property quality send style vote amazing august blood china complete dog economic hell involved itself language lord november oil related serious stage terms title add article attack born couldn't damn decided decision enjoy entire french january kill met perhaps poor release situation technology turned website written choice code considered continue council cover currently door election european events financial foreign hair increase legal lose michael pick race seem seven sign simple simply staff super union walk washington bed began built career changed crazy daily daughter december die difficult figure hospital knows loss modern ones paper parts popular published safe starting systems version voice whose writing army australia earth forget goal huge internet listen okay practice rules sea sir success towards waiting ways access aren't base below created deep followed la lol mark missing offer pass professional released risk schools sleep table ten truth ball box build card cases dark district europe george india mine minister note percent piece products recent seeing straight visit wall wanna we've wrote allowed boys culture etc fans february gives growth included married officer pain paul places respect response river rock shall speak specific standard tonight write album century charge cold create effect eight except eye funny ii limited moving network peace provided recently required sales spent store student tomorrow track via watching weight addition ahead allow anti association beat brown capital chinese committee conference difference double expect gas island moved normal plans population potential pressure radio russian station text treatment western ass beginning california campaign certainly completely content credit cross described despite female focus hi husband ice individual interesting join kept leading loved message miles nearly particular previous quickly region reported section sort speed travel consider contact drop fair feet jesus kid link positive sale throughout tour welcome absolutely additional beyond conditions earlier extra forces immediately jobs leaving minute nature numbers quick sell significant studies unless winning agree canada clean computer construction " +
            "episode favorite income justice levels manager movement photo posted safety san scene sold sounds spend statement sun teams ability announced asking calling coach collection continued costs definitely designed expected friday gun happens heavy includes knowledge particularly search subject train wide wow author centre claim dad developed fear fit generally german global goals gotta hotel interested judge lady leader letter lines material named nobody opportunity plus pre product regular secretary sister stories unit workers annual anymore bar battle brain contract degree families features finished floor france growing hurt image insurance majority meant opening opinion physical pro reach rule seriously sports stupid successful active administration approach australian biggest cancer civil dance defense direction independent master none reasons russia ship stock trump weekend wonder worst africa awesome band beach cash clearly commercial compared effort ended fan fighting imagine impact lack latest learning multiple older operation organization passed pictures protect secret senior spring sunday telling wear activities address analysis anyway bought calls choose christmas color commission competition details direct dream easily finish grand here's increased indian literally luck marriage names necessary patients resources rich skin speaking supposed sweet thus touch yesterday caught closed congress damage directly disease doctor doubt drink driving established facebook feels fish gay germany glad greater grow largest machine notice overall planning professor programs records reports shown sit trip associated basic captain carry cars crime effective effects explain fully highly holding japan laws male mrs parties plant reality smith spot texas we'll winter worse advice agreement ain't award block broken caused challenge characters christian comment equipment eventually helped holy killing lived lots nation otherwise peter prices primary purpose rates responsible shop showing sick teacher theory uses william agency avoid camera catch cell coast comments drug economy environment executive foot hall mass meaning mission nine officers operations politics pop produced ran saturday status therefore trial truly weather activity app application claims coffee complex condition division evening flight freedom google heat highest interview library located location murder obama offered putting queen seconds showed sitting standing stars walking accept actual appear attempt broke channel distance eating exchange fat fell finding glass learned losing mobile northern opened placed powerful prior protection reached receive religious ride robert royal screen serve signed slow species speech traffic tree types vs wearing who's whom wonderful agreed airport animals appears begin benefits bottom cities demand engine everybody famous ideas investment keeping lie notes partner plays raised runs sad solution songs sources southern square stopped structure thomas traditional twice wind worry americans appeared becomes brand bus cent chicago count covered critical digital forced fourth fresh lake mental mentioned missed mostly mouth owner photos previously realize remain scale score separate smart starts surface throw tom totally twitter views wedding you'd acting actions african arms benefit budget click estate failed faith fashion feature fund generation hearing hill jack larger louis metal mid paris profile pull push returned rose seat seemed sexual shouldn't " +
            "target understanding village agent animal apply authority basis becoming chris draw dude employees enter ex follows foundation gain http individuals japanese leaders memory prime projects ring rise selling served silver soul spread supply waste weird adult apparently artist chairman edition engineering grade happening healthy institute method mike monday nations obviously option prison provides remains senate smaller somebody stone strength users wild window winner arrived bag bet camp cast christ continues correct dangerous ed extremely firm greatest handle improve indeed leaves movies negative prevent removed richard spirit television till trouble usa videos advantage apart aware cat customers decide dinner dollars eastern fifth function gift helping herself impossible influence items joe los marketing mary materials nor produce progress proud require shooting shut standards tells thinks van wood background birth bridge carried charles classes completed concept copy dear dogs drugs efforts garden host housing inc israel journal labor leadership length lucky neither onto patient possibly prove rare setting skills software thousands tough units ad alive apple balance birthday bitch boss cards changing connection dress easier fellow florida horse knowing liked magic managed map net owned request stick they've turns vehicle volume wake aid beauty believed billion busy buying cells concerned conversation corner criminal cultural develop driver ends existing farm file fix fly frank guide images investigation mexico operating paying presented raise responsibility roll slightly suggest surprise technical thoughts treat unique variety violence weapons yours youth appreciate bigger breaking discovered dont dry edge evil excited forever funds helps henry injury iron lovely mad magazine martin models offers ordered parliament prepared reference religion sites somewhere stated strategy teachers web wine accounts angeles arm audience bay blog closer core democratic description dropped excellent exist figures forms guard honest issued joined jones lee lies likes medicine mention mountain nuclear orders port presence reaction reduce shoot sides solid spanish sport steps stress taste tea victory afternoon assistant britain citizens classic clothes decisions electric emergency entered entirely facts failure festival flat fuel harry hello houses ill initial introduced johnson kick links mail massive matters pair picked pieces plane plenty prince proper providing quarter regional scott session shape sky teaching toward transfer upper useful valley watched willing windows zone accident advanced alternative anywhere articles awards bear boat bringing capacity cheap climate communities discussion drinking duty fantastic feelings flying governor hasn't hundred industrial joint mix museum options path plants policies promise proposed purchase rain remove signs spending steel steve supporting terrible they'll tired treated turning vice warm afraid arts beer border canadian command crew crowd dating dick elements enemy ensure environmental filled fixed forest intelligence intended labour limit moon ocean powers profit proof republican soldiers suit wins women's appearance asian attorney banks behavior ben bodies brothers buildings chair creating debt domestic expensive grew historical homes honestly honor im jump launch listed minimum native noted originally planned pm ray sets suddenly supreme survey tech trees update user writer yellow younger ancient " +
            "attacks charges combined communication connected contains download email ending exercise express flow formed girlfriend hero illegal increasing joke loan methods officials people's performed planet relationships restaurant scotland selected shared shopping soft stuck sugar suggested supported surprised taught transport weren't accepted adding affairs allows appeal applied appropriate artists boston ca confirmed device drama entry era factor feed golden grant grown heads hoping keeps lawyer legs lying measures mistake ms muslim organizations platform pool pulled regarding relations requires route saved schedule scientific shoes smoke squad teach testing tests values walked williams ya abuse angry businesses candidate comfortable concern developing discuss elections emotional et everywhere facilities falling fox guns hole holiday interests internal ireland italian italy jersey laugh leg letters liberal listening ll loves lunch max milk pack payment perform recorded relatively sector sharing snow storm streets strike studio sub weak youtube actor advance apartment asia chain chapter committed confidence cook cute equal fake finance focused hits identity journey kitchen korea leads maintain measure mm numerous owners posts properties quiet revealed specifically split task taxes taylor twenty urban acts affected aircraft applications approved approximately argument arrested claimed conflict considering corporate debate determined distribution documents escape extended factors faster fault fill films flowers friendly ladies lay lights millions mixed phase properly pure reduced requirements residents revenue sam sat secure smile strange talent temperature thousand tony troops truck votes ah authorities basically besides bird blame bob bowl causes chicken collected context coverage determine display dying elected examples experienced falls false fired forgot funding identified iii incredible inspired launched ma meat ministry mode neck noticed novel obvious passing positions remaining scored shirt shots slowly stadium stores surgery trading tuesday vision whenever worried zero alex allowing begins champion charged cream crisis daniel delivered editor estimated eu giant iran jail jim kingdom literature mayor minor moments opposite orange ourselves pages remained selection serving signal stream struggle suicide talked theme thursday tiny typically un unfortunately usual vehicles virginia voted voting walls wave alcohol assembly breakfast bright brings capable carrying chosen combination conservative customer cutting desire destroyed draft drunk essential fail familiar finds granted guilty humans hundreds id improved jewish largely laughing markets medium ohio opportunities papers perfectly recommend referred relevant seek sending solo spoke stands talks ticket unable upset wing world's answers birds bomb creative cycle dealing directed don educational entertainment extreme facility fields goods hang holds info mainly maximum newspaper offering painting republic reserve returns row salt scared scottish shares statistics switch territory threat tickets wales adults affect appointed armed aside assistance bell blow bond boyfriend careful circumstances communications concerns controlled corporation cry danger deals delivery deserve devices dollar dreams empty enjoyed explained faces folks fucked gender instance kim kinda matches mile motion moves nick pacific prize realized reasonable receiving register resolution rural ryan saving sees singing " +
            "spain tools typical universe warning wars wednesday admit attitude branch brazil conducted decades dedicated definition drawing favor flag frame guest ha heaven independence institutions it'll jackson kiss load plot possibility random recovery rent replace represent reviews scenes seeking senator sentence teeth tips trained understood academic academy accurate achieve adam afford andrew assume bbc bottle bunch category chat cheese chemical clinton competitive detail diet em favourite fruit harder he'd index item lane mess navy normally occurred opposition parent permanent personally pleasure prefer programme representative scheme shift stood storage tank tend tight transportation ultimately unlike weekly yard anybody assets basketball button candidates combat constitution consumer counter creation crown crying dc defined depending depression describe drivers el employment exclusive excuse expert frequently golf grace hopefully identify importance kevin laid latter manufacturing mining object partners pattern performing personnel perspective pregnant premier promote revolution rooms severe sleeping suppose tool tournament turkey ve victim victims agents amazon arrest attend ban brilliant carbon catholic chose circle concert crash declared deliver depth deputy dirty doctors earned electronic error existence experiences expression factory headed interior joy jr legislation maintenance manner mate matt nearby noise origin pakistan panel personality plate practices prepare relief replaced resistance retail rice roads roof shame ships somewhat staying stronger surely tip updated writers absolute advertising agencies baseball bathroom bible cable calm championship checked client constant da dates degrees democrats doors driven dumb empire exciting expansion he'll heavily hide incident irish linked manage messages michigan multi nfl politicians print quit refused reporting sight significantly sing soviet weapon wet widely worldwide ages anniversary attractive bike broad burn cake causing closely constantly contest deaths depends drawn fees francisco haha hardly hat height hidden hong invited letting loud manchester marine motor officially pc peak portion pounds princess protein puts raw reform regions represented respond retirement sample seats secondary solar somehow stayed suffering sydney today's tries ultimate unknown wilson wondering attached attacked automatically balls battery bills blind breath brief carolina chest conduct debut decade destroy differences edward engaged experts expressed external fantasy ft grab hollywood immediate introduction joseph license paint pilot pink presidential principal recognize recognized registered regularly representatives rising seasons shipping singer smoking steam suffered survive tall thats theatre therapy witness adopted aim campus cap chances childhood clinical clubs comedy commander comparison covers dan defeat defence democracy detailed entitled exact exposed fed fee injured jan jordan kinds lets loans lock musical nose objects opposed organized plastic protected purposes quote recording semi statements suspect swear techniques tie tim trend valuable wealth wise yards aged approval aspects attempts bread burning champions contain convention dancing document eggs employee en engineer equivalent facing fairly fingers ford founded functions gang graduate greek hanging inner islands le lift marked memories miller monthly mountains neighborhood operate outstanding permission porn racing recommended " +
            "regulations reply republicans rid roman scientists shoulder shower solutions sons stations stephen tower tradition visited visual wheel zealand achieved admitted appointment authors barely bc bush cabinet celebrate challenges chocolate coal colour contemporary criticism davis dna effectively eric extensive faced filed formation fought gained gallery highway historic hunt improvement inch initially junior jury kong korean marks monster obtained olympic philosophy pride promised repeat returning riding rough santa settlement smell sought speaker studied suggests surrounding tone topic toronto universal vast visitors wanting auto consistent continuing earn exists finger grey guitar heading howard ignore involving latin lewis meal meanwhile meetings naturally necessarily offices pants partnership payments percentage pocket practical primarily proved rape regardless relative represents rescue resulting rush sarah sessions sharp simon soccer stable structures supplies symptoms temporary tested trick attended audio bone brian bullshit chamber chart children's circuit clothing complicated confused consequences defend divided elizabeth everyday extent fishing format gap gate gotten harm healthcare household immigration impressive jews joining killer lesson limits loving ltd managers membership miami mirror mount nights occur parking proposal province purchased recognition reputation rolling shortly situations strongly tears technique thin tied accused adventure argue assessment atmosphere awful bedroom belief bound breaks carefully cats ceo choices closing cloud colorado colors contrast courses courts donald drew egg element elsewhere establish extension files founder gear georgia hills hip hitting increases infrastructure jason locations loose machines men's moral offensive pa package pointed poverty processes processing qualified railway reaching ridiculous sensitive server shock silence soldier superior supporters thick threw tons transition violent voters wash acid actress administrative alan alongside angel anxiety babies bars bonus castle charity clients compare contained cooking covering curious directors discovery discussed duke egypt encourage enforcement featuring finals flash formal formula fort governments gray gross horses hungry informed innocent jeff losses luke mac math minds mistakes mystery networks olympics palace passes penalty pet phones photography producing protest publication rating refer respectively rome scheduled select silent spoken successfully suffer temple tracks trail uncle unusual waters woods yo arrival asks assault awareness badly bath captured chase components concrete dave deeply expectations explanation exposure featured fiction guarantee happiness harris hearts horrible ideal illinois injuries islamic jimmy kelly legend lieutenant mini mood muscle muslims passion picking pleased procedure producer pushing rank replacement retired roles sand savings settled shadow singles tag tape thread victoria visiting wage we'd wings andy avenue bags beating believes blocks boring charlie checking clock commissioner commitment confident containing copies crimes custom denied desk drinks ear electricity episodes farmers fbi grounds gym helpful horror iphone iraq label liverpool locked naked ny opens output persons pitch pizza plain pushed raising rear reveal romantic scores sisters speaks stages strategic swimming welfare winners wire worker afterwards alright android anger architecture assist attempted behalf belt " +
            "capture centers ceremony comic cops cuts dallas designer diamond disappointed dressed economics efficient electrical employed enjoying entering essentially establishment expecting explains flower ghost guests handed hockey houston https hunting industries islam jane judges kit lab languages maps min morgan moscow na nervous newly odd op ordinary participate philadelphia prayer principles racist rarely references sexy skill soil solve stomach struck studying suck supports trash ugly vegas virus walker whoever amounts anthony arthur aspect banned boost bureau colonel comfort controls cousin crack deck demands dies dragon dramatic dust dutch engineers evolution foods hired illness inspiration institution kings knife lately lowest memorial mexican minority mum opinions patterns presents priority promotion rail readers remote repair root saint steal stolen telephone tho titles trans ups vol whereas abandoned acquired actors alexander alliance annoying ap bid bro buddy buried butter cares columbia conclusion confirm congratulations contracts convinced crap crystal dean decent decline delay describes desert downtown elite enemies forgotten forth gods hadn't hire hop hopes insane installed israeli landing layer managing marry nah nowhere nurse obtain organic ownership participants pennsylvania poetry pot pray printed recall rugby sake sheet signing smooth spiritual stops string sudden sweden syria throwing thrown vacation abroad arab assigned associate assumed atlantic bench bother broadcast bye cambridge citizen cleaning compete consists consumers contributed cricket critics damaged disaster discover disney entrance equally fallen figured fitness francis friendship gary handling idiot intense keys lawyers lifetime liquid makeup medal mortgage narrative narrow nba observed occasionally one's pan physics posting potentially reduction reflect refuse researchers resource roger ross sciences seattle serves shell silly subsequent they'd towns translation visible yep adds allen amendment angle arizona arrive belong berlin bishop channels clark commonly connect defensive designs efficiency enterprise experiment feb females findings firms forum gifts grass hence increasingly incredibly iv jay journalist kicked lessons lists maintained mill mo occasion oxford pace passenger pen pope possession pp races rapid regulation resident rocks shaped sixth spin styles subjects sucks suitable thirty valid vital whilst year's agriculture alleged anna atlanta bands christians collect commerce cop creek currency emotions exhibition fraud funeral genuine god's gordon honey honour hook hunter immigrants improving instructions introduce kansas km lands legacy log matthew merely monitor mother's nov patrick phil prisoners programming publishing ratio regret rejected remind resort resulted reverse routine scary seed settle sin spell summary survival sword tongue ward waves wayne achievement anderson argued asleep austin automatic begun behaviour cd cents coat comprehensive consent daddy destruction diego diseases divorce doc drove ears engage extraordinary fate frequency gaming gene glory headquarters heritage initiative interviews jean juice landscape logic meets melbourne microsoft objective organisation privacy procedures profits reducing regard representing residence roughly salary scoring script searching sections strip surrounded threatened transferred tube universities walter wisconsin would've writes ambassador ann apps awarded banking breast cant carter chelsea " +
            "chemistry concluded consumption corruption cotton crossed detroit discount dozen engines epic exception exit expand fancy gorgeous grateful heroes holes impression inches indicate input johnny josh knock leather lips luxury lyrics manufacturers masters movements oct operated ought outcome painted poll preferred pulling ranked referring removal rep reporter rio risks rob screaming sept sequence singapore stretch tear tennis terrorist theater ties twelve versions virgin voices wishes wolf absence agricultural asshole ate athletes bears blues boxes bruce bull cameras commonwealth contribute contribution contributions couples delicious deny deserves ease extend fame flood generated genetic glasses impressed indicated instant investors involves kate kills liberty man's maria ministers monitoring occurs passengers photographs principle producers progressive punishment rally rapidly reader representation restaurants reveals roots samples shops sum swing tail texts twin upcoming veterans alert arena arguments aug billy boom boots brave claiming column commit compensation composition computers conservation constitutional crossing defending density di difficulty dropping drops elementary ethnic expenses fleet foster fuckin fundamental gen genius greatly guidance hospitals infection instagram intention iowa jokes knee mechanical nigeria parks participation periods precious pregnancy premium preparing pretend priest prominent proven radical remembered requested residential reward rings robin russell satellite shake shore spots stats struggling substantial teen temperatures transmission trap uniform wildlife wooden ads aggressive anne answered apparent bang blast bones brands centuries communist complaint component connections courage cure del desperate diversity duties encouraged eve faculty feedback fighter frozen guards hiding humanity ian il innovation instruments invest jacket justin legislative listing manual mothers murdered nursing occupied ongoing operator painful pound preparation punch purple railroad registration releases rick romance someone's submitted sufficient survived suspended technologies tissue trailer trends trials ukraine underground versus virtual walks wounded ali amongst announcement arranged arsenal attending attracted biological bite blocked boards burned categories checks chip company's concerning dare database define discrimination disorder distributed districts documentary domain dynamic edited engagement explore favour fewer footage giants grave hamilton implementation indiana investigate jazz jon jonathan laboratory lawrence lincoln literary mask massachusetts midnight minnesota mouse oscar packed piano praise presentation psychology relation restrictions rocket ruin saudi sean sec secrets slave stability steady stones symbol terminal toilet treaty triple unlikely updates vietnam viewed affair agenda bat bow calendar cape collective conversations cooperation craft darkness deeper devil edit enable equity estimates failing finishing fortune gates goodbye graham hardware hillary hurts intellectual invite involvement kentucky madrid mi nuts oregon partly petition phrase physically protecting racial rated regime rivers rounds ruled sa sauce seal separated shield similarly slide stem summit talented throat tiger touched toy visits warriors wisdom accounting alien attacking awkward beast beef candy carrier celebration celebrity certificate cited clay coaching colleagues constructed dated dec default delhi derived dialogue " +
            "disabled distinct drag educated eligible estimate execution existed fifty followers fool framework franchise funded furniture generations guaranteed integrated intelligent interaction jet journalists lifestyle lighting lisa loop mall mp overseas performances philippines polish recommendations recover regarded relax reliable rely remarkable responses ruling sacrifice se sole stopping strategies succeed tables tale targets timing ton volunteers witnesses wore worship worthy acted alarm bass bloody breathing butt characteristics cnn collaboration con consideration counts creates crucial daughters dependent discussions drives dual edinburgh equipped expanded experimental feeding filter galaxy globe grades greece gulf highlights hoped intent involve judgment kennedy knight larry las lmao logo malaysia mature moore nazi netherlands odds peaceful philip photographer pin prevention printing promoting publicly pump repeated replied requests revenge satisfied seeds signals slip spaces spare specialist stocks stranger submit surprising tap thompson threats tourism turkish volunteer acceptable allies attempting auction bonds challenging chaos churches cleveland cm composed concentration copper corp corps counting credits dawn dispute earnings editing everyone's executed firing fits frequent gardens gathered hilarious huh ignored improvements investments isis margin mars maryland mechanism moderate murray oklahoma opera overcome parallel passage pit psychological publications quest radiation shocked sized stroke stunning tanks tokyo topics trains traveling treating tune utility vessel weed wherever acquisition addressed alabama alice angels anime announce autumn backed barry bold borders breathe cameron choosing classical classified clip coaches coins concepts conspiracy controversy convince cooper disappeared eh encounter equality exam examination fails father's federation fi fiscal guardian hd homeless instrument intervention jerry lover mainstream menu missouri mounted mutual nope occasions offense oral panic pays peoples pursue realise refugees removing requirement responded rip ruined scope segment spectrum stays ted terror uh va venture virtually waited warren worn yea ac accompanied adams aids aimed alpha approaches arguing arrangement beliefs boats boundaries brick brooklyn colleges considerable conventional danny des designated dvd emperor employers enormous errors focusing forgive gains garage gathering guidelines handled hosted indians indonesia inquiry inspector jumped khan li lion loaded lonely maintaining measured mercy nevertheless newspapers outer oxygen pipe pissed poem powder powered promises quotes racism ratings reads recovered refers roy rude screw seventh shelter signature sooner spider stewart strikes suggesting suits toys tracking tribute trigger vary venue wages wells wheels ye abc abortion accuracy albert applying artificial belongs beneath bitcoin bullet burns carl celebrated consistently conversion copyright counties democrat deposit destination dirt diverse divine emails er exclusively export fastest formerly functional gather grandfather habit harvard indicates isolated jealous knocked landed laughed laura lazy mama marshall mitchell modified municipal naval neighbors nelson neutral noble oldest pat picks poland popularity professionals pussy reactions relate robot sacred securities shoe speakers springs spy steven suggestions supplied susan suspension terrorism terry toxic treasury tunnel unions upgrade warrant wider " +
            "wound aaron actively afghanistan ai applies arrangements asset assuming backing baker barcelona blessed brazilian brush burden campbell carries casual certified charter chef city's civilian coalition cock complain complaints controversial denver describing differently directions discipline discussing disgusting dj dominant earning emma essay expense explaining furthermore graphic greg healing hiring hosts implemented instantly invasion jacob jumping laptop legendary leo maker margaret mario opponents outdoor palm parker photograph pole pub quarters queensland rangers ranks reception recipe regulatory reviewed rolls rubber secured serial settings shed snake sponsored stealing strict subsequently substance suggestion switzerland syndrome tasks trips ultra unexpected usage utah worlds accidentally affordable amateur appeals argentina baltimore batman bearing beats bin biology bobby briefly canal cancelled charlotte cheaper christopher climb com competing completion cruise custody delete demonstrated departure developers developments dig eagles employer evans explosion fever fluid folk generate gop handsome ho holidays hotels imagination integration integrity interpretation leaf legitimate lightning loads longest magical mills motivation nasty oliver outfit pension permit perry plates pleasant portrait productive reminds reserves ron safely shirts shorter slight socialist streaming sue targeted tension thailand theories touching transactions twist ugh unemployment unity useless viewers winds woke wtf abilities advocate aims arc backup beaten bitter blown branches campaigns chips cia clever clinic closest collections continuous converted correctly creator creatures criteria declined detective difficulties disability dish douglas du duck egyptian ep evaluation excess farming fence fifa fighters flights forcing forming franklin fred gradually gravity habits hawaii highlight holder hood hung identical imperial investigations jose ken legally lied listened males manufacturer meters nail nasa negotiations nonsense ontario operational orleans owns phoenix playoffs poet quoted relating repeatedly robinson rolled scientist sink skip slavery snap sorts souls stole swedish swim swiss tennessee transaction transformation veteran vulnerable wealthy additionally amy attract barbara beta blowing bored bronze bug caring catching cave cheating chronic cleared communicate convicted cultures dealt delayed demonstrate departments depend developer diagnosis dismissed distinguished dose eighth experiments fa flesh flip forty generous germans hated hr implement incorporated influenced jerusalem kidding laser loyal marijuana md mentally missions occupation opponent paintings patch patience pic pointing pollution precisely prisoner privilege proposals protests punk radar regards relatives resist solely stepped striking terrorists th tourist transit trucks trusted vessels villa volumes websites wireless wondered wrap wright yoga adopt airlines alaska albums america's anytime bacteria beings beside blade boot bottles bucks bulk camps cargo census christianity coastal coin colored commentary confusion congressional corn cried customs dealer deemed destiny distant electronics emerging emotion emphasis ethics excitement exploration fights filling filming glasgow graphics helen humor insight invested it'd jennifer lit louisiana mar marie meals mississippi nerve netflix nightmare operators overnight partially participating pie platforms populations poster pr practically " +
            "preserve produces qualify raid ram ranging ranking receives respective restricted routes samuel sandy scenario sheep situated slaves sony spotted spreading stanley sustainable sustained taxi themes threatening tobacco trace trapped turner uncomfortable wasted weakness widespread xbox accepting accessible acknowledge advised advisory animation assignment balanced bare basement bases battles bias birmingham bits cancel carpet ceiling cherry chill classification clue codes cole collapse collecting compound conscious consecutive contents costume craig deleted devoted didnt displayed dominated earl endless escaped examine floating garbage gospel grain grid grows heating identification knees lap lions liver metro metropolitan mines mixture nominated oak parliamentary patent perception physician portland proceed proceedings pupils reserved restore rifle rival rs runner sadly sc she'd she'll shoulders significance sits sizes slept soap spray stored stressed structural suite tbh tropical ukrainian unnecessary verse victor vintage warned watson acres adapted adoption anonymous antonio approaching artistic attendance aviation barrel beds beloved bless boxing celebrating charging chemicals chuck cinema colonial comics compliance contrary controlling corporations couch country's crush dam decrease defeated diabetes dressing expanding fears fires genre gentle grammar hiv idk illustrated invented jake jam jamie jessica keith kent layers lease lens licensed loyalty madison magnetic metres monsters mysterious notion partial piss placing propaganda rat reflection reminded resolve revolutionary scandal shine si simultaneously substitute surveillance tactics testimony thai treasure trophy tweet tyler underlying unfair villages von wa acceptance accidents affects annually apologize appreciated approached arriving ash aunt benjamin blake bubble buyers casino charts clouds connecting counsel creature deadly decides der desired determination embrace emerged exhibit flew gentleman gm halloween hammer hitler hosting icon imposed indigenous infinite installation inter interactions introducing iranian kicking laying legislature liability maine makers manhattan marathon marvel michelle moreover mps neil organisations ours parade paradise perceived pics planes politician preliminary premiere presidency reaches react realistic remarks retain roberts rocky russians saints satisfaction scratch shade sheets sheriff shy sometime spirits sporting strictly sunshine teens thou tier tommy travelling vancouver vocal warrior woman's worries yield accomplished admission adventures aka appearing bacon barrier belgium believing blacks bombs burst caps casting cattle cc classroom collins colours compromise convenient costa criminals crop earthquake elderly eliminate embarrassing farmer finest grants harbor harvey hates incidents inform ion jeremy lesbian lovers lt mathematics medication minded morris norway par podcast portfolio productivity promoted protocol quietly rachel replacing responsibilities salad scholarship screening sends smiling soup southeast stake stating strain suspected swift tackle tigers timeline torture traded translated tricks twins urgent vegetables vertical violation wallet welsh workshop wrapped aboard abstract accent addiction associates awake beam beans binding blank buffalo cbs commons conservatives contacts conviction corrupt cow curve depressed deserved dining disorders duration eddie emily encouraging farms fifteen flows ga genes graduated " +
            "grandmother harsh heights horn hurry immune inflation ingredients inspection install instruction intensity inventory investigated invitation judicial justify kyle lakes lean lecture libraries logical mason meaningful migration missile motivated muscles nancy norman northwest nurses organ patrol pearl peer pepper pig pile plug provision releasing requiring revised rod scream stairs staring statistical sticks strangers succeeded sweat switched syrian tattoo teenage thunder tours tragedy trauma vincent wrestling zoo accordance acquire activist activists addresses alike applicable arrow availability aw ba bend boundary breach cabin cage chancellor cheers circles closet combine companion comparing consciousness consultant controller corresponding courtesy cuba damages demanding disc dishes dozens eagle eaten embassy engaging fascinating financing fitted flexible gaining gentlemen goodness guilt haven helicopter homework households hp iconic infected keen kenya lesser liberals lip mandatory manufactured mechanics mere miracle mt mud murphy nathan observation operates owe permitted phenomenon pittsburgh playoff precise profession prospect protective providers publisher putin reportedly retreat rookie sandwich seeks sentences separation sexually ski skilled sterling stuart surgeon theft um understands valve visa washing adjacent agreements appreciation arabia athletic authorized banner beijing blew blocking brad caribbean charm chasing climbing colony complaining cookies cruel curriculum deadline deer delta demanded dive divide easter electoral eleven entity excessive exercises feminist governing ham heal interface ios jewelry journalism juan julia jungle linear mg occasional oriented pete pilots prayers predicted pressed preventing prof provisions pursuit rap reflected reminder restored resume rev richmond ridge samsung scholars sealed sounded sri streams strongest tends tribe unfortunate variable victorian worrying xi zones ace adjusted alternate arrives artwork ashley athlete attraction babe bankruptcy canon capabilities cared catherine chains closure cognitive competitors connecticut convert cooked ct cups deciding defender dental diplomatic divisions drum editorial enabled entertaining est establishing eternal freeze generic grandma grip handful happily harmony hmm humble hurting hybrid intentions investing keyboard lasting locally loses mild minimal mixing molecular nearest neighbor noon nowadays openly overview pairs palestinian parish pathetic poems possibilities potato potter preference promising proportion purchases rage rd reflects respected restoration selfish sergeant silk stamp throne thy urge voter warner wasting witch advantages ally archives array assisted backs belly booth breakdown bridges brutal calculated cam centres chapters citizenship civilians cliff conflicts consensus cycling declaration dennis derby distinction donations dragons draws examined facial faithful fatal fig fitting genuinely hardest holland honored hunger hurricane implications import innovative ipad jurisdiction laughter lemon les lifted loading lung matching mighty monetary novels nutrition ore os outcomes outta pine polls poorly portugal pose pour proteins provider publish purely ralph rental resolved rewards sang seemingly senators severely shark shocking southwest ss studios survivors tales technically titled traditions unlimited washed watches advise anxious appearances bee bombing cafe carlos challenged cigarettes colin consisting cult dairy dakota " +
            "darling delighted delivering destroying diary disagree disappear drill earliest edges entries euro evolved exports fixing fl flags flies forecast fr governance heated hug importantly indicating indoor influential intend invisible jeans jets julie karen lasted lawsuit leak lighter lucas marcus mentions meter mice musicians olive passionate potatoes prevented receiver recommendation riot rogers roster safer sells sentenced servant setup should've skull slot smash statue surprisingly surrender suspicious team's teenager tender thoroughly todd treatments tweeted vacuum variations vi where's wi wont acknowledged advances agrees allegations anticipated approve architect basin beneficial bleeding breed breeding bride broadway bros bud butler careers cartoon celebrities chick coke comparable confirmation console contractor contributing diameter dubai dublin dump duo dynamics elephant enhanced essays exhausted fabric fabulous fairy fathers focuses fold freak frustrated gambling gently glorious grief harrison historically hub hughes inevitable investigating kg labels lacking laughs layout lined lodge lords merchant merit micro myth nintendo objectives obsessed organised overwhelming pale particles pastor penalties permanently pets pockets poison predict presenting presidents pressing prints provincial raped realised rebel repairs rotation separately shaking shaw societies solved starring struggles subtle tastes throws toll tooth torn tragic trainer transformed unbelievable underneath variation viewing viral warehouse wears widow wives adjust administrator affecting allied altogether animated answering assess assumption assured austria avoided avoiding basket beard bio blanket brains bucket burger capability charming chiefs commented computing concentrate conducting consequence continent cookie cruz curse displays drain emissions ethical excellence flame forests freely fruits grabbed graduation hint horizon hostile imagined inhabitants ink inn intel kicks legends lo lucy magazines matrix measuring miserable momentum monkey montreal motorcycle nationwide nest newcastle nicely ninth nomination notable obligation optical outlook penny petty phd ports preserved programmes prospects publishers quantity quantum rainbow rebels recognised reed reign responding retained rises saves scan scare sectors shorts span specialized spencer submission sunny supporter te testament toe tops tremendous valued wounds ab accommodation achievements addressing adorable allegedly ambulance ar ashamed assure bailey ballot batteries blessing btw cemetery chambers cheat cheer chile cigarette compact completing consulting cooling corners could've deficit demo demon demonstration detected detection doll donated elaborate elder encountered expertise exploring fc fiber filmed fried grocery guided guinea halfway happier heels holmes hull independently indication insisted instances intensive interactive intimate laundry lbs lifting linda martial nigerian northeast observe packing panels password pokemon politically presumably pretending priorities pronounced prosecution proves pulse purchasing qualities queens rational realm reforms revenues rides ripped rope shadows shout sierra smartphone specified spectacular stan streak subscription switching technological temporarily tolerance tourists traditionally traveled treats unhappy whites yup accomplish adequate alter apology arkansas attributed beg belonging booked bout bowling brass buzz clarke comeback cos crops declare designers " +
            "detect diagnosed diesel dimensions dip disturbing doesnt dot dresses dylan effectiveness eliminated ellen embarrassed exceptional filing fled foul frankly freezing graph hack hannah hatred ignorant influences interact judging knights lamp limitations majesty measurement measurements median medieval milan mobility montana murders nc ne nyc omg orientation oven owen passport penis pills planets proceeds rabbit raises ranges rats retire rhythm ruth savage servers shook shooter siblings slim someday sophisticated spam speeds stack stance state's static subway supportive surgical symbols tablet tent thesis tide travels wallace warfare warming week's weekends withdraw withdrawal youngest aging airline alternatives anyways argues audit authentic ave backwards bi blonde blows bolt brooks bugs bust clearing clips collar columbus comply cope counted crashed creepy cum denmark divorced donate drawings dried ebay echo editors edwards emotionally enhance experiencing extending finale flavor floors freaking gloves harper hart ignorance ignoring immigrant induced inspiring intermediate invention ip jesse joins joking lgbt likewise lineup logan magnificent mathematical meantime nails nevada newest nonetheless nut o'clock opposing origins orlando person's physicians pipeline placement planted pricing pt puerto questioning recreation renewed resigned rt shallow shanghai shitty singh sins sketch smells soda spite sponsor strengthen strings sunset taiwan thanksgiving thee thermal trades transform witnessed workplace yelling yorkshire achieving aliens amsterdam analyst arabic arctic assists bennett bristol burnt buyer calories cannabis cease championships chapel cloth conferences considers container cowboys crushed deployed differ dimensional eager elect elevated essence executives family's flames fork fur gps harold harvest headline hudson hype identifying impacts insist jo junk kenny kidney king's ladder lloyd lobby marc mechanisms mineral mob modest motors mph navigation nicholas orbit paragraph passive peninsula phillips pill pork portuguese profitable provinces ranch rays reasonably reject remainder schemes screens seized semester sentiment servants shipped socks sp sr suited supplement surviving thereby threshold til tin tires tribal tribes trunk uncertainty vampire varied verdict abandon accommodate accordingly aesthetic algorithm altered anchor angela apr arch associations au audiences axis badge bernard bizarre bounce broadcasting bs bullets buses cannon carol carriers chairs cleaned complexity confusing consultation continental convenience deliberately diamonds diana dictionary dignity dimension disappointing diving doug duncan ego enthusiasm environments equation extract favorites ferry fisher flexibility flowing fm fridge functioning fusion gauge goat graduates gut heck helmet holders ideology idiots inclusion initiatives innings insects instructor isolation ive justified keeper lamb liar machinery mansion mega mercury namely nbc needing nerves nhl obama's observations ordering palmer paths peers pending platinum possess praised premises probability ps questioned refuses resignation rider ritual ruins shelf slam stakes starter sticking subscribe superman surfaces ta territories tire tl towers transfers utterly voltage warn width workout aa abu activated adaptation advisor aluminum apartments attitudes attorneys bail barriers belonged bradley brandon broader buck cal caroline characterized civilization congrats contractors creativity dealers " +
            "delicate den derek desires disappointment disk enters evaluate formally frames goddess gov hampshire harassment hats hugh insert joan lebanon leeds legit leonard liquor loser malcolm massage matched messed milwaukee musician nato nephew notably orchestra oz packages pad pakistani participated precision preservation priests privately prizes pulls qualifying reasoning relaxed reporters roses rumors sail salmon secretly seller sen seo sheer shifts simpson smallest specially stark struggled sympathy tan teenagers theoretical thumb timber transparent travis trump's tweets tx upside urged visitor vitamin void voluntary wheat whip wipe wolves wrist abused acute admiral amanda arnold arrange banana behave betting blair bo borrow camping capitol celtic chan chin civic clerk conclusions considerably contacted cottage coup criticized crude dash decreased defended demons deposits disclosure disposal distinctive documented donation dragged drone else's encounters ensuring enterprises escort exams firmly flour gdp geneva hindu holdings indie indirect inspire institutional interim interviewed java jefferson jerk karl kindly kindness leaked locals lottery magnitude mc minus nhs noting nude organs outlet outlets parameters pause pledge portal prescription protesters proving publicity punished puppy recruitment screwed shades shakespeare silicon slice spelling spurs subscribers surveys survivor telegraph tits vaccine vinyl westminster wished wonders accurately adelaide affiliate alfred asylum barn bent bernie brussels cathedral centered child's clause cluster complained compounds consistency cr cracked cylinder dancer deaf debts denial digging dock entrepreneur evident expectation expedition expressing extends facilitate failures feat fossil founding freight generating goddamn guides honesty inappropriate infant initiated injection instrumental insult interference interstate julian launching liking linux luis mates mediterranean nation's neat negotiate neo nicole obligations offset outbreak pal palestine perfection pigs pirates posters practicing praying probe prohibited projected propose quarterly recipes recruiting refusing rehabilitation reid remix resistant reynolds riders robots rockets roller sailing shapes skinny slipped sneak solving sore spark speculation steep stevens straw successor targeting triggered troubles uncertain upload vector violations weigh whatsoever wicked abraham absent acoustic adapt ancestors archive atomic bean bicycle bryan bump buttons cart circus claire cocaine cohen colleague compelling compiled complications construct cord crowded cyber dale debates defendant delays dense desperately doctrine expose financially freshman furious gameplay geography gig government's habitat harbour hazard hydrogen implies intact intake irrelevant jaw jin kitty lauren lawn manufacture martha medals mercedes mistaken moses nashville nebraska needle ol olds organize ottawa oval pity pond porter portions prey prophet raymond recalled reduces referendum refugee regulated rounded ruby rushed sanders satisfy scales seasonal segments sensible sequel shifted shifting shining slower spinning stanford stepping teammates touches township travelled twisted usb vienna wade whale writings admire af amber ankle armor autism bachelor berry billions brady brisbane bulls bullying capitalism caution certification characteristic clan clash columns compatible concerts condemned configuration continuously convincing coupled curiosity delight determining entities " +
            "exceptions explosive flooding fortunate fortunately foundations frontier frustrating frustration geographic glenn grande grasp handy hardcore harmful headache hers hispanic incentive inclusive infections jackie joel kissing lanes licence lungs madness mandate manga memorable merger minorities nj occurring organizing performs ph po poker portable priced quebec randomly rankings realizing resign revealing rico robbery rub runners sally scattered scout searched sexuality shouting slap steak succession superintendent suspicion sweep tactical talents therapist thereafter thorough tuition tumor usd variables varying wholesale wwe administered affiliated apples architectural artillery assembled bangladesh barack beaches bees boarding bothered canvas canyon casey cheek chen cincinnati circular circulation clearance closes coincidence comedian commands commissioned concentrated conscience cooler countless curry dame deceased dedication defining detention disputes drake employ enforce explicit explicitly eyed florence flu forbidden fraction girl's hes infantry integral investor janet judged katie kidnapped lectures lightly linking maintains marble maritime melt modes monica mumbai nominee oath offence packaging patriots pee pillow pirate polar prediction preview processed pursuing puzzle rapper rebecca reconstruction renowned revelation sara scholar sharks shoots skirt socially spa spike sprint stir stuffed substantially suburbs superb supposedly tab tendency that'll theirs toast toes touchdown traits trek tricky triumph uber underwear unto viable waist welcomed wit wreck absurd accessories adrian advocates ag ambitious amid annoyed appealing appointments assumptions ballet bargain binary blend blogs brake builds businessman cab ch chi col collision colombia compassion consumed corrected correction cough cousins critic czech defenders denying depot distress documentation doubts dramatically drank dudes eats elegant elevator ellis exchanges excuses execute factories feast finland frederick friend's frost goin herald hike hollow homeland how's imported ing internationally iraqi itunes kane kissed lame licensing lily limiting locker mainland marking meditation messenger metals missiles munich norwegian pencil philosophical pierre pipes plasma plea punish purse quarterback reagan ref relieved replies reservation rhetoric rivals rushing salvation sanctions secular sensitivity shane sigh sixteen sovereign specifications spends spouse stat supervisor synthetic teaches tense terrifying toyota tracked traders troy varieties vegan waking walmart wang wilderness admits adviser aggregate anal anatomy annie announces applicants automobile barnes breasts cement chess citing colonies composite consequently consist councils cox curtis decorated delegates dreaming dull enables fare fashioned feared float generator grind grinding grove guessing gum hobby hunters idol illusion incorrect jun junction lance leap locate locks lou lynch manages masses medicare modeling motive nazis neighbourhood networking newer newton oppose optimal other's overtime packs permits playstation pops postal predictions prep president's profound prosecutor rebellion recipient refund remembering rescued risky robust scam sci sep shareholders sided simulation sober spice squeeze storms supervision suspects swap swept terrain terrified themed threaten thrilled towel trio tubes unconscious und varies vegetable verified vibe virtue wifi wishing workforce zombie acre airports alot amen andrews " +
            "arise ashes automotive battlefield begging berkeley bloom bore bundle butterfly buys casualties catches chad clown committees conjunction costly cows cries cuban cycles darker davies descent desktop dial directory disabilities discharge discusses dodge downs drilling drums elimination enjoys es espn ginger governors guild halt han henderson ibm imaging implied impress inability incoming isaac jar kay lb leicester liam litigation mentor merchandise minerals miners monk neighborhoods ni noah norm obtaining occupy offended orthodox overhead pac painter party's perth pierce pistol printer prone raiders readily reflecting regiment remembers reunion revival sanctuary satan satisfying seas securing sensors seoul shells siege sixty sleeve sonic soundtrack speeches spine steering substances sullivan sustain tenure texture thankful translate treasurer triangle unclear upgraded venezuela venice vladimir wizard yankees absorbed admin affection airplane altitude athens attributes baked baking beautifully betty biblical bmw boo cardiff collapsed coloured competent countryside cracking crane debris delegation demographic descriptions donor easiest educate enabling enrolled enrollment essex exceed excluding expressions fierce forgetting gabriel garlic gaza gratitude hail heroin honda hooked illustration impose indicator inequality ins interpreted jamaica joey joshua journals leisure lend lengths leon lounge luckily manuscript marco marines mint molecules montgomery notification nova oakland outline pasta pi polite productions professors quicker randy receipt recognise reliability researcher retailers reviewing romans runway sculpture senses sensor seth sharon showcase smoked su subsidiary tampa tenth theology topped trails underwater uploaded velocity venues wax wikipedia winston yay yu accountability aerial albeit alcoholic amazed ambition ammunition anthem architects automated bake batch borrowed carson catalog catalogue charitable christine clicking club's collector compliment consisted continually coordinator damaging danish def deployment drafted enjoyable exotic exterior feminine firearms fountain fury gb genocide glance glow hay headlines hebrew hometown humanitarian hungary idaho immunity implementing inherited killers labeled lebron liberation likelihood lone massacre meme mitch mod nationalist nationals necessity nickname nixon observer offshore optional papa parked paste pioneer plaza prescribed pressures prosperity recreational reds refuge religions renewable richardson ricky rode ronald sack settlements sheffield shortage skies smarter smiles sophie sphere sponsors stamps stare suburban sung suppliers tablets terribly territorial thirds thriller toss transgender troubled turtle ur verbal violated vocals wool yang accountable advocacy aftermath aggression analyzed angles arguably armies armstrong assessed attractions balloon beers bells blamed blunt boobs bosses brakes brigade bulgaria burial canceled cardinal champ champagne cheated china's chorus chrome clarity classics cleaner combining conclude confidential coordination cracks cs dancers delaware directing discretion ditch dome dope drought ducks dumped elevation entrepreneurs epa esteem eva explored fe finances finishes fog framed fucks gesture ghana gibson gif gilbert gosh griffin historian horizontal hospitality hostage hottest individually inevitably jeffrey kenneth lad lakers lasts leagues leslie listings literacy marriages mcdonald's migrants mins misleading moisture monument " +
            "mortality ng notices obsession opt particle peanut penn persistent personalities petroleum pharmaceutical progression quinn ra rack rebuild recordings rejection relaxing reservoir respects riley scrap sebastian sensation shaft shepherd shuttle slope snack sounding specialists spotlight stabbed stern stiff striker sudan sued sums sworn tel terrific theres titans tomatoes tory trafficking transparency trinity unemployed unite unlock vault vet vince wagon walt withdrawn accessed adverse aiming allah alumni ana awhile aye bastard behaviors bikes biography br broker browser bury cellular cocktail cod conditioning consuming contracted costumes counseling crews cubs cuz dangers designing destructive develops dislike doubled doubles economies embedded emerge excluded expects farewell feeds fist fond foolish frog fry garcia gifted hacking hawks heir highlighted holocaust homer hon hopkins imprisonment indonesian irs isnt jenny ji lacks landlord landmark lanka launches leaning liable life's memphis midst misery module mommy monroe mosque moss museums mvp nursery obamacare onion perspectives peru phrases plague plains positively powell prevents profiles pursued raids recruit resting rex rogue roosevelt salaries sd seated sharply showers sincerely sings solidarity specialty supernatural surprises td tens thirteen tomb touring traces trademark trim umbrella utilities voyage weaker willie yields abbey accepts adjustment andrea assignments attachment baron beatles belfast blah blaming bomber bt bunny candle carved choir clutch coconut committing comprising confession consume corridor credibility credited critically dem distracted dm dolphins estates ferguson ferrari filters fools fourteen fu geometry gf ghosts gossip gp grandparents group's haul header headphones highways holly immense imports incentives interfere intersection investigators juvenile karma ki knocking kurt leaks leverage lil lining luther manila mankind mapping masks med metric militia naming ncaa night's nike node obstacles opener overwhelmed performers pg pl pointless poles preferences prompted proximity qualification qualifications ranger rendered rented reversed robbed sadness scenarios selective seniors sf shiny socialism son's sour spoon stressful stretched sucking teddy tenants terrace thief transported tribunal undoubtedly uniforms verify villain whats whistle wife's workshops yale yearly yemen abusive alley announcing appetite backyard beth beverly bids billboard blades boris bully burke cables calculate calculations chicks conceived consult crashes crowds cunt damned dissolved distinguish dominate dynasty economist endorsed europeans examining extensively fda festivals forehead foreigners forgiveness gem glen graves gregory haunted hayes heather hiking hypothesis illegally illustrations inclined informal jew learnt lending marker marsh marshal maturity maya messy mia minneapolis molly morrison mtv muhammad neighboring neighbours ninja optimistic outlined owl parenting peaks pharmacy pools preparations problematic proceeded processor promotional pros prospective psychiatric regulate renaissance repeal reuters riots roast robertson rubbish saga salon seventeen shields sliding sodium surplus swallow systematic theaters transmitted tuned unacceptable unaware uncommon underway unified unstable upstairs vague wee woo xd zip abs abundance advancing ahh alberta ant antique autonomy baptist behavioral biden booking breeze brett browns canadians carnival commodity congressman " +
            "containers cooperative coral correlation correspondent coupon covid crosses curtain curves defines delivers demonstrates dentist dodgers dough dug endangered envelope exhibited fade fatigue fellowship fictional fragile fringe fulfill gaps granite greens handbook hardy honors india's insights instinct inviting irony ivan joyce judgement judiciary jumps lads legion lethal lime lively logistics lowered lynn maid manning manuel maple mickey midfielder mindset mistress moms mon monkeys morality mortal mounting nonprofit nsa oils operative outs owed panama patches pickup portraits pouring prestigious prompt quantities radius referee relay rig risen rows sacramento scroll searches sh smiled snacks snakes sovereignty strips stunt subjected sucked sunlight surf symbolic sync taxpayer tempted thrust trevor trilogy url weights wheelchair whore wiped yahoo youre yourselves accompanying accusations acids administrators aired allowance andre apologies arbitrary atm autonomous averaged bait bark bets blogger bra brighton brotherhood buddhist builder cakes carriage celebrations censorship cf cl clarify climbed comp compilation composer comprises constitute correspondence cowboy defendants desirable devastating diagram dismiss editions erected explorer farther favorable feminism flaws forums freed galleries gasoline genesis geographical governed governmental grandson guy's halls handles heavier herbert hints husband's incomplete incorporate interrupted ivory kerry kirk lang lengthy levy lp manipulation merchants misses mlb mock necklace niche nina o'brien obscure ot para peterson popped porch portrayed possessed princeton proposition railways readings recession richards rim seals secondly sequences settling sherman spinal spiral spit splash stretching successive superhero taxpayers therapeutic threads ti timely tomato tub ufc undergraduate undertaken uranium utter vietnamese volleyball walsh wires yell advertisement analysts analyze atmospheric bangkok batting bb bitches bracket branded bryant cairo cardiac catholics commanding confirms confronted crashing crawford creep daylight dee dems devon disclose doe donna elbow encourages enthusiastic envy establishments exile exploitation felix futures gel genetics goose grill grounded hating heel heroic hut inmates instructed ira jenkins johns knives louisville malaysian margins marina mat melissa milton miranda ml monopoly nash nationally nobel norfolk outrage owning pains paperwork pdf pitched poets poisoning promptly que rains recovering renewal repeating rifles robbie ruler school's screams sellers sights sincere skating skiing slaughter smashed sox sperm spill steadily stripped supplier swamp swan switches synthesis tasty tattoos teammate testify tolerate tournaments travelers treason trustees typing urine vanilla vermont vic vii violet weighing wendy activation afghan afterward agreeing ahmed allocated appealed applause bald barrels boil borough boyd bp breakthrough calif ce charities cheering chooses churchill combinations commenting competitions cone connects convey critique crushing curved cyrus decay declining depressing dessert destinations diagnostic diane differential discourse distances dominance donors downloaded earth's economically entertain evaluated exploit fireworks flown floyd founders freeman game's gandhi gateway ge guarantees humidity humour imagery imply indicators inherent inland inning innocence investigator isle ivy justification ka katherine lego licenses livestock liz llc mafia " +
            "manners merry mick missionary nationalism naughty nepal newman notified notorious obey olivia organizational outfits outright overly oversight panthers persian phases photographers polling popping prisons prototype pumpkin pumps punched ramp rand reactor reef refined refreshing refusal reinforced remedies reset sage shave sickness simpler sinking slots sorted sq staged startup statute stems straightforward strengths suffers superstar telecommunications thieves thoughtful thru tissues toddler utilized vicious victories vikings vodka vr wholly zoom accidental accounted addicted adjustments apollo archbishop assassination athletics basics bats belgian bibliography bot broadly calcium calvin candles capita certainty cheeks chickens christina citation clues collectively commercials commissions compression comprised confess confined congregation consolidated coordinate coordinates cube dana declaring decoration decree definitions deliberate despair discovering dividend dragging drift dye eden educators electron endure enzyme evolutionary exhibits extensions fellows fragments fraser fuels geological globally grams guru hacked hans hatch hindi historians hm hormone inadequate indianapolis infinity intentionally joints kilometers labs lace libya losers louder maiden marching marketplace membrane messing metallic methodology modifications monitors murderer nap nickel niece nm nominations numbered offerings overlooked pardon partnerships persuade pier poured practiced predecessor premise quiz rainfall recipients reckless redemption relates relied remedy replay revision rooted scent slate spells stimulus strengthening structured sunrise surge tagged tags tapes tee testified timothy token tornado tracy tunes tunnels twilight unprecedented vagina verses vocabulary wellington whoa willingness woody worthless yacht aberdeen absorb accompany accord advancement albany algorithms alt alternatively anglo archer asap assurance barber bash battalion bidding boycott bricks bruno buddies bulgarian carpenter ceased chester coding competitor creators cuisine detained dioxide dolls doom dubbed ea eclipse eighteen eleanor elephants enjoyment exhaust expired flee forbes forwards fries fundraising gal glimpse hahaha hawk healthier homemade honorable infectious inferior injustice inquiries insulin interpret intro jackets jill kindle lid lindsay logs manor masterpiece melody memo mic mirrors mom's myanmar narrator nate nets nsw obesity partisan planting pony posed possessions privileged prolonged promo protestant pumping pupil qb recruited reliance relies reluctant relying respiratory retention rewarded ribbon rochester rodgers roommate rotten sands schedules selecting shah shawn shotgun singers snapped sofa solomon southampton spoil spoiled stephanie submarine suburb surgeons sympathetic taxation temper undergo venus weighed wu acquiring additions admitting afl aligned allan altar amp arrows atlas austrian automation awe balancing banning bishops boeing broncos builders burton caesar canada's cans carroll cavalry clara coffin collectors colorful combo communism conductor confront constraints crow dad's davidson decisive decorative definitive disclosed displaced disturbed diy doin epidemic eternity eugene evolve explode extraction fatty filthy fletcher flush font freestyle glue grandpa hairy homicide horns ie inheritance introduces ironic lacked lin luggage lyon madame maggie marion mel melting messaging microwave midwest minimize modi morocco natalie ops organisms " +
            "originated ounce pablo peel pensions performer picnic pins practitioners predominantly primitive providence psychic psychologist puppet reproductive requesting responds restrict retiring retrieved ribs righteous rivalry rosa royalty sandra sausage seize sim skeleton spicy sticky sting sufficiently thankfully thrones tick traced trent trusts tutorial twentieth unpleasant unrelated ussr vacant vent vicinity wan wandering wardrobe warmth weaknesses wines wired amendments analyses asses assessments assisting australia's axe backgrounds baldwin belle bf bites bombers bonuses bred brexit bubbles buddha bulletin capitalist cautious clinics commitments companions comparisons constable cooperate coordinated copied counselor cp curb dances darren deeds destined detached devils discounts distribute dong edgar efficiently eliminating elliott encouragement enforced evan explosives faction fascist feathers fixtures flooded fuller gamble goalkeeper grandchildren gt guardians harmless hearings hesitate hid hips hopeful horny hungarian hygiene iceland imaginary imprisoned inconsistent int iso jared johnston judy kindergarten latino lopez loudly master's mechanic megan mls modify neglect northwestern nz offenders oppression patriotic phillip pictured pitcher playground populated poses positioned prejudice preston probable probation projection promotes pumped rails raven receptor rehab remake rendering reproduction res reservations rey rhode shrimp similarities skins slopes spelled spokesman springfield stained stall starving strap subjective surround surroundings sweeping swinging tearing traumatic trillion tucker vatican vendor watts yr abbott aboriginal academics adopting alignment allergic allison amended apparatus assumes avengers backpack balcony banker bliss bodily buffer calgary chapman chopped collaborative commenced compensate compromised constructive conventions cosmic crystals daisy daughter's definite demonstrations departed depths developmental disco distraction dom dorothy doses drawer driver's drones durham ecological ecosystem elvis euros exclude exempt exposing faint fertility ff fines finn floods flynn foam folded foremost forge greenhouse hears hierarchy ideals identities installations invalid jade jointly jung kits lancaster lightweight lowering mb melted metabolism neglected negotiated negotiating negotiation newborn newport nodes notch omega onions packers paired parental parody parole participant penguin phantom photoshop pitt precedent prevalent prom promotions python qatar questionable queue quo regrets render respondents retaining romania sailor seventy shouted show's simmons sims slides sociology somerset soo specify splitting stab supermarket sweater tenant tensions thomson tortured traction tractor trout turnover uganda university's unwanted upgrades valentine's variant vegetarian vernon visibility warnings wherein whiskey worms wyoming aaa abundant africans alexandria algebra analytics antenna attribute audition bankers biting fleeing footmen footman willingly evacuation scum trinidad couldnt shouldnt wouldnt havent hasnt arent wasnt werent aint sorta damnit greyhound demise " +
            "undetected "
        ).split(' ').filter { it.isNotEmpty() }.toSet()

    private val WORDS: Set<String> = (
        "the of and a an in is it you that he was for on are as with his they i at be this have " +
            "from or one had by word but not what all were we when your can said there use each which " +
            "she do how their if will up other about out many then them these so some her would make " +
            "like him into time has look two more write go see number no way could people my than " +
            "first water been call who oil its now find long down day did get come made may part " +
            "over new sound take only little work know place year live me back give most very after " +
            "thing our just name good sentence man think say great where help through much before " +
            "line right too mean old any same tell boy follow came want show also around form three " +
            "small set put end does another well large must big even such because turn here why ask " +
            "went men read need land different home us move try kind hand picture again change off " +
            "play spell air away animal house point page letter mother answer found study still learn " +
            "should world high every near add food between own below country plant last school father " +
            "keep tree never start city earth eye light thought head under story saw left few while " +
            "along might close something seem next hard open example begin life always those both " +
            "paper together got group often run don't i'm you're he's she's it's we're they're " +
            "demon king feast begins begin madness takes root human hearts heart everything think " +
            "dies die dead death kill killed killing blood sword blade master young lord lady god " +
            "gods heaven hell world power strength strong weak warrior martial sect clan family " +
            "brother sister mother father son daughter friend enemy battle fight war army soldier " +
            "captain general emperor prince princess queen royal palace kingdom empire hunter guild " +
            "mana magic spell skill level system quest dungeon monster beast dragon spirit soul body " +
            "mind eye eyes hand hands face voice sound silence dark darkness light shadow fire flame " +
            "water earth wind thunder ice poison cure heal wound pain fear anger rage hate love " +
            "hope dream night day morning sky ground mountain river forest village town city gate " +
            "door room hall throne crown treasure secret truth lie lies promise revenge betray " +
            "protect save rescue escape attack defend strike punch kick slash pierce break broken " +
            "fall fallen rise risen stand stood sit walk walked run ran come came go gone leave " +
            "left return returned arrive arrived wait waited stop stopped look looked watch watched " +
            "see saw hear heard speak spoke talk talked shout shouted scream screamed whisper " +
            "laugh laughed smile smiled cry cried tears please sorry thank thanks yes no okay " +
            "right wrong true false sure maybe perhaps really actually finally suddenly slowly " +
            "quickly quietly loudly together alone again once twice never always ever still already " +
            "yet soon now then today tomorrow yesterday here there where when why how what who whom " +
            "whose which this that these those mine yours ours theirs myself yourself himself " +
            "herself itself ourselves themselves someone anyone everyone nobody somebody anybody " +
            "everybody nothing something anything everything another other others same different " +
            "first second third last next previous new old young big small large little huge tiny " +
            "long short tall high low deep shallow wide narrow thick thin heavy light hard soft " +
            "rough smooth sharp dull bright dim loud quiet hot cold warm cool wet dry clean dirty " +
            "full empty open closed free busy ready able unable willing afraid angry happy sad " +
            "glad sorry proud ashamed surprised shocked amazed terrified furious jealous lonely " +
            "hungry thirsty tired sick healthy alive asleep awake silent serious funny strange " +
            "normal special ordinary common rare precious worthless useful useless dangerous safe " +
            "deadly fatal mortal immortal eternal infinite absolute perfect complete incomplete " +
            "chapter episode part volume page pages title author artist translator scan scans " +
            "feast banquet festival celebration ritual ceremony sacrifice offering prayer curse " +
            "blessing fate destiny prophecy legend myth ancient sacred holy divine evil wicked " +
            "cruel merciless ruthless arrogant humble noble honour honor glory shame victory " +
            "defeat surrender retreat advance charge ambush trap scheme plot conspiracy rebellion " +
            "revolution invasion conquest destruction ruin ruins ashes grave tomb corpse ghost " +
            "real impressive consistent submitted submit marvel barely contain conceal struggling " +
            "struggle chi nice yourself fact heard realise realize understand remember forget " +
            "believe suppose expect imagine wonder notice recognise recognize admit deny refuse " +
            "agree disagree promise swear beg plead warn threaten dare challenge invite welcome " +
            "farewell greeting goodbye hello thanks please sorry excuse pardon forgive bless curse " +
            "phantom illusion nightmare abyss void chaos order balance harmony discord symphony " +
            "shut deaf skull folded greyhound sentenced demise blame wicked sigh support stupid " +
            "trigger gang twin mere apologized unforgivable destruction former rig undetected " +
            "noise weeks protect alright damn hell heaven dog dogs oil silent arms past move " +
            "mouth lead bullet bullets squeeze tempted folded folded yeah gonna wanna gotta " +
            "ain't isn't aren't wasn't weren't hasn't haven't hadn't wouldn't couldn't shouldn't " +
            "let's that's what's there's here's where's when's why's how's who'd you'd he'd she'd " +
            "we'd they'd i'd i'll you'll he'll she'll we'll they'll i've you've we've they've " +
            "about above across afraid after again against ahead almost alone along already also " +
            "although always among another answer any anyone anything around ask asked away back " +
            "become been before began begin behind believe below beside besides better between " +
            "beyond bit both bring brought build built busy buy call called came cannot care carry " +
            "catch caught cause certain chance change charge check children choose chose chosen " +
            "clear clearly close closed closer cold come coming common company complete consider " +
            "contain continue control cook cool copy corner correct count course cover crack create " +
            "cross crowd cry current cut damage dance danger dark date daughter dawn dead deal dear " +
            "death decide deep degree delay deliver demand depend describe desert design destroy " +
            "detail develop die died different difficult dinner direct discover discuss disease " +
            "distance divide doctor does dog door double doubt down dozen draw dream dress drift " +
            "drink drive drop dry duck during each early earn earth ease east easy eat edge effect " +
            "effort egg eight either elbow elder elect element else empty end enemy energy engine " +
            "enough enter entire escape especially even evening event every exact except exchange " +
            "excuse exercise expect explain eye face fact factory fail fair faith fall false family " +
            "famous far farm fast fate father fear feather feature feel feet fell fellow fence few " +
            "field fierce fight figure fill film final find fine finger finish fire firm first fish " +
            "fit fix flag flame flat flee flesh flight float flood floor flow fly focus fog follow " +
            "food fool foot force forest forget forgive form former fortune forward found frame free " +
            "freeze fresh friend frog front frost fruit fuel full fun funny further future gain game " +
            "gap garden gas gate gather general gentle get gift girl give glad glance glass glide " +
            "glory glove glow goal goat god gold gone good govern grab grace grade grain grand grant " +
            "grass grave great green greet grief grin grip ground group grow guard guess guest guide " +
            "guilty gun guy habit hair half hall hand handle hang happen happy harbour hard harm hat " +
            "hate have head heal health hear heart heat heavy heel height held hell hello help hence " +
            "her here hero hidden hide high hill hint hire history hit hold hole holy home honour " +
            "hope horn horrible horse hospital host hot hotel hour house however huge human hunt " +
            "hurry hurt husband ice idea ideal identify idle ignore ill image imagine immediate " +
            "impact important impose improve inch include income indeed index indicate industry " +
            "influence inform ingredient initial injury inner input insect inside insist inspire " +
            "install instance instant instead instrument insult intend intense interest internal " +
            "interrupt interview into invent invest invite involve iron island issue item itself " +
            "jacket jewel job join joint joke journey joy judge juice jump jungle junior just keep " +
            "key kick kid kill kind king kiss knee knife knock know label labour lack lady lake land " +
            "language large last late laugh laundry law layer lazy lead leaf league lean learn least " +
            "leather leave lecture left leg legal lend length less lesson let level lie life lift " +
            "light like likely limit line link lion liquid list listen little live load loan local " +
            "locate lock log lonely long look loose lose loss lost lot loud love lovely lover low " +
            "luck luggage lump lunch lung luxury machine mad magic mail main major make male mall " +
            "manage manner many map march mark marriage married mask mass master match material " +
            "matter maximum may maybe meal mean measure meat mechanism media medicine meet member " +
            "memory mental mention menu mere merely mess metal method middle might mild milk mill " +
            "mind mine minimum minor minute miracle mirror miss mistake mix mobile mode model modern " +
            "moment money monitor month mood moon moral more moreover morning most mostly mother " +
            "motion motor mount mouse mouth move movie much mud muscle music must mutual myself " +
            "mystery nail naked name narrow nation native natural near nearly neck need needle " +
            "negative negotiate neighbour neither nerve nest net never nevertheless new news next " +
            "nice night noble nobody nod noise none noon nor normal north nose note nothing notice " +
            "notion novel now nuclear number nurse nut obey object observe obtain obvious occasion " +
            "occupy occur ocean odd off offer officer official often oil old once one onion only " +
            "onto open operate opinion opponent opportunity oppose option orange order ordinary " +
            "organ origin other otherwise ought ounce our ourselves out outcome outer output outside " +
            "oven over overall owe own owner pace pack page pain paint pair palace pale palm pan " +
            "panel panic pant paper parade parent park part participant particular partly partner " +
            "party pass passage passenger passion past patch path patient pattern pause pay peace " +
            "peak peanut pear peculiar peel peer pen penalty pension people pepper perceive perfect " +
            "perform perhaps period permanent permit person persuade pet phase phone photo phrase " +
            "physical piano pick picture piece pig pile pilot pin pink pipe pitch place plain plan " +
            "plane planet plant plastic plate play please pleasure plenty plot plus pocket poem poet " +
            "point poison police policy poll pool poor popular population porch port pose position " +
            "possess possibility possible post pot potato potential pound pour poverty powder power " +
            "practical practice praise pray precise predict prefer premise prepare presence present " +
            "president press pressure pretend pretty prevent price pride priest primary prime prince " +
            "principal print prior prison private prize probably problem proceed process produce " +
            "product profession profit program progress project promise prompt proof proper property " +
            "prospect protect proud prove provide public publish pull pulp pulse pump pupil purchase " +
            "pure purpose pursue push put puzzle qualify quality quantity quarter queen question " +
            "quick quiet quit quite quote race radio rail rain raise rally ramp range rapid rare " +
            "rate rather ratio raw reach react read ready real realm rear reason rebel recall receive " +
            "recent recipe reckon recognise recommend record recover recycle reduce refer reflect " +
            "reform refuse regard region register regret regular reject relate relax release relief " +
            "rely remain remark remember remind remote remove render rent repair repeat replace reply " +
            "report represent request require rescue resemble reserve resist resolve resort resource " +
            "respect respond response rest restaurant restore restrict result resume retain retire " +
            "return reveal revenue review reward rice rich rid ride rifle right rigid ring riot ripe " +
            "rise risk rival river road roar roast rob rock role roll roof rookie room root rope " +
            "rough round route row royal rub rude rug ruin rule run rural rush sad safe sail saint " +
            "salad salary sale salt same sample sanction sand satisfy sauce save scale scan scared " +
            "scene schedule scheme scholar school science scissors score scratch scream screen script " +
            "sea search season seat second secret section sector secure seed seek seem segment seize " +
            "select sell send senior sense sentence separate series serious serve session set settle " +
            "seven several severe sew shade shadow shake shallow shame shape share sharp shed sheep " +
            "sheet shelf shell sheriff shield shift shine ship shirt shock shoe shoot shop shore " +
            "short shot should shoulder shout show shower shut sick side sigh sight sign signal " +
            "silence silent silk silly silver similar simple simply sin since sing single sink sir " +
            "sister sit site situation six size ski skill skin skirt sky slave sleep slice slide " +
            "slight slip slope slow small smart smell smile smoke smooth snake snap snow so soap " +
            "soccer social society sock soft soil solar soldier solid solution solve some son song " +
            "soon sophisticated sorry sort soul sound soup source south space spare speak special " +
            "species specific speech speed spell spend sphere spill spin spirit split spokesman sport " +
            "spot spread spring square squeeze stability stable staff stage stair stake stand star " +
            "stare start state statement station status stay steady steal steel steep stem step stick " +
            "still stir stock stomach stone stop store storm story stove straight strange strategy " +
            "stream street strength stress stretch strict strike string strip stroke strong structure " +
            "student studio study stuff stupid style subject submit substance succeed such sudden " +
            "suffer sugar suggest suit summer sun super supply support suppose supreme sure surface " +
            "surprise surround survey survive suspect sustain swear sweat sweep sweet swim swing " +
            "switch sword symbol symptom system table tackle tail take tale talent talk tall tank " +
            "tap tape target task taste tax tea teach team tear technical technique technology teen " +
            "telescope tell temperature temple temporary ten tend tennis tension tent term terrible " +
            "territory test text than thank that theatre their theme then theory therapy there " +
            "therefore these thick thief thin thing think third thorough those though thought " +
            "thousand threat three throat through throw thus ticket tide tight till timber time tin " +
            "tiny tip tire title to tobacco today toe together tomato tomorrow ton tone tongue tonight " +
            "too tool tooth top topic toss total touch tough tour toward tower town toy trace track " +
            "trade tradition traffic trail train transfer transform translate transport trap travel " +
            "tray treasure treat treaty tree trend trial tribe trick trigger trim trip troop trouble " +
            "truck true truly trunk trust truth try tube tune tunnel turkey turn tutor twice twin " +
            "twist two type typical ugly ultimate unable uncle under undergo uniform union unique unit " +
            "united universe unknown unless unlike unlikely until unusual up upon upper upset urban " +
            "urge us use used useful user usual utility vacant vacuum vague vain valley valuable " +
            "value van various vary vast vegetable vehicle venture version versus very vessel veteran " +
            "via victim victory video view village violate violence violent virtual virus visible " +
            "vision visit visual vital voice volume volunteer vote voyage wage waist wait wake walk " +
            "wall wander want war warm warn wash waste watch water wave way weak wealth weapon wear " +
            "weather weave wedding week weigh weird welcome welfare well west wet what whatever wheat " +
            "wheel when whenever where whereas whether which while whisper white who whole whom whose " +
            "why wide wife wild will win wind window wine wing winner winter wipe wire wisdom wise " +
            "wish with withdraw within without witness wolf woman wonder wood wooden word work worker " +
            "world worry worth would wound wrap wrist write wrong yard yeah year yell yellow yes " +
            "yesterday yet yield you young your yours yourself youth zone"
        ).split(' ').toSet()
}
