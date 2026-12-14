package com.seth.screenreader

object TextUtil {
    // Split after . ! ? Arabic question mark, Arabic full stop, ellipsis, or on line breaks.
    private val splitRegex = Regex("(?<=[.!?\\u061F\\u06D4\\u2026])\\s+|\\n+")
    private val spaces = Regex("\\s+")

    private fun isArabicChar(ch: Char): Boolean =
        ch in '؀'..'ۿ' || ch in 'ݐ'..'ݿ' ||
            ch in 'ﭐ'..'﷿' || ch in 'ﹰ'..'﻿'

    /** "ar" if the sentence is mostly Arabic script, otherwise "en". */
    fun langOf(s: String): String {
        var ar = 0
        var other = 0
        for (ch in s) {
            if (isArabicChar(ch)) ar++ else if (ch.isLetter()) other++
        }
        // Qur’an transliteration is Latin-script text, but semantically Arabic.
        // Recognize scholarly transliteration here as Arabic so translation direction
        // remains Arabic -> English instead of incorrectly requesting Arabic output.
        val hasScholarlyArabicMarker = s.any { it in "āīūṭḥṣḍẓʿʾṯḏšġḫĀĪŪṬḤṢḌẒ" }
        return if (ar > other || hasScholarlyArabicMarker) "ar" else "en"
    }

    private fun hasContent(s: String): Boolean = s.any { it.isLetterOrDigit() }


    /**
     * Split mixed text into consecutive Arabic, transliterated-Arabic and English runs.
     * Transliteration is detected conservatively from scholarly Arabic characters so
     * ordinary English words are not accidentally sent to the Arabic voice.
     */
    fun splitLanguageRuns(text: String): List<Pair<String, String>> {
        if (text.isEmpty()) return emptyList()

        // A Latin-script passage containing scholarly Arabic transliteration markers
        // is one transliteration passage, not a word-by-word mixture of English and
        // Arabic. In particular, ordinary transliteration words such as "wa-law",
        // "min", and "anfusakum" have no special marker and must stay with the
        // marked words around them. Keep the complete passage in one Arabic-voice run.
        val containsArabicScript = text.any { isArabicChar(it) }
        val containsTransliterationMarker = text.any { it in "āīūṭḥṣḍẓʿʾṯḏšġḫĀĪŪṬḤṢḌẒ" }
        if (!containsArabicScript && containsTransliterationMarker) {
            return listOf(text to "ar-latn")
        }

        val out = ArrayList<Pair<String, String>>()
        // Keep every separator exactly as supplied; classify each non-space token.
        val pieces = Regex("\\s+|[^\\s]+")
        val tokens = pieces.findAll(text).map { it.value }.toList()
        val translit = tokens.indices.filter { isArabicTransliteration(tokens[it]) }
        val translitIndices = translit.toMutableSet()
        // A Latin-script passage with scholarly markers is normally one continuous
        // transliteration. Include the unmarked Arabic words between its first and
        // last marked tokens (for example, "wa-law annahum idh").
        if (translit.isNotEmpty()) {
            for (i in translit.first()..translit.last()) {
                if (!tokens[i].all { it.isWhitespace() }) translitIndices.add(i)
            }
        }
        var currentLang: String? = null
        val current = StringBuilder()
        for (i in tokens.indices) {
            val token = tokens[i]
            val lang = if (token.all { it.isWhitespace() }) null else when {
                token.any { isArabicChar(it) } -> "ar"
                i in translitIndices -> "ar-latn"
                else -> "en"
            }
            if (lang == null) {
                current.append(token)
                continue
            }
            if (currentLang != null && currentLang != lang) {
                out.add(current.toString() to currentLang)
                current.setLength(0)
            }
            currentLang = lang
            current.append(token)
        }
        if (current.isNotEmpty()) out.add(current.toString() to (currentLang ?: "en"))
        return out
    }

    private fun isArabicTransliteration(token: String): Boolean {
        // These characters are distinctive in scholarly Arabic transliteration.
        val markers = "āīūṭḥṣḍẓʿʾṯḏšġḫĀĪŪṬḤṢḌẒ"
        return token.any { it in markers }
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
