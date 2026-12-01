package io.github.dualkey.core

import java.text.BreakIterator
import java.util.Locale

/** Owns accepted ranges in the original reading while the editor still owns one composing span. */
class ConversionSession(val originalReading: String) {
    private data class Part(val end: Int, val candidate: Candidate)

    private val parts = mutableListOf<Part>()
    private val offset get() = parts.lastOrNull()?.end ?: 0
    val remainingReading get() = originalReading.substring(offset)
    val accepted get() = parts.map { it.candidate }
    val lastAccepted get() = parts.lastOrNull()?.candidate
    val hasAcceptedParts get() = parts.isNotEmpty()

    fun preview(candidate: Candidate? = null): String {
        val remaining = remainingReading
        val end = candidate?.leading?.let { sourceBoundary(remaining, it.reading) }
        return buildString {
            parts.forEach { append(it.candidate.text) }
            when {
                candidate == null -> append(remaining)
                candidate.leading == null -> append(candidate.text)
                end != null -> append(candidate.text).append(remaining, end, remaining.length)
                else -> append(remaining)
            }
        }
    }

    fun accept(candidate: Candidate): Boolean {
        val head = candidate.leading ?: return false
        val end = sourceBoundary(remainingReading, head.reading) ?: return false
        parts.add(Part(offset + end, candidate))
        return true
    }

    /** Returns the previously accepted choice so its highlight can be restored. */
    fun undo(): Candidate? = parts.removeLastOrNull()?.candidate

    companion object {
        internal fun eligibleBoundary(reading: String, end: Int): Boolean {
            if (end !in 1 until reading.length || Character.isLowSurrogate(reading[end])) return false
            val next = reading.codePointAt(end)
            val previous = reading.codePointBefore(end)
            return reading[end] !in "ぁぃぅぇぉゃゅょゎゕゖァィゥェォャュョヮヵヶﾞﾟ" &&
                next != 0x200D && previous != 0x200D && next !in 0x1F3FB..0x1F3FF &&
                Character.getType(next) !in combiningTypes
        }

        private val combiningTypes = setOf(Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())

        private fun sourceBoundary(reading: String, normalizedHead: String): Int? {
            if (normalizedHead.isEmpty()) return null
            // Validate the source boundary after normalization, which can change UTF-16 length.
            val normalized = Personalization.normalizeComposition(reading)
            if (!normalized.startsWith(normalizedHead) || normalizedHead.length == normalized.length) return null
            val breaks = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(reading) }
            var end = breaks.next()
            while (end != BreakIterator.DONE && end < reading.length) {
                if (eligibleBoundary(reading, end) && Personalization.normalizeComposition(reading.substring(0, end)) == normalizedHead &&
                    Personalization.normalizeComposition(reading.substring(end)) == normalized.substring(normalizedHead.length)) return end
                end = breaks.next()
            }
            return null
        }
    }
}
