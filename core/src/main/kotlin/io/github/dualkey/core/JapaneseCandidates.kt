package io.github.dualkey.core

data class CandidateLists(
    val all: List<Candidate> = emptyList(),
    val exact: List<Candidate> = emptyList(),
    val emoji: List<Candidate> = emptyList(),
    val face: List<Candidate> = emptyList(),
)

/** Separates dictionary ranking from presentation, where each source has its own budget. */
object JapaneseCandidates {
    fun generate(reading: String, prediction: Boolean, limit: Int, engine: ConversionEngine,
        history: List<LearnedChoice> = emptyList(), continuations: List<LearnedContinuation> = emptyList(),
        semantic: JapaneseLexicon? = null, symbols: Map<String, List<String>> = emptyMap(),
        expressions: ExpressionCandidates = ExpressionCandidates(), emoji: Boolean = true, face: Boolean = true,
        context: Candidate? = null, now: Long = System.currentTimeMillis(),
        includeLeading: Boolean = false, previousRight: Int = 0,
    ): CandidateLists {
        val key = Personalization.normalizeComposition(reading)
        if (key.isEmpty()) return CandidateLists()
        val count = limit.coerceIn(2, 10000)
        val choices = history.asSequence().filter { it.reading.isNotEmpty() && key.contains(it.reading) }
            .groupBy { it.reading }.mapValues { (_, values) -> values.associateBy { it.text } }
        val converted = if (engine is DictionaryConversionEngine)
            engine.search(key, prediction, count, choices, now, semantic, includeLeading && !prediction,
                if (previousRight != 0) previousRight else engine.confirmedParticleRight(context))
            else engine.candidates(key, prediction, count)
        val byReason = converted.groupBy { it.evidence?.reason }
        fun group(reason: CandidateReason) = byReason[reason].orEmpty()
        fun rankCost(candidate: Candidate): Int = candidate.evidence?.let { (it.cost ?: 0) - it.learningDiscount } ?: 0
        val byCost = compareBy(::rankCost)
        val kata = SemanticConversion.katakana(key)
        val literals = mergeCandidates(listOf(
            Candidate(kata, key, evidence = CandidateEvidence(CandidateReason.KATAKANA, CandidateSource.INPUT, key)),
            Candidate(key, key, evidence = CandidateEvidence(CandidateReason.LITERAL, CandidateSource.INPUT, key)),
        ))
        val literalSurfaces = literals.map { it.text }.toSet()
        val phrases = PhrasePrediction.candidates(key, prediction)
        val counters = expressions.words[key].orEmpty().map {
            Candidate(it, key, evidence = CandidateEvidence(CandidateReason.COUNTER, CandidateSource.EXPRESSION, key))
        }
        val remembered = Personalization.recallConfirmedTerms(key, history, now) { choice ->
            (engine as? DictionaryConversionEngine)?.learningUnits(choice.reading,choice.text,semantic).orEmpty()
        }
        val trusted = mergeCandidates(group(CandidateReason.USER_DICTIONARY) + counters +
            phrases.filter { it.reading == key } + remembered)
        val matched = mergeCandidates((group(CandidateReason.DICTIONARY_EXACT) + group(CandidateReason.SEGMENTED))
            .sortedWith(byCost))
        val contextual = context?.let { next(it, continuations, engine, semantic, 64, now) }.orEmpty()
            .filter { it.reading == key || prediction && it.reading.startsWith(key) }
        val historyForKey = choices[key].orEmpty()
        val evidenceBySurface = converted.asSequence().filter { it.text in literalSurfaces }.groupBy { it.text }
        val raw = literals.map { candidate ->
            evidenceBySurface[candidate.text].orEmpty().fold(candidate) { result, alternative -> result.withAlternative(alternative) }
        }
        fun rankSymbols(base: List<Candidate>): List<Candidate> {
            if (base.firstOrNull()?.reading != key || historyForKey.isEmpty()) return base
            val ranked = Personalization.rank(base, historyForKey, now)
            // The general rank has a capped boost. Keep the most-used explicit
            // spelling first within the symbol group even if both hit that cap.
            fun uses(candidate: Candidate) = historyForKey[candidate.text]?.let { Personalization.recentUses(it, now) } ?: 0
            val preferred = ranked.maxByOrNull(::uses)
            val ordered = if (preferred != null && uses(preferred) >= 3)
                listOf(preferred) + ranked.filter { it.text != preferred.text }
            else ranked
            // A width preference only swaps the two spellings in their existing slots.
            val positions = ordered.withIndex().associate { it.value.text to it.index }
            val result = ordered.toMutableList()
            for ((index, candidate) in ordered.withIndex()) {
                val alternateText = SymbolCandidates.alternateWidth(candidate.text) ?: continue
                val alternate = positions[alternateText] ?: continue
                if (alternate > index && uses(ordered[alternate]) > uses(candidate)) {
                    result[index] = ordered[alternate]
                    result[alternate] = candidate
                }
            }
            return result
        }
        val alias = rankSymbols(SymbolCandidates.candidates(key, expressions.symbols, prediction, CandidateSource.SYMBOL_ALIAS))
        val symbol = rankSymbols(SymbolCandidates.candidates(key, symbols, prediction))
        val exactAlias = alias.filter { it.reading == key }
        // Keep a dictionary-backed hiragana or katakana spelling eligible for its
        // natural rank. Generated script variants also have reserved short-input slots.
        // A short reading with many homophones benefits from several lexical
        // choices before literal script variants, which remain in the exact tab.
        val manyHomophones = key.length <= 2 && matched.count { it.text !in literalSurfaces } >= 6
        val lexicalOrder = if (manyHomophones) matched.filterNot { it.text in literalSurfaces } else matched
        val directWords = Personalization.rank(lexicalOrder, historyForKey, now,
            contextual.filter { it.reading == key }.associateBy { it.text })
        val directHead = when {
            trusted.isNotEmpty() -> trusted.take(3)
            exactAlias.isEmpty() -> directWords.take(3)
            group(CandidateReason.DICTIONARY_EXACT).isEmpty() -> emptyList()
            else -> directWords.take(1)
        }
        val showScriptsEarly = counters.isNotEmpty() || matched.isEmpty() && trusted.isEmpty()
        val scriptFallback = if (counters.isEmpty() && key.length > 2) raw.asReversed() else raw
        val leadingJapanese = (trusted + directWords).firstOrNull()?.text ?: key
        val spellings = SemanticConversion.loanwordSpellings(key, leadingJapanese, semantic)
        val meaningCandidates = SemanticConversion.suggestions(key, leadingJapanese, semantic)
        // The legacy rank operates within each source. It cannot move a frequently chosen
        // JMdict spelling or alias above Japanese words. Compare actual current candidates only.
        val learnedSpelling = if (historyForKey.isEmpty() || trusted.isNotEmpty()) null else {
            val candidates = (spellings + meaningCandidates + group(CandidateReason.DICTIONARY_EXACT))
            val winner = candidates.asSequence().mapNotNull { cand ->
                val choice=historyForKey[cand.text] ?: return@mapNotNull null
                if (Personalization.recentUses(choice,now)<2 ||
                    !SemanticConversion.isAttestedLatinSpelling(key,cand.text,leadingJapanese,semantic,engine)) null
                else cand to choice
            }.maxWithOrNull(compareBy<Pair<Candidate,LearnedChoice>> { Personalization.recentUses(it.second,now) }
                .thenBy { it.second.lastUsed })
            if (winner==null) null else {
                val (candidate,choice) = winner
                val uses = Personalization.recentUses(choice,now)
                // Keep a stronger established Japanese/symbol preference; ties go to the
                // more recent confirmation. No additive scoring of the same confirmation.
                val stronger=(directWords.asSequence()+raw.asSequence()+exactAlias.asSequence()+symbol.asSequence()).any {
                    val rival=historyForKey[it.text]
                    rival!=null && rival.text!=choice.text && (Personalization.recentUses(rival,now)>uses ||
                        Personalization.recentUses(rival,now)==uses && rival.lastUsed>=choice.lastUsed)
                }
                if (stronger) null else Candidate(candidate.text,key,evidence=CandidateEvidence(
                    CandidateReason.LOANWORD_SPELLING,candidate.evidence!!.source,key)).withAlternative(candidate)
                    .withEvidence(listOf(CandidateEvidence(CandidateReason.LEARNED,CandidateSource.HISTORY,key,choice=choice)))
            }
        }
        val wordsBeforeScripts = if (key.length > 2) 8 else directWords.size
        val direct = mergeCandidates(buildList {
            if (learnedSpelling!=null) add(learnedSpelling)
            if (showScriptsEarly && directHead.isEmpty()) addAll(scriptFallback.take(1))
            if (spellings.isEmpty()) addAll(directHead) else {
                addAll(directHead.take(1))
                addAll(spellings)
                addAll(directHead.drop(1))
            }
            addAll(exactAlias.take(3))
            if (showScriptsEarly) addAll(scriptFallback)
            addAll(trusted)
            addAll(directWords.take(wordsBeforeScripts))
            addAll(raw)
            addAll(exactAlias.drop(3))
            addAll(directWords.drop(wordsBeforeScripts))
            addAll(symbol.filter { it.reading == key })
        })

        val wholePrefixes = mergeCandidates(group(CandidateReason.USER_PREFIX) +
            group(CandidateReason.PREFIX).sortedWith(byCost))
        val phrasePrefixes = phrases.filter { it.reading != key }
        val tails = mergeCandidates(group(CandidateReason.TAIL).sortedWith(byCost))
        val weak = mergeCandidates(group(CandidateReason.WEAK_SEGMENT).sortedWith(byCost))
        val contextualPrefixes = contextual.filter { it.reading != key }.map { candidate ->
            candidate.copy(evidence = candidate.evidence?.copy(matchedLength = key.length))
        }
        val meanings = Personalization.rank(meaningCandidates, historyForKey, now)
        val emotional = findExpressions(key, prediction, count, expressions, emoji, face, directWords, wholePrefixes,
            historyForKey, now)
        val head = if (prediction && phrasePrefixes.isNotEmpty())
            mergeCandidates(listOfNotNull(learnedSpelling) + directHead.take(2) + phrasePrefixes.take(2) + direct.take(5)) else direct.take(5)
        val leading = head.take(2)
        val learnedPrefixes = if (prediction && key.length >= 2 && history.isNotEmpty()) {
            learnedPrefixes(key, history, leading.map { it.text }.toSet(), contextualPrefixes,
                engine, semantic, symbols, expressions, now)
        } else emptyList()

        // Show a sample from secondary sources early, then continue through the full
        // ranked lists. A huge prefix result cannot exhaust the symbol or meaning slots.
        val fallback = if (matched.isEmpty() && trusted.isEmpty() || key.any { !it.isLetter() && it != 'ー' })
            weak.take(5) else emptyList()
        val prefix = mergeCandidates(wholePrefixes.take(4) + tails.take(4)).sortedWith(byCost)
        val leadingPredictions = if (matched.isEmpty() && trusted.isEmpty()) prefix.take(4)
            else prefix.filter { (it.evidence?.addedReadingLength ?: 0) <= 3 }.take(2)
        // When the exact spelling would require splitting an almost complete
        // word, reserve one slot for a competitive one-kana dictionary match.
        val bestDirect = matched.firstOrNull()
        val nearComplete = if (prediction && key.length >= 4 && trusted.isEmpty() && exactAlias.isEmpty() &&
            group(CandidateReason.DICTIONARY_EXACT).isEmpty()) {
            (wholePrefixes.take(4) + tails.take(4)).asSequence().filter {
                it.evidence?.addedReadingLength == 1 && it.evidence.cost != null &&
                    (bestDirect == null || rankCost(it) <= rankCost(bestDirect))
            }.minWithOrNull(byCost)
        } else null
        // Round-robin the extended word lists in small groups after the first
        // screenful, so hundreds of exact kanji cannot bury valid completions.
        val followups = interleave(direct.drop(5), wholePrefixes, tails)
        val all = mergeCandidates(buildList {
            addAll(leading)
            addAll(learnedPrefixes)
            if (nearComplete != null) add(nearComplete)
            addAll(head.drop(2))
            addAll(fallback)
            addAll(contextualPrefixes.take(2))
            addAll(leadingPredictions)
            addAll(emotional.first.take(2))
            addAll(emotional.second.take(2))
            addAll(meanings.take(4))
            addAll(symbol.take(4))
            addAll(direct.take(5))
            addAll(phrasePrefixes)
            addAll(meanings.drop(4))
            addAll(followups)
            addAll(contextualPrefixes)
            addAll(alias)
            addAll(symbol)
            addAll(emotional.first)
            addAll(emotional.second)
            addAll(weak)
        })
        val partial = group(CandidateReason.LEADING)
        val limited = if (partial.isEmpty()) all.take(count) else {
            // The costs of leading ranges are not comparable to whole readings.
            // Keep competitive full conversions ahead, then offer the heads
            // before longer-margin, script-only or auxiliary-source candidates.
            val bestCost = matched.firstOrNull()?.let(::rankCost)
            val competitive = all.takeWhile {
                it.text !in literalSurfaces && (it in trusted || bestCost != null &&
                    it.evidence?.reason in setOf(CandidateReason.DICTIONARY_EXACT, CandidateReason.SEGMENTED) &&
                    rankCost(it) <= bestCost + 800)
            }.size
            val insertion = if (matched.isEmpty() && trusted.isEmpty() && learnedSpelling==null) 0 else competitive.coerceIn(1, 5)
            (all.take(insertion) + partial + all.drop(insertion)).take(count)
        }
        val ranked = if (learnedPrefixes.isEmpty()) limited else {
            val learnedBySurface = learnedPrefixes.associateBy { it.text }
            // The same symbol can have a shorter dictionary reading. The
            // prediction credits its stored full reading; the exact tab keeps its own.
            limited.map { candidate -> learnedBySurface[candidate.text]?.withAlternative(candidate) ?: candidate }
        }
        return CandidateLists(ranked, direct.take(count), emotional.first, emotional.second)
    }

    private fun learnedPrefixes(key: String, history: List<LearnedChoice>, reserved: Set<String>,
        contextual: List<Candidate>, engine: ConversionEngine, semantic: JapaneseLexicon?, symbols: Map<String, List<String>>,
        expressions: ExpressionCandidates, now: Long,
    ): List<Candidate> {
        val inContext = contextual.map { it.reading to it.text }.toSet()
        return history.asSequence().filter { it.reading.startsWith(key) && it.text !in reserved }
            .map { it to Personalization.recentUses(it, now) }
            .filter { (choice, uses) ->
                val added = choice.reading.length - key.length
                // A short prefix has more homophones and needs stronger evidence.
                added in 1..4 && uses >= if (key.length == 2 || added > 2) 6 else 3
            }
            .sortedWith(compareBy<Pair<LearnedChoice, Int>> { it.first.reading.length }
                .thenByDescending { (it.first.reading to it.first.text) in inContext }
                .thenByDescending { it.second }.thenByDescending { it.first.lastUsed })
            .take(12)
            .mapNotNull { (choice) ->
                val (reading, text) = choice
                val isSymbol = SymbolCandidates.contains(expressions.symbols, reading, text) ||
                    SymbolCandidates.contains(symbols, reading, text)
                val known = isSymbol || text in expressions.words[reading].orEmpty() ||
                    (engine as? DictionaryConversionEngine)?.knownChoice(reading, text, semantic) == true ||
                    PhrasePrediction.candidates(reading, false).any { it.text == text }
                if (!known) return@mapNotNull null
                Candidate(text, reading, if (isSymbol) CandidateKind.SYMBOL else CandidateKind.WORD,
                    CandidateEvidence(CandidateReason.LEARNED, CandidateSource.HISTORY, reading, key.length, choice = choice))
            }.distinctBy { it.text }.take(2).toList()
    }

    fun next(context: Candidate, history: List<LearnedContinuation>, engine: ConversionEngine, semantic: JapaneseLexicon?,
        limit: Int, now: Long = System.currentTimeMillis()): List<Candidate> {
        val known = history.filter { pair ->
            pair.count >= 2 && context.text.endsWith(pair.context) && pair.context.length <= 32 &&
                pair.text.length <= 32 && pair.reading.length <= 32 &&
                ((engine as? DictionaryConversionEngine)?.knownChoice(pair.reading, pair.text, semantic) == true ||
                    PhrasePrediction.candidates(pair.reading, false).any { it.text == pair.text } ||
                    pair.text in SemanticConversion.equivalents(semantic, pair.reading))
        }
        return NextWordPrediction.candidates(context, known, limit, now)
    }

    private fun interleave(direct: List<Candidate>, prefix: List<Candidate>, tail: List<Candidate>): List<Candidate> = buildList {
        var word = 0
        var prediction = 0
        var completion = 0
        while (word < direct.size || prediction < prefix.size || completion < tail.size) {
            repeat(4) { if (word < direct.size) add(direct[word++]) }
            repeat(3) { if (prediction < prefix.size) add(prefix[prediction++]) }
            if (completion < tail.size) add(tail[completion++])
        }
    }

    private fun findExpressions(key: String, prediction: Boolean, count: Int, dictionary: ExpressionCandidates,
        emoji: Boolean, face: Boolean, words: List<Candidate>, prefixes: List<Candidate>,
        history: Map<String, LearnedChoice>, now: Long,
    ): Pair<List<Candidate>, List<Candidate>> {
        if (!emoji && !face) return emptyList<Candidate>() to emptyList()
        val expanded = count == 10000
        val exact = dictionary.find(key, false, false, emoji, face, expanded)
        val meaning = words.asSequence().take(2)
            .filter { it.evidence?.reason == CandidateReason.DICTIONARY_EXACT && it.text != key }
            .flatMap { word ->
                dictionary.find(word.text, false, false, emoji, face, expanded).asSequence().map { candidate ->
                    candidate.copy(reading = key, evidence = CandidateEvidence(CandidateReason.EXPRESSION_MEANING,
                        CandidateSource.EXPRESSION, key, context = word.text))
                }
            }.toList()
        val prefix = if (!prediction || key.length < 2) emptyList() else {
            val supported = prefixes.asSequence().take(8).map { it.reading }.toSet()
            dictionary.find(key, false, true, emoji, face, expanded, maxAddedReading = 2).filter { candidate ->
                val added = candidate.reading.length - key.length
                added == 1 || (added == 2 && candidate.reading in supported)
            }
        }
        fun ranked(kind: CandidateKind): List<Candidate> =
            mergeCandidates(Personalization.rank(exact.filter { it.kind == kind }, history, now) +
                Personalization.rank(meaning.filter { it.kind == kind }, history, now) + prefix.filter { it.kind == kind })
        return ranked(CandidateKind.EMOJI) to ranked(CandidateKind.FACE)
    }
}
