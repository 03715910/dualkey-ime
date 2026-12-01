package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class JapaneseDictionaryTest {
    companion object {
        private lateinit var lexicon: JapaneseLexicon
        private lateinit var semantic: JapaneseLexicon
        @JvmStatic @BeforeClass fun load() {
            val asset = File("../app/src/main/assets/japanese/lexicon.dklz")
            val temp = File.createTempFile("dualkey-lexicon", ".dkl").apply { deleteOnExit() }
            GZIPInputStream(asset.inputStream(),65536).use { source -> temp.outputStream().use { source.copyTo(it) } }
            lexicon = JapaneseLexicon.open(temp)
            val meanings=File.createTempFile("dualkey-meanings", ".dkl").apply { deleteOnExit() }
            GZIPInputStream(File("../app/src/main/assets/semantic/lexicon.dklz").inputStream(),65536).use { source ->
                meanings.outputStream().use { source.copyTo(it) }
            }
            semantic=JapaneseLexicon.open(meanings)
        }
    }
    private val engine get() = DictionaryConversionEngine(lexicon)
    private fun words(reading: String, predict: Boolean = false, limit: Int = 30) =
        engine.candidates(reading, predict, limit).map { it.text }

    @Test fun dictionaryAttestedLoanwordsCanParticipateInsideWholeSentences() {
        val examples=mapOf(
            "がちゃはひかないでしょ？" to "ガチャは引かないでしょ？",
            "こんかいのがちゃはひかないでしょ？" to "今回のガチャは引かないでしょ？",
            "がちゃをひいたけど、ほしいきゃらくたーがでなかった" to "ガチャを引いたけど、欲しいキャラクターが出なかった",
            "がちゃを3かいひいてから、けっかをおしえてください" to "ガチャを3回引いてから、結果を教えてください",
            "がちゃはひかないでしょ？🙂" to "ガチャは引かないでしょ？🙂",
        )
        for ((reading,expected) in examples) {
            for (prediction in listOf(false,true)) {
                val values=JapaneseCandidates.generate(reading,prediction,64,engine,semantic=semantic)
                assertEquals(reading,expected,values.all.first().text)
                assertEquals(reading,expected,values.exact.first().text)
                assertTrue(values.all.first().text.contains("ガチャ"))
                assertTrue(values.all.any { it.text==reading })
                assertEquals(values.all.size,values.all.map { it.text }.distinct().size)
            }
        }
        val literal=JapaneseCandidates.generate("がちゃ",false,64,engine,semantic=semantic).exact.first { it.text=="ガチャ" }
        assertEquals(CandidateSource.JMDICT,literal.evidence?.source)
        assertTrue(engine.knownChoice("がちゃ","ガチャ",semantic))
        assertFalse(engine.knownChoice("がちゃ","カプセルトイ",semantic))
        val units=engine.learningUnits("がちゃをひきます","ガチャを引きます",semantic)
        assertEquals("ガチャを引きます",units.joinToString("") { it.text })
        assertEquals("がちゃをひきます",units.joinToString("") { it.reading })
        assertTrue(units.any { it.text=="ガチャ" && it.reading=="がちゃ" })
    }

    @Test fun negativeVerbSpellingsUseTheDictionaryFormAsWellAsTheInflectedCost() {
        for ((reading,expected) in mapOf(
            "ひかないでください" to "引かないでください",
            "ほんはよまないでください" to "本は読まないでください",
            "めーるをかかないつもりです" to "メールを書かないつもりです",
            "このぼたんはおさないでください" to "このボタンは押さないでください",
        )) assertEquals(reading,expected,words(reading).first())
    }

    @Test fun literalDigitsDoNotTurnOtherwiseRecognizedSentencesIntoUnknownReadings() {
        for ((reading,expected) in mapOf(
            "あしたのかいぎは10じからはじまります" to "明日の会議は10時から始まります",
            "らいしゅうのかいぎは15じからです" to "来週の会議は15時からです",
            "このどうがを2かいみてから、しりょうをよんでください" to "この動画を2回見てから、資料を読んでください",
        )) {
            val values=JapaneseCandidates.generate(reading,false,64,engine)
            assertEquals(reading,expected,values.all.first().text)
            assertEquals(reading,expected,values.exact.first().text)
            assertTrue(values.all.any { it.text==reading })
        }
    }

    @Test fun reconversionRecoversReadingsAndKeepsUnchangedSpansAndSeparators() {
        val converter=engine
        fun reconvert(text: String) = converter.reconvert(text) { converter.candidates(it,false,48) }.map { it.text }
        val homophones=reconvert("漢字")
        assertTrue(homophones.toString(),homophones.containsAll(listOf("感じ","かんじ","カンジ")))
        assertTrue("漢字" in reconvert("かんじ"))
        val mixed=reconvert("いい漢字です？ ABC🙂 てんき")
        assertTrue(mixed.toString(),"いい感じです？ ABC🙂 てんき" in mixed)
        assertTrue(mixed.toString(),"いい漢字です？ ABC🙂 天気" in mixed)
        assertTrue(reconvert("ABC ! 🙂").isEmpty())
        assertTrue(reconvert("あ".repeat(161)).isEmpty())
    }

    @Test fun broadVocabularyAndHomophones() {
        assertTrue(lexicon.entryCount > 1_000_000)
        for ((reading, spelling) in mapOf("かんじる" to "感じる", "ゆうしょう" to "優勝", "けんこう" to "健康",
            "かいはつ" to "開発", "そうぞう" to "想像", "かんきょう" to "環境", "しんかんせん" to "新幹線",
            "びじゅつかん" to "美術館", "きょうりょく" to "協力", "しょうがっこう" to "小学校")) {
            assertTrue("$reading → $spelling: ${words(reading)}", spelling in words(reading))
        }
        val homophones = words("かんじ", limit = 60)
        assertTrue(homophones.toString(), homophones.containsAll(listOf("感じ", "漢字", "幹事", "監事")))
        assertTrue("Multiple spellings are reachable", words("こうしょう", limit = 60).size >= 20)
    }
    @Test fun hundredsOfChoicesAndRareSingleKanjiRemainReachable() {
        val many=words("こう",false,1000)
        println("Single-kanji/word choices for こう: ${many.size}")
        assertTrue("More than the previous 60 choices: ${many.size}",many.size>100)
        assertTrue(words("よし",false,1000).toString(),"𠮷" in words("よし",false,1000))
        assertTrue(words("たか",false,1000).toString(),"髙" in words("たか",false,1000))
        val completion=engine.candidates("いいかん",true,100).first { it.text=="いい感じ" }
        assertEquals("いいかんじ",completion.reading)
    }
    @Test fun feelingPhraseAndSentenceAlternatives() {
        for (reading in listOf("いいかんじ", "いいかんじです", "かんじがいい", "きょうはいいてんきです", "にほんごをべんきょうします")) {
            println("$reading: ${words(reading).take(10)}")
        }
        assertEquals("いい感じ", words("いいかんじ").first())
        assertTrue(words("いいかんじ").toString(), "いい漢字" in words("いいかんじ"))
        assertEquals("いい感じです", words("いいかんじです").first())
        assertEquals("感じがいい", words("かんじがいい").first())
        assertEquals("今日は", words("きょうは").first())
        assertEquals("今日は日本語を勉強します", words("きょうはにほんごをべんきょうします").first())
    }
    @Test fun prefixAndSentencePredictionsUseLargeDictionary() {
        for (reading in listOf("かんじ", "いいかん", "とうきょ", "きょうはにほ")) println("predict $reading: ${words(reading, true).take(10)}")
        assertTrue(words("かんじ", true).toString(), "感じる" in words("かんじ", true))
        assertTrue(words("いいかん", true).toString(), "いい感じ" in words("いいかん", true))
        assertTrue(words("とうきょ", true).toString(), "東京" in words("とうきょ", true))
        assertTrue(words("きょうはにほ", true, 60).toString(), "今日は日本語" in words("きょうはにほ", true, 60))
    }
    @Test fun clausesStartingMidSentenceKeepHiraganaParticlesAndNaturalKanji() {
        val examples = mapOf(
            "のきごう" to "の記号",
            "についてです" to "についてです",
            "をさんこうにするといいかもしれません" to "を参考にするといいかもしれません",
            "はにほんごをべんきょうします" to "は日本語を勉強します",
            "のなかにあります" to "の中にあります",
        )
        for ((reading, expected) in examples) {
            val candidates = JapaneseCandidates.generate(reading, false, 64, engine)
            assertEquals(reading, expected, candidates.all.first().text)
            assertEquals(reading, expected, candidates.exact.first().text)
            assertTrue(reading, candidates.all.any { it.text == SemanticConversion.katakana(reading) })
        }
        assertEquals("あいおえう".repeat(33), words("あいおえう".repeat(33)).first())
    }
    @Test fun fullWidthSentenceMarksDoNotDemoteOtherwiseNaturalClauses() {
        val examples = mapOf(
            "こちらはかんりょうしていますか？" to "こちらは完了していますか？",
            "ですがこちらはかんりょうしていますか？" to "ですがこちらは完了していますか？",
            "にまにあいますか？" to "に間に合いますか？",
            "もおねがいできますか？" to "もお願いできますか？",
            "きょうのことはわすれないでね！" to "今日のことは忘れないでね！",
            "ごめん、ちょっとまってくれる？" to "ごめん、ちょっと待ってくれる？",
        )
        for ((reading, expected) in examples) {
            val candidates = JapaneseCandidates.generate(reading, false, 64, engine)
            assertEquals(reading, expected, candidates.all.first().text)
            assertEquals(reading, expected, candidates.exact.first().text)
        }
        assertEquals("でお願いします", words("でおねがいします").first())
        assertEquals("に間に合いますか?", words("にまにあいますか?").first())
    }
    @Test fun literalSymbolsInsideAReadingDoNotDemoteTheConvertedSentence() {
        val examples = mapOf(
            "こちらはかんりょうしていますか…" to "こちらは完了していますか…",
            "ですが、こちらはかんりょうしていますか⋯" to "ですが、こちらは完了していますか⋯",
            "このしりょう📝をあしたまでにかくにんしてください" to "この資料📝を明日までに確認してください",
            "では（きんようび）までにおねがいします。" to "では（金曜日）までにお願いします。",
            "ではこのあと かいぎをはじめます" to "ではこのあと 会議を始めます",
        )
        for ((reading, expected) in examples) {
            for (prediction in listOf(false, true)) {
                val candidates = JapaneseCandidates.generate(reading, prediction, 64, engine)
                assertEquals(reading, expected, candidates.all.first().text)
                assertEquals(reading, expected, candidates.exact.first().text)
                assertTrue(reading, candidates.all.any { it.text == reading })
                assertTrue(reading, candidates.all.any { it.text == SemanticConversion.katakana(reading) })
            }
        }
    }
    @Test fun aNearCompleteDictionaryWordIsVisibleWithoutChangingExplicitConversion() {
        val reading = "しんかんせ"
        val prediction = engine.candidates(reading, true, 64)
        assertTrue(prediction.take(3).any { it.text == "新幹線" && it.reading == "しんかんせん" })
        assertTrue(engine.candidates(reading, false, 64).none { it.text == "新幹線" })
        val full = engine.candidates("わたしは", true, 64)
        assertTrue(full.take(7).none { it.evidence?.addedReadingLength ?: 0 > 3 })
        assertTrue(full.any { it.text == "私は貝になりたい" })
    }

    @Test fun repeatedConfirmedContextRanksTheMatchingHomophoneWithoutChangingGeneralOrder() {
        val reading = "かみ"
        val now = 1L
        val context = Candidate("白い", "しろい")
        fun place(count: Int, previous: Candidate? = context) = JapaneseCandidates.generate(reading, false, 64, engine,
            continuations = listOf(LearnedContinuation(context.text, "紙", reading, count, now)),
            context = previous, now = now).all.indexOfFirst { it.text == "紙" } + 1
        assertEquals(place(0), place(1))
        assertTrue(place(0) > 1)
        assertEquals(1, place(8))
        assertEquals(place(0), place(8, Candidate("長い", "ながい")))
    }

    @Test fun fullAndLeadingChoicesUseTheSameLatticeWithoutChangingTheOtherModes() {
        val reading = "きょうはがっこうにいきます"
        fun lists(key: String, predict: Boolean = false, previousRight: Int = 0) = JapaneseCandidates.generate(
            key, predict, 64, engine, semantic = semantic, includeLeading = true, previousRight = previousRight)
        val first = lists(reading)
        assertEquals("今日は学校に行きます", first.all.first().text)
        val session = ConversionSession(reading)
        val today = first.all.first { it.text == "今日は" && it.leading != null }
        assertTrue(first.all.take(10).any { it.text == "今日" && it.leading != null })
        assertTrue(first.exact.none { it.leading != null })
        assertTrue(first.emoji.none { it.leading != null })
        assertTrue(first.face.none { it.leading != null })
        assertTrue(lists(reading, predict = true).all.none { it.leading != null })
        assertTrue(session.accept(today))
        val second = lists(session.remainingReading, previousRight = today.evidence!!.rightPos!!)
        val school = second.all.first { it.text == "学校に" && it.leading != null }
        assertTrue(session.accept(school))
        val rest = lists(session.remainingReading, previousRight = school.evidence!!.rightPos!!)
        assertEquals("今日は学校に行きます", session.preview(rest.all.first()))
    }

    @Test fun aReadingBeyondTheFullLatticeLimitRetainsItsUnconvertedSuffix() {
        val clause = "きょうはがっこうにいきます。"
        val reading = clause.repeat(15)
        val results = JapaneseCandidates.generate(reading, false, 64, engine, includeLeading = true)
        val head = results.all.first { it.text == "今日は" && it.leading != null }
        val session = ConversionSession(reading)
        assertTrue(session.accept(head))
        assertEquals(reading.removePrefix("きょうは"), session.remainingReading)
        assertTrue(results.all.any { it.text == reading && it.leading == null })
    }

    @Test fun aConjugatedPredicateCanOutrankAnUnrelatedKatakanaHomophone() {
        val reading = "あしたはあめがふるかもしれません"
        val values = JapaneseCandidates.generate(reading, false, 64, engine, semantic = semantic)
        assertEquals("明日は雨が降るかもしれません", values.all.first().text)
        assertTrue(values.all.any { it.text == SemanticConversion.katakana(reading) })
        assertTrue(words("ふる", false, 64).contains("フル"))
    }
    @Test fun userDictionaryLiteralsAndNormalization() {
        val custom = DictionaryConversionEngine(lexicon) { mapOf("でゅある" to listOf("DualKey")) }
        assertEquals("DualKey", custom.candidates("でゅある", false, 30).first().text)
        assertTrue(custom.candidates("でゅあるをつかう", false, 30).any { it.text == "DualKeyを使う" })
        assertEquals("いい感じ", words("ｲｲｶﾝｼﾞ").first())
        assertTrue(words("みちのご😀").any { it.endsWith("😀") })
        assertTrue(words("かんじ").containsAll(listOf("かんじ", "カンジ")))
        assertTrue(words("", true).isEmpty())
        assertTrue(words("あ".repeat(200), true).isNotEmpty())
    }
    @Test fun indexedLookupDoesNotScanDictionaryPerKeystroke() {
        // A generous regression ceiling, not a claim about Samsung device latency.
        repeat(2) { words("いいかんじです", true) }
        val start = System.nanoTime()
        repeat(6) { for (input in listOf("あ", "かん", "いいかんじ", "きょうはにほ", "きょうはいいてんきですね")) words(input, true) }
        val millis = (System.nanoTime() - start) / 1_000_000
        println("30 dictionary/prediction searches: ${millis}ms")
        assertTrue("Bounded indexed search: ${millis}ms", millis < 15_000)
    }
    @Test fun learningUsesKnownUnitsRatherThanAnArbitraryInputSentence() {
        val reading="にほんごをべんきょうします"
        val surface=engine.candidates(reading,false,30).first().text
        val units=engine.learningUnits(reading,surface)
        assertTrue(units.isNotEmpty())
        assertEquals(reading,units.joinToString("") { it.reading })
        assertEquals(surface,units.joinToString("") { it.text })
        assertTrue(units.all { engine.knownChoice(it.reading,it.text) && it.text.length<=32 })
        val arbitrary="あいおえうえお".repeat(10)
        assertTrue(engine.learningUnits(arbitrary,arbitrary).none { it.reading==arbitrary || it.text==arbitrary })
    }
    @Test fun learnedWordCostsParticipateInsideASentence() {
        val before=engine.candidates("かんじがいい",false,100).map { it.text }
        val after=JapaneseCandidates.generate("かんじがいい",false,100,engine,history=listOf(LearnedChoice("かんじ","漢字",1000,1)),now=1).all.map { it.text }
        assertTrue(after.toString(),"漢字がいい" in after)
        assertTrue("$before -> $after",after.indexOf("漢字がいい")<=before.indexOf("漢字がいい"))
        val details=JapaneseCandidates.generate("かんじがいい",false,100,engine,
            history=listOf(LearnedChoice("かんじ","漢字",1000,1)),now=1).all.first { it.text=="漢字がいい" }.evidence!!
        assertTrue(details.learningDiscount in 1..400)
        assertNotNull(details.cost)
    }
    @Test fun typedAndExplicitRankingKeepDirectFormsWithoutWeakShortSuffixes() {
        val expressions=ExpressionCandidates(words=mapOf("にこ" to listOf("2個","２個","二個")),
            symbols=mapOf("てんてんてん" to listOf("…","・・・","⋯")))
        for (prediction in listOf(true,false)) {
            val nico=JapaneseCandidates.generate("にこ",prediction,100,engine,expressions=expressions)
            assertEquals(listOf("2個","２個","二個","ニコ","にこ"),nico.all.take(5).map { it.text })
            assertTrue(nico.all.none { it.evidence?.reason==CandidateReason.TAIL })
            assertTrue(nico.exact.none { it.text in listOf("に来","にこれ","にコメント","に公開") })
            val ellipsis=JapaneseCandidates.generate("てんてんてん",prediction,100,engine,expressions=expressions)
            assertTrue(ellipsis.all.take(3).any { it.text=="…" })
            assertTrue(ellipsis.exact.any { it.text=="⋯" })
            assertEquals("日本語",engine.candidates("にほんご",prediction,100).first().text)
            assertTrue(engine.candidates("にほんご",prediction,100).take(5).none { it.text=="日本5" })
        }
        assertTrue(engine.candidates("おは",true,100).take(3).any { it.text=="おはよう" })
        assertFalse(engine.candidates("おは",false,100).any { it.text=="おはよう" })
    }

    @Test fun modesHaveIndependentCandidateBudgetsAndDedupKeepsAllEvidence() {
        val emoji=(1..45).map { "😀$it" }
        val faces=(1..45).map { "(^_^)$it" }
        val expressions=ExpressionCandidates(ja=ExpressionIndex(mapOf("こう" to emoji)),
            faces=ExpressionIndex(mapOf("こう" to faces)))
        val lists=JapaneseCandidates.generate("こう",true,100,engine,expressions=expressions)
        assertEquals(100,lists.exact.size)
        assertTrue(lists.exact.any { candidate -> lists.all.none { it.text==candidate.text } })
        assertTrue(lists.exact.all { it.directlyMatches("こう") })
        val expanded=JapaneseCandidates.generate("こう",true,10000,engine,expressions=expressions)
        assertEquals(emoji,expanded.emoji.map { it.text })
        assertEquals(faces,expanded.face.map { it.text })

        val entries=ExpressionCandidates(words=mapOf("にこ" to listOf("二個")))
        val history=listOf(LearnedChoice("にこ","二個",4,10))
        val result=JapaneseCandidates.generate("にこ",true,100,engine,history=history,expressions=entries,now=10)
        val candidate=result.all.single { it.text=="二個" }
        val provenance=listOfNotNull(candidate.evidence)+candidate.alternatives
        assertTrue(provenance.any { it.reason==CandidateReason.COUNTER })
        assertTrue(provenance.any { it.reason==CandidateReason.DICTIONARY_EXACT && it.wordCost!=null })
        assertTrue(provenance.any { it.reason==CandidateReason.LEARNED && it.choice==history.single() })
    }

    @Test fun repeatedSymbolSelectionsPromoteTheOriginalReadingWithoutCrowdingShortPrefixes() {
        val reading = "てんてんてん"
        val now = 200L * 24 * 60 * 60 * 1000
        val expressions = ExpressionCandidates(symbols = mapOf(
            "てん" to listOf("・", "、", "."), "てんてん" to listOf("‥", "・・", ":"),
            reading to listOf("…", "・・・", "⋯", "……", "⋮", "⋱"),
        ))
        fun results(key: String, uses: Int, prediction: Boolean = true, lastUsed: Long = now) =
            JapaneseCandidates.generate(key, prediction, 64, engine, expressions = expressions, now = now,
                history = listOf(LearnedChoice(reading, "⋯", uses, lastUsed), LearnedChoice(reading, "…", 1, now)))
        fun List<Candidate>.rank(text: String) = indexOfFirst { it.text == text } + 1
        for (prediction in listOf(true, false)) {
            val before = results(reading, 0, prediction).all
            val afterOne = results(reading, 1, prediction).all
            val after = results(reading, 6, prediction).all
            assertEquals(1, before.rank("…"))
            assertEquals(3, before.rank("⋯"))
            assertEquals(before.rank("⋯"), afterOne.rank("⋯"))
            assertEquals(1, after.rank("⋯"))
            assertTrue(after.rank("…") > 1)
            println("prediction=$prediction: ⋯ rank ${before.rank("⋯")} -> ${after.rank("⋯")} (6 uses); … rank ${after.rank("…")} (1 use)")
        }
        assertTrue(results("てんてん", 2).all.none { it.text == "⋯" })
        assertTrue(results("てん", 5).all.none { it.text == "⋯" })
        for ((key, uses) in listOf("てんてん" to 3, "てん" to 6)) {
            val lists = results(key, uses)
            val candidate = lists.all.single { it.text == "⋯" }
            assertEquals(reading, candidate.reading)
            assertEquals(key.length, candidate.evidence?.matchedLength)
            assertEquals(CandidateKind.SYMBOL, candidate.kind)
            assertEquals(3, lists.all.rank("⋯"))
            assertTrue(lists.exact.none { it.text == "⋯" })
            assertTrue(results(key, uses, prediction = false).all.none { it.text == "⋯" })
            assertEquals(results(key, 0).all.first().text, lists.all.first().text)
            println("$key: ⋯ rank ${lists.all.rank("⋯")} ($uses uses)")
        }
        assertEquals(results("て", 0).all.map { it.text }, results("て", 100).all.map { it.text })
        assertTrue(results("てん", 6, lastUsed = 0).all.none { it.text == "⋯" })
        val bothUsed = JapaneseCandidates.generate(reading, false, 64, engine, expressions = expressions, now = now,
            history = listOf(LearnedChoice(reading, "⋯", 30, now), LearnedChoice(reading, "…", 10, now)))
        assertEquals("⋯", bothUsed.all.first().text)

        // Mozc's bundled symbol dictionary also lists ⋯ under the shorter てん reading.
        val overlapping = JapaneseCandidates.generate("てん", true, 10000, engine, expressions = expressions, now = now,
            symbols = mapOf("てん" to listOf("・", "、", "⋯")),
            history = listOf(LearnedChoice(reading, "⋯", 6, now)))
        assertEquals(3, overlapping.all.rank("⋯"))
        assertEquals(reading, overlapping.all.single { it.text == "⋯" }.reading)
        assertEquals("てん", overlapping.exact.single { it.text == "⋯" }.reading)
    }

    @Test fun relatedSymbolWidthsAreDistinctAndTheMoreUsedWidthRanksFirst() {
        val reading="かっこ"
        val entries=mapOf(reading to listOf("（）", "「」", "［］", "｛｝"), "ころん" to listOf("："), "てん" to listOf("…","⋯"))
        val expressions=ExpressionCandidates(symbols=entries)
        val now=1L
        fun result(vararg history: LearnedChoice) = JapaneseCandidates.generate(reading, false, 64, engine,
            expressions=expressions,history=history.toList(),now=now)
        val defaults=result().exact.map { it.text }
        assertTrue(defaults.toString(),defaults.containsAll(listOf("（）","()","「」","｢｣","［］","[]","｛｝","{}")))
        assertTrue(defaults.indexOf("（）")<defaults.indexOf("()"))
        for ((full,half) in listOf(0 to 1, 3 to 9, 10 to 4)) {
            val ranks=result(LearnedChoice(reading,"（）",full,now),LearnedChoice(reading,"()",half,now))
            for (candidates in listOf(ranks.all,ranks.exact)) {
                val first=if (full>half) "（）" else "()"
                val second=if (full>half) "()" else "（）"
                assertTrue(candidates.indexOfFirst { it.text==first } in 0 until candidates.indexOfFirst { it.text==second })
                assertEquals(1,candidates.count { it.text==first })
            }
        }
        assertTrue(SymbolCandidates.contains(entries,reading,"()"))
        assertEquals(listOf("：",":"),SymbolCandidates.candidates("ころん",entries,false).map { it.text })
        assertEquals(listOf("…","⋯"),SymbolCandidates.candidates("てん",entries,false).map { it.text })
        assertFalse(SymbolCandidates.isBracketPair("(T_T)"))
    }

    @Test fun conversionKeepsTheChosenPunctuationWidthInTheReading() {
        assertTrue(JapaneseCandidates.generate("こんにちわ", false, 64, engine).all.any { it.text == "こんにちは" })
        for (mark in listOf("！", "？", "!", "?")) {
            val reading = "ほんとう$mark"
            val results = JapaneseCandidates.generate(reading, false, 64, engine)
            assertTrue(results.exact.any { it.text == reading && it.directlyMatches(reading) })
            assertTrue(results.all.any { it.text == "本当$mark" })
        }
    }
}
