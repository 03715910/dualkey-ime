package io.github.dualkey.core

/** Pure, deterministic romaji conversion. Unfinished keystrokes stay in the composing span. */
object Romaji {
    private val table = buildMap {
        fun row(keys: List<String>, values: List<String>) { keys.zip(values).forEach { (k, v) -> put(k, v) } }
        row(listOf("a","i","u","e","o"), listOf("あ","い","う","え","お"))
        val rows = mapOf("k" to "かきくけこ", "s" to "さしすせそ", "t" to "たちつてと", "n" to "なにぬねの",
            "h" to "はひふへほ", "m" to "まみむめも", "r" to "らりるれろ", "g" to "がぎぐげご",
            "z" to "ざじずぜぞ", "d" to "だぢづでど", "b" to "ばびぶべぼ", "p" to "ぱぴぷぺぽ")
        rows.forEach { (c, kana) -> "aiueo".toList().zip(kana.toList()).forEach { (v,k) -> put("$c$v", "$k") } }
        putAll(mapOf("ya" to "や", "yu" to "ゆ", "yo" to "よ", "wa" to "わ", "wo" to "を", "wi" to "うぃ", "we" to "うぇ",
            "shi" to "し", "si" to "し", "chi" to "ち", "ti" to "ち", "tsu" to "つ", "tu" to "つ", "fu" to "ふ", "ji" to "じ",
            "ye" to "いぇ", "n'" to "ん", "-" to "ー", "," to "、", "." to "。", "[" to "「", "]" to "」", "/" to "・"))
        // These are alternate spellings during Japanese composition, not hardware remaps.
        row(listOf("ca","ci","cu","ce","co"), listOf("か","し","く","せ","こ"))
        row(listOf("qa","qi","qu","qe","qo"), listOf("くぁ","くぃ","く","くぇ","くぉ"))
        putAll(mapOf("wu" to "う", "xn" to "ん", "vu" to "ゔ",
            "wyi" to "ゐ", "wye" to "ゑ", "lyi" to "ぃ", "xyi" to "ぃ", "lye" to "ぇ", "xye" to "ぇ",
            "whu" to "う", "hwa" to "ふぁ", "hwi" to "ふぃ", "hwe" to "ふぇ", "hwo" to "ふぉ", "hwyu" to "ふゅ",
            "t'i" to "てぃ", "t'yu" to "てゅ", "t'u" to "とぅ", "d'i" to "でぃ", "d'yu" to "でゅ", "d'u" to "どぅ"))
        mapOf("ky" to "き", "gy" to "ぎ", "sy" to "し", "sh" to "し", "zy" to "じ", "jy" to "じ", "j" to "じ",
            "ty" to "ち", "ch" to "ち", "cy" to "ち", "dy" to "ぢ", "ny" to "に", "hy" to "ひ", "by" to "び",
            "py" to "ぴ", "my" to "み", "ry" to "り", "vy" to "ゔ", "th" to "て", "dh" to "で").forEach { (k,v) ->
            mapOf("a" to "ゃ", "i" to "ぃ", "u" to "ゅ", "e" to "ぇ", "o" to "ょ").forEach { (a,b) -> putIfAbsent(k+a,v+b) }
        }
        putAll(mapOf("fya" to "ふゃ", "fyu" to "ふゅ", "fyo" to "ふょ"))
        mapOf("f" to "ふ", "v" to "ゔ", "ts" to "つ", "tw" to "と", "dw" to "ど", "kw" to "く", "gw" to "ぐ",
            "sw" to "す", "zw" to "ず", "wh" to "う").forEach { (k,v) ->
            "aiueo".toList().zip("ぁぃぅぇぉ".toList()).forEach { (a,b) -> putIfAbsent(k+a,v+b) }
        }
        mapOf("a" to "ぁ", "i" to "ぃ", "u" to "ぅ", "e" to "ぇ", "o" to "ぉ", "ya" to "ゃ", "yu" to "ゅ", "yo" to "ょ", "tu" to "っ", "tsu" to "っ", "wa" to "ゎ", "ka" to "ゕ", "ke" to "ゖ").forEach { (k,v) -> put("x$k",v); put("l$k",v) }
    }
    private val prefixes = table.keys.flatMap { k -> (1 until k.length).map { k.take(it) } }.toSet()
    private const val sokuonInitials = "bcdfghjkmpqrstvyz"

    private fun syllableAt(text: String, start: Int): String? {
        for (length in minOf(4, text.length - start) downTo 1) {
            val key = text.substring(start, start + length)
            if (key in table) return key
        }
        return null
    }

    fun convert(raw: String, flush: Boolean = false, preserveAsciiBangAndQuestion: Boolean = false): String =
        convert(raw, flush, preserveAsciiBangAndQuestion, consumeDoubleN = true)

    internal fun alternateReading(raw: String, preserveAsciiBangAndQuestion: Boolean): String? {
        if (!raw.contains("nn", ignoreCase = true)) return null
        val alternate = convert(raw, true, preserveAsciiBangAndQuestion, consumeDoubleN = false)
        return alternate.takeUnless { it == convert(raw, true, preserveAsciiBangAndQuestion) }
    }

    private fun convert(raw: String, flush: Boolean, preserveAsciiBangAndQuestion: Boolean,
        consumeDoubleN: Boolean): String = buildString {
        val s = raw.lowercase()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c !in 'a'..'z' && c !in "-,.[]/") {
                // Japanese punctuation uses full-width forms; numbers stay half-width.
                val resolvedWidth = preserveAsciiBangAndQuestion && c in "!?"
                append(if (!resolvedWidth && c in '!'..'~' && !c.isLetterOrDigit()) c + 0xfee0 else c)
                i++; continue
            }
            val next = s.getOrNull(i + 1)
            val doubled = c == next && c in sokuonInitials
            val tBeforeCh = c == 't' && s.startsWith("ch", i + 1)
            if ((doubled || tBeforeCh) && syllableAt(s, i + 1) != null) {
                append('っ'); i++; continue
            }
            if (c == 'n') {
                if (next == 'n') {
                    append('ん')
                    // Both keys belong to the displayed ん. Later keys cannot
                    // reinterpret the second n as the start of another syllable.
                    val afterPair = s.getOrNull(i + 2)
                    i += when {
                        afterPair == '\'' -> 3
                        consumeDoubleN -> 2
                        // The older overlapping reading remains an explicit
                        // conversion alternative, separate from the visible input.
                        afterPair != null && (syllableAt(s, i + 1) != null || s.substring(i + 1) in prefixes) -> 1
                        else -> 2
                    }
                    continue
                }
                if (next == null) { append(if (flush) 'ん' else 'n'); i++; continue }
                if (next !in "aiueoy'") { append('ん'); i++; continue }
            }
            val match = syllableAt(s, i)
            if (match != null) { append(table.getValue(match)); i += match.length }
            else if (!flush && s.substring(i) in prefixes) { append(s.substring(i)); break }
            else { append(c); i++ }
        }
    }
}

class Composer(private val preserveAsciiBangAndQuestion: Boolean = false) {
    private val raw = StringBuilder()
    val text get() = Romaji.convert(raw.toString(), preserveAsciiBangAndQuestion = preserveAsciiBangAndQuestion)
    val reading get() = Romaji.convert(raw.toString(), flush = true, preserveAsciiBangAndQuestion = preserveAsciiBangAndQuestion)
    val alternateReading get() = Romaji.alternateReading(raw.toString(), preserveAsciiBangAndQuestion)
    val isEmpty get() = raw.isEmpty()
    fun append(value: String) { raw.append(value) }
    fun delete(): Boolean {
        if (raw.isEmpty()) return false
        val rendered=text
        // Undo a pending key without losing lookahead state (nnk -> nn).
        if (rendered.last() in 'a'..'z' && rendered.last()==raw.last().lowercaseChar()) {
            raw.setLength(raw.length-1)
            return true
        }
        // Once converted, delete a displayed character instead of undoing a romaji key.
        replace(rendered.substring(0,rendered.offsetByCodePoints(rendered.length,-1)))
        return true
    }
    fun clear() { raw.clear() }
    fun replace(value: String) { raw.clear(); raw.append(value) }
}
