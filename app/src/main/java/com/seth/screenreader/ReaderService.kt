package com.seth.screenreader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.Display
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.GestureDetector
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ReaderService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ReaderService? = null

        private const val ACTION_PLAY_PAUSE = "com.seth.screenreader.PLAY_PAUSE"
        private const val ACTION_NEXT = "com.seth.screenreader.NEXT"
        private const val ACTION_PREV = "com.seth.screenreader.PREV"
        private const val ACTION_STOP = "com.seth.screenreader.STOP"
        private const val ACTION_SHOW = "com.seth.screenreader.SHOW_BAR"
        private const val HIDDEN_NOTIF_ID = 4712
        private const val CHANNEL_ID = "reader_controls"
        private const val NOTIF_ID = 4711
    }

    private enum class State { IDLE, PLAYING, PAUSED }

    private class Sentence(val text: String, val lang: String)

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var engine: String? = null

    private val queue = ArrayList<Sentence>()
    private val seen = LinkedHashSet<String>()
    private var idx = 0
    private var state = State.IDLE

    @Volatile
    private var currentId: String? = null
    private var gen = 0

    // Resume support: how many characters of the current sentence were already spoken.
    private var baseOffset = 0
    // Current sentence is spoken as consecutive script-specific runs.
    private var speechRuns: List<Pair<String, String>> = emptyList()
    private var speechRunIndex = 0
    private var speechRunStart = 0

    @Volatile
    private var curOffset = 0

    private var waiting = false        // everything queued has been spoken, waiting for more text
    private var scrollPending = false  // an auto-scroll was issued and its result not yet captured
    private var noNew = 0              // consecutive auto-scrolls that produced no new text
    private var lastPkg: String? = null
    private var arabicWarned = false

    private lateinit var wm: WindowManager
    private var overlay: View? = null
    private var playBtn: TextView? = null

    private var highlightView: HighlightView? = null
    private val wsRegex = Regex("\\s+")

    private var ocrMode = false
    private var ocrBusy = false
    private val ocr by lazy { OcrEngine(applicationContext) }
    private val ocrExec: ExecutorService = Executors.newSingleThreadExecutor()

    private var session: MediaSession? = null
    private var mediaReceiverRegistered = false
    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                ACTION_PLAY_PAUSE -> togglePlay()
                ACTION_NEXT -> jump(1)
                ACTION_PREV -> jump(-1)
                ACTION_STOP -> stopAll()
                ACTION_SHOW -> Prefs.setShowOverlay(this@ReaderService, true)
            }
        }
    }

    private var captureScheduled = false
    private val captureRunnable = Runnable {
        captureScheduled = false
        doCapture()
        updateHighlight()
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "showOverlay") {
            handler.post {
                if (Prefs.showOverlay(this)) {
                    showOverlay()
                    cancelHiddenNotice()
                } else {
                    hideOverlay()
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        initTts()
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefListener)
        addHighlight()
        setupMedia()
        showOverlay()
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        try {
            Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefListener)
        } catch (e: Exception) {
        }
        hideOverlay()
        removeHighlight()
        stopSpeech()
        synthExec.shutdownNow()
        neural.release()
        ocrExec.shutdownNow()
        ocr.release()
        trExec.shutdownNow()
        cancelHiddenNotice()
        teardownMedia()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    private fun currentEngineSetting(): String? =
        try {
            Settings.Secure.getString(contentResolver, "tts_default_synth")
        } catch (e: Exception) {
            null
        }

    private fun initTts() {
        engine = currentEngineSetting()
        ttsReady = false
        tts = TextToSpeech(applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) tts?.setOnUtteranceProgressListener(listener)
        }
    }

    /** Called by the settings screen so a changed system voice engine is picked up. */
    fun checkEngineChange() {
        handler.post {
            if (currentEngineSetting() != engine) {
                stopSpeech()
                tts?.shutdown()
                initTts()
            }
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}

        override fun onDone(utteranceId: String?) {
            handler.post { onUtteranceDone(utteranceId) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            handler.post { onUtteranceDone(utteranceId) }
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            if (utteranceId != null && utteranceId == currentId) curOffset = speechRunStart + start
        }
    }

    // ---------------------------------------------------------------- events

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            scheduleDodge()
            if (area != null) scheduleAreaCheck()
            return
        }
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && area != null) scheduleAreaCheck()
        if (state == State.IDLE) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || pkg.startsWith("com.android.systemui")) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                setHl(emptyList())
                scheduleCapture(600, true)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> scheduleCapture(700, true)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ->
                if (state == State.PLAYING && !scrollPending && queue.size - idx <= 2) {
                    scheduleCapture(1000, false)
                }
        }
    }

    private fun scheduleCapture(delayMs: Long, reset: Boolean) {
        if (reset) {
            handler.removeCallbacks(captureRunnable)
            captureScheduled = true
            handler.postDelayed(captureRunnable, delayMs)
        } else if (!captureScheduled) {
            captureScheduled = true
            handler.postDelayed(captureRunnable, delayMs)
        }
    }

    // ---------------------------------------------------------------- capturing text

    private fun doCapture() {
        if (state == State.IDLE) return
        if (ocrMode) {
            runOcr { added -> onCaptured(added) }
            return
        }
        val root = rootInActiveWindow
        val rootPkg = root?.packageName?.toString()
        if (root == null || rootPkg == null || rootPkg == packageName ||
            rootPkg.startsWith("com.android.systemui")
        ) {
            onCaptured(0)
            return
        }
        // Switched to a different app: forget the old queue and start on the new screen.
        if (lastPkg != null && rootPkg != lastPkg) newContext()
        lastPkg = rootPkg
        skipJunk = Prefs.skipJunk(this)
        onCaptured(appendFrom(root))
    }

    private fun newContext() {
        currentId = null
        resetPhase()
        if (state == State.PLAYING) stopSpeech()
        queue.clear()
        seen.clear()
        idx = 0
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        noNew = 0
        scrollPending = false
        waiting = state == State.PLAYING
    }

    private fun appendFrom(root: AccessibilityNodeInfo): Int {
        val items = ArrayList<Triple<Int, Int, String>>()
        collect(root, items, 0)
        items.sortWith(compareBy<Triple<Int, Int, String>>({ it.first }, { it.second }))
        var added = 0
        for (item in items) {
            for (s in TextUtil.splitSentences(item.third)) {
                val key = TextUtil.key(s)
                if (key.isEmpty() || !seen.add(key)) continue
                queue.add(Sentence(s, TextUtil.langOf(s)))
                added++
            }
        }
        while (seen.size > 3000) {
            val iter = seen.iterator()
            iter.next()
            iter.remove()
        }
        return added
    }

    private fun collect(
        n: AccessibilityNodeInfo?,
        out: MutableList<Triple<Int, Int, String>>,
        depth: Int
    ) {
        if (n == null || depth > 60 || !n.isVisibleToUser) return
        if (skipJunk && isJunkContainer(n)) return
        val t = n.text?.toString()
        if (!t.isNullOrBlank() && !n.isPassword && !(skipJunk && isJunkText(n, t))) {
            val r = Rect()
            n.getBoundsInScreen(r)
            val a = area
            if (a == null) {
                out.add(Triple(r.top, r.left, t))
            } else {
                val dm = resources.displayMetrics
                val c = Rect(r)
                if (c.intersect(0, 0, dm.widthPixels, dm.heightPixels) &&
                    a.contains(c.centerX().toFloat(), c.centerY().toFloat())
                ) {
                    out.add(Triple(r.top, r.left, t))
                }
            }
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), out, depth + 1)
    }

    // ---- skip menus, buttons and toolbars

    private var skipJunk = true
    private val junkId = Regex(
        "(^|_)(toolbar|action_?bar|app_?bar|tab_?layout|tabs?|bottom_?nav\\w*|navigation\\w*|nav_?bar|" +
            "status_?bar|fab|snackbar|menu)(_|$)",
        RegexOption.IGNORE_CASE
    )

    /** A whole toolbar / tab bar / navigation bar: nothing inside it is read. */
    private fun isJunkContainer(n: AccessibilityNodeInfo): Boolean {
        val id = n.viewIdResourceName
        if (id != null && junkId.containsMatchIn(id.substringAfter('/'))) return true
        val cn = n.className?.toString() ?: return false
        return cn.endsWith("Toolbar") || cn.contains("ActionMenu") || cn.endsWith("TabWidget") ||
            cn.endsWith("BottomNavigationView") || cn.endsWith("TabLayout")
    }

    /** Text of a control (button, tab, switch, short tappable label) rather than page content. */
    private fun isJunkText(n: AccessibilityNodeInfo, t: String): Boolean {
        val cn = n.className?.toString() ?: ""
        if (cn.endsWith("Button") || cn.endsWith("CheckBox") || cn.endsWith("Switch") ||
            cn.endsWith("Spinner") || cn.endsWith("Chip") || cn.endsWith("Tab") ||
            cn.endsWith("ActionMenuItemView")
        ) return true
        if (n.isClickable && t.length <= 24 && t.trim().split(wsRegex).size <= 3) return true
        return false
    }

    private fun onCaptured(added: Int) {
        if (scrollPending) {
            scrollPending = false
            if (added == 0) noNew++ else noNew = 0
        } else if (added > 0) {
            noNew = 0
        }
        if (state != State.PLAYING) return
        if (added > 0 && waiting) {
            waiting = false
            speakNext()
            return
        }
        if (waiting) onQueueExhausted() else maybeAutoScroll()
    }

    // ---------------------------------------------------------------- scrolling

    private fun onQueueExhausted() {
        if (scrollPending) return
        if (Prefs.autoScroll(this) && noNew < 2) scrollOnce() else finish()
    }

    private fun maybeAutoScroll() {
        if (state != State.PLAYING || !Prefs.autoScroll(this) || scrollPending || noNew >= 2) return
        if (queue.size - idx > 1) return
        scrollOnce()
    }

    private fun scrollOnce() {
        if (!scrollForward()) {
            // Nothing can scroll down here (a single image, a one-page view, or the end).
            scrollPending = false
            noNew = 2
            if (waiting) finish()
            return
        }
        scrollPending = true
        handler.removeCallbacks(captureRunnable)
        captureScheduled = true
        handler.postDelayed(captureRunnable, 900)
    }

    private fun scrollForward(): Boolean {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findScrollable(root)
            // Vertical scrolling only, so image viewers and pagers (which scroll sideways)
            // are never flipped to the next picture.
            if (target != null &&
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)
            ) {
                return true
            }
        }
        return false
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isScrollable && n.isVisibleToUser &&
                n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id }
            ) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val area = r.width().toLong() * r.height().toLong()
                if (area > bestArea) {
                    best = n
                    bestArea = area
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best
    }

    private fun swipeUp(): Boolean {
        return try {
            val dm = resources.displayMetrics
            val x = dm.widthPixels / 2f
            val path = Path()
            path.moveTo(x, dm.heightPixels * 0.75f)
            path.lineTo(x, dm.heightPixels * 0.30f)
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
                .build()
            dispatchGesture(g, null, null)
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- speaking

    private fun applyVoice(lang: String): Boolean {
        val t = tts ?: return false
        val voiceLang = if (lang == "ar-latn") "ar" else lang
        val wanted = Prefs.voice(this, voiceLang)
        val voice = if (wanted != null) {
            try {
                t.voices?.firstOrNull { it.name == wanted }
            } catch (e: Exception) {
                null
            }
        } else null
        val result = if (voice != null) {
            t.setVoice(voice)
        } else {
            t.setLanguage(if (voiceLang == "ar") Locale("ar") else Locale.US)
        }
        return result >= 0
    }

    private fun speakNext() {
        if (state != State.PLAYING) return
        if (!ttsReady) {
            toast("Voice engine is not ready yet")
            finish()
            return
        }
        if (idx >= queue.size) {
            waiting = true
            onQueueExhausted()
            return
        }
        waiting = false
        val orig = queue[idx]
        if (phase == 0 && translateOn()) {
            // Start translating this sentence and the next one while the original is read.
            requestTranslation(orig)
            queue.getOrNull(idx + 1)?.let { requestTranslation(it) }
        }
        if (phase == 0 && translateOn() && Prefs.trOnly(this)) {
            // Translation only: skip the original and go straight to its translation.
            beginTranslationPhase()
            return
        }
        val s = if (phase == 1) (transSentence ?: orig) else orig
        if (speechRuns.isEmpty() || speechRunIndex !in speechRuns.indices) {
            // A translation is already assigned a target language. Do not run mixed-
            // language detection over it: transliterated names/terms inside an English
            // translation can otherwise trigger Arabic voice switches mid-sentence.
            speechRuns = if (phase == 1) listOf(s.text to s.lang)
                else TextUtil.splitLanguageRuns(s.text)
            speechRunIndex = 0
            speechRunStart = 0
            // On resume, find the run containing the saved sentence offset.
            if (baseOffset > 0) {
                var offset = 0
                for (i in speechRuns.indices) {
                    val length = speechRuns[i].first.length
                    if (baseOffset < offset + length || i == speechRuns.lastIndex) {
                        speechRunIndex = i
                        speechRunStart = offset
                        break
                    }
                    offset += length
                }
            }
        }
        speakCurrentRun(s)
        updateHighlight()
        if (idx == queue.size - 1) maybeAutoScroll()
    }

    private fun speakCurrentRun(sentence: Sentence) {
        if (speechRunIndex !in speechRuns.indices) return
        val (runText, runLang) = speechRuns[speechRunIndex]
        val run = Sentence(runText, runLang)
        val localOffset = (baseOffset - speechRunStart).coerceAtLeast(0)
        curOffset = speechRunStart + localOffset
        if (useNeural(runLang)) {
            gen++
            currentId = "u$gen"
            neuralMode = true
            speakNeural(run)
            return
        }
        neuralMode = false
        if (!applyVoice(runLang)) {
            if ((runLang == "ar" || runLang == "ar-latn") && !arabicWarned) {
                arabicWarned = true
                toast("No Arabic voice installed. Open the app > Voice engine settings to add one.")
            }
            // Skip only this run; the next run may have an available voice.
            onRunDone()
            return
        }
        val text = if (localOffset in 1 until runText.length) runText.substring(localOffset) else runText
        gen++
        val id = "u$gen"
        currentId = id
        tts?.setSpeechRate(Prefs.rate(this))
        val speechText = when (runLang) {
            "ar-latn" -> TextUtil.transliterationToArabic(text)
            "en" -> TextUtil.normalizeMacronUForTts(text)
            else -> text
        }
        tts?.speak(Pron.apply(this, speechText, if (runLang == "ar-latn") "ar" else runLang), TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun onRunDone() {
        if (speechRunIndex < speechRuns.lastIndex) {
            speechRunStart += speechRuns[speechRunIndex].first.length
            speechRunIndex++
            baseOffset = speechRunStart
            speakCurrentRun(curSentence() ?: return)
        } else {
            speechRuns = emptyList()
            speechRunIndex = 0
            speechRunStart = 0
            baseOffset = 0
            if (phase == 0 && translateOn() && idx < queue.size) {
                beginTranslationPhase()
            } else {
                advance()
            }
        }
    }

    private fun onUtteranceDone(id: String?) {
        if (state != State.PLAYING || id == null || id != currentId) return
        onRunDone()
    }

    /** Move on to the next sentence of the page. */
    private fun advance() {
        phase = 0
        transSentence = null
        trWait = null
        idx++
        baseOffset = 0
        curOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        if (idx > 300) {
            queue.subList(0, 200).clear()
            idx -= 200
        }
        speakNext()
    }

    // ---------------------------------------------------------------- translation

    // phase 0 = reading the original sentence, phase 1 = reading its translation
    private var phase = 0
    private var transSentence: Sentence? = null
    private var trWait: String? = null
    private var trWarned = false
    private val trCache = LinkedHashMap<String, String>()
    private val trInflight = HashSet<String>()
    private val trExec: ExecutorService = Executors.newSingleThreadExecutor()

    private fun translateOn() = Prefs.translate(this)
    private fun targetLang(src: String) = if (src == "ar") "en" else "ar"
    private fun trKey(s: Sentence) = s.lang + "|" + s.text

    private fun resetPhase() {
        phase = 0
        transSentence = null
        trWait = null
    }

    private fun curSentence(): Sentence? =
        if (phase == 1) transSentence ?: queue.getOrNull(idx) else queue.getOrNull(idx)

    private fun requestTranslation(s: Sentence) {
        val key = trKey(s)
        if (trCache.containsKey(key) || trInflight.contains(key)) return
        trInflight.add(key)
        trExec.execute {
            val t = try {
                TranslateEngine.translate(applicationContext, s.text, s.lang)
            } catch (e: Throwable) {
                null
            }
            handler.post {
                trInflight.remove(key)
                val clean = t?.trim() ?: ""
                trCache[key] = clean
                while (trCache.size > 60) {
                    val iter = trCache.keys.iterator()
                    iter.next()
                    iter.remove()
                }
                if (clean.isEmpty() && !trWarned) {
                    trWarned = true
                    toast("Translation unavailable. Download the translation data in the app.")
                }
                val tl = targetLang(s.lang)
                if (clean.isNotEmpty() && useNeural(tl)) ensureSynth(Sentence(clean, tl), Prefs.rate(this))
                onTranslationReady(key)
            }
        }
    }

    private fun beginTranslationPhase() {
        val s = queue[idx]
        val key = trKey(s)
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        val cached = trCache[key]
        when {
            cached == null -> {
                phase = 1
                transSentence = null
                trWait = key
                requestTranslation(s)
            }
            cached.isEmpty() -> advance()
            else -> {
                phase = 1
                transSentence = Sentence(cached, targetLang(s.lang))
                speakNext()
            }
        }
    }

    private fun onTranslationReady(key: String) {
        if (trWait != key || state != State.PLAYING) return
        if (!trCache.containsKey(key)) return
        trWait = null
        val s = queue.getOrNull(idx) ?: return
        val t = trCache[key]
        if (t.isNullOrEmpty()) {
            advance()
            return
        }
        transSentence = Sentence(t, targetLang(s.lang))
        speakNext()
    }

    // ---------------------------------------------------------------- controls

    fun togglePlay() {
        when (state) {
            State.PLAYING -> pauseNow()
            State.PAUSED -> resumeNow()
            State.IDLE -> startFresh()
        }
    }

    private fun pauseNow() {
        if (state != State.PLAYING) return
        state = State.PAUSED
        if (neuralMode) {
            // Natural voices pause the audio itself, so resume continues from the exact spot.
            neural.pause()
            updateButton()
            return
        }
        currentId = null
        val cur = curSentence()
        if (cur != null && curOffset in 1 until spoken(cur).length) baseOffset = curOffset
        stopSpeech()
        updateButton()
    }

    private fun resumeNow() {
        if (state != State.PAUSED) return
        state = State.PLAYING
        updateButton()
        val waitKey = trWait
        if (waitKey != null) {
            onTranslationReady(waitKey)
            return
        }
        if (neuralMode && currentId != null) {
            resumeNeural()
            return
        }
        speakNext()
    }

    // ---------------------------------------------------------------- natural (offline) voices

    private val neural by lazy { NeuralEngine(applicationContext) }
    private val synthExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val neuralCache = LinkedHashMap<String, NeuralEngine.Audio>()
    private val inflight = HashSet<String>()
    private var waitingKey: String? = null
    private var neuralMode = false

    private fun stopSpeech() {
        tts?.stop()
        waitingKey = null
        neuralMode = false
        neural.stop()
    }

    private fun useNeural(lang: String): Boolean {
        val voiceLang = if (lang == "ar-latn") "ar" else lang
        return Prefs.neural(this) && NeuralVoices.installed(this, NeuralVoices.active(this, voiceLang))
    }

    /** What the voice is actually given: the sentence with the pronunciation rules applied. */
    private fun spoken(s: Sentence): String {
        val text = when (s.lang) {
            "ar-latn" -> TextUtil.transliterationToArabic(s.text)
            "en" -> TextUtil.normalizeMacronUForTts(s.text)
            else -> s.text
        }
        return Pron.apply(this, text, if (s.lang == "ar-latn") "ar" else s.lang)
    }

    private fun voiceTag(lang: String): String {
        val voiceLang = if (lang == "ar-latn") "ar" else lang
        val d = NeuralVoices.active(this, voiceLang)
        return d.dir + (if (d.kind == "kokoro") Prefs.kokoroSid(this) else 0)
    }

    private fun keyFor(s: Sentence, speed: Float) = "${voiceTag(s.lang)}|${s.lang}|$speed|${spoken(s)}"

    private fun ensureSynth(s: Sentence, speed: Float) {
        val key = keyFor(s, speed)
        if (neuralCache.containsKey(key) || inflight.contains(key)) return
        inflight.add(key)
        val say = spoken(s)
        synthExec.execute {
            val audio = neural.synth(if (s.lang == "ar-latn") "ar" else s.lang, say, speed)
            handler.post {
                inflight.remove(key)
                if (audio != null) {
                    neuralCache[key] = audio
                    while (neuralCache.size > 8) {
                        val iter = neuralCache.keys.iterator()
                        iter.next()
                        iter.remove()
                    }
                }
                onSynthReady(key)
            }
        }
    }

    private fun speakNeural(s: Sentence) {
        val speed = Prefs.rate(this)
        val key = keyFor(s, speed)
        waitingKey = key
        if (neuralCache.containsKey(key)) startPlayback(key) else ensureSynth(s, speed)
    }

    private fun onSynthReady(key: String) {
        if (waitingKey != key || state != State.PLAYING) return
        if (neuralCache.containsKey(key)) {
            startPlayback(key)
        } else {
            // Synthesis failed: read this sentence with the system voice instead.
            waitingKey = null
            neuralMode = false
            Prefs.sp(this).edit().putBoolean("neuralFailed", true).apply()
            if (speechRunIndex !in speechRuns.indices) return
            val run = speechRuns[speechRunIndex]
            toast("Natural voice failed, using the system voice")
            speakSystemOnly(Sentence(run.first, run.second))
        }
    }

    private fun speakSystemOnly(s: Sentence) {
        // Natural synthesis failed for this run; use the matching system voice.
        if (!applyVoice(s.lang)) {
            onRunDone()
            return
        }
        gen++
        val id = "u$gen"
        currentId = id
        tts?.setSpeechRate(Prefs.rate(this))
        val speechText = when (s.lang) {
            "ar-latn" -> TextUtil.transliterationToArabic(s.text)
            "en" -> TextUtil.normalizeMacronUForTts(s.text)
            else -> s.text
        }
        tts?.speak(Pron.apply(this, speechText, if (s.lang == "ar-latn") "ar" else s.lang), TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun startPlayback(key: String) {
        val audio = neuralCache[key] ?: return
        waitingKey = null
        val id = currentId ?: return
        neural.play(audio.samples, audio.rate) { handler.post { onUtteranceDone(id) } }
    }

    private fun resumeNeural() {
        val key = waitingKey
        if (key != null) {
            if (neuralCache.containsKey(key)) startPlayback(key)
        } else {
            neural.resume()
        }
    }

    fun startFresh() {
        stopSpeech()
        currentId = null
        queue.clear()
        seen.clear()
        idx = 0
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        noNew = 0
        scrollPending = false
        lastPkg = null
        arabicWarned = false
        ocrMode = false
        resetPhase()
        handler.removeCallbacks(captureRunnable)
        captureScheduled = false
        state = State.PLAYING
        waiting = true
        updateButton()
        doCapture()
    }

    fun stopAll() {
        state = State.IDLE
        ocrMode = false
        resetPhase()
        currentId = null
        waiting = false
        scrollPending = false
        handler.removeCallbacks(captureRunnable)
        captureScheduled = false
        stopSpeech()
        updateButton()
        setHl(emptyList())
    }

    private fun finish() {
        val empty = queue.isEmpty()
        // Nothing to read as text (for example a picture or screenshot): read it with OCR instead.
        if (empty && !ocrMode && Build.VERSION.SDK_INT >= 30 && OcrData.installed(this)) {
            startOcr()
            return
        }
        stopAll()
        toast(if (empty) "Nothing readable found. Try the OCR button for images." else "Finished reading")
    }

    private fun jump(delta: Int) {
        if (queue.isEmpty()) return
        idx = (idx + delta).coerceIn(0, queue.size)
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        currentId = null
        stopSpeech()
        resetPhase()
        if (state == State.PLAYING) {
            speakNext()
        } else {
            updateHighlight()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- floating bar

    private fun updateButton() {
        playBtn?.text = if (state == State.PLAYING) "⏸" else "▶"
        updateMedia()
    }

    private fun showOverlay() {
        if (overlay != null || !Prefs.showOverlay(this)) return
        val dm = resources.displayMetrics
        val dp = dm.density
        // Narrow screens (portrait): make the buttons slimmer so the whole bar fits.
        val btnW = Math.min(54 * dp, (dm.widthPixels - 110 * dp) / 12f).toInt()

        fun button(label: String, desc: String, size: Float, onClick: () -> Unit): TextView {
            val tv = TextView(this)
            tv.text = label
            tv.textSize = size
            tv.setTextColor(0xFFE8EAED.toInt())
            tv.gravity = Gravity.CENTER
            tv.minWidth = btnW
            tv.minHeight = (54 * dp).toInt()
            tv.setPadding(0, 0, 0, 0)
            tv.contentDescription = desc
            tv.setOnClickListener { onClick() }
            return tv
        }

        val handle = TextView(this)
        handle.text = "⋮⋮"
        handle.textSize = 26f
        handle.setTextColor(0xFF9AA0A6.toInt())
        handle.gravity = Gravity.CENTER
        handle.setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)

        val play = button("▶", "Play or pause", 26f) { togglePlay() }
        play.setTextColor(0xFF8AB4F8.toInt())
        playBtn = play

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val bg = GradientDrawable()
        bg.setColor(0xEE202124.toInt())
        bg.cornerRadius = 34 * dp
        bg.setStroke((1 * dp).toInt(), 0xFF5F6368.toInt())
        row.background = bg
        row.elevation = 8 * dp
        row.setPadding(0, 0, (10 * dp).toInt(), 0)
        val prev = button("⏮", "Previous sentence", 22f) { jump(-1) }
        val next = button("⏭", "Next sentence", 22f) { jump(1) }
        val again = button("↻", "Read this screen from the start", 24f) { startFresh() }
        val stop = button("■", "Stop", 22f) { stopAll() }
        val ocrBtn = button("OCR", "Read this screen from a picture of it (for images)", 14f) { startOcr() }
        val trBtn = button(if (Prefs.translate(this)) "Tr ✓" else "Tr", "Translate: read the original, then its translation", 14f) {}
        trBtn.setOnClickListener {
            val on = !Prefs.translate(this)
            Prefs.setTranslate(this, on)
            trBtn.text = if (on) "Tr ✓" else "Tr"
            toast(if (on) "Translation on: original, then translation" else "Translation off")
        }
        val tapBtn = button("Tap", "Tap mode: tap a sentence to read from there, long-press a word to add a pronunciation", 14f) {}
        tapBtn.setOnClickListener {
            setSelectMode(!selectMode)
            tapBtn.text = if (selectMode) "Tap ✓" else "Tap"
            tapBtnRef = tapBtn
        }
        tapBtnRef = tapBtn
        val areaBtn = button("Area", "Choose the part of the screen to read", 14f) { areaClick() }
        areaBtnRef = areaBtn
        val sleepBtn = button("Zz", "Sleep timer: pause reading after 15, 30 or 60 minutes", 14f) {}
        sleepBtn.setOnClickListener { cycleSleep() }
        sleepBtnRef = sleepBtn
        val closeBtn = button("✕", "Hide the bar and stop reading", 20f) { hideBar() }
        val extras = listOf(prev, next, again, ocrBtn, trBtn, tapBtn, areaBtn, sleepBtn, stop)
        val toggle = button("−", "Shrink or expand the bar", 26f) { }
        toggle.setOnClickListener {
            val shrink = prev.visibility == View.VISIBLE
            for (v in extras) v.visibility = if (shrink) View.GONE else View.VISIBLE
            toggle.text = if (shrink) "+" else "−"
            Prefs.sp(this).edit().putBoolean("barMini", shrink).apply()
            scheduleDodge()
        }
        row.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (54 * dp).toInt()))
        row.addView(prev)
        row.addView(play)
        row.addView(next)
        row.addView(again)
        row.addView(ocrBtn)
        row.addView(trBtn)
        row.addView(tapBtn)
        row.addView(areaBtn)
        row.addView(sleepBtn)
        row.addView(stop)
        row.addView(toggle)
        row.addView(closeBtn)
        if (Prefs.sp(this).getBoolean("barMini", false)) {
            for (v in extras) v.visibility = View.GONE
            toggle.text = "+"
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        val savedX = Prefs.sp(this).getInt("barX", Int.MIN_VALUE)
        val savedY = Prefs.sp(this).getInt("barY", Int.MIN_VALUE)
        if (savedX == Int.MIN_VALUE || savedY == Int.MIN_VALUE) {
            lp.x = dm.widthPixels / 2 - (170 * dp).toInt()
            lp.y = dm.heightPixels - (150 * dp).toInt()
        } else {
            lp.x = savedX.coerceIn(0, dm.widthPixels - (80 * dp).toInt())
            lp.y = savedY.coerceIn(0, dm.heightPixels - (80 * dp).toInt())
        }

        barLp = lp
        userBarY = lp.y
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (dm.widthPixels - row.width - (10 * dp).toInt()).coerceAtLeast(0)
                    lp.x = (startX + (ev.rawX - downX).toInt()).coerceIn(0, maxX)
                    lp.y = startY + (ev.rawY - downY).toInt()
                    try {
                        wm.updateViewLayout(row, lp)
                    } catch (e: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    userBarY = lp.y
                    Prefs.sp(this).edit().putInt("barX", lp.x).putInt("barY", lp.y).apply()
                    scheduleDodge()
                    true
                }
                else -> true
            }
        }

        try {
            wm.addView(row, lp)
            overlay = row
            updateButton()
            row.post { scheduleDodge() }
        } catch (e: Exception) {
            overlay = null
        }
    }

    /** The ✕ button: stop reading, hide the bar, and leave a notification to bring it back. */
    private fun hideBar() {
        stopAll()
        setSelectMode(false)
        Prefs.setShowOverlay(this, false)
        try {
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_speaker)
                .setContentTitle("Screen Reader bar hidden")
                .setContentText("Tap “Show bar” to bring it back")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_media_play),
                        "Show bar", pending(ACTION_SHOW)
                    ).build()
                )
                .build()
            getSystemService(NotificationManager::class.java).notify(HIDDEN_NOTIF_ID, n)
        } catch (e: Exception) {
        }
        toast("Bar hidden. Use the notification or the app to bring it back.")
    }

    private fun cancelHiddenNotice() {
        try {
            getSystemService(NotificationManager::class.java).cancel(HIDDEN_NOTIF_ID)
        } catch (e: Exception) {
        }
    }

    /** Fully switches the accessibility service off (turn it on again in Accessibility settings). */
    fun shutDown() {
        handler.post {
            stopAll()
            setSelectMode(false)
            cancelHiddenNotice()
            toast("Reader turned off")
            try {
                disableSelf()
            } catch (e: Exception) {
            }
        }
    }

    private fun hideOverlay() {
        val v = overlay ?: return
        try {
            wm.removeView(v)
        } catch (e: Exception) {
        }
        overlay = null
        playBtn = null
        barLp = null
        tapBtnRef = null
        areaBtnRef = null
        sleepBtnRef = null
    }

    // ---------------------------------------------------------------- keyboard dodge

    private var barLp: WindowManager.LayoutParams? = null
    private var userBarY = 0
    private val dodgeRunnable = Runnable { dodgeKeyboard() }

    private fun scheduleDodge() {
        handler.removeCallbacks(dodgeRunnable)
        handler.postDelayed(dodgeRunnable, 250)
    }

    private fun keyboardTop(): Int {
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    val r = Rect()
                    w.getBoundsInScreen(r)
                    if (r.height() > 0) return r.top
                }
            }
        } catch (e: Exception) {
        }
        return -1
    }

    private var lastRects: List<RectF> = emptyList()

    private fun setHl(r: List<RectF>) {
        highlightView?.setRects(r)
        lastRects = r
        scheduleDodge()
    }

    /**
     * Keeps the bar out of the way: above the on-screen keyboard, and (if enabled) off the sentence
     * being read. With nothing in the way it goes back to the spot the user chose.
     */
    private fun dodgeKeyboard() {
        val row = overlay ?: return
        val lp = barLp ?: return
        val dm = resources.displayMetrics
        val dp = dm.density
        val kb = keyboardTop()
        val h = if (row.height > 0) row.height else (60 * dp).toInt()
        val w = if (row.width > 0) row.width else (300 * dp).toInt()
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val maxX = (dm.widthPixels - w - (10 * dp).toInt()).coerceAtLeast(0)
        if (lp.x > maxX || lp.x < 0) {
            lp.x = lp.x.coerceIn(0, maxX)
            try {
                wm.updateViewLayout(row, lp)
            } catch (e: Exception) {
            }
        }
        val offY = loc[1] - lp.y
        val margin = (8 * dp).toInt()
        val rects = if (Prefs.dodgeHighlight(this) && state != State.IDLE) lastRects else emptyList()

        fun hitsText(screenTop: Int): Boolean {
            val l = loc[0].toFloat()
            val r = l + w
            val t = screenTop.toFloat()
            val b = t + h
            for (q in rects) {
                if (r > q.left - margin && l < q.right + margin && b > q.top - margin && t < q.bottom + margin) return true
            }
            return false
        }

        fun ok(y: Int): Boolean {
            val top = y + offY
            if (top < 0 || top + h > dm.heightPixels) return false
            if (kb > 0 && top + h + margin > kb) return false
            return !hitsText(top)
        }

        var target = userBarY
        if (!ok(userBarY)) {
            val cands = ArrayList<Int>()
            for (q in rects) {
                cands.add(q.top.toInt() - h - margin - offY)
                cands.add(q.bottom.toInt() + margin - offY)
            }
            if (kb > 0) cands.add(kb - h - margin - offY)
            val good = cands.filter { ok(it) }.minByOrNull { Math.abs(it - userBarY) }
            target = good ?: if (kb > 0 && userBarY + offY + h + margin > kb) {
                (kb - h - margin - offY).coerceAtLeast(0)
            } else userBarY
        }
        if (lp.y != target) {
            lp.y = target
            try {
                wm.updateViewLayout(row, lp)
            } catch (e: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- sleep timer

    private var sleepStep = 0
    private var sleepBtnRef: TextView? = null
    private val sleepMinutes = intArrayOf(0, 15, 30, 60)
    private val sleepRunnable = Runnable {
        sleepStep = 0
        sleepBtnRef?.text = "Zz"
        if (state == State.PLAYING) {
            pauseNow()
            toast("Sleep timer: reading paused")
        }
    }

    private fun cycleSleep() {
        handler.removeCallbacks(sleepRunnable)
        sleepStep = (sleepStep + 1) % sleepMinutes.size
        val m = sleepMinutes[sleepStep]
        if (m > 0) {
            handler.postDelayed(sleepRunnable, m * 60_000L)
            sleepBtnRef?.text = "Zz ${m}m"
            toast("Sleep timer: pause in $m minutes")
        } else {
            sleepBtnRef?.text = "Zz"
            toast("Sleep timer off")
        }
    }

    // ---------------------------------------------------------------- tap mode (tap a sentence, long-press a word)

    private var selectMode = false
    private var tapBtnRef: TextView? = null
    private var highlightLp: WindowManager.LayoutParams? = null

    private var areaDraw = false
    private var area: RectF? = null
    private var areaBtnRef: TextView? = null

    /** Applies tap mode / area-drawing mode to the full-screen window (touchable only in those modes). */
    private fun applyMode() {
        val hv = highlightView ?: return
        val lp = highlightLp ?: return
        val on = selectMode || areaDraw
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!on) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = f
        hv.mode = if (areaDraw) 2 else if (selectMode) 1 else 0
        hv.area = area
        try {
            wm.updateViewLayout(hv, lp)
        } catch (e: Exception) {
        }
        hv.invalidate()
        tapBtnRef?.text = if (selectMode) "Tap ✓" else "Tap"
        areaBtnRef?.text = if (area != null || areaDraw) "Area ✓" else "Area"
    }

    private fun setSelectMode(on: Boolean) {
        selectMode = on
        if (on) areaDraw = false
        applyMode()
        if (on) {
            toast("Tap mode: tap a sentence to read from there. Long-press a word to add a pronunciation. Scrolling is off until you tap Tap again.")
        }
    }

    private fun areaClick() {
        when {
            areaDraw -> {
                areaDraw = false
                applyMode()
            }
            area != null -> {
                area = null
                applyMode()
                toast("Area cleared: reading the whole screen")
                restartForArea()
            }
            else -> {
                selectMode = false
                areaDraw = true
                applyMode()
                toast("Drag to choose the area to read")
            }
        }
    }

    private var areaPkg: String? = null
    private val areaCheck = Runnable {
        if (area == null) return@Runnable
        val pkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        if (pkg != null && pkg != areaPkg && pkg != packageName && !pkg.startsWith("com.android.systemui")) {
            area = null
            areaDraw = false
            applyMode()
            toast("Area cleared (you left that app)")
        }
    }

    private fun scheduleAreaCheck() {
        handler.removeCallbacks(areaCheck)
        handler.postDelayed(areaCheck, 600)
    }

    private fun onAreaChosen(r: RectF) {
        areaPkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        area = r
        areaDraw = false
        applyMode()
        toast("Reading only this area")
        restartForArea()
    }

    private fun restartForArea() {
        if (state == State.IDLE) return
        if (ocrMode) startOcr() else startFresh()
    }

    private fun nodeAt(n: AccessibilityNodeInfo?, x: Int, y: Int, depth: Int): AccessibilityNodeInfo? {
        if (n == null || depth > 60 || !n.isVisibleToUser) return null
        val r = Rect()
        n.getBoundsInScreen(r)
        var best: AccessibilityNodeInfo? = null
        if (r.contains(x, y) && !n.text.isNullOrBlank()) best = n
        for (i in 0 until n.childCount) {
            val c = nodeAt(n.getChild(i), x, y, depth + 1)
            if (c != null) return c
        }
        return best
    }

    /** Index of the character under the finger, or -1 if the app doesn't report character positions. */
    private fun charIndexAt(node: AccessibilityNodeInfo, x: Float, y: Float, full: String): Int {
        try {
            val len = minOf(full.length, 4000)
            val args = Bundle()
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len)
            if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) return -1
            val arr = node.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
                ?: return -1
            var bestI = -1
            var bestD = Float.MAX_VALUE
            for (i in arr.indices) {
                val r = arr[i] as? RectF ?: continue
                if (r.isEmpty) continue
                if (r.left - 2 <= x && x <= r.right + 2 && r.top - 2 <= y && y <= r.bottom + 2) return i
                val dx = if (x < r.left) r.left - x else if (x > r.right) x - r.right else 0f
                val dy = if (y < r.top) r.top - y else if (y > r.bottom) y - r.bottom else 0f
                val d = dx * dx + dy * dy
                if (d < bestD) {
                    bestD = d
                    bestI = i
                }
            }
            return bestI
        } catch (e: Exception) {
            return -1
        }
    }

    private fun onTapAt(x: Float, y: Float) {
        val root = rootInActiveWindow ?: return
        val node = nodeAt(root, x.toInt(), y.toInt(), 0)
        if (node == null) {
            toast("No text here")
            return
        }
        val full = node.text?.toString() ?: return
        val ci = charIndexAt(node, x, y, full)
        val norm = full.replace(wsRegex, " ")
        var target = -1
        var fallback = -1
        for (i in queue.indices) {
            val q = queue[i].text
            val st = full.indexOf(q)
            if (st >= 0) {
                if (ci in st until st + q.length) {
                    target = i
                    break
                }
                if (fallback < 0) fallback = i
            } else if (fallback < 0 && norm.contains(q)) {
                fallback = i
            }
        }
        if (target < 0) target = fallback
        if (target < 0) {
            toast("Press play first, then tap a sentence")
            return
        }
        jumpTo(target)
    }

    private fun jumpTo(i: Int) {
        if (i !in queue.indices) return
        idx = i
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        currentId = null
        stopSpeech()
        resetPhase()
        noNew = 0
        waiting = false
        state = State.PLAYING
        updateButton()
        speakNext()
    }

    private fun isWordChar(c: Char): Boolean {
        if (Character.isLetterOrDigit(c) || c == '\'' || c == '’' || c == 'ـ') return true
        val t = Character.getType(c)
        return t == Character.NON_SPACING_MARK.toInt() || t == Character.COMBINING_SPACING_MARK.toInt() ||
            t == Character.ENCLOSING_MARK.toInt()
    }

    private fun onLongPressAt(x: Float, y: Float) {
        val root = rootInActiveWindow ?: return
        val node = nodeAt(root, x.toInt(), y.toInt(), 0)
        val full = node?.text?.toString()
        var word = ""
        if (node != null && full != null) {
            val ci = charIndexAt(node, x, y, full)
            if (ci in full.indices && isWordChar(full[ci])) {
                var a = ci
                var b = ci
                while (a > 0 && isWordChar(full[a - 1])) a--
                while (b < full.length - 1 && isWordChar(full[b + 1])) b++
                word = full.substring(a, b + 1).trim('\'', '’')
            }
        }
        if (state == State.PLAYING) pauseNow()
        setSelectMode(false)
        Prefs.sp(this).edit()
            .putString("pendingWord", word)
            .putBoolean("pendingAdd", true)
            .apply()
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        } catch (e: Exception) {
            try {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("word", word))
            } catch (e2: Exception) {
            }
            toast("Open the Screen Reader app and tap \"Add a word\" (the word was copied)")
        }
    }

    // ---------------------------------------------------------------- OCR (images, scanned pages)

    fun startOcr() {
        if (Build.VERSION.SDK_INT < 30) {
            toast("OCR needs Android 11 or newer")
            return
        }
        if (!OcrData.installed(this)) {
            toast("Download the OCR data first (Screen Reader app > Images and scans)")
            return
        }
        setSelectMode(false)
        stopSpeech()
        currentId = null
        queue.clear()
        seen.clear()
        idx = 0
        baseOffset = 0
        speechRuns = emptyList()
        speechRunIndex = 0
        speechRunStart = 0
        curOffset = 0
        noNew = 0
        scrollPending = false
        arabicWarned = false
        handler.removeCallbacks(captureRunnable)
        captureScheduled = false
        ocrMode = true
        resetPhase()
        state = State.PLAYING
        waiting = true
        updateButton()
        toast("Reading the screen…")
        doCapture()
    }

    private fun runOcr(cb: (Int) -> Unit) {
        if (ocrBusy || Build.VERSION.SDK_INT < 30) return
        ocrBusy = true
        // Hide our own bar and highlight so they are not part of the picture.
        overlay?.visibility = View.INVISIBLE
        highlightView?.visibility = View.INVISIBLE
        setHl(emptyList())
        handler.postDelayed({
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    ocrExec,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            var bmp: Bitmap? = null
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hw?.recycle()
                            } catch (e: Exception) {
                            }
                            try {
                                result.hardwareBuffer.close()
                            } catch (e: Exception) {
                            }
                            handler.post { overlay?.visibility = View.VISIBLE; highlightView?.visibility = View.VISIBLE }
                            val a = area
                            if (bmp != null && a != null) {
                                try {
                                    val x = a.left.toInt().coerceIn(0, bmp.width - 1)
                                    val y = a.top.toInt().coerceIn(0, bmp.height - 1)
                                    val w = (a.right.toInt() - x).coerceIn(1, bmp.width - x)
                                    val h = (a.bottom.toInt() - y).coerceIn(1, bmp.height - y)
                                    val cropped = Bitmap.createBitmap(bmp, x, y, w, h)
                                    if (cropped !== bmp) bmp.recycle()
                                    bmp = cropped
                                } catch (e: Exception) {
                                }
                            }
                            val text = if (bmp != null) ocr.recognize(bmp) else ""
                            handler.post {
                                ocrBusy = false
                                cb(appendText(text))
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            handler.post {
                                overlay?.visibility = View.VISIBLE; highlightView?.visibility = View.VISIBLE
                                ocrBusy = false
                                toast("Could not capture the screen")
                                cb(0)
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                overlay?.visibility = View.VISIBLE; highlightView?.visibility = View.VISIBLE
                ocrBusy = false
                cb(0)
            }
        }, 150)
    }

    private fun appendText(text: String): Int {
        var added = 0
        for (para in text.split(Regex("\\n\\s*\\n"))) {
            val flat = para.replace('\n', ' ')
            for (s in TextUtil.splitSentences(flat)) {
                val key = TextUtil.key(s)
                if (key.length < 3 || !seen.add(key)) continue
                queue.add(Sentence(s, TextUtil.langOf(s)))
                added++
            }
        }
        return added
    }

    // ---------------------------------------------------------------- lock-screen / notification controls

    private fun setupMedia() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Reading controls", NotificationManager.IMPORTANCE_LOW)
            )
            val s = MediaSession(this, "ScreenReader")
            s.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (state != State.PLAYING) togglePlay()
                }

                override fun onPause() {
                    if (state == State.PLAYING) togglePlay()
                }

                override fun onSkipToNext() {
                    jump(1)
                }

                override fun onSkipToPrevious() {
                    jump(-1)
                }

                override fun onStop() {
                    stopAll()
                }
            })
            session = s
            val filter = IntentFilter()
            filter.addAction(ACTION_PLAY_PAUSE)
            filter.addAction(ACTION_NEXT)
            filter.addAction(ACTION_PREV)
            filter.addAction(ACTION_STOP)
            filter.addAction(ACTION_SHOW)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mediaReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(mediaReceiver, filter)
            }
            mediaReceiverRegistered = true
        } catch (e: Exception) {
            session = null
        }
    }

    private fun teardownMedia() {
        try {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        } catch (e: Exception) {
        }
        if (mediaReceiverRegistered) {
            try {
                unregisterReceiver(mediaReceiver)
            } catch (e: Exception) {
            }
            mediaReceiverRegistered = false
        }
        try {
            session?.release()
        } catch (e: Exception) {
        }
        session = null
    }

    private fun pending(action: String): PendingIntent =
        PendingIntent.getBroadcast(
            this, action.hashCode(), Intent(action).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun updateMedia() {
        val s = session ?: return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (state == State.IDLE) {
                s.isActive = false
                nm.cancel(NOTIF_ID)
                return
            }
            val playing = state == State.PLAYING
            s.isActive = true
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
                    )
                    .setState(
                        if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        if (playing) 1f else 0f
                    )
                    .build()
            )
            s.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Reading aloud")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Screen Reader")
                    .build()
            )
            val prevA = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "Previous", pending(ACTION_PREV)
            ).build()
            val playA = Notification.Action.Builder(
                Icon.createWithResource(
                    this,
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
                ),
                if (playing) "Pause" else "Play", pending(ACTION_PLAY_PAUSE)
            ).build()
            val nextA = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "Next", pending(ACTION_NEXT)
            ).build()
            val stopA = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Stop", pending(ACTION_STOP)
            ).build()
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_speaker)
                .setContentTitle("Screen Reader")
                .setContentText(if (playing) "Reading aloud" else "Paused")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .addAction(prevA)
                .addAction(playA)
                .addAction(nextA)
                .addAction(stopA)
                .setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(s.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                )
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- highlight

    private class HighlightView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var rects: List<RectF> = emptyList()
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hintText = Paint(Paint.ANTI_ALIAS_FLAG)
        var mode = 0   // 0 normal, 1 tap mode, 2 drawing an area
        var area: RectF? = null
        var onArea: ((RectF) -> Unit)? = null
        private var dragRect: RectF? = null
        private var ax = 0f
        private var ay = 0f
        private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        var onTap: ((Float, Float) -> Unit)? = null
        var onLong: ((Float, Float) -> Unit)? = null

        private val detector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                onTap?.invoke(e.rawX, e.rawY)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                onLong?.invoke(e.rawX, e.rawY)
            }
        })

        init {
            paint.color = 0x66FFD54F.toInt()
            val d = ctx.resources.displayMetrics.density
            edge.style = Paint.Style.STROKE
            edge.strokeWidth = 4 * d
            edge.color = 0xFF8AB4F8.toInt()
            areaPaint.style = Paint.Style.STROKE
            areaPaint.strokeWidth = 3 * d
            areaPaint.color = 0xFF81C995.toInt()
            dragPaint.color = 0x3381C995
            hintBg.color = 0xEE202124.toInt()
            hintText.color = 0xFFE8EAED.toInt()
            hintText.textSize = 15 * d
            hintText.textAlign = Paint.Align.CENTER
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (mode) {
                1 -> {
                    detector.onTouchEvent(event)
                    return true
                }
                2 -> {
                    val d = resources.displayMetrics.density
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            ax = event.rawX
                            ay = event.rawY
                            dragRect = RectF(ax, ay, ax, ay)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            dragRect = RectF(
                                Math.min(ax, event.rawX), Math.min(ay, event.rawY),
                                Math.max(ax, event.rawX), Math.max(ay, event.rawY)
                            )
                            invalidate()
                        }
                        MotionEvent.ACTION_UP -> {
                            val r = dragRect
                            dragRect = null
                            invalidate()
                            if (r != null && r.width() > 40 * d && r.height() > 40 * d) onArea?.invoke(r)
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            dragRect = null
                            invalidate()
                        }
                    }
                    return true
                }
                else -> return false
            }
        }

        fun setRects(r: List<RectF>) {
            rects = r
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            val a = area
            if (a != null) {
                canvas.drawRect(a.left - loc[0], a.top - loc[1], a.right - loc[0], a.bottom - loc[1], areaPaint)
            }
            val dr = dragRect
            if (dr != null) {
                canvas.drawRect(dr.left - loc[0], dr.top - loc[1], dr.right - loc[0], dr.bottom - loc[1], dragPaint)
                canvas.drawRect(dr.left - loc[0], dr.top - loc[1], dr.right - loc[0], dr.bottom - loc[1], areaPaint)
            }
            if (mode != 0) {
                val d = resources.displayMetrics.density
                canvas.drawRect(2 * d, 2 * d, width - 2 * d, height - 2 * d, edge)
                val msg = if (mode == 2) "Drag a box over the part you want read"
                else "Tap a sentence to read from it  ·  long-press a word to add a pronunciation"
                val w = hintText.measureText(msg) + 36 * d
                val top = 14 * d
                canvas.drawRoundRect(
                    (width - w) / 2f, top, (width + w) / 2f, top + 40 * d, 20 * d, 20 * d, hintBg
                )
                canvas.drawText(msg, width / 2f, top + 26 * d, hintText)
            }
            for (r in rects) {
                canvas.drawRoundRect(
                    r.left - loc[0] - 3f, r.top - loc[1] - 2f,
                    r.right - loc[0] + 3f, r.bottom - loc[1] + 2f,
                    8f, 8f, paint
                )
            }
        }
    }

    private fun addHighlight() {
        if (highlightView != null) return
        val hv = HighlightView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        hv.onTap = { x, y -> onTapAt(x, y) }
        hv.onLong = { x, y -> onLongPressAt(x, y) }
        hv.onArea = { r -> onAreaChosen(r) }
        highlightLp = lp
        try {
            wm.addView(hv, lp)
            highlightView = hv
        } catch (e: Exception) {
            highlightView = null
        }
    }

    private fun removeHighlight() {
        val v = highlightView ?: return
        try {
            wm.removeView(v)
        } catch (e: Exception) {
        }
        highlightView = null
    }

    private fun updateHighlight() {
        val hv = highlightView ?: return
        if (!Prefs.highlight(this) || state == State.IDLE || idx >= queue.size) {
            setHl(emptyList())
            return
        }
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() == packageName) {
            setHl(emptyList())
            return
        }
        setHl(locate(root, queue[idx].text))
    }

    private fun findTextNode(n: AccessibilityNodeInfo?, sentence: String, depth: Int): AccessibilityNodeInfo? {
        if (n == null || depth > 60 || !n.isVisibleToUser) return null
        var best: AccessibilityNodeInfo? = null
        val t = n.text?.toString()
        if (t != null && t.replace(wsRegex, " ").contains(sentence)) best = n
        for (i in 0 until n.childCount) {
            val c = findTextNode(n.getChild(i), sentence, depth + 1)
            if (c != null) {
                val cLen = c.text?.length ?: Int.MAX_VALUE
                val bLen = best?.text?.length ?: Int.MAX_VALUE
                if (best == null || cLen < bLen) best = c
            }
        }
        return best
    }

    private fun locate(root: AccessibilityNodeInfo, sentence: String): List<RectF> {
        val node = findTextNode(root, sentence, 0) ?: return emptyList()
        val full = node.text?.toString() ?: return emptyList()
        val start = full.indexOf(sentence)
        if (start >= 0) {
            val rects = charRects(node, start, sentence.length)
            if (rects.isNotEmpty()) return rects
        }
        val b = Rect()
        node.getBoundsInScreen(b)
        return listOf(RectF(b))
    }

    private fun charRects(node: AccessibilityNodeInfo, start: Int, len: Int): List<RectF> {
        try {
            val args = Bundle()
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
            args.putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, len)
            if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) {
                return emptyList()
            }
            val arr = node.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
                ?: return emptyList()
            val rects = ArrayList<RectF>()
            for (p in arr) {
                val r = p as? RectF
                if (r != null && !r.isEmpty) rects.add(r)
            }
            return mergeLines(rects)
        } catch (e: Exception) {
            return emptyList()
        }
    }

    /** Merge per-character boxes into one box per line of text. */
    private fun mergeLines(rects: List<RectF>): List<RectF> {
        val out = ArrayList<RectF>()
        var cur: RectF? = null
        for (r in rects) {
            val c = cur
            if (c == null) {
                cur = RectF(r)
            } else if (Math.abs(r.centerY() - c.centerY()) < c.height() * 0.6f) {
                c.union(r)
            } else {
                out.add(c)
                cur = RectF(r)
            }
        }
        val last = cur
        if (last != null) out.add(last)
        return out
    }
}
