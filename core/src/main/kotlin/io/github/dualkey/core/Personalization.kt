package io.github.dualkey.core

import java.text.Normalizer

data class LearnedChoice(val reading: String, val text: String, val count: Int, val lastUsed: Long)

object Personalization {
    internal const val literalPunctuation = "！？…（）"
    private val betweenLiteralPunctuation = Regex("[^$literalPunctuation]+")

    fun normalize(reading: String): String = Normalizer.normalize(reading,Normalizer.Form.NFKC)
        .map { if (it in 'ァ'..'ヶ') it-0x60 else it }.joinToString("")

    /** Shared by dictionary lookup and user-selected conversion ranges; keep literal punctuation intact. */
    fun normalizeComposition(reading: String): String =
        if (reading.any { it in literalPunctuation }) betweenLiteralPunctuation.replace(reading) { normalize(it.value) }
        else normalize(reading)

    fun valid(reading: String,text: String): Boolean = reading.length in 1..80 && text.length in 1..160 &&
        reading.all { it in 'ぁ'..'ゖ' || it=='ー' } && text.none { it.isISOControl() } &&
        !text.contains('@') && !text.contains("://")

    private const val HALF_LIFE = 90L * 24 * 60 * 60 * 1000

    internal fun recentUses(choice: LearnedChoice, now: Long): Int {
        val age = (now - choice.lastUsed.coerceAtLeast(0)).coerceAtLeast(0)
        return choice.count shr (age / HALF_LIFE).coerceAtMost(30).toInt()
    }

    /** Each doubling after the first selection buys one step, with a four-step ceiling. */
    internal fun strength(choice: LearnedChoice?, now: Long): Int {
        if (choice == null || choice.count < 2) return 0
        return (31 - Integer.numberOfLeadingZeros(recentUses(choice, now))).coerceIn(0, 4)
    }

    // A closed vocabulary for *combining* short, reusable technical terms. Do not turn
    // a successful conversion of an arbitrary message/name into whole-sentence history.
    private val termNouns = ("指示 仕様 解析 実験 計測 検証 測定 研究 集計 処理 刺激 波形 結果 条件 評価 " +
        "入力 出力 変換 候補 予測 学習 辞書 編集 検索 設定 更新 通信 接続 " +
        "端末 実機 開発 環境 動作 性能 表示 画面 履歴 画像 音声 言語 文字 列 " +
        "データ モデル アプリ テスト サーバー キーボード プログラム ファイル システム " +
        "機械 圧力 荷重 移動 感覚 記録 比較 数値 表現 判定 計算 " +
        "VR IME USB GPU CPU API Unity Blender Android").split(' ').groupBy { it.first() }
    private val termEndings = listOf("文","書","表","用","値","数","率","量","式","中","後","前","別")
    private val actionEndings = setOf("確認","確認する","確認して","保存","保存する","保存して",
        "作成","作成する","作成して","表示","表示する","表示して","検証","検証する","検証して",
        "解析","解析する","解析して","変更","変更する","変更して","書く","書いて","調べる","調べて")
    private fun actionTail(s: String): Boolean = s in actionEndings ||
        (s.startsWith("を") || s.startsWith("で")) && s.substring(1) in actionEndings
    private fun termTail(s: String): Boolean = s in termEndings || actionTail(s) ||
        termEndings.any { s.startsWith(it) && actionTail(s.substring(it.length)) }

    /** Accept combinations, not an arbitrary first word followed by a technical suffix. */
    fun reusableTermShape(reading: String, text: String): Boolean {
        if (reading.length !in 3..24 || text.length !in 2..18 ||
            !valid(reading,text) || !ClipboardPrivacy.retain(text,false)) return false
        fun nounEnd(start: Int, count: Int): Boolean {
            for (noun in termNouns[text[start]].orEmpty()) {
                if (!text.startsWith(noun,start)) continue
                val next=start+noun.length
                if (next==text.length) { if (count>=2) return true; continue }
                val rest=text.substring(next)
                if (termTail(rest)) return true
                if (count<3) {
                    if (nounEnd(next,count+1)) return true
                    if (text[next]=='の' && next+1<text.length && nounEnd(next+1,count+1)) return true
                }
            }
            return false
        }
        return nounEnd(0,1)
    }

    /** The caller supplies only units verified by the current dictionary; require full coverage. */
    fun matchesTerm(reading: String,text: String,units: List<Candidate>): Boolean =
        units.size in 1..12 && units.all { it.kind==CandidateKind.WORD && valid(it.reading,it.text) } &&
            units.joinToString("") { it.reading }==reading && units.joinToString("") { it.text }==text

    /** Whole form OR its components, never both for the same explicit confirmation. */
    fun confirmedTerm(reading: String,text: String,groups: List<List<Candidate>>): Candidate? {
        val key=normalize(reading)
        if (groups.isEmpty() || groups.any { it.isEmpty() } || !reusableTermShape(key,text)) return null
        val units=groups.flatten()
        return if (units.size>=2 && matchesTerm(key,text,units)) Candidate(text,key) else null
    }

    /** Revalidate against the current dictionary; exactly matching readings only, never a raw-text log. */
    fun recallConfirmedTerms(key: String,history: List<LearnedChoice>,now: Long,
        verify: (LearnedChoice)->List<Candidate>): List<Candidate> =
        history.asSequence().filter { it.reading==key && recentUses(it,now)>=2 && reusableTermShape(key,it.text) }
            .sortedWith(compareByDescending<LearnedChoice> { recentUses(it,now) }.thenByDescending { it.lastUsed })
            .take(4).filter { matchesTerm(key,it.text,verify(it)) }.distinctBy { it.text }.take(2)
            .map { choice -> Candidate(choice.text,key,evidence=CandidateEvidence(
                CandidateReason.PHRASE,CandidateSource.HISTORY,key,choice=choice)) }.toList()

    internal fun rank(base: List<Candidate>, history: Map<String, LearnedChoice>, now: Long,
        context: Map<String, Candidate> = emptyMap()): List<Candidate> {
        if (history.isEmpty() && context.isEmpty()) return base
        return base.mapIndexed { index, candidate ->
            val choice = history[candidate.text]
            val continuation = context[candidate.text]
            // Segmented paths already used bounded learning on their constituent words.
            val shift = if (candidate.evidence?.reason == CandidateReason.SEGMENTED) 0 else strength(choice, now)
            val learned = choice?.let { CandidateEvidence(CandidateReason.LEARNED, CandidateSource.HISTORY,
                it.reading, choice = it) }
            val enriched = candidate.withEvidence(listOfNotNull(learned)).let {
                if (continuation == null) it else it.withAlternative(continuation)
            }
            // A repeatedly chosen spelling after the same confirmed text is
            // stronger evidence than a generic continuation suggestion.
            val contextShift = if (continuation == null) 0 else {
                val pair = continuation.evidence?.continuation
                    ?: continuation.alternatives.firstNotNullOfOrNull { it.continuation?.takeIf { pair -> pair.text == candidate.text } }
                if (pair == null) 1 else strength(
                    LearnedChoice(pair.reading, pair.text, pair.count, pair.lastUsed), now,
                ).coerceAtMost(3)
            }
            // One confirmation can contribute to both the choice and its
            // continuation. Use the stronger signal without counting it twice.
            val boost = maxOf(shift, contextShift)
            (index * 2 - boost * 2 - if (boost > 0) 1 else 0) to enriched
        }.sortedBy { it.first }.map { it.second }
    }
}
