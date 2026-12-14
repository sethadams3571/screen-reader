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

    /** One stretch of a single script (Arabic or English) inside a sentence. */
    class Run(val lang: String, val text: String, val start: Int)

    // 1 = Arabic script or Arabic-Indic digits, 0 = other letters, -1 = neutral
    // (spaces, punctuation and Western digits stay with the run they follow).
    private fun scriptOf(ch: Char): Int = when {
        isArabicChar(ch) || ch in '٠'..'٩' -> 1
        ch.isLetter() -> 0
        else -> -1
    }

    /**
     * Splits [s] into consecutive Arabic and English runs, so each can be spoken
     * with a matching voice. [Run.start] is the run's index inside [s].
     */
    fun splitRuns(s: String): List<Run> {
        val out = ArrayList<Run>()
        if (s.isEmpty()) return out
        var runStart = 0
        var cur = -1
        for (i in s.indices) {
            val sc = scriptOf(s[i])
            if (sc >= 0) {
                if (cur >= 0 && sc != cur) {
                    addRun(s, runStart, i, out)
                    runStart = i
                }
                cur = sc
            }
        }
        addRun(s, runStart, s.length, out)
        return out
    }

    private fun addRun(s: String, start: Int, end: Int, out: MutableList<Run>) {
        val t = s.substring(start, end).trim()
        if (t.isEmpty()) return
        var lang = "en"
        for (ch in t) {
            val sc = scriptOf(ch)
            if (sc >= 0) {
                lang = if (sc == 1) "ar" else "en"
                break
            }
        }
        out.add(Run(lang, t, start))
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
