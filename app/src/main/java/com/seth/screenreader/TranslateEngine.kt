package com.seth.screenreader

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Translates Arabic to English and English to Arabic.
 * Uses DeepL when an API key is set, and falls back to the offline ML Kit translator.
 * All functions block: call them from a background thread.
 */
object TranslateEngine {
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()

    fun translate(ctx: Context, text: String, srcLang: String): String? {
        val key = Prefs.deeplKey(ctx)
        if (!key.isNullOrBlank()) {
            val viaDeepl = try {
                deepl(key.trim(), text, srcLang)
            } catch (e: Exception) {
                null
            }
            if (!viaDeepl.isNullOrBlank()) return viaDeepl
        }
        return offline(text, srcLang)
    }

    private fun deepl(key: String, text: String, src: String): String? {
        val host = if (key.endsWith(":fx")) "api-free.deepl.com" else "api.deepl.com"
        val target = if (src == "ar") "EN-US" else "AR"
        val conn = URL("https://$host/v2/translate").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 8000
        conn.readTimeout = 15000
        conn.setRequestProperty("Authorization", "DeepL-Auth-Key $key")
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = "text=" + URLEncoder.encode(text, "UTF-8") +
            "&source_lang=" + src.uppercase() + "&target_lang=" + target
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode != 200) return null
        val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return JSONObject(resp).getJSONArray("translations").getJSONObject(0).getString("text")
    }

    private fun translatorFor(src: String): Pair<String, Translator> {
        val tgt = if (src == "ar") "en" else "ar"
        val name = "$src-$tgt"
        val t = synchronized(this) {
            translators.getOrPut(name) {
                Translation.getClient(
                    TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
                )
            }
        }
        return Pair(name, t)
    }

    private fun offline(text: String, src: String): String? {
        val (name, t) = translatorFor(src)
        if (!synchronized(this) { ready.contains(name) }) {
            Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 2, TimeUnit.MINUTES)
            synchronized(this) { ready.add(name) }
        }
        return Tasks.await(t.translate(text), 30, TimeUnit.SECONDS)
    }

    /** Downloads the offline translation data. Returns null on success, otherwise an error message. */
    fun downloadModels(): String? {
        return try {
            for (src in listOf("ar", "en")) {
                val (name, t) = translatorFor(src)
                Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES)
                synchronized(this) { ready.add(name) }
            }
            null
        } catch (e: Exception) {
            "Download failed: " + (e.cause?.message ?: e.message ?: e.javaClass.simpleName)
        }
    }

    /** True when the Arabic translation data is on the device. */
    fun modelsReady(): Boolean {
        return try {
            Tasks.await(
                RemoteModelManager.getInstance().isModelDownloaded(TranslateRemoteModel.Builder("ar").build()),
                10, TimeUnit.SECONDS
            ) == true
        } catch (e: Exception) {
            false
        }
    }
}
