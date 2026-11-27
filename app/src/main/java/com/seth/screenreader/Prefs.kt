package com.seth.screenreader

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    fun sp(c: Context): SharedPreferences =
        c.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)

    fun autoScroll(c: Context) = sp(c).getBoolean("autoScroll", true)
    fun setAutoScroll(c: Context, v: Boolean) = sp(c).edit().putBoolean("autoScroll", v).apply()

    fun showOverlay(c: Context) = sp(c).getBoolean("showOverlay", true)
    fun setShowOverlay(c: Context, v: Boolean) = sp(c).edit().putBoolean("showOverlay", v).apply()

    fun highlight(c: Context) = sp(c).getBoolean("highlight", true)
    fun setHighlight(c: Context, v: Boolean) = sp(c).edit().putBoolean("highlight", v).apply()

    /** Use the downloaded natural offline voices when they are installed. */
    fun neural(c: Context) = sp(c).getBoolean("neural", true)
    fun setNeural(c: Context, v: Boolean) = sp(c).edit().putBoolean("neural", v).apply()

    /** Read each sentence, then its translation (Arabic to English, English to Arabic). */
    fun translate(c: Context) = sp(c).getBoolean("translate", false)
    fun setTranslate(c: Context, v: Boolean) = sp(c).edit().putBoolean("translate", v).apply()

    /** With translation on: read only the translation (not the original first). */
    fun trOnly(c: Context) = sp(c).getBoolean("trOnly", false)
    fun setTrOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("trOnly", v).apply()

    /** Optional DeepL API key for higher-quality translation. */
    fun deeplKey(c: Context): String? = sp(c).getString("deeplKey", null)
    fun setDeeplKey(c: Context, v: String?) = sp(c).edit().putString("deeplKey", v).apply()

    /** Skip menus, buttons and toolbars when reading a screen. */
    fun skipJunk(c: Context) = sp(c).getBoolean("skipJunk", true)
    fun setSkipJunk(c: Context, v: Boolean) = sp(c).edit().putBoolean("skipJunk", v).apply()

    /** Move the floating bar off the sentence being read. */
    fun dodgeHighlight(c: Context) = sp(c).getBoolean("dodgeHighlight", true)
    fun setDodgeHighlight(c: Context, v: Boolean) = sp(c).edit().putBoolean("dodgeHighlight", v).apply()

    /** Which English natural voice to use: "lessac" or "kokoro". */
    fun enVoice(c: Context) = sp(c).getString("enVoice", "lessac") ?: "lessac"
    fun setEnVoice(c: Context, v: String) = sp(c).edit().putString("enVoice", v).apply()

    /** Kokoro speaker number. */
    fun kokoroSid(c: Context) = sp(c).getInt("kokoroSid", 1)
    fun setKokoroSid(c: Context, v: Int) = sp(c).edit().putInt("kokoroSid", v).apply()

    fun rate(c: Context) = sp(c).getFloat("rate", 1.0f)
    fun setRate(c: Context, v: Float) = sp(c).edit().putFloat("rate", v).apply()

    /** Saved voice name for "en" or "ar", or null for automatic. */
    fun voice(c: Context, lang: String): String? = sp(c).getString("voice_$lang", null)
    fun setVoice(c: Context, lang: String, name: String?) =
        sp(c).edit().putString("voice_$lang", name).apply()
}
