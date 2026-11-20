package com.seth.screenreader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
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

    private var captureScheduled = false
    private val captureRunnable = Runnable {
        captureScheduled = false
        doCapture()
        updateHighlight()
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "showOverlay") {
            handler.post { if (Prefs.showOverlay(this)) showOverlay() else hideOverlay() }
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
            if (utteranceId != null && utteranceId == currentId) curOffset = baseOffset + start
        }
    }

    // ---------------------------------------------------------------- events

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || state == State.IDLE) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || pkg.startsWith("com.android.systemui")) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                highlightView?.setRects(emptyList())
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
        onCaptured(appendFrom(root))
    }

    private fun newContext() {
        currentId = null
        if (state == State.PLAYING) stopSpeech()
        queue.clear()
        seen.clear()
        idx = 0
        baseOffset = 0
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
        val t = n.text?.toString()
        if (!t.isNullOrBlank() && !n.isPassword) {
            val r = Rect()
            n.getBoundsInScreen(r)
            out.add(Triple(r.top, r.left, t))
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), out, depth + 1)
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
        scrollPending = true
        scrollForward()
        handler.removeCallbacks(captureRunnable)
        captureScheduled = true
        handler.postDelayed(captureRunnable, 900)
    }

    private fun scrollForward(): Boolean {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findScrollable(root)
            if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                return true
            }
        }
        return swipeUp()
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isScrollable && n.isVisibleToUser &&
                n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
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
        val wanted = Prefs.voice(this, lang)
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
            t.setLanguage(if (lang == "ar") Locale("ar") else Locale.US)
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
        val s = queue[idx]
        if (useNeural(s.lang)) {
            baseOffset = 0
            curOffset = 0
            gen++
            currentId = "u$gen"
            neuralMode = true
            speakNeural(s)
            updateHighlight()
            if (idx == queue.size - 1) maybeAutoScroll()
            return
        }
        neuralMode = false
        if (!applyVoice(s.lang)) {
            if (s.lang == "ar" && !arabicWarned) {
                arabicWarned = true
                toast("No Arabic voice installed. Open the app > Voice engine settings to add one.")
            }
            idx++
            baseOffset = 0
            handler.post { speakNext() }
            return
        }
        val text = if (baseOffset in 1 until s.text.length) s.text.substring(baseOffset) else {
            baseOffset = 0
            s.text
        }
        curOffset = baseOffset
        gen++
        val id = "u$gen"
        currentId = id
        tts?.setSpeechRate(Prefs.rate(this))
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        updateHighlight()
        if (idx == queue.size - 1) maybeAutoScroll()
    }

    private fun onUtteranceDone(id: String?) {
        if (state != State.PLAYING || id == null || id != currentId) return
        idx++
        baseOffset = 0
        curOffset = 0
        if (idx > 300) {
            queue.subList(0, 200).clear()
            idx -= 200
        }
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
        if (idx < queue.size && curOffset in 1 until queue[idx].text.length) baseOffset = curOffset
        stopSpeech()
        updateButton()
    }

    private fun resumeNow() {
        if (state != State.PAUSED) return
        state = State.PLAYING
        updateButton()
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

    private fun useNeural(lang: String): Boolean =
        Prefs.neural(this) && NeuralVoices.installed(this, NeuralVoices.forLang(lang))

    private fun keyFor(s: Sentence, speed: Float) = "${s.lang}|$speed|${s.text}"

    private fun ensureSynth(s: Sentence, speed: Float) {
        val key = keyFor(s, speed)
        if (neuralCache.containsKey(key) || inflight.contains(key)) return
        inflight.add(key)
        synthExec.execute {
            val audio = neural.synth(s.lang, s.text, speed)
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
            val s = queue.getOrNull(idx) ?: return
            toast("Natural voice failed, using the system voice")
            speakSystemOnly(s)
        }
    }

    private fun speakSystemOnly(s: Sentence) {
        if (!applyVoice(s.lang)) {
            idx++
            handler.post { speakNext() }
            return
        }
        gen++
        val id = "u$gen"
        currentId = id
        tts?.setSpeechRate(Prefs.rate(this))
        tts?.speak(s.text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun startPlayback(key: String) {
        val audio = neuralCache[key] ?: return
        waitingKey = null
        val id = currentId ?: return
        neural.play(audio.samples, audio.rate) { handler.post { onUtteranceDone(id) } }
        // Prepare the next sentence while this one plays, so there is no gap.
        val next = queue.getOrNull(idx + 1)
        if (next != null && useNeural(next.lang)) ensureSynth(next, Prefs.rate(this))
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
        curOffset = 0
        noNew = 0
        scrollPending = false
        lastPkg = null
        arabicWarned = false
        handler.removeCallbacks(captureRunnable)
        captureScheduled = false
        state = State.PLAYING
        waiting = true
        updateButton()
        doCapture()
    }

    fun stopAll() {
        state = State.IDLE
        currentId = null
        waiting = false
        scrollPending = false
        handler.removeCallbacks(captureRunnable)
        captureScheduled = false
        stopSpeech()
        updateButton()
        highlightView?.setRects(emptyList())
    }

    private fun finish() {
        val empty = queue.isEmpty()
        stopAll()
        toast(if (empty) "Nothing readable found on this screen" else "Finished reading")
    }

    private fun jump(delta: Int) {
        if (queue.isEmpty()) return
        idx = (idx + delta).coerceIn(0, queue.size)
        baseOffset = 0
        curOffset = 0
        currentId = null
        stopSpeech()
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
    }

    private fun showOverlay() {
        if (overlay != null || !Prefs.showOverlay(this)) return
        val dm = resources.displayMetrics
        val dp = dm.density

        fun button(label: String, desc: String, size: Float, onClick: () -> Unit): TextView {
            val tv = TextView(this)
            tv.text = label
            tv.textSize = size
            tv.setTextColor(0xFFE8EAED.toInt())
            tv.gravity = Gravity.CENTER
            tv.minWidth = (54 * dp).toInt()
            tv.minHeight = (54 * dp).toInt()
            tv.contentDescription = desc
            tv.setOnClickListener { onClick() }
            return tv
        }

        val handle = TextView(this)
        handle.text = "⋮⋮"
        handle.textSize = 26f
        handle.setTextColor(0xFF9AA0A6.toInt())
        handle.gravity = Gravity.CENTER
        handle.setPadding((22 * dp).toInt(), 0, (22 * dp).toInt(), 0)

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
        val prev = button("⏮", "Previous sentence", 22f) { jump(-1) }
        val next = button("⏭", "Next sentence", 22f) { jump(1) }
        val again = button("↻", "Read this screen from the start", 24f) { startFresh() }
        val stop = button("■", "Stop", 22f) { stopAll() }
        val extras = listOf(prev, next, again, stop)
        val toggle = button("−", "Shrink or expand the bar", 26f) { }
        toggle.setOnClickListener {
            val shrink = prev.visibility == View.VISIBLE
            for (v in extras) v.visibility = if (shrink) View.GONE else View.VISIBLE
            toggle.text = if (shrink) "+" else "−"
            Prefs.sp(this).edit().putBoolean("barMini", shrink).apply()
        }
        row.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (54 * dp).toInt()))
        row.addView(prev)
        row.addView(play)
        row.addView(next)
        row.addView(again)
        row.addView(stop)
        row.addView(toggle)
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
                    lp.x = startX + (ev.rawX - downX).toInt()
                    lp.y = startY + (ev.rawY - downY).toInt()
                    try {
                        wm.updateViewLayout(row, lp)
                    } catch (e: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    Prefs.sp(this).edit().putInt("barX", lp.x).putInt("barY", lp.y).apply()
                    true
                }
                else -> true
            }
        }

        try {
            wm.addView(row, lp)
            overlay = row
            updateButton()
        } catch (e: Exception) {
            overlay = null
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
    }

    // ---------------------------------------------------------------- highlight

    private class HighlightView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var rects: List<RectF> = emptyList()

        init {
            paint.color = 0x66FFD54F.toInt()
        }

        fun setRects(r: List<RectF>) {
            rects = r
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val loc = IntArray(2)
            getLocationOnScreen(loc)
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
            hv.setRects(emptyList())
            return
        }
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() == packageName) {
            hv.setRects(emptyList())
            return
        }
        hv.setRects(locate(root, queue[idx].text))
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
