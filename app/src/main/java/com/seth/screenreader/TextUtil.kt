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
        return if (ar > other) "ar" else "en"
    }

    private fun hasContent(s: String): Boolean = s.any { it.isLetterOrDigit() }


    /**
     * Split mixed-script text into consecutive Arabic and English speech runs.
     * Whitespace and punctuation stay attached to the surrounding run, so the
     * spoken text remains in its original order without losing separators.
     */
    fun splitLanguageRuns(text: String): List<Pair<String, String>> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        var currentLang: String? = null
        val current = StringBuilder()
        var pendingNeutral = StringBuilder()

        fun flush() {
            if (current.isNotEmpty()) {
                out.add(current.toString() to (currentLang ?: "en"))
                current.setLength(0)
            }
        }

        for (ch in text) {
            val lang = when {
                isArabicChar(ch) -> "ar"
                ch.isLetter() -> "en"
                else -> null
            }
            if (lang == null) {
                if (current.isEmpty()) pendingNeutral.append(ch) else current.append(ch)
                continue
            }
            if (currentLang == null) {
                current.append(pendingNeutral)
                pendingNeutral.setLength(0)
                currentLang = lang
            } else if (lang != currentLang) {
                // Keep intervening spaces/punctuation with the preceding run.
                current.append(pendingNeutral)
                pendingNeutral.setLength(0)
                flush()
                currentLang = lang
            } else if (pendingNeutral.isNotEmpty()) {
                current.append(pendingNeutral)
                pendingNeutral.setLength(0)
            }
            current.append(ch)
        }
        if (pendingNeutral.isNotEmpty()) current.append(pendingNeutral)
        flush()
        return out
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
