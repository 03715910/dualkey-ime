package io.github.dualkey.core

/** Offline word equivalents. Japanese lookup data never becomes a network request. */
object SemanticConversion {
    fun katakana(reading: String) = reading.map { if (it in 'ぁ'..'ゖ') it+0x60 else it }.joinToString("")

    /** Only attested spellings with the same reading can enter Japanese sentence paths. */
    internal fun loanwordMatches(input: String, start: Int, lexicon: JapaneseLexicon?): List<LexiconMatch> {
        if (lexicon == null || input.length - start < 3) return emptyList()
        // The bundled semantic builder restricts loanword readings to 18 characters.
        // Keep a bounded, in-memory cache of the short dictionary lookups.
        val prefix = input.substring(start, minOf(input.length, start + 18))
        val relative = synchronized(lexicon.loanwordCache) {
            lexicon.loanwordCache.getOrPut(prefix) {
                lexicon.prefixes(prefix, 0).mapNotNull { match ->
                    val reading = prefix.substring(0, match.end)
                    val word = match.word
                    if (reading.length < 3 || word.cost !in 5000..6000 ||
                        word.text != katakana(reading)) null
                    else match.copy(word = word.copy(left = 1851, right = 1851), source = CandidateSource.JMDICT)
                }
            }
        }
        return if (start == 0) relative else relative.map { it.copy(end = start + it.end) }
    }

    // Current names and common readings that may be missing from the bundled JMdict snapshot.
    private val spellingAliases = mapOf(
        "Windows" to "うぃんどうず ういんどうず うぃんどーず ういんどーず",
        "Microsoft" to "まいくろそふと",
        "Google" to "ぐーぐる",
        "Android" to "あんどろいど",
        "iPhone" to "あいふぉん",
        "Bluetooth" to "ぶるーとぅーす ぶるーとーす",
        "ChatGPT" to "ちゃっとじーぴーてぃー ちゃっとじーぴーてぃ",
        "GitHub" to "ぎっとはぶ",
        "YouTube" to "ゆーちゅーぶ",
        "JavaScript" to "じゃばすくりぷと",
        "TypeScript" to "たいぷすくりぷと",
    ).flatMap { (spelling, readings) -> readings.split(' ').map { it to spelling } }.toMap()

    private fun latinToken(text: String): Boolean = text.length in 2..23 &&
        text.all { it in 'A'..'Z' || it in 'a'..'z' } && ClipboardPrivacy.retain(text,false)

    /** A tapped meaning must have been supplied by the bundled sense of a real Japanese word,
     * not by arbitrary history, a user entry, online translation or raw letters. */
    fun isAttestedLatinMeaning(candidate: Candidate, lexicon: JapaneseLexicon?, engine: ConversionEngine?): Boolean {
        if (candidate.leading!=null || !latinToken(candidate.text) || candidate.reading.length !in 1..64 ||
            lexicon==null || engine !is DictionaryConversionEngine) return false
        val key=Personalization.normalize(candidate.reading)
        if (!Personalization.valid(key,candidate.text)) return false
        return (listOfNotNull(candidate.evidence)+candidate.alternatives).any { evidence ->
            val sense=evidence.context
            evidence.reason==CandidateReason.MEANING && evidence.source==CandidateSource.JMDICT &&
                evidence.reading==key && sense!=null && sense.length in 1..32 &&
                engine.bundledExact(key,sense) && lexicon.exact(Personalization.normalize(sense),24).any { it.text==candidate.text }
        }
    }

    /** Verify a short, case-sensitive spelling without trusting input/history or sending it anywhere.
     * JMdict translations for other Japanese senses do not become original loanword spellings. */
    fun isAttestedLatinSpelling(reading: String, text: String, japanese: String,
        lexicon: JapaneseLexicon?, engine: ConversionEngine? = null): Boolean {
        if (reading.length !in 1..64 || !latinToken(text)) return false
        val key = Personalization.normalize(reading)
        if (!Personalization.valid(key,text)) return false
        if (spellingAliases[key]==text) return true
        val dictionary=engine as? DictionaryConversionEngine
        if (dictionary?.bundledExact(key,text)==true) return true
        if (lexicon==null || japanese!=katakana(key) || japanese==key) return false
        val entries=lexicon.exact(key,24)
        if (entries.none { it.text==text }) return false
        // No arbitrary user dictionary entry or generated input-script variant is proof.
        return dictionary?.bundledExact(key,japanese)==true || entries.any {
            it.text==japanese && it.cost in 5000..6000
        }
    }

    fun loanwordSpellings(reading: String, japanese: String, lexicon: JapaneseLexicon?): List<Candidate> {
        val key = Personalization.normalize(reading)
        spellingAliases[key]?.let { spelling ->
            return listOf(Candidate(spelling, reading, evidence =
                CandidateEvidence(CandidateReason.LOANWORD_SPELLING, CandidateSource.LOANWORD_ALIAS, reading)))
        }
        if (lexicon == null || key.length !in 3..80 || japanese != katakana(key) ||
            japanese.any { it !in 'ァ'..'ヶ' && it != 'ー' }) return emptyList()

        val meanings = lexicon.exact(key, 24)
        val firstCost = meanings.firstOrNull()?.cost ?: return emptyList()
        return meanings.asSequence().takeWhile { it.cost <= firstCost + 2 }.filter { word ->
            word.text.any { it in 'A'..'Z' } && word.text.all {
                it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-'
            }
        }.take(2).map { word ->
            Candidate(word.text, reading, evidence =
                CandidateEvidence(CandidateReason.LOANWORD_SPELLING, CandidateSource.JMDICT, reading))
        }.toList()
    }

    fun equivalents(lexicon: JapaneseLexicon?, reading: String, japanese: String = reading): List<String> {
        if (reading.length !in 1..80) return emptyList()
        val spellings = loanwordSpellings(reading, japanese, lexicon).map { it.text }
        if (lexicon == null) return spellings
        val preferred=lexicon.exact(Personalization.normalize(japanese),24)
        val words = if (preferred.isNotEmpty()) preferred else lexicon.exact(Personalization.normalize(reading),24)
        return (spellings + words.map { it.text }).distinct()
    }
    fun english(lexicon: JapaneseLexicon?, reading: String, japanese: String) =
        equivalents(lexicon,reading,japanese).firstOrNull { value -> value.any { it in 'a'..'z' || it in 'A'..'Z' } }

    fun suggestions(reading: String, japanese: String, lexicon: JapaneseLexicon?): List<Candidate> {
        if (reading.none { it in 'ぁ'..'ゖ' }) return emptyList()
        // Candidate suggestions use the selected Japanese sense. A reading-only
        // fallback could surface another homophone (e.g. a noun for a number).
        val meanings = lexicon?.exact(Personalization.normalize(japanese), 24).orEmpty().map { it.text }.distinct()
        val katakana = meanings.filter { text -> text.any { it in 'ァ'..'ヶ' } }.take(4)
        val english = meanings.filter { text -> text.any { it in 'a'..'z' || it in 'A'..'Z' } }.take(8)
        return (katakana + english).distinct().map {
            Candidate(it, reading, CandidateKind.RELATED,
                CandidateEvidence(CandidateReason.MEANING, CandidateSource.JMDICT, reading, context = japanese))
        }
    }
}

enum class CompositionScript { KATAKANA, ENGLISH, HIRAGANA }

/** Immutable requests also let the IME discard a translation after another tap. */
data class CompositionVariant(val reading: String, val japanese: String, val script: CompositionScript,
    val text: String, val googlePowered: Boolean=false) {
    fun next(): CompositionVariant = when (script) {
        CompositionScript.KATAKANA -> copy(script=CompositionScript.ENGLISH,googlePowered=false)
        CompositionScript.ENGLISH -> copy(script=CompositionScript.HIRAGANA,text=reading,googlePowered=false)
        CompositionScript.HIRAGANA -> start(reading,japanese)
    }
    companion object {
        fun start(reading: String,japanese: String) = CompositionVariant(reading,japanese,CompositionScript.KATAKANA,SemanticConversion.katakana(reading))
    }
}
