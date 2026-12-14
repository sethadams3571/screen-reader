package com.seth.screenreader

object TextUtil {
    // Split after . ! ? Arabic question mark, Arabic full stop, ellipsis, or on line breaks.
    private val splitRegex = Regex("(?<=[.!?\\u061F\\u06D4\\u2026])\\s+|\\n+")
    private val spaces = Regex("\\s+")

    private fun isArabicChar(ch: Char): Boolean =
        ch in '؀'..'ۿ' || ch in 'ݐ'..'ݿ' ||
            ch in 'ﭐ'..'﷿' || ch in 'ﹰ'..'﻿'

    /** Select language strictly from the writing system: Arabic script => Arabic; Latin script => English. */
    fun langOf(s: String): String {
        var arabicLetters = 0
        var latinLetters = 0
        for (ch in s) {
            if (!ch.isLetter()) continue
            when {
                isArabicChar(ch) -> arabicLetters++
                ch in 'A'..'Z' || ch in 'a'..'z' || ch.code > 127 && Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.LATIN -> latinLetters++
            }
        }
        return if (arabicLetters > latinLetters) "ar" else "en"
    }

    private fun hasContent(s: String): Boolean = s.any { it.isLetterOrDigit() }

    /** Split only by writing system. Every Latin-script word, including Arabic transliteration,
     * is sent to the English voice. Arabic-script words are sent to the Arabic voice.
     * Spaces and punctuation stay attached to the surrounding run and never trigger a switch.
     */
    fun splitLanguageRuns(text: String): List<Pair<String, String>> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        val tokens = Regex("\\s+|[^\\s]+").findAll(text).map { it.value }.toList()
        var currentLang: String? = null
        val current = StringBuilder()
        for (token in tokens) {
            val hasArabic = token.any { it.isLetter() && isArabicChar(it) }
            val hasLatin = token.any {
                it.isLetter() && (it in 'A'..'Z' || it in 'a'..'z' ||
                    (it.code > 127 && Character.UnicodeScript.of(it.code) == Character.UnicodeScript.LATIN))
            }
            val lang = when {
                hasArabic -> "ar"
                hasLatin -> "en"
                else -> null // punctuation/whitespace belongs to the current run
            }
            if (lang != null && currentLang != null && lang != currentLang) {
                out.add(current.toString() to currentLang)
                current.setLength(0)
            }
            if (lang != null) currentLang = lang
            current.append(token)
        }
        if (current.isNotEmpty()) out.add(current.toString() to (currentLang ?: "en"))
        return out
    }

    /** Convert marked Latin Arabic transliteration to vocalized Arabic for TTS only. */
    fun transliterationToArabic(input: String): String {
        val out = StringBuilder()
        var i = 0
        val text = input
        fun isVowel(c: Char) = c == 'a' || c == 'i' || c == 'u' || c == 'ā' || c == 'ī' || c == 'ū'
        fun appendShortVowel(c: Char) {
            when (c.lowercaseChar()) {
                'a' -> out.append('َ')
                'i' -> out.append('ِ')
                'u' -> out.append('ُ')
            }
        }
        fun isConsonant(c: Char): Boolean = c.lowercaseChar() in "btdṭjḥhḏrzsṣḍẓfqklmnwyʿʾġḫṯš" || c == '\''
        while (i < text.length) {
            val c = text[i]
            val lower = c.lowercaseChar()
            // Digraph consonants must be consumed before their first character.
            val pair = if (i + 1 < text.length) text.substring(i, i + 2).lowercase() else ""
            val mappedPair = when (pair) {
                "th" -> 'ث'; "dh" -> 'ذ'; "sh" -> 'ش'; "kh" -> 'خ'; "gh" -> 'غ'
                else -> null
            }
            if (mappedPair != null) {
                out.append(mappedPair); i += 2; continue
            }
            val mapped = when (lower) {
                'b' -> 'ب'; 't' -> 'ت'; 'ṭ' -> 'ط'; 'j' -> 'ج'; 'ḥ' -> 'ح'; 'h' -> 'ه'
                'd' -> 'د'; 'ḏ' -> 'ذ'; 'r' -> 'ر'; 'z' -> 'ز'; 's' -> 'س'; 'ṣ' -> 'ص'
                'ḍ' -> 'ض'; 'ẓ' -> 'ظ'; 'f' -> 'ف'; 'q' -> 'ق'; 'k' -> 'ك'; 'l' -> 'ل'
                'm' -> 'م'; 'n' -> 'ن'; 'w' -> 'و'; 'y' -> 'ي'; 'ʿ' -> 'ع'; 'ʾ', '\'' , '’' -> 'ء'
                'ġ' -> 'غ'; 'ḫ' -> 'خ'; 'ṯ' -> 'ث'; 'š' -> 'ش'
                else -> null
            }
            if (mapped != null) {
                out.append(mapped)
                // A doubled consonant is represented with shadda.
                if (i + 1 < text.length && text[i + 1].lowercaseChar() == lower && lower.isLetter()) {
                    out.append('ّ'); i++
                } else if (i + 1 >= text.length || isConsonant(text[i + 1]) || text[i + 1].isWhitespace() || text[i + 1] in "-.,!?;:") {
                    out.append('ْ')
                }
            } else when (c) {
                'ā', 'Ā' -> out.append('ا')
                'ī', 'Ī' -> out.append('ي')
                'ū', 'Ū' -> out.append('و')
                'a', 'i', 'u' -> appendShortVowel(c)
                '-' -> { /* transliteration morpheme boundary: join in Arabic */ }
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /** Normalize the scholarly long-u marker for English TTS, without changing displayed text. */
    fun normalizeMacronUForTts(input: String): String =
        input.replace("ū", "oo").replace("Ū", "Oo")

    /** Key used to recognise a sentence that has already been queued. */
    fun key(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    fun splitSentences(block: String): List<String> {
        val out = ArrayList<String>()
        for (part in block.split(splitRegex)) {
            val t = part.trim().replace(spaces, " ")
            if (t.isEmpty() || !hasContent(t)) continue
            if (t.length <= 260) out.add(t) else chunk(t, out)
        }
        return out
    }

    private fun chunk(t: String, out: MutableList<String>) {
        val sb = StringBuilder()
        for (w in t.split(' ')) {
            if (sb.isNotEmpty() && sb.length + w.length + 1 > 240) {
                out.add(sb.toString())
                sb.setLength(0)
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(w)
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
    }
}
