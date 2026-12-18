package io.github.dualkey.core

import org.junit.Assert.*
import org.junit.Test

class InputTest {
    @Test fun standardRomaji() {
        mapOf("KYO" to "きょ", "KYOU" to "きょう", "KYOUHA" to "きょうは", "NIHONGO" to "にほんご", "SHA" to "しゃ",
            "CHA" to "ちゃ", "TTA" to "った", "NNNA" to "んな", "gakkou" to "がっこう", "kan'i" to "かんい",
            "shinjuku" to "しんじゅく", "xtsu" to "っ", "ltsu" to "っ", "kya" to "きゃ", "fa" to "ふぁ", "va" to "ゔぁ").forEach { (r,k) -> assertEquals(r,k,Romaji.convert(r,true)) }
    }
    @Test fun cRowAndAlternativeSpellingsConvertWithoutLeavingLatinLetters() {
        val groups=listOf(
            "ca ci cu ce co" to "か し く せ こ", "qa qi qu qe qo" to "くぁ くぃ く くぇ くぉ",
            "vya vyi vyu vye vyo vu" to "ゔゃ ゔぃ ゔゅ ゔぇ ゔょ ゔ",
            "kyi gyi syi zyi tyi cyi dyi nyi hyi byi pyi myi ryi jyi" to "きぃ ぎぃ しぃ じぃ ちぃ ちぃ ぢぃ にぃ ひぃ びぃ ぴぃ みぃ りぃ じぃ",
            "tha thu tho dha dhu dho" to "てゃ てゅ てょ でゃ でゅ でょ",
            "t'i t'yu t'u d'i d'yu d'u" to "てぃ てゅ とぅ でぃ でゅ どぅ",
            "fya fyu fyo hwa hwi hwe hwo hwyu" to "ふゃ ふゅ ふょ ふぁ ふぃ ふぇ ふぉ ふゅ",
            "xn wu lyi xyi lye xye wyi wye" to "ん う ぃ ぃ ぇ ぇ ゐ ゑ",
            "wha whi whu whe who" to "うぁ うぃ う うぇ うぉ",
            "swa swi swu swe swo zwa zwi zwu zwe zwo" to "すぁ すぃ すぅ すぇ すぉ ずぁ ずぃ ずぅ ずぇ ずぉ",
            "chi shi ji tsu fu" to "ち し じ つ ふ",
            "coco cco qqo matcha" to "ここ っこ っくぉ まっちゃ")
        groups.forEach { (left,right) ->
            val keys=left.split(' '); val expected=right.split(' ')
            assertEquals(keys.size, expected.size)
            keys.zip(expected).forEach { (raw,kana) ->
                val composer=Composer()
                raw.forEach { composer.append(it.toString()) }
                assertEquals(raw, kana, composer.text)
                assertEquals(raw, kana, composer.reading)
            }
        }
        assertRomajiSteps("cco",listOf("c","cc","っこ"))
        assertRomajiSteps("tcha",listOf("t","tc","tch","っちゃ"))
        val composer=Composer(); composer.append("co"); assertTrue(composer.delete()); assertTrue(composer.isEmpty)
    }
    @Test fun incompleteAndN() {
        assertEquals("ky",Romaji.convert("KY"))
        assertEquals("n",Romaji.convert("n"))
        assertEquals("ん",Romaji.convert("n",true))
        assertEquals("ん",Romaji.convert("nn"))
        assertEquals("ん",Romaji.convert("NN",true))
        assertEquals("かんp",Romaji.convert("kanp"))
        assertEquals("こんや",Romaji.convert("kon'ya"))
        assertEquals("んあ",Romaji.convert("n'a"))
    }
    @Test fun mixedFlickAndRomajiDeletion() {
        val c=Composer(); c.append("あ"); c.append("kyo"); assertEquals("あきょ",c.text)
        c.delete(); assertEquals("あき",c.text); c.append("u"); assertEquals("あきう",c.text)
        c.clear(); assertTrue(c.isEmpty); assertFalse(c.delete())
        c.append("あ😀"); c.delete(); assertEquals("あ",c.text)
    }
    @Test fun repeatedLettersOnlyFormSokuonBeforeAValidSyllable() {
        assertRomajiSteps("www", listOf("w", "ww", "www"))
        assertRomajiSteps("wa", listOf("w", "わ"))
        assertRomajiSteps("wwa", listOf("w", "ww", "wわ"))
        assertRomajiSteps("kko", listOf("k", "kk", "っこ"))
        assertRomajiSteps("tta", listOf("t", "tt", "った"))
        assertRomajiSteps("kkya", listOf("k", "kk", "kky", "っきゃ"))
        assertRomajiSteps("aa", listOf("あ", "ああ"))
        assertRomajiSteps("kyou", listOf("k", "ky", "きょ", "きょう"))
    }

    @Test fun doubleNConsumesBothKeysBeforeTheNextSyllable() {
        assertRomajiSteps("nnka", listOf("n", "ん", "んk", "んか"))
        assertRomajiSteps("nna", listOf("n", "ん", "んあ"))
        assertRomajiSteps("nni", listOf("n", "ん", "んい"))
        assertRomajiSteps("nnu", listOf("n", "ん", "んう"))
        assertRomajiSteps("nne", listOf("n", "ん", "んえ"))
        assertRomajiSteps("nno", listOf("n", "ん", "んお"))
        assertRomajiSteps("nnwa", listOf("n", "ん", "んw", "んわ"))
        assertRomajiSteps("nnya", listOf("n", "ん", "んy", "んや"))
        assertRomajiSteps("nn?", listOf("n", "ん", "ん？"))
        assertRomajiSteps("na", listOf("n", "な"))
        assertRomajiSteps("ni", listOf("n", "に"))
        assertRomajiSteps("nka", listOf("n", "んk", "んか"))
        val composer = Composer()
        composer.append("nnk")
        assertTrue(composer.delete())
        assertEquals("ん", composer.text)
        composer.append("a")
        assertEquals("んあ", composer.reading)
        composer.clear()
        composer.append("ww")
        assertTrue(composer.delete())
        composer.append("a")
        assertEquals("わ", composer.reading)
    }

    @Test fun twoExplicitDoubleNsCanEncloseAVowelWithoutLosingTheOtherReading() {
        val composer = Composer()
        for ((keys, reading, alternate) in listOf(
            Triple("genninn", "げんいん", "げんにん"),
            Triple("genninnga", "げんいんが", "げんにんが"),
            Triple("tenninn", "てんいん", "てんにん"),
            Triple("sennenn", "せんえん", "せんねん")
        )) {
            composer.replace(keys)
            assertEquals(keys, reading, composer.text)
            assertEquals(keys, reading, composer.reading)
            assertEquals(keys, alternate, composer.alternateReading)
        }
        composer.replace("konnnichiha")
        assertEquals("こんにちは", composer.reading)
        assertNull(composer.alternateReading)
        composer.replace("genninn")
        assertTrue(composer.delete())
        assertEquals("げんい", composer.reading)
        composer.append("nn")
        assertEquals("げんいん", composer.reading)
    }

    @Test fun confirmedDoubleNReadingIsStableAfterEachKeyIncludingDigits() {
        val composer=Composer()
        val displays=listOf("g","げ","げn","げん","げんい","げんいn","げんいん")
        val readings=listOf("g","げ","げん","げん","げんい","げんいん","げんいん")
        "genninn".forEachIndexed { index,key ->
            composer.append(key.toString())
            assertEquals("visible after ${index+1} keys",displays[index],composer.text)
            assertEquals("reading after ${index+1} keys",readings[index],composer.reading)
        }
        composer.replace("genn")
        composer.append("2")
        assertEquals("げん2",composer.text)
        assertEquals("げん2",composer.reading)
        composer.replace("nn")
        composer.append("na")
        assertEquals("んな",composer.text)
        composer.replace("nn")
        composer.append("ni")
        assertEquals("んに",composer.text)
        composer.replace("nn")
        composer.append("nya")
        assertEquals("んにゃ",composer.text)
    }

    private fun assertRomajiSteps(keys: String, displays: List<String>) {
        val composer = Composer()
        keys.forEachIndexed { index, key ->
            composer.append(key.toString())
            val prefix = keys.take(index + 1)
            assertEquals(prefix, displays[index], composer.text)
            assertEquals("$prefix on commit", if (prefix == "n") "ん" else displays[index], composer.reading)
        }
    }
    @Test fun deletesConvertedKanaRatherThanOriginalRomaji() {
        listOf("ka" to "", "k" to "", "ky" to "k", "nn" to "", "nna" to "ん",
            "tta" to "っ", "kyo" to "き", "nihongo" to "にほん", "kan" to "か").forEach { (raw,expected) ->
            val c=Composer(); c.append(raw); assertTrue(c.delete()); assertEquals(raw,expected,c.text)
        }
        val c=Composer(); c.append("kak"); c.delete(); assertEquals("か",c.text)
        c.append("na"); assertEquals("かな",c.text); c.delete(); c.delete(); assertTrue(c.isEmpty)
    }
    @Test fun japanesePunctuationIsFullWidthWithoutChangingNumbersOrRomajiN() {
        assertEquals("？！（）：；＠１２",Romaji.convert("?!():;@１２"))
        assertEquals("、。「」・ー1230",Romaji.convert(",.[]/-1230"))
        assertEquals("かんい",Romaji.convert("kan'i"))
        assertEquals("ん？",Romaji.convert("n?"))
    }
    @Test fun kanjiSentencesAndUserDictionary() {
        val engine=LocalConversionEngine { mapOf("でゅある" to listOf("DualKey")) }
        assertEquals("今日",engine.candidates("きょう",false,10).first().text)
        assertTrue(engine.candidates("きょう",false,10).any { it.text=="京都" })
        assertEquals("今日は",engine.candidates("きょうは",false,10).first().text)
        assertEquals("日本語",engine.candidates("にほんご",false,10).first().text)
        assertEquals("今日は日本語を勉強します",engine.candidates("きょうはにほんごをべんきょうします",false,10).first().text)
        assertEquals("DualKey",engine.candidates("でゅある",false,10).first().text)
        assertTrue(engine.candidates("にほ",true,10).any { it.text=="日本語" })
        assertTrue(engine.candidates("",true,10).isEmpty())
    }
    @Test fun englishPredictions() { assertEquals(listOf("hello","help","helmet"),EnglishPrediction.candidates("hel",10)); assertEquals("Hello",EnglishPrediction.candidates("Hel",1).first()) }
    @Test fun hardwareDisplayLifecycle() {
        val c=VisibilityController(); assertEquals(DisplayMode.FULL,c.mode)
        c.connectionChanged(true); assertEquals(DisplayMode.HIDDEN,c.mode)
        c.manual=DisplayMode.FULL; c.connectionChanged(true); assertEquals(DisplayMode.FULL,c.mode)
        c.manual=DisplayMode.COMPACT; assertEquals(DisplayMode.COMPACT,c.mode)
        c.connectionChanged(false); assertEquals(DisplayMode.FULL,c.mode)
        c.connectionChanged(true,DisplayMode.COMPACT); assertEquals(DisplayMode.COMPACT,c.mode)
        c.toggle(); assertEquals(DisplayMode.FULL,c.mode); c.toggle(); assertEquals(DisplayMode.HIDDEN,c.mode)
    }
    @Test fun explicitHardwarePolicy() {
        val c=VisibilityController(); c.policy=HardwarePolicy.COMPACT; c.connectionChanged(true)
        assertEquals(DisplayMode.COMPACT,c.mode); c.policy=HardwarePolicy.FULL; assertEquals(DisplayMode.FULL,c.mode)
        c.policy=HardwarePolicy.HIDDEN; assertEquals(DisplayMode.HIDDEN,c.mode)
        c.connectionChanged(false); assertEquals(DisplayMode.FULL,c.mode)
    }
}
