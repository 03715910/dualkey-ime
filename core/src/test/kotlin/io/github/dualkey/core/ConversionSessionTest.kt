package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class ConversionSessionTest {
    private fun head(text: String, reading: String) = Candidate(text, reading, leading = LeadingSpan(reading))

    @Test fun acceptedHeadsComposeInOrderAndEachStepCanBeUndone() {
        val session = ConversionSession("きょうはがっこうにいきます")
        val today = head("今日は", "きょうは")
        val school = head("学校に", "がっこうに")
        assertEquals("今日はがっこうにいきます", session.preview(today))
        assertTrue(session.accept(today))
        assertEquals("がっこうにいきます", session.remainingReading)
        assertTrue(session.accept(school))
        assertEquals("いきます", session.remainingReading)
        assertEquals("今日は学校に行きます", session.preview(Candidate("行きます", "いきます")))
        assertEquals(listOf(today, school), session.accepted)
        assertEquals(school, session.undo())
        assertEquals("今日はがっこうにいきます", session.preview())
        assertEquals(today, session.undo())
        assertEquals(session.originalReading, session.preview())
        assertNull(session.undo())
    }

    @Test fun rangesFollowSourceBoundariesAcrossNormalizationAndUnicode() {
        val session = ConversionSession("ｶﾞっこう👩‍💻きゃんぱす")
        assertFalse(session.accept(head("仮", "か")))
        assertFalse(session.accept(head("仮", "がっこう👩")))
        assertFalse(session.accept(head("仮", "がっこう👩‍💻き")))
        assertFalse(session.accept(head("仮", "がっこう👩‍💻きゃんぱす")))
        assertTrue(session.accept(head("学校", "がっこう")))
        assertEquals("👩‍💻きゃんぱす", session.remainingReading)
        assertEquals("学校👩‍💻キャンパス", session.preview(Candidate("👩‍💻キャンパス", session.remainingReading)))
        val decomposed = ConversionSession("か\u3099っこうに")
        assertTrue(decomposed.accept(head("学校", "がっこう")))
        assertEquals("に", decomposed.remainingReading)
    }

    @Test fun sameSurfaceWithDifferentConsumptionRemainsSelectable() {
        val full = Candidate("言葉", "ことばの")
        val first = head("言葉", "ことば")
        assertEquals(listOf(full, first), mergeCandidates(listOf(full, first, first)))
        val session = ConversionSession("ことばの")
        assertEquals("言葉の", session.preview(first))
        assertEquals("言葉", session.preview(full))
        assertFalse(session.accept(full))
    }
}
