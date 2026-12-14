package com.seth.screenreader

object TextUtil {
    // Split after . ! ? Arabic question mark, Arabic full stop, ellipsis, or on line breaks.
    private val splitRegex = Regex("(?<=[.!?\\u061F\\u06D4\\u2026])\\s+|\\n+")
    private val spaces = Regex("\\s+")

    fun isArabicChar(ch: Char): Boolean =
        ch in '؀'..'ۿ' || ch in 'ݐ'..'ݿ' ||
            ch in 'ﭐ'..'﷿' || ch in 'ﹰ'..'﻿'

    /** "ar" if the sentence is mostly Arabic script, otherwise "en". */
    fun langOf(s: String): String {
        var ar = 0
        var other = 0
        for (ch in s) {
            if (isArabicChar(ch)) ar++ else if (ch.isLetter()) other++
        }
        return if (ar > other) "ar" else "en"
    }


    /** A stretch of a sentence in one script, spoken with that language's voice. */
    class Run(val text: String, val lang: String)

    /**
     * Splits a sentence into Arabic and English runs. Spaces, digits and punctuation stay with the
     * letters before them (leading ones go with the first run), so every run has real letters.
     * A sentence with no letters at all is one run in [fallback].
     */
    fun splitRuns(s: String, fallback: String): List<Run> {
        val out = ArrayList<Run>()
        val sb = StringBuilder()
        var cur: String? = null
        for (ch in s) {
            val l = if (ch.isLetter()) (if (isArabicChar(ch)) "ar" else "en") else null
            if (l != null && cur != null && l != cur) {
                out.add(Run(sb.toString(), cur))
                sb.setLength(0)
            }
            if (l != null) cur = l
            sb.append(ch)
        }
        if (sb.isNotEmpty()) out.add(Run(sb.toString(), cur ?: fallback))
        return out
    }

    private val markRegex = Regex("\\p{Mn}+")
    private val translitRegex = Regex("[\u02BE\u02BF\u02BB]")

    /**
     * For text read by the English voice: drops accents and transliteration marks (macrons, dots
     * under letters, carons, the ayn and hamza signs) so the voice says the letter, not "a macron".
     */
    fun plainLatin(s: String): String {
        val d = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        return translitRegex.replace(markRegex.replace(d, ""), "")
    }

    private fun hasContent(s: String): Boolean = s.any { it.isLetterOrDigit() }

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
