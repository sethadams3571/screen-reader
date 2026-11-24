package com.seth.screenreader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Catalogue and downloader for the offline neural voices (Piper voices run through sherpa-onnx). */
object NeuralVoices {
    class Def(
        val lang: String,
        val label: String,
        val dir: String,
        val sizeMb: Int,
        val kind: String = "vits"
    ) {
        val url: String
            get() = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$dir.tar.bz2"
    }

    val all = listOf(
        Def("en", "English – Lessac (US)", "vits-piper-en_US-lessac-medium", 75),
        Def("ar", "Arabic – Kareem (Jordan)", "vits-piper-ar_JO-kareem-medium", 70),
        Def("en", "English – Kokoro (more natural, large download)", "kokoro-en-v0_19", 330, "kokoro")
    )

    val kokoroSpeakers = listOf(
        "af", "af_bella", "af_nicole", "af_sarah", "af_sky", "am_adam",
        "am_michael", "bf_emma", "bf_isabella", "bm_george", "bm_lewis"
    )

    /** The basic voice for a language (Lessac for English, Kareem for Arabic). */
    fun forLang(lang: String): Def = all.first { it.lang == lang && it.kind == "vits" }

    val kokoro: Def get() = all.first { it.kind == "kokoro" }

    /** The voice actually used for [lang]: Kokoro for English when chosen and installed. */
    fun active(c: Context, lang: String): Def {
        if (lang == "en" && Prefs.enVoice(c) == "kokoro" && installed(c, kokoro)) return kokoro
        return forLang(lang)
    }

    private fun root(c: Context) = File(c.filesDir, "voices")
    fun dir(c: Context, d: Def) = File(root(c), d.dir)
    fun installed(c: Context, d: Def) = File(dir(c, d), ".ok").exists()

    fun modelFile(c: Context, d: Def): File? {
        val files = dir(c, d).listFiles() ?: return null
        return files.firstOrNull { it.name == "model.onnx" } ?: files.firstOrNull { it.name.endsWith(".onnx") }
    }

    fun delete(c: Context, d: Def) {
        dir(c, d).deleteRecursively()
    }

    /** Blocking. Returns null on success, otherwise an error message. Run on a background thread. */
    fun download(c: Context, d: Def, onProgress: (Int) -> Unit): String? {
        val root = root(c)
        root.mkdirs()
        val target = dir(c, d)
        target.deleteRecursively()
        try {
            val conn = URL(d.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.connect()
            if (conn.responseCode != 200) return "Download failed (HTTP ${conn.responseCode})"
            val total = conn.contentLengthLong
            var read = 0L
            var lastPct = -1
            val counting = object : FilterInputStream(BufferedInputStream(conn.inputStream, 65536)) {
                private fun tick(n: Int) {
                    read += n
                    if (total > 0) {
                        val pct = (read * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }

                override fun read(): Int {
                    val b = super.read()
                    if (b >= 0) tick(1)
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) tick(n)
                    return n
                }
            }
            val rootPath = root.canonicalPath + File.separator
            BZip2CompressorInputStream(counting).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    var entry: ArchiveEntry? = tar.nextEntry
                    while (entry != null) {
                        val out = File(root, entry.name)
                        if (!out.canonicalPath.startsWith(rootPath)) throw IOException("Unsafe path in archive")
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { tar.copyTo(it) }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
            if (!target.isDirectory) return "Unexpected download layout"
            File(target, ".ok").writeText("ok")
            return null
        } catch (e: Exception) {
            target.deleteRecursively()
            return "Download failed: " + (e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Synthesises speech with the downloaded voices and plays it with exact pause/resume. */
class NeuralEngine(private val ctx: Context) {
    class Audio(val samples: FloatArray, val rate: Int)

    private val models = HashMap<String, OfflineTts>()
    private val lock = Any()

    @Volatile
    private var token = 0

    @Volatile
    private var paused = false
    private var track: AudioTrack? = null

    @Synchronized
    private fun model(d: NeuralVoices.Def): OfflineTts? {
        models[d.dir]?.let { return it }
        if (!NeuralVoices.installed(ctx, d)) return null
        val dir = NeuralVoices.dir(ctx, d)
        val onnx = NeuralVoices.modelFile(ctx, d) ?: return null
        val mc = if (d.kind == "kokoro") {
            OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = onnx.absolutePath,
                    voices = File(dir, "voices.bin").absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = File(dir, "espeak-ng-data").absolutePath
                ),
                numThreads = 4, debug = false, provider = "cpu"
            )
        } else {
            OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = File(dir, "espeak-ng-data").absolutePath
                ),
                numThreads = 4, debug = false, provider = "cpu"
            )
        }
        val m = OfflineTts(config = OfflineTtsConfig(model = mc))
        models[d.dir] = m
        return m
    }

    /** Blocking and slow: call from a background thread. [forced] picks a specific voice. */
    fun synth(lang: String, text: String, speed: Float, forced: NeuralVoices.Def? = null): Audio? {
        return try {
            val d = forced ?: NeuralVoices.active(ctx, lang)
            val m = model(d) ?: return null
            val sid = if (d.kind == "kokoro") Prefs.kokoroSid(ctx) else 0
            val a = m.generate(text = text, sid = sid, speed = speed)
            if (a.samples.isEmpty()) null else Audio(a.samples, a.sampleRate)
        } catch (e: Throwable) {
            null
        }
    }

    fun play(samples: FloatArray, rate: Int, onDone: () -> Unit) {
        stop()
        val my = ++token
        Thread {
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
                )
                val at = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, rate * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                synchronized(lock) {
                    if (token != my) {
                        at.release()
                        return@Thread
                    }
                    track = at
                }
                if (!paused) at.play()
                var off = 0
                while (off < samples.size && token == my) {
                    val n = at.write(samples, off, minOf(4096, samples.size - off), AudioTrack.WRITE_BLOCKING)
                    if (n < 0) break
                    off += n
                }
                // Wait for the buffered audio to finish (the head position stalls while paused).
                while (token == my && at.playbackHeadPosition < samples.size) Thread.sleep(25)
                val finished = token == my
                synchronized(lock) {
                    if (track === at) track = null
                }
                try {
                    at.stop()
                } catch (e: Exception) {
                }
                at.release()
                if (finished) onDone()
            } catch (e: Exception) {
            }
        }.start()
    }

    fun pause() {
        paused = true
        synchronized(lock) {
            try {
                track?.pause()
            } catch (e: Exception) {
            }
        }
    }

    fun resume() {
        paused = false
        synchronized(lock) {
            try {
                track?.play()
            } catch (e: Exception) {
            }
        }
    }

    fun stop() {
        token++
        paused = false
        synchronized(lock) {
            try {
                track?.pause()
                track?.flush()
                track?.stop()
            } catch (e: Exception) {
            }
        }
    }

    fun release() {
        stop()
        synchronized(this) {
            for (m in models.values) {
                try {
                    m.release()
                } catch (e: Throwable) {
                }
            }
            models.clear()
        }
    }
}
