package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class LatinPreferenceTest {
    companion object {
        private lateinit var engine: DictionaryConversionEngine
        private lateinit var semantic: JapaneseLexicon
        @JvmStatic @BeforeClass fun openBundledDictionaries() {
            fun open(name: String): JapaneseLexicon {
                val temp=File.createTempFile("dualkey-latin-$name-", ".dkl").apply { deleteOnExit() }
                GZIPInputStream(File("../app/src/main/assets/$name/lexicon.dklz").inputStream(),65536).use { input ->
                    temp.outputStream().use { input.copyTo(it) }
                }
                return JapaneseLexicon.open(temp)
            }
            engine=DictionaryConversionEngine(open("japanese"))
            semantic=open("semantic")
        }
    }

    private fun gen(key: String, history: List<LearnedChoice>, predict: Boolean=true, now: Long=300L)=
        JapaneseCandidates.generate(key,predict,48,engine,history,semantic=semantic,now=now,includeLeading=!predict)
    private fun choice(r: String,t: String,n: Int,last: Long=100L)=LearnedChoice(r,t,n,last)

    @Test fun repeatedSelectedSpellingMovesAcrossSectionsInPredictAndExplicitConversion() {
        for ((key,word) in listOf("こーでっくす" to "codex","まうす" to "mouse",
            "うぃんどうず" to "Windows","ぎっとはぶ" to "GitHub")) for (predict in listOf(true,false)) {
            val baseline=gen(key,emptyList(),predict).all
            assertTrue("$key / $predict",baseline.indexOfFirst { it.text==word }>0)
            assertEquals(baseline.first().text,gen(key,listOf(choice(key,word,1)),predict).all.first().text)
            val row=choice(key,word,2)
            val active=gen(key,listOf(row),predict)
            for (list in listOf(active.all,active.exact)) {
                assertEquals(word,list.first().text)
                assertEquals(1,list.count { it.text==word })
                assertTrue(list.first().directlyMatches(key))
                assertTrue(list.first().alternatives.any { it.choice==row })
            }
        }
    }

    @Test fun originalCaseReadingAndHistoryAreNotInvented() {
        val key="こーでっくす"; val selected=choice(key,"codex",8)
        assertTrue(SemanticConversion.isAttestedLatinSpelling("ｺｰﾃﾞｯｸｽ","codex","コーデックス",semantic,engine))
        assertFalse(SemanticConversion.isAttestedLatinSpelling(key,"Codex","コーデックス",semantic,engine))
        assertTrue(SemanticConversion.isAttestedLatinSpelling("ぎっとはぶ","GitHub","ギットハブ",null,engine))
        assertFalse(SemanticConversion.isAttestedLatinSpelling("ぎっとはぶ","github","ギットハブ",null,engine))
        for (other in listOf("こでっくす","こーでっ","こーでっくすです")) {
            assertEquals(gen(other,emptyList()).all.first().text,gen(other,listOf(selected)).all.first().text)
        }
        assertEquals("codex",gen("コーデックス",listOf(selected)).all.first().text)
        val initial=gen(key, emptyList()).all.first().text
        for (unverified in listOf("Codex","neverTypedSecret","someone@example.org","alpha beta","https://example.com","abc123","privateWord")) {
            val attacked=gen(key,listOf(choice(key,unverified,80)))
            assertEquals(initial,attacked.all.first().text)
            assertFalse(attacked.all.any { it.text==unverified })
            assertFalse(SemanticConversion.isAttestedLatinSpelling(key,unverified,"コーデックス",semantic,engine))
        }
        val stale=gen(key,listOf(choice(key,"codex",2,0)),now=91L*24*60*60*1000)
        assertEquals(initial,stale.all.first().text)
    }

    @Test fun strongerJapaneseChoiceWinsAndMeaningsUseTheSelectedSenses() {
        val key="こーでっくす"; val jp="コーデックス"
        assertEquals(jp,gen(key,listOf(choice(key,"codex",2,210),choice(key,jp,8,100))).all.first().text)
        assertEquals(jp,gen(key,listOf(choice(key,"codex",8,200),choice(key,jp,8,210))).all.first().text)
        assertEquals("codex",gen(key,listOf(choice(key,"codex",8,220),choice(key,jp,8,210))).all.first().text)
        val tone=SemanticConversion.suggestions("おと","音",semantic).first { it.text=="tone" }
        assertFalse(tone.text in SemanticConversion.equivalents(semantic,"おと","おと"))
        assertTrue(SemanticConversion.isAttestedLatinMeaning(tone,semantic,engine))
        assertFalse(SemanticConversion.isAttestedLatinMeaning(tone.copy(text="PrivateWord"),semantic,engine))
        assertFalse(SemanticConversion.isAttestedLatinMeaning(tone.copy(evidence=tone.evidence!!.copy(context="猫")),semantic,engine))
        assertFalse(SemanticConversion.isAttestedLatinSpelling("おと","tone","音",semantic,engine))
        assertEquals("水",gen("みず",listOf(choice("みず","water",60))).all.first().text)
    }
}
