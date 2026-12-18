package io.github.dualkey.core

import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test

/** Regression cases use the APK's real dictionary and NO learned or user dictionary entries. */
class PhraseContextRegressionTest {
    companion object {
        private lateinit var engine: DictionaryConversionEngine
        private lateinit var semantic: JapaneseLexicon
        @BeforeClass @JvmStatic fun openAssets() {
            fun load(folder: String): JapaneseLexicon {
                val file=File.createTempFile("dualkey-phrase-", ".dkl").apply { deleteOnExit() }
                GZIPInputStream(File("../app/src/main/assets/$folder/lexicon.dklz").inputStream(),65536).use { gz ->
                    file.outputStream().use { gz.copyTo(it) }
                }
                return JapaneseLexicon.open(file)
            }
            engine=DictionaryConversionEngine(load("japanese"))
            semantic=load("semantic")
        }
    }
    private fun query(reading: String, predicting: Boolean = false, context: Candidate? = null) =
        JapaneseCandidates.generate(reading,predicting,64,engine,semantic=semantic,
            includeLeading=!predicting,context=context).all
    @Test fun completeCompoundAndActorPronounAreNotConfused() {
        for (predicting in listOf(false,true)) for ((reading,text) in mapOf(
            "しじぶんかいて" to "指示文書いて",
            "しじぶんをかいて" to "指示文を書いて",
            "しじぶんのさくせい" to "指示文の作成",
            "しょうかいぶんかいて" to "紹介文書いて",
            "せつめいぶんをかく" to "説明文を書く",
            "わたしじぶんで" to "私自分で",
            "きょうはがっこうにいきます" to "今日は学校に行きます",
        )) {
            val actual=query(reading,predicting)
            assertEquals(reading,text,actual.first().text)
            assertNull("must consume the entire reading",actual.first().leading)
        }
        val fixed=query("しじぶんかいて")
        assertTrue("alternative parse remains available",fixed.any { it.text=="し自分書いて" })
        assertTrue(query("きょうはがっこうにいきます").take(4).any { it.text=="今日は" && it.leading!=null })
    }
    @Test fun unlearnedShortInflectionsCompeteWithExactWords() {
        for (predicting in listOf(false,true)) {
            val candidates=query("きた",predicting)
            for (surface in listOf("来た","着た","北")) assertTrue(surface,candidates.take(3).any { it.text==surface && it.directlyMatches("きた") })
            assertTrue(query("みた",predicting).take(3).any { it.text=="見た" })
            assertTrue(candidates.any { it.text=="きた" })
        }
    }
    @Test fun confirmedWordEndChangesRankingWithNoLearnedHistory() {
        for ((preceding,reading,expected) in listOf(
            Triple("友達が","ともだちが","来た"),Triple("コートを","こーとを","着た"),Triple("方角は","ほうがくは","北"),
        )) {
            val confirmed=query(reading).first { it.text==preceding && it.leading==null }
            assertTrue("existing selection carries a real POS",confirmed.evidence?.rightPos!=null)
            for (predicting in listOf(false,true)) {
                assertEquals(preceding,expected,query("きた",predicting,confirmed).first().text)
                assertEquals(preceding,expected,query("きた",predicting,Candidate(preceding,reading)).first().text)
            }
        }
        assertEquals(0,engine.confirmedParticleRight(Candidate("あずまが","あずまが")))
        assertEquals(0,engine.confirmedParticleRight(Candidate("a@bを","を")))
        val fresh=query("きた").take(3).map { it.text }
        assertEquals(listOf("来た","北","着た"),fresh)
    }
}
