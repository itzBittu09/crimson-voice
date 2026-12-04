package com.example.crimsonvoice.score

/**
 * Lightweight offline G2P helper for converting note lyrics (romaji, basic kana, or simple
 * syllables) into UTAU/synthesis phoneme tokens without external dictionaries or high RAM usage.
 */
object SimpleG2pConverter {
    private val kanaToRomaji = mapOf(
        "あ" to "a", "い" to "i", "う" to "u", "え" to "e", "お" to "o",
        "か" to "ka", "き" to "ki", "く" to "ku", "け" to "ke", "こ" to "ko",
        "さ" to "sa", "し" to "shi", "す" to "su", "せ" to "se", "そ" to "so",
        "た" to "ta", "ち" to "chi", "つ" to "tsu", "て" to "te", "と" to "to",
        "な" to "na", "に" to "ni", "ぬ" to "nu", "ね" to "ne", "の" to "no",
        "は" to "ha", "ひ" to "hi", "ふ" to "fu", "へ" to "he", "ほ" to "ho",
        "ま" to "ma", "み" to "mi", "む" to "mu", "め" to "me", "も" to "mo",
        "や" to "ya", "ゆ" to "yu", "よ" to "yo",
        "ら" to "ra", "り" to "ri", "る" to "ru", "れ" to "re", "ろ" to "ro",
        "わ" to "wa", "を" to "o", "ん" to "n",
        "が" to "ga", "ぎ" to "gi", "ぐ" to "gu", "げ" to "ge", "ご" to "go",
        "ざ" to "za", "じ" to "ji", "ず" to "zu", "ぜ" to "ze", "ぞ" to "zo",
        "だ" to "da", "ぢ" to "ji", "づ" to "zu", "で" to "de", "ど" to "do",
        "ば" to "ba", "び" to "bi", "ぶ" to "bu", "べ" to "be", "ぼ" to "bo",
        "ぱ" to "pa", "ぴ" to "pi", "ぷ" to "pu", "ぺ" to "pe", "ぽ" to "po",
        "ア" to "a", "イ" to "i", "ウ" to "u", "エ" to "e", "オ" to "o",
        "カ" to "ka", "キ" to "ki", "ク" to "ku", "ケ" to "ke", "コ" to "ko",
        "サ" to "sa", "シ" to "shi", "ス" to "su", "セ" to "se", "ソ" to "so",
        "タ" to "ta", "チ" to "chi", "ツ" to "tsu", "テ" to "te", "ト" to "to",
        "ナ" to "na", "ニ" to "ni", "ヌ" to "nu", "ネ" to "ne", "ノ" to "no",
        "ハ" to "ha", "ヒ" to "hi", "フ" to "fu", "ヘ" to "he", "ホ" to "ho",
        "マ" to "ma", "ミ" to "mi", "ム" to "mu", "メ" to "me", "モ" to "mo",
        "ヤ" to "ya", "ユ" to "yu", "ヨ" to "yo",
        "ラ" to "ra", "リ" to "ri", "ル" to "ru", "レ" to "re", "ロ" to "ro",
        "ワ" to "wa", "ヲ" to "o", "ン" to "n",
    )

    private val onsetDigraphs = listOf("sh", "ch", "ts", "th", "ng", "ky", "ny", "hy", "my", "ry", "gy", "by", "py")
    private val vowels = setOf('a', 'e', 'i', 'o', 'u')

    fun convertToPhonemes(lyric: String): List<String> {
        val trimmed = lyric.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed == "-" || trimmed == "ー") return listOf("-")

        val romaji = buildString {
            for (ch in trimmed) {
                val s = ch.toString()
                append(kanaToRomaji[s] ?: s)
            }
        }.lowercase().replace(Regex("[^a-z]"), "")

        if (romaji.isEmpty()) return listOf("a")

        val tokens = mutableListOf<String>()
        var idx = 0
        while (idx < romaji.length) {
            val digraph = onsetDigraphs.firstOrNull { romaji.startsWith(it, startIndex = idx) }
            if (digraph != null) {
                tokens.add(digraph)
                idx += digraph.length
                continue
            }
            val ch = romaji[idx]
            if (ch in vowels) {
                tokens.add(ch.toString())
            } else {
                tokens.add(ch.toString())
            }
            idx++
        }
        return tokens
    }

    fun parseManualPhonemes(input: String): List<String> =
        input.split(Regex("[\\s,;]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
}
