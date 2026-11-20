package com.seth.screenreader

import android.content.Context
import android.graphics.Bitmap
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Language data for the OCR engine (English and Arabic), downloaded once from inside the app. */
object OcrData {
    private val files = listOf("eng", "ara")

    private fun dir(c: Context) = File(c.filesDir, "tessdata")

    fun installed(c: Context): Boolean = files.all {
        val f = File(dir(c), "$it.traineddata")
        f.exists() && f.length() > 100_000
    }

    fun delete(c: Context) {
        dir(c).deleteRecursively()
    }

    /** Blocking. Returns null on success, otherwise an error message. Run on a background thread. */
    fun download(c: Context, onProgress: (Int) -> Unit): String? {
        val d = dir(c)
        d.mkdirs()
        try {
            for ((i, name) in files.withIndex()) {
                val tmp = File(d, "$name.part")
                val url = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/$name.traineddata"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 20000
                conn.readTimeout = 30000
                conn.connect()
                if (conn.responseCode != 200) return "Download failed (HTTP ${conn.responseCode})"
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(65536)
                        var read = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            read += n
                            if (total > 0) onProgress(((i * 100L + read * 100 / total) / files.size).toInt())
                        }
                    }
                }
                if (!tmp.renameTo(File(d, "$name.traineddata"))) return "Could not save $name"
            }
            return null
        } catch (e: Exception) {
            return "Download failed: " + (e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Reads text out of a screenshot with Tesseract (English + Arabic). */
class OcrEngine(private val ctx: Context) {
    private var api: TessBaseAPI? = null

    /** Blocking and slow: call from a background thread. Recycles the bitmap. */
    @Synchronized
    fun recognize(bmp: Bitmap): String {
        try {
            var a = api
            if (a == null) {
                a = TessBaseAPI()
                if (!a.init(ctx.filesDir.absolutePath, "eng+ara")) {
                    a.recycle()
                    return ""
                }
                a.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                api = a
            }
            a.setImage(bmp)
            val text = a.getUTF8Text() ?: ""
            a.clear()
            return text
        } catch (e: Throwable) {
            return ""
        } finally {
            bmp.recycle()
        }
    }

    @Synchronized
    fun release() {
        try {
            api?.recycle()
        } catch (e: Throwable) {
        }
        api = null
    }
}
