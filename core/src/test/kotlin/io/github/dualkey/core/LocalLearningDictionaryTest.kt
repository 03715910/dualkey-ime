package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class LocalLearningDictionaryTest {
    @Test fun realBundledDictionaryRevalidatesSelectedSegmentsAndRecallsWholeTechnicalTerm() {
        val tmp=File.createTempFile("dualkey-learning-test-",".dkl").apply { deleteOnExit() }
        val src=File("../app/src/main/assets/japanese/lexicon.dklz")
        GZIPInputStream(src.inputStream(),65536).use { stream -> tmp.outputStream().use { stream.copyTo(it) } }
        val engine=DictionaryConversionEngine(JapaneseLexicon.open(tmp))
        val r="じっきけんしょう"; val t="実機検証"
        val groups=listOf("じっき" to "実機","けんしょう" to "検証").map { (key,v) -> engine.learningUnits(key,v) }
        assertTrue(groups.all { it.isNotEmpty() })
        val term=requireNotNull(Personalization.confirmedTerm(r,t,groups))
        val saved=LearnedChoice(term.reading,term.text,2,10)
        fun select(on: Boolean)=JapaneseCandidates.generate(r,false,16,engine,
            history=if(on) listOf(saved) else emptyList(),now=10)
        val off=select(false)
        assertTrue(off.exact.none { it.evidence?.source==CandidateSource.HISTORY ||
            it.alternatives.any { e -> e.source==CandidateSource.HISTORY } })
        assertEquals(t,select(true).all.first().text)
        val recalled=select(true).exact.first()
        assertEquals(t,recalled.text)
        assertTrue((listOfNotNull(recalled.evidence)+recalled.alternatives)
            .any { it.source==CandidateSource.HISTORY && it.choice==saved })
        assertEquals(off,select(false))

        // Existing normal prefix suggestions may appear, but this multiword record must not
        // introduce/re-rank completions while the user has entered only part of the reading.
        assertFalse(engine.knownChoice(r,t))
        fun incomplete(history:List<LearnedChoice>)=JapaneseCandidates.generate(
            "じっきけんしょ",true,32,engine,history=history,now=10)
        assertEquals(incomplete(emptyList()),incomplete(listOf(saved.copy(count=30))))

        val stimulus=LearnedChoice("しげきち","刺激値",2,10)
        val before=JapaneseCandidates.generate(stimulus.reading,false,32,engine,now=10)
        val after=JapaneseCandidates.generate(stimulus.reading,false,32,engine,history=listOf(stimulus),now=10)
        assertTrue(before.all.indexOfFirst { it.text==stimulus.text }>0)
        assertEquals(stimulus.text,after.all.first().text)
    }
}
