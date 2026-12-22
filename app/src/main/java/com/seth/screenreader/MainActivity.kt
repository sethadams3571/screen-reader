package com.seth.screenreader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        /** Page shown last (index), or -1 for the menu on narrow screens. Survives rotation. */
        private var lastPage = 0
    }

    private class Page(val title: String, val sub: String, val icon: Int)

    private val pages by lazy {
        listOf(
            Page("Home", "Status and getting started", R.drawable.ic_home),
            Page("Playback", "Speed, auto-scroll, highlighting", R.drawable.ic_play_circle),
            Page("Voices", "English & Arabic voices, downloads", R.drawable.ic_mic),
            Page("Translation", "Reading mode, offline data, DeepL", R.drawable.ic_translate),
            Page("Pronunciation", "Custom words and diacritics", R.drawable.ic_waveform),
            Page("OCR", "Scan images and PDFs", R.drawable.ic_scan),
            Page("Accessibility", "Floating bar, permissions, off switch", R.drawable.ic_accessibility)
        )
    }

    private val cBg = 0xFF0B0B14.toInt()
    private val cCard = 0xFF16162A.toInt()
    private val cStroke = 0xFF2E2E4A.toInt()
    private val cAccent = 0xFF6D5CFF.toInt()
    private val cAccent2 = 0xFF4B3AD9.toInt()
    private val cText = 0xFFE8EAED.toInt()
    private val cMuted = 0xFF9AA0A6.toInt()

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private lateinit var enSpinner: Spinner
    private lateinit var arSpinner: Spinner
    private lateinit var arHint: TextView
    private var density = 1f
    private var wide = false
    private lateinit var contentHost: FrameLayout
    private val navItems = ArrayList<LinearLayout>()
    private val statusViews = ArrayList<TextView>()

    private fun px(v: Int) = (v * density).toInt()

    // ---------------------------------------------------------------- styling helpers

    private fun rounded(color: Int, radiusDp: Int = 16, stroke: Int = 0): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = radiusDp * density
        if (stroke != 0) g.setStroke(px(1), stroke)
        return g
    }

    private fun accentBg(radiusDp: Int = 16): GradientDrawable {
        val g = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(cAccent, cAccent2))
        g.cornerRadius = radiusDp * density
        return g
    }

    private fun label(t: String, size: Float = 16f): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.textSize = size
        tv.setTextColor(cText)
        tv.setPadding(0, px(14), 0, px(4))
        return tv
    }

    private fun muted(t: String, size: Float = 14f): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.textSize = size
        tv.setTextColor(cMuted)
        tv.setPadding(0, px(2), 0, px(6))
        return tv
    }

    private fun button(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.setAllCaps(false)
        b.setTextColor(cText)
        b.background = rounded(0xFF26264A.toInt(), 14, cStroke)
        b.stateListAnimator = null
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, px(4), 0, px(4))
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun primaryButton(t: String, onClick: () -> Unit): Button {
        val b = button(t, onClick)
        b.background = accentBg(14)
        return b
    }

    private fun icon(res: Int, sizeDp: Int, tint: Int): ImageView {
        val iv = ImageView(this)
        iv.setImageResource(res)
        iv.setColorFilter(tint)
        iv.layoutParams = LinearLayout.LayoutParams(px(sizeDp), px(sizeDp))
        return iv
    }

    /** A rounded card added to [parent]; returns the card's content column. */
    private fun card(parent: LinearLayout, title: String? = null, sub: String? = null): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = rounded(cCard, 20, cStroke)
        c.setPadding(px(18), px(14), px(18), px(14))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, 0, 0, px(14))
        c.layoutParams = lp
        if (title != null) {
            val t = TextView(this)
            t.text = title
            t.textSize = 18f
            t.setTextColor(cText)
            t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
            c.addView(t)
        }
        if (sub != null) c.addView(muted(sub))
        parent.addView(c)
        return c
    }

    private fun switchRow(
        parent: LinearLayout, title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit
    ): Switch {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, px(8), 0, px(8))
        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        val t = TextView(this)
        t.text = title
        t.textSize = 16f
        t.setTextColor(cText)
        texts.addView(t)
        if (sub != null) {
            val st = TextView(this)
            st.text = sub
            st.textSize = 13f
            st.setTextColor(cMuted)
            texts.addView(st)
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this)
        sw.isChecked = checked
        sw.setOnCheckedChangeListener { _, v -> onChange(v) }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        parent.addView(row)
        return sw
    }

    // ---------------------------------------------------------------- shell: menu + pages

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        wide = resources.configuration.screenWidthDp >= 840
        buildShell()

        // Android 16 uses the new back gesture handling, which no longer calls onBackPressed().
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                android.window.OnBackInvokedCallback {
                    if (!wide && lastPage in pages.indices) showMenu()
                    else if (isTaskRoot) moveTaskToBack(true)
                    else finish()
                }
            )
        }

        // Android 13+ needs permission to show the lock-screen / notification controls.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        tts = TextToSpeech(this) { ok ->
            if (ok == TextToSpeech.SUCCESS) runOnUiThread {
                ttsReady = true
                populateVoices()
            }
        }
    }

    private fun buildShell() {
        contentHost = FrameLayout(this)
        val root = LinearLayout(this)
        root.setBackgroundColor(cBg)
        if (wide) {
            root.orientation = LinearLayout.HORIZONTAL
            root.addView(buildSidebar(), LinearLayout.LayoutParams(px(300), ViewGroup.LayoutParams.MATCH_PARENT))
            val div = View(this)
            div.setBackgroundColor(cStroke)
            root.addView(div, LinearLayout.LayoutParams(px(1), ViewGroup.LayoutParams.MATCH_PARENT))
            root.addView(contentHost, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            showPage(lastPage.coerceIn(0, pages.size - 1))
        } else {
            root.orientation = LinearLayout.VERTICAL
            root.addView(
                contentHost,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            if (lastPage in pages.indices) showPage(lastPage) else showMenu()
        }
        setContentView(root)
        // Android 15+ draws apps edge to edge, under the status and navigation bars (and the
        // keyboard), so pad the screen by the bars to keep the content clear of them.
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout() or
                        android.view.WindowInsets.Type.ime()
                )
                v.setPadding(b.left, b.top, b.right, b.bottom)
                insets
            }
        }
    }

    private fun buildSidebar(): View {
        val side = LinearLayout(this)
        side.orientation = LinearLayout.VERTICAL
        side.setPadding(px(14), px(20), px(14), px(14))

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(px(6), 0, 0, px(18))
        head.addView(icon(R.drawable.ic_speaker, 40, cAccent))
        val ht = LinearLayout(this)
        ht.orientation = LinearLayout.VERTICAL
        ht.setPadding(px(12), 0, 0, 0)
        val name = TextView(this)
        name.text = "Screen Reader"
        name.textSize = 20f
        name.setTextColor(cText)
        name.setTypeface(name.typeface, android.graphics.Typeface.BOLD)
        ht.addView(name)
        val tag = TextView(this)
        tag.text = "Read · Listen · Understand"
        tag.textSize = 12f
        tag.setTextColor(cMuted)
        ht.addView(tag)
        head.addView(ht)
        side.addView(head)

        navItems.clear()
        for (i in pages.indices) {
            val p = pages[i]
            val item = LinearLayout(this)
            item.orientation = LinearLayout.HORIZONTAL
            item.gravity = Gravity.CENTER_VERTICAL
            item.setPadding(px(14), px(12), px(14), px(12))
            item.addView(icon(p.icon, 26, cText))
            val tx = LinearLayout(this)
            tx.orientation = LinearLayout.VERTICAL
            tx.setPadding(px(14), 0, 0, 0)
            val t = TextView(this)
            t.text = p.title
            t.textSize = 16f
            t.setTextColor(cText)
            tx.addView(t)
            val st = TextView(this)
            st.text = p.sub
            st.textSize = 12f
            st.setTextColor(cMuted)
            tx.addView(st)
            item.addView(tx)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, px(8))
            item.layoutParams = lp
            item.setOnClickListener { showPage(i) }
            navItems.add(item)
            side.addView(item)
        }
        val sc = ScrollView(this)
        sc.addView(side)
        return sc
    }

    private fun highlightNav(sel: Int) {
        for (i in navItems.indices) {
            navItems[i].background = if (i == sel) accentBg(16) else rounded(cCard, 16, cStroke)
        }
    }

    /** Narrow screens: a list of cards, tap one to open it. */
    private fun showMenu() {
        lastPage = -1
        statusViews.clear()
        contentHost.removeAllViews()
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(px(20), px(24), px(20), px(28))

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(icon(R.drawable.ic_speaker, 44, cAccent))
        val ht = LinearLayout(this)
        ht.orientation = LinearLayout.VERTICAL
        ht.setPadding(px(12), 0, 0, 0)
        val name = TextView(this)
        name.text = "Screen Reader"
        name.textSize = 26f
        name.setTextColor(cText)
        name.setTypeface(name.typeface, android.graphics.Typeface.BOLD)
        ht.addView(name)
        val st = TextView(this)
        st.textSize = 14f
        statusViews.add(st)
        ht.addView(st)
        head.addView(ht)
        col.addView(head)
        col.addView(View(this), LinearLayout.LayoutParams(1, px(16)))
        refreshStatus()

        for (i in pages.indices) {
            val p = pages[i]
            val item = LinearLayout(this)
            item.orientation = LinearLayout.HORIZONTAL
            item.gravity = Gravity.CENTER_VERTICAL
            item.background = rounded(cCard, 20, cStroke)
            item.setPadding(px(16), px(16), px(16), px(16))
            item.addView(icon(p.icon, 28, cAccent))
            val tx = LinearLayout(this)
            tx.orientation = LinearLayout.VERTICAL
            tx.setPadding(px(16), 0, 0, 0)
            val t = TextView(this)
            t.text = p.title
            t.textSize = 17f
            t.setTextColor(cText)
            tx.addView(t)
            val s2 = TextView(this)
            s2.text = p.sub
            s2.textSize = 13f
            s2.setTextColor(cMuted)
            tx.addView(s2)
            item.addView(tx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val chev = TextView(this)
            chev.text = "›"
            chev.textSize = 26f
            chev.setTextColor(cMuted)
            item.addView(chev)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, px(12))
            item.layoutParams = lp
            item.setOnClickListener { showPage(i) }
            col.addView(item)
        }
        val sc = ScrollView(this)
        sc.addView(col)
        contentHost.addView(sc)
    }

    private fun showPage(i: Int) {
        lastPage = i
        statusViews.clear()
        contentHost.removeAllViews()
        if (wide) highlightNav(i)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(px(if (wide) 32 else 20), px(if (wide) 28 else 16), px(if (wide) 32 else 20), px(32))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        if (!wide) {
            val back = TextView(this)
            back.text = "←"
            back.textSize = 28f
            back.setTextColor(cText)
            back.setPadding(0, 0, px(16), 0)
            back.setOnClickListener { showMenu() }
            top.addView(back)
        }
        val ht = LinearLayout(this)
        ht.orientation = LinearLayout.VERTICAL
        val title = TextView(this)
        title.text = pages[i].title
        title.textSize = 28f
        title.setTextColor(cText)
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        ht.addView(title)
        ht.addView(muted(pages[i].sub))
        top.addView(ht)
        col.addView(top)
        col.addView(View(this), LinearLayout.LayoutParams(1, px(14)))

        when (i) {
            0 -> pageHome(col)
            1 -> pagePlayback(col)
            2 -> pageVoices(col)
            3 -> pageTranslation(col)
            4 -> pagePron(col)
            5 -> pageOcr(col)
            else -> pageAccess(col)
        }
        val sc = ScrollView(this)
        sc.addView(col)
        contentHost.addView(sc)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!wide && lastPage in pages.indices) showMenu() else super.onBackPressed()
    }

    private fun refreshStatus() {
        val on = ReaderService.instance != null
        for (tv in statusViews) {
            tv.text = if (on) {
                "● Reader is ON"
            } else {
                "○ Reader is OFF — enable \"Screen Reader\" under Installed apps in Accessibility settings."
            }
            tv.setTextColor(if (on) 0xFF81C995.toInt() else 0xFFF6AD55.toInt())
        }
    }

    // ---------------------------------------------------------------- pages

    private fun openAccessibilitySettings() = startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    private fun openAppInfo() = startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
    )

    private fun turnOff() {
        val svc = ReaderService.instance
        if (svc != null) {
            svc.shutDown()
            contentHost.postDelayed({ refreshStatus() }, 800)
        } else {
            android.widget.Toast.makeText(this, "The reader is already off", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun pageHome(col: LinearLayout) {
        val c = card(col, "Reader status")
        val st = TextView(this)
        st.textSize = 16f
        st.setPadding(0, px(6), 0, px(10))
        statusViews.add(st)
        c.addView(st)
        refreshStatus()
        c.addView(primaryButton("1. Open Accessibility settings") { openAccessibilitySettings() })

        val how = card(col, "How to use")
        how.addView(
            muted(
                "Open any app, then use the floating bar:\n" +
                    "▶/⏸  play and pause\n" +
                    "⏮ ⏭  previous and next sentence\n" +
                    "↻  read this screen from the start\n" +
                    "OCR  read a picture or scan\n" +
                    "Tr  translation on/off\n" +
                    "Tap  tap a sentence to read from there, long-press a word to add a pronunciation\n" +
                    "Area  read only a box you draw. Move or resize it, then press Play. The box follows the text when you scroll. Tap Done to lock it in\n" +
                    "Zz  sleep timer\n" +
                    "■  stop     ✕  hide the bar     −/+  shrink or expand it\n" +
                    "Drag the ⋮⋮ handle to move the bar.",
                14f
            )
        )
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            ""
        }
        col.addView(muted("Screen Reader  ·  version $ver"))
    }

    private fun pagePlayback(col: LinearLayout) {
        val c = card(col, "Reading")
        val rateRow = LinearLayout(this)
        rateRow.orientation = LinearLayout.HORIZONTAL
        rateRow.gravity = Gravity.CENTER_VERTICAL
        val rl = TextView(this)
        rl.text = "Reading speed"
        rl.textSize = 16f
        rl.setTextColor(cText)
        rateRow.addView(rl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val rateLabel = TextView(this)
        rateLabel.textSize = 16f
        rateLabel.setTextColor(cAccent)
        val rateNow = Prefs.rate(this)
        rateLabel.text = String.format(Locale.US, "%.2f", rateNow) + "×"
        rateRow.addView(rateLabel)
        rateRow.setPadding(0, px(8), 0, 0)
        c.addView(rateRow)
        val seek = SeekBar(this)
        seek.max = 150
        seek.progress = ((rateNow - 0.5f) * 100).toInt().coerceIn(0, 150)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val r = 0.5f + p / 100f
                rateLabel.text = String.format(Locale.US, "%.2f", r) + "×"
                if (fromUser) Prefs.setRate(this@MainActivity, r)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        c.addView(seek)
        switchRow(c, "Auto-scroll", "Scroll the page while reading", Prefs.autoScroll(this)) { Prefs.setAutoScroll(this, it) }
        switchRow(c, "Highlight spoken text", "Mark the sentence being read", Prefs.highlight(this)) { Prefs.setHighlight(this, it) }
        switchRow(c, "Skip menus, buttons and toolbars", "Read only the page content", Prefs.skipJunk(this)) { Prefs.setSkipJunk(this, it) }

        val m = card(col, "Reading mode", "Original only, translation only, or the original followed by its translation.")
        modeChips(m)
    }

    /** Original / Translation / Bilingual chooser. */
    private fun modeChips(parent: LinearLayout) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val names = listOf("Original", "Translation", "Bilingual")
        val chips = ArrayList<TextView>()
        fun current(): Int =
            if (!Prefs.translate(this)) 0 else if (Prefs.trOnly(this)) 1 else 2
        fun paint() {
            val cur = current()
            for (k in chips.indices) {
                chips[k].background = if (k == cur) accentBg(22) else rounded(0xFF1F1F38.toInt(), 22, cStroke)
            }
        }
        for (k in names.indices) {
            val tv = TextView(this)
            tv.text = names[k]
            tv.textSize = 15f
            tv.gravity = Gravity.CENTER
            tv.setTextColor(cText)
            tv.setPadding(px(10), px(12), px(10), px(12))
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(px(3), px(8), px(3), px(4))
            tv.layoutParams = lp
            tv.setOnClickListener {
                when (k) {
                    0 -> Prefs.setTranslate(this, false)
                    1 -> {
                        Prefs.setTranslate(this, true)
                        Prefs.setTrOnly(this, true)
                    }
                    else -> {
                        Prefs.setTranslate(this, true)
                        Prefs.setTrOnly(this, false)
                    }
                }
                paint()
            }
            chips.add(tv)
            row.addView(tv)
        }
        parent.addView(row)
        paint()
    }

    private fun pageVoices(col: LinearLayout) {
        val intro = card(col, "Voices in use", "These voices are read aloud right now.")
        val sum = TextView(this)
        sum.textSize = 16f
        sum.setTextColor(cText)
        sum.setPadding(0, px(4), 0, px(4))
        voiceSummary = sum
        intro.addView(sum)
        intro.addView(
            muted(
                "Download a natural voice once (over Wi-Fi). It then works offline. Kokoro is the most " +
                    "natural English voice but is a large download and a little slower to start each sentence."
            )
        )
        col.addView(label("English", 20f))
        for (d in NeuralVoices.all.filter { it.lang == "en" }) addVoiceRow(card(col), d)
        col.addView(label("Arabic", 20f))
        for (d in NeuralVoices.all.filter { it.lang == "ar" }) addVoiceRow(card(col), d)

        // Everything about the built-in system voices lives in this collapsed section.
        val advCard = card(col)
        val adv = LinearLayout(this)
        adv.orientation = LinearLayout.VERTICAL
        adv.visibility = View.GONE
        val advButton = button("Advanced: system voices  ▾") {}
        advButton.setOnClickListener {
            val open = adv.visibility == View.GONE
            adv.visibility = if (open) View.VISIBLE else View.GONE
            advButton.text = if (open) "Advanced: system voices  ▴" else "Advanced: system voices  ▾"
        }
        advCard.addView(advButton)
        advCard.addView(adv)

        switchRow(adv, "Use natural voices when downloaded", null, Prefs.neural(this)) { Prefs.setNeural(this, it) }
        adv.addView(muted("System voices are used when a natural voice isn't installed."))
        adv.addView(label("English system voice"))
        enSpinner = Spinner(this)
        adv.addView(enSpinner)
        adv.addView(button("Test English system voice") { test("en", true) })

        adv.addView(label("Arabic system voice"))
        arSpinner = Spinner(this)
        adv.addView(arSpinner)
        arHint = label("", 13f)
        arHint.setTextColor(0xFFF6AD55.toInt())
        arHint.visibility = View.GONE
        adv.addView(arHint)
        adv.addView(button("Test Arabic system voice") { test("ar", true) })
        adv.addView(
            muted("System voices come from the phone's voice engine. Google Speech Services usually sounds best.")
        )
        adv.addView(button("Voice engine settings") {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        })
        refreshAllVoices()
        if (ttsReady) populateVoices()
    }

    private fun pageTranslation(col: LinearLayout) {
        val m = card(
            col, "Reading mode",
            "Arabic is translated to English and English to Arabic. You can also switch translation " +
                "on or off with the Tr button on the floating bar."
        )
        modeChips(m)

        val d = card(col, "Offline translation")
        trStatus = muted("", 14f)
        d.addView(trStatus)
        trButton = button("Download translation data") { onTranslateDownload() }
        d.addView(trButton)
        refreshTranslate()

        val k = card(
            col, "DeepL (optional)",
            "A DeepL API key gives better quality. Leave it empty to use the offline translation."
        )
        val keyEdit = EditText(this)
        keyEdit.hint = "DeepL API key (optional)"
        keyEdit.setTextColor(cText)
        keyEdit.setHintTextColor(cMuted)
        keyEdit.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyEdit.setText(Prefs.deeplKey(this) ?: "")
        keyEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                val v = s?.toString()?.trim()
                Prefs.setDeeplKey(this@MainActivity, if (v.isNullOrEmpty()) null else v)
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        k.addView(keyEdit)
    }

    private fun pagePron(col: LinearLayout) {
        val c = card(
            col, "Fix words the voice gets wrong",
            "Enter the word and how it should sound. For the natural Arabic voice, type the word with " +
                "full diacritics. You can also turn on Tap on the floating bar and long-press a word on " +
                "screen to add it here."
        )
        pronList = LinearLayout(this)
        pronList.orientation = LinearLayout.VERTICAL
        c.addView(pronList)
        c.addView(primaryButton("Add a word") { showPronDialog(null, "", "", "") })
        val pronRow = LinearLayout(this)
        pronRow.orientation = LinearLayout.HORIZONTAL
        pronRow.addView(
            button("Export list") { exportPron() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        pronRow.addView(
            button("Import list") { importPron() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        c.addView(pronRow)
        refreshPron()
    }

    private fun pageOcr(col: LinearLayout) {
        val c = card(
            col, "Images and scans",
            "For pages that are pictures or scanned PDFs. Download the reading data once (about 6 MB), " +
                "then tap OCR on the floating bar."
        )
        ocrStatus = muted("", 14f)
        c.addView(ocrStatus)
        ocrButton = button("") { onOcrButton() }
        c.addView(ocrButton)
        refreshOcr()
    }

    private fun pageAccess(col: LinearLayout) {
        val bar = card(col, "Floating bar")
        switchRow(bar, "Show floating bar", "The play/pause bar over other apps", Prefs.showOverlay(this)) {
            Prefs.setShowOverlay(this, it)
        }
        switchRow(bar, "Move the bar off the sentence being read", null, Prefs.dodgeHighlight(this)) {
            Prefs.setDodgeHighlight(this, it)
        }
        val perm = card(col, "Permissions")
        perm.addView(primaryButton("1. Open Accessibility settings") { openAccessibilitySettings() })
        perm.addView(button("If the switch is greyed out: allow restricted settings") { openAppInfo() })
        val off = card(col, "Turn off", "Switches the reader off completely. Turn it on again in Accessibility settings.")
        off.addView(button("Turn the reader off completely") { turnOff() })
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        ReaderService.instance?.checkEngineChange()
        val sp = Prefs.sp(this)
        if (sp.getBoolean("pendingAdd", false)) {
            val w = sp.getString("pendingWord", "") ?: ""
            sp.edit().putBoolean("pendingAdd", false).remove("pendingWord").apply()
            if (lastPage != 4) {
                if (wide) showPage(4) else showPage(4)
            }
            showPronDialog(null, w, "", "")
        }
    }

    // ---------------------------------------------------------------- pronunciation

    private lateinit var pronList: LinearLayout
    private val reqExport = 41
    private val reqImport = 42

    private fun langName(l: String) = when (l) {
        "ar" -> "Arabic"
        "en" -> "English"
        else -> "any language"
    }

    private fun refreshPron() {
        pronList.removeAllViews()
        val rules = Pron.all(this)
        if (rules.isEmpty()) {
            pronList.addView(label("No words yet.", 14f))
            return
        }
        for (r in rules) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            val tv = TextView(this)
            tv.text = r.word + "  →  " + r.sound + "   (" + langName(r.lang) + ")"
            tv.textSize = 15f
            tv.setTextColor(0xFFE8EAED.toInt())
            tv.setPadding(0, px(10), px(8), px(10))
            tv.setOnClickListener { showPronDialog(r, r.word, r.sound, r.lang) }
            row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val del = Button(this)
            del.text = "✕"
            del.contentDescription = "Delete this word"
            del.setOnClickListener {
                Pron.save(this, Pron.all(this).filter { it !== r })
                refreshPron()
            }
            row.addView(del)
            pronList.addView(row)
        }
    }

    private fun showPronDialog(existing: Pron.Rule?, word0: String, sound0: String, lang0: String) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(px(20), px(10), px(20), px(0))
        val wordEt = EditText(this)
        wordEt.hint = "Word as written on screen"
        wordEt.setText(word0)
        val soundEt = EditText(this)
        soundEt.hint = "How it should sound"
        soundEt.setText(sound0)
        val langSp = Spinner(this)
        val langs = listOf("", "en", "ar")
        langSp.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Any language", "English sentences only", "Arabic sentences only")
        )
        langSp.setSelection(langs.indexOf(lang0).coerceAtLeast(0))
        box.addView(wordEt)
        box.addView(soundEt)
        box.addView(langSp)
        box.addView(button("Test how it sounds") {
            val say = soundEt.text.toString().trim()
            if (say.isNotEmpty()) test(TextUtil.langOf(say), false, say, false)
        })
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add a word" else "Edit word")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val w = wordEt.text.toString().trim()
                val s = soundEt.text.toString().trim()
                if (w.isNotEmpty() && s.isNotEmpty()) {
                    val l = langs[langSp.selectedItemPosition]
                    val list = Pron.all(this)
                        .filter { it !== existing && !(it.word.equals(w, true) && it.lang == l) }
                        .toMutableList()
                    list.add(Pron.Rule(l, w, s))
                    Pron.save(this, list)
                    refreshPron()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportPron() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_TITLE, "pronunciation.txt")
        startActivityForResult(i, reqExport)
    }

    private fun importPron() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, reqImport)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            if (requestCode == reqExport) {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(Pron.serialize(Pron.all(this)).toByteArray(Charsets.UTF_8))
                }
                android.widget.Toast.makeText(this, "Exported", android.widget.Toast.LENGTH_SHORT).show()
            } else if (requestCode == reqImport) {
                val text = contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                val incoming = Pron.parse(text)
                val merged = Pron.all(this).toMutableList()
                for (r in incoming) {
                    merged.removeAll { it.word.equals(r.word, true) && it.lang == r.lang }
                    merged.add(r)
                }
                Pron.save(this, merged)
                refreshPron()
                android.widget.Toast.makeText(
                    this, "Imported ${incoming.size} words", android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        neuralEngine.release()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun voicesFor(lang: String): List<Voice> {
        val all = try {
            tts?.voices?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return all.filter { it.locale.language == lang }.sortedBy { it.name }
    }

    private fun populateVoices() {
        if (!::enSpinner.isInitialized || !::arSpinner.isInitialized || !::arHint.isInitialized) return
        fill(enSpinner, voicesFor("en"), "en")
        val ar = voicesFor("ar")
        fill(arSpinner, ar, "ar")
        if (ar.isEmpty()) {
            arHint.text = "No Arabic voice found. Use Voice engine settings below to install one."
            arHint.visibility = View.VISIBLE
        } else {
            arHint.visibility = View.GONE
        }
    }

    private fun fill(sp: Spinner, list: List<Voice>, lang: String) {
        val names = ArrayList<String>()
        names.add("Automatic (system default)")
        for (v in list) {
            names.add(v.name + " – " + v.locale.displayName + (if (v.isNetworkConnectionRequired) " (online)" else ""))
        }
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val saved = Prefs.voice(this, lang)
        sp.setSelection(list.indexOfFirst { it.name == saved } + 1, false)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) {
                Prefs.setVoice(this@MainActivity, lang, if (position == 0) null else list[position - 1].name)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private lateinit var trStatus: TextView
    private lateinit var trButton: Button

    private fun refreshTranslate() {
        Thread {
            val ok = TranslateEngine.modelsReady()
            runOnUiThread {
                trStatus.text =
                    if (ok) "✓ Offline translation data installed"
                    else "Offline translation data not downloaded yet (about 60 MB)."
                trButton.text = if (ok) "Download again" else "Download translation data"
                trButton.isEnabled = true
            }
        }.start()
    }

    private fun onTranslateDownload() {
        trButton.isEnabled = false
        trButton.text = "Downloading… this can take a minute"
        Thread {
            val err = TranslateEngine.downloadModels()
            runOnUiThread {
                if (err != null) {
                    trStatus.text = "✗ $err"
                    trButton.isEnabled = true
                    trButton.text = "Download translation data"
                } else {
                    refreshTranslate()
                }
            }
        }.start()
    }

    private lateinit var ocrStatus: TextView
    private lateinit var ocrButton: Button

    private fun refreshOcr() {
        val inst = OcrData.installed(this)
        ocrStatus.text =
            if (inst) "✓ OCR data installed (English and Arabic)"
            else "Not downloaded yet (about 6 MB)."
        ocrButton.text = if (inst) "Remove OCR data" else "Download OCR data"
        ocrButton.isEnabled = true
    }

    private fun onOcrButton() {
        if (OcrData.installed(this)) {
            OcrData.delete(this)
            refreshOcr()
            return
        }
        ocrButton.isEnabled = false
        ocrButton.text = "Downloading… 0%"
        Thread {
            val err = OcrData.download(this) { p -> runOnUiThread { ocrButton.text = "Downloading… $p%" } }
            runOnUiThread {
                refreshOcr()
                if (err != null) ocrStatus.text = "✗ " + err
            }
        }.start()
    }

    private val neuralEngine by lazy { NeuralEngine(applicationContext) }
    private val voiceStatus = HashMap<String, TextView>()
    private val voiceButton = HashMap<String, Button>()
    private val voiceUse = HashMap<String, Button>()
    private val voiceCard = HashMap<String, LinearLayout>()
    private var voiceSummary: TextView? = null

    private fun isActive(d: NeuralVoices.Def): Boolean =
        Prefs.neural(this) && NeuralVoices.installed(this, d) && NeuralVoices.active(this, d.lang).dir == d.dir

    private fun speakerLabel(n: String): String {
        val accent = if (n.startsWith("b")) "British" else "American"
        val sex = if (n.length > 1 && n[1] == 'f') "female" else "male"
        val who = if (n.contains('_')) n.substringAfter('_').replaceFirstChar { it.uppercase() } else "Default"
        return who + " – " + accent + " " + sex
    }

    private fun activeName(lang: String): String {
        val d = NeuralVoices.active(this, lang)
        if (!Prefs.neural(this) || !NeuralVoices.installed(this, d)) return "System voice"
        if (d.kind == "kokoro") {
            val sp = NeuralVoices.kokoroSpeakers
            return "Kokoro – " + speakerLabel(sp[Prefs.kokoroSid(this).coerceIn(0, sp.size - 1)])
        }
        return d.label
    }

    private fun addVoiceRow(col: LinearLayout, d: NeuralVoices.Def) {
        voiceCard[d.dir] = col
        col.addView(label(d.label, 18f))
        val st = label("", 14f)
        st.setPadding(0, 0, 0, px(4))
        voiceStatus[d.dir] = st
        col.addView(st)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val btn = button("") { onVoiceButton(d) }
        voiceButton[d.dir] = btn
        val testBtn = button("Test") { test(d.lang, false, null, true, d) }
        row.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
        row.addView(testBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row)
        val useBtn = primaryButton("Use this voice for English") {
            Prefs.setEnVoice(this, if (d.kind == "kokoro") "kokoro" else "lessac")
            refreshAllVoices()
        }
        voiceUse[d.dir] = useBtn
        col.addView(useBtn)
        if (d.kind == "kokoro") {
            col.addView(label("Kokoro voice", 14f))
            val sp = Spinner(this)
            sp.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                NeuralVoices.kokoroSpeakers.map { speakerLabel(it) }
            )
            sp.setSelection(Prefs.kokoroSid(this).coerceIn(0, NeuralVoices.kokoroSpeakers.size - 1), false)
            sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) {
                    Prefs.setKokoroSid(this@MainActivity, position)
                    refreshAllVoices()
                }

                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
            col.addView(sp)
        }
        refreshVoice(d)
    }

    private fun refreshAllVoices() {
        for (d in NeuralVoices.all) refreshVoice(d)
        voiceSummary?.text = "English:  " + activeName("en") + "\nArabic:  " + activeName("ar")
    }

    private fun refreshVoice(d: NeuralVoices.Def) {
        val inst = NeuralVoices.installed(this, d)
        val active = isActive(d)
        voiceStatus[d.dir]?.text =
            if (inst) (if (active) "✓ Installed   ●  IN USE" else "✓ Installed")
            else "Not downloaded yet (about ${d.sizeMb} MB)."
        voiceStatus[d.dir]?.setTextColor(if (active) 0xFF81C995.toInt() else cMuted)
        voiceUse[d.dir]?.visibility = if (inst && !active && d.lang == "en") View.VISIBLE else View.GONE
        voiceCard[d.dir]?.background = GradientDrawable().also {
            it.setColor(cCard)
            it.cornerRadius = 20 * density
            it.setStroke(if (active) px(2) else px(1), if (active) cAccent else cStroke)
        }
        val btn = voiceButton[d.dir] ?: return
        btn.text = if (inst) "Remove voice" else "Download natural voice"
        btn.isEnabled = true
    }

    private fun onVoiceButton(d: NeuralVoices.Def) {
        if (NeuralVoices.installed(this, d)) {
            NeuralVoices.delete(this, d)
            if (d.kind == "kokoro") Prefs.setEnVoice(this, "lessac")
            refreshAllVoices()
            return
        }
        val btn = voiceButton[d.dir] ?: return
        btn.isEnabled = false
        btn.text = "Downloading… 0%"
        Thread {
            val err = NeuralVoices.download(this, d) { p -> runOnUiThread { btn.text = "Downloading… $p%" } }
            runOnUiThread {
                if (err == null && d.kind == "kokoro") Prefs.setEnVoice(this, "kokoro")
                refreshAllVoices()
                if (err != null) voiceStatus[d.dir]?.text = "✗ " + err
            }
        }.start()
    }

    private fun test(
        lang: String, forceSystem: Boolean, text: String? = null, rules: Boolean = true,
        forced: NeuralVoices.Def? = null
    ) {
        val base = text ?: if (lang == "ar") "مرحبا، هذا اختبار للصوت." else "Hello, this is a test of the reading voice."
        val sample = if (rules) Pron.apply(this, base, lang) else base
        val def = forced ?: NeuralVoices.active(this, lang)
        if (!forceSystem && (forced != null || Prefs.neural(this)) && NeuralVoices.installed(this, def)) {
            Thread {
                val a = neuralEngine.synth(lang, sample, Prefs.rate(this), forced)
                if (a != null) {
                    neuralEngine.play(a.samples, a.rate) {}
                } else {
                    runOnUiThread { voiceStatus[def.dir]?.text = "Could not start the natural voice" }
                }
            }.start()
            return
        }
        val t = tts ?: return
        val name = Prefs.voice(this, lang)
        val voice = try {
            t.voices?.firstOrNull { it.name == name }
        } catch (e: Exception) {
            null
        }
        if (voice != null) {
            t.setVoice(voice)
        } else {
            t.setLanguage(if (lang == "ar") Locale("ar") else Locale.US)
        }
        t.setSpeechRate(Prefs.rate(this))
        t.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "test")
    }
}
