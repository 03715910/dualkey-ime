package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class LocalLearningPolicyTest {
    private val reading="じっきけんしょう"
    private val text="実機検証"
    private val parts=listOf(Candidate("実機","じっき"),Candidate("検証","けんしょう"))
    private val now=1_800_000_000_000L
    private fun recall(history: List<LearnedChoice>,key: String=reading,verified: List<Candidate> = parts) =
        Personalization.recallConfirmedTerms(key,history,now) { verified }

    @Test fun explicitCompoundCanReplaceItsUnitsAsOneObservation() {
        val term=Personalization.confirmedTerm(reading,text,listOf(parts))
        assertEquals(Candidate(text,reading),term)
        assertEquals(term,Personalization.confirmedTerm(reading,text,parts.map { listOf(it) }))
        assertNull(Personalization.confirmedTerm(reading,text,listOf(listOf(Candidate(text,reading)))))
        assertNull(Personalization.confirmedTerm(reading,text,listOf(parts,emptyList())))
        assertNull(Personalization.confirmedTerm(reading,text,listOf(parts.dropLast(1))))
    }

    @Test fun commonWorkVocabularyComposesInsteadOfHardcodingOneSentence() {
        listOf("しじぶんかいて" to "指示文書いて","しようしょをさくせい" to "仕様書を作成",
            "にゅうりょくのりれき" to "入力の履歴","でーたをかいせき" to "データを解析",
            "つうしんせってい" to "通信設定","へんかんこうほ" to "変換候補"
        ).forEach { (r,t) -> assertTrue(t,Personalization.reusableTermShape(r,t)) }
    }

    @Test fun arbitraryTextPersonalNamesIdentifiersAndSingleNounsDoNotBecomeWholePhrases() {
        listOf("山田さんを確認","田中の実機","今日は学校に行きます","解析結果は秘密",
            "入力123456","APIキー","https://sample.invalid/入力","データ@例","出力\n設定","入力",
            "実機で検証してからあの人に送る"
        ).forEach { assertFalse(it,Personalization.reusableTermShape("にゅうりょく",it)) }
        assertFalse(Personalization.reusableTermShape("xxyy",text))
    }

    @Test fun disabledNewSingleStaleOrUnverifiedEntriesCannotIntroduceDirectRecall() {
        assertTrue(recall(emptyList()).isEmpty())
        val row=LearnedChoice(reading,text,1,now)
        assertTrue(recall(listOf(row)).isEmpty())
        val twice=row.copy(count=2)
        assertTrue(recall(listOf(twice.copy(lastUsed=now-91L*24*60*60*1000))).isEmpty())
        assertTrue(recall(listOf(twice),key="じっき").isEmpty())
        assertTrue(recall(listOf(twice),verified=emptyList()).isEmpty())
        assertTrue(recall(listOf(twice),verified=parts.reversed()).isEmpty())
        assertTrue(recall(listOf(twice),verified=listOf(Candidate(text,reading,CandidateKind.SYMBOL))).isEmpty())
        val result=recall(listOf(twice,twice)).single()
        assertEquals(text,result.text)
        assertEquals(twice,result.evidence?.choice)
        assertTrue(result.directlyMatches(reading))
    }
}
