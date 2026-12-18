package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class PartialCorrectionTest {
    private fun to(session: ConversionSession, head: String) {
        while (session.selectedPrefix!=head) assertTrue(session.resizePrefix(-1))
    }
    private fun pick(text:String, head:String)=Candidate(text,head,leading=LeadingSpan(head))

    @Test fun changeMiddleWithoutRetypingOrCommittingTheTail() {
        val s=ConversionSession("きょうはしかいをする")
        to(s,"きょうは")
        assertTrue(s.accept(pick("今日は","きょうは")))
        to(s,"しかい")
        val wrong=pick("視界","しかい")
        val right=pick("司会","しかい")
        assertEquals("今日は視界をする",s.preview(wrong))
        assertEquals("今日は司会をする",s.preview(right))
        assertTrue(s.accept(right))
        assertEquals("をする",s.remainingReading)
        assertEquals("今日は司会をする",s.preview(Candidate("をする","をする")))
        assertEquals(right,s.undo())
        assertEquals("しかい",s.selectedPrefix)
        assertEquals("今日は視界をする",s.preview(wrong))
        assertTrue(s.cancelPrefix())
        assertNull(s.selectedPrefix)
        assertEquals("しかいをする",s.remainingReading)
        assertEquals("今日はしかいをする",s.preview())
    }

    @Test fun rejectingStaleCandidatePreservesBothSides() {
        val s=ConversionSession("しじぶんかいて")
        to(s,"しじぶん")
        assertFalse(s.accept(pick("指示","しじ")))
        assertEquals("指示文かいて",s.preview(pick("指示文","しじぶん")))
        assertTrue(s.accept(pick("指示文","しじぶん")))
        assertEquals("指示文書いて",s.preview(Candidate("書いて","かいて")))
    }

    @Test fun explicitChoicePreservesLiteralSuffixAndKeepsKanjiSelectable() {
        val s=ConversionSession("きょうはの")
        val automatic=pick("今日は","きょうは")
        assertTrue(s.accept(automatic))
        assertFalse(s.preserveRemainder) // Existing auto-segment workflows do not change.
        s.undo()
        assertTrue(s.resizePrefix(-1))
        assertTrue(s.accept(automatic))
        assertTrue(s.preserveRemainder)
        val kanji=Candidate("野","の")
        val options=ConversionSession.withLiteralRemainderFirst(CandidateLists(all=listOf(kanji)),s.remainingReading,64)
        assertEquals(listOf("の","野"),options.all.map { it.text })
        assertEquals("今日はの",s.preview(options.all.first()))
        assertEquals("今日は野",s.preview(options.all.last()))
        assertNotNull(s.undo()); assertFalse(s.preserveRemainder)
    }

    @Test fun lengtheningBackToWholeReadingReturnsToNormalConversion() {
        val s=ConversionSession("しかい")
        assertFalse(s.resizePrefix(1))
        assertTrue(s.resizePrefix(-1)); assertEquals("しか",s.selectedPrefix)
        assertTrue(s.resizePrefix(-1)); assertEquals("し",s.selectedPrefix)
        assertFalse(s.canShorten); assertFalse(s.resizePrefix(-1))
        assertTrue(s.resizePrefix(1)); assertEquals("しか",s.selectedPrefix)
        assertTrue(s.resizePrefix(1)); assertNull(s.selectedPrefix)
        assertEquals("司会",s.preview(Candidate("司会","しかい")))
    }

    @Test fun noBrokenGraphemesOrKanaAndResourcesBounded() {
        val s=ConversionSession("ｶﾞきゃ👩‍💻の")
        val got=mutableListOf<String?>()
        while(s.resizePrefix(-1)) got+=s.selectedPrefix
        assertEquals(listOf("ｶﾞきゃ👩‍💻","ｶﾞきゃ","ｶﾞ"),got)
        assertFalse(ConversionSession("きゃ").canResize)
        assertFalse(ConversionSession("か".repeat(161)).canResize)
    }
}
