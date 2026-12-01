package io.github.dualkey.core

import java.text.Normalizer

data class LearnedChoice(val reading: String, val text: String, val count: Int, val lastUsed: Long)

object Personalization {
    internal const val literalPunctuation = "！？…（）"
    private val betweenLiteralPunctuation = Regex("[^$literalPunctuation]+")

    fun normalize(reading: String): String = Normalizer.normalize(reading,Normalizer.Form.NFKC)
        .map { if (it in 'ァ'..'ヶ') it-0x60 else it }.joinToString("")

    internal fun normalizeComposition(reading: String): String =
        if (reading.any { it in literalPunctuation }) betweenLiteralPunctuation.replace(reading) { normalize(it.value) }
        else normalize(reading)

    fun valid(reading: String,text: String): Boolean = reading.length in 1..80 && text.length in 1..160 &&
        reading.all { it in 'ぁ'..'ゖ' || it=='ー' } && text.none { it.isISOControl() } &&
        !text.contains('@') && !text.contains("://")

    private const val HALF_LIFE = 90L * 24 * 60 * 60 * 1000

    internal fun recentUses(choice: LearnedChoice, now: Long): Int {
        val age = (now - choice.lastUsed.coerceAtLeast(0)).coerceAtLeast(0)
        return choice.count shr (age / HALF_LIFE).coerceAtMost(30).toInt()
    }

    /** Each doubling after the first selection buys one step, with a four-step ceiling. */
    internal fun strength(choice: LearnedChoice?, now: Long): Int {
        if (choice == null || choice.count < 2) return 0
        return (31 - Integer.numberOfLeadingZeros(recentUses(choice, now))).coerceIn(0, 4)
    }

    internal fun rank(base: List<Candidate>, history: Map<String, LearnedChoice>, now: Long,
        context: Map<String, Candidate> = emptyMap()): List<Candidate> {
        if (history.isEmpty() && context.isEmpty()) return base
        return base.mapIndexed { index, candidate ->
            val choice = history[candidate.text]
            val continuation = context[candidate.text]
            // Segmented paths already used bounded learning on their constituent words.
            val shift = if (candidate.evidence?.reason == CandidateReason.SEGMENTED) 0 else strength(choice, now)
            val learned = choice?.let { CandidateEvidence(CandidateReason.LEARNED, CandidateSource.HISTORY,
                it.reading, choice = it) }
            val enriched = candidate.withEvidence(listOfNotNull(learned)).let {
                if (continuation == null) it else it.withAlternative(continuation)
            }
            // A repeatedly chosen spelling after the same confirmed text is
            // stronger evidence than a generic continuation suggestion.
            val contextShift = if (continuation == null) 0 else {
                val pair = continuation.evidence?.continuation
                    ?: continuation.alternatives.firstNotNullOfOrNull { it.continuation?.takeIf { pair -> pair.text == candidate.text } }
                if (pair == null) 1 else strength(
                    LearnedChoice(pair.reading, pair.text, pair.count, pair.lastUsed), now,
                ).coerceAtMost(3)
            }
            // One confirmation can contribute to both the choice and its
            // continuation. Use the stronger signal without counting it twice.
            val boost = maxOf(shift, contextShift)
            (index * 2 - boost * 2 - if (boost > 0) 1 else 0) to enriched
        }.sortedBy { it.first }.map { it.second }
    }
}
