package io.github.dualkey.core

import java.text.BreakIterator
import java.util.Locale

/** Owns accepted ranges in the original reading while the editor still owns one composing span. */
class ConversionSession(val originalReading: String) {
    private data class Part(val end: Int, val candidate: Candidate, val manual: Boolean)
    // End offset relative to remainingReading; null means the normal full-reading conversion.
    private var manualEnd: Int? = null

    private val parts = mutableListOf<Part>()
    private val offset get() = parts.lastOrNull()?.end ?: 0
    val remainingReading get() = originalReading.substring(offset)
    val accepted get() = parts.map { it.candidate }
    val lastAccepted get() = parts.lastOrNull()?.candidate
    val hasAcceptedParts get() = parts.isNotEmpty()

    // Only an explicitly delimited choice asks us to leave the rest initially unchanged.
    val preserveRemainder get() = manualEnd==null && parts.lastOrNull()?.manual==true
    val selectedPrefix: String? get() = manualEnd?.let { remainingReading.substring(0,it) }
    val canResize get() = remainingReading.length in 2..160 && validBoundaries().size > 1

    val canShorten get() = canResize && (manualEnd ?: remainingReading.length)>validBoundaries().first()

    private var cachedOffset = -1
    private var cachedBoundaries = emptyList<Int>()
    private fun validBoundaries(): List<Int> {
        if (cachedOffset==offset) return cachedBoundaries
        val source=remainingReading
        // Operate on complete source graphemes, not normalized UTF-16 offsets.
        val iterator=BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(source) }
        val normalized=Personalization.normalizeComposition(source)
        cachedBoundaries=buildList {
            var end=iterator.next()
            while (end!=BreakIterator.DONE) {
                if (end==source.length || (eligibleBoundary(source,end) &&
                    Personalization.normalizeComposition(source.substring(0,end))+
                        Personalization.normalizeComposition(source.substring(end))==normalized)) add(end)
                end=iterator.next()
            }
        }
        cachedOffset=offset
        return cachedBoundaries
    }
    fun resizePrefix(step: Int): Boolean {
        if ((step != -1 && step != 1) || !canResize) return false
        val stops=validBoundaries()
        val index=stops.indexOf(manualEnd ?: remainingReading.length)
        val end=stops.getOrNull(index+step) ?: return false
        manualEnd=end.takeUnless { it==remainingReading.length }
        return true
    }
    fun cancelPrefix(): Boolean {
        if (manualEnd==null) return false
        manualEnd=null
        return true
    }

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
        if (manualEnd!=null && manualEnd!=end) return false
        parts.add(Part(offset + end, candidate, manualEnd!=null))
        manualEnd=null
        return true
    }

    /** Returns the previously accepted choice so its highlight can be restored. */
    fun undo(): Candidate? {
        val part=parts.removeLastOrNull() ?: return null
        manualEnd=if (part.manual) part.end-offset else null
        return part.candidate
    }

    companion object {
        /** Preserve the raw reading (including its original spelling), but retain all other choices. */
        fun withLiteralRemainderFirst(options: CandidateLists, reading: String, limit: Int): CandidateLists {
            val literal=options.all.firstOrNull { it.text==reading && it.leading==null }
                ?: Candidate(reading,Personalization.normalizeComposition(reading))
            fun prefer(list:List<Candidate>)=(listOf(literal)+list.filterNot { it.text==reading && it.leading==null }).take(limit)
            return options.copy(all=prefer(options.all),exact=prefer(options.exact))
        }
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
