package com.seth.screenreader

import android.content.Context
import java.io.File

/**
 * Pronunciation rules: "word => how it should sound".
 * Applied only to the text handed to the voice, never to what is shown or highlighted.
 */
object Pron {

    class Rule(val lang: String, val word: String, val sound: String)

    private class Compiled(val rule: Rule, val regex: Regex)

    private val lock = Any()

    @Volatile
    private var rules: List<Rule>? = null

    @Volatile
    private var compiled: List<Compiled> = emptyList()

    private const val DIAC = "\\u0640\\u064B-\\u065F\\u0670\\u06D6-\\u06ED"
    private val diacRegex = Regex("[$DIAC]")

    private fun file(c: Context) = File(c.filesDir, "pronunciation.txt")

    fun all(c: Context): List<Rule> {
        rules?.let { return it }
        synchronized(lock) {
            rules?.let { return it }
            val f = file(c)
            val list = if (f.exists()) parse(try { f.readText() } catch (e: Exception) { "" }) else emptyList()
            install(list)
            return list
        }
    }

    fun save(c: Context, list: List<Rule>) {
        synchronized(lock) {
            try {
                file(c).writeText(serialize(list))
            } catch (e: Exception) {
            }
            install(list)
        }
    }

    private fun install(list: List<Rule>) {
        rules = list
        compiled = list
            .sortedByDescending { it.word.length }
            .mapNotNull { r ->
                val re = build(r.word)
                if (re == null) null else Compiled(r, re)
            }
    }

    fun parse(text: String): List<Rule> {
        val out = ArrayList<Rule>()
        for (raw in text.lines()) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            var lang = ""
            if (line.startsWith("ar:") || line.startsWith("en:")) {
                lang = line.substring(0, 2)
                line = line.substring(3).trim()
            }
            val i = line.indexOf("=>")
            if (i <= 0) continue
            val w = line.substring(0, i).trim()
            val s = line.substring(i + 2).trim()
            if (w.isEmpty() || s.isEmpty()) continue
            out.add(Rule(lang, w, s))
        }
        return out
    }

    fun serialize(list: List<Rule>): String {
        val sb = StringBuilder()
        sb.append("# Screen Reader pronunciation rules: word => how it sounds\n")
        sb.append("# Optional prefix ar: or en: limits a rule to Arabic or English sentences\n")
        for (r in list) {
            if (r.lang.isNotEmpty()) sb.append(r.lang).append(':')
            sb.append(r.word).append(" => ").append(r.sound).append('\n')
        }
        return sb.toString()
    }

    private fun isArabicLetter(ch: Char) = ch in '؀'..'ۿ' || ch in 'ݐ'..'ݿ'

    private fun build(word: String): Regex? {
        val w = diacRegex.replace(word.trim(), "")
        if (w.isEmpty()) return null
        val sb = StringBuilder()
        sb.append("(?<![\\p{L}\\p{M}\\p{N}])")
        for (ch in w) {
            when {
                ch == '\'' || ch == '’' -> sb.append("['’]")
                ch.isWhitespace() -> sb.append("\\s+")
                else -> {
                    sb.append(Regex.escape(ch.toString()))
                    if (isArabicLetter(ch)) sb.append("[$DIAC]*")
                }
            }
        }
        sb.append("(?![\\p{L}\\p{M}\\p{N}])")
        return try {
            Regex(sb.toString(), RegexOption.IGNORE_CASE)
        } catch (e: Exception) {
            null
        }
    }

    /** Returns [text] with all matching rules applied, for speaking. */
    fun apply(c: Context, text: String, lang: String): String {
        all(c)
        val list = compiled
        if (list.isEmpty()) return text
        var out = text
        for (cr in list) {
            val l = cr.rule.lang
            if (l.isNotEmpty() && l != lang) continue
            out = cr.regex.replace(out, Regex.escapeReplacement(cr.rule.sound))
        }
        return out
    }
}
