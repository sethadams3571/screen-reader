package com.seth.screenreader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.speech.tts.Voice
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {

    private var tts: TextToSpeech? = null
    private lateinit var status: TextView
    private lateinit var enSpinner: Spinner
    private lateinit var arSpinner: Spinner
    private lateinit var arHint: TextView
    private var density = 1f

    private fun px(v: Int) = (v * density).toInt()

    private fun label(t: String, size: Float = 16f): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.textSize = size
        tv.setTextColor(0xFFE8EAED.toInt())
        tv.setPadding(0, px(14), 0, px(4))
        return tv
    }

    private fun button(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.setAllCaps(false)
        b.setOnClickListener { onClick() }
        return b
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(px(24), px(32), px(24), px(40))

        col.addView(label("Screen Reader", 28f))
        status = label("", 16f)
        col.addView(status)
        col.addView(
            label(
                "Open any app, then use the floating bar: ▶/⏸ play and pause, ⏮ ⏭ previous and " +
                    "next sentence, ↻ read this screen from the start, ■ stop. Drag the ⋮⋮ handle to move it. " +
                    "Tap = tap a sentence to read from there. Zz = sleep timer.",
                14f
            )
        )

        col.addView(button("1. Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(button("Turn the reader off completely") {
            val svc = ReaderService.instance
            if (svc != null) {
                svc.shutDown()
                status.postDelayed({ onResume() }, 800)
            } else {
                android.widget.Toast.makeText(this, "The reader is already off", android.widget.Toast.LENGTH_SHORT).show()
            }
        })
        col.addView(button("If the switch is greyed out: allow restricted settings") {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        })

        val autoSwitch = Switch(this)
        autoSwitch.text = "Auto-scroll while reading"
        autoSwitch.setTextColor(0xFFE8EAED.toInt())
        autoSwitch.isChecked = Prefs.autoScroll(this)
        autoSwitch.setOnCheckedChangeListener { _, v -> Prefs.setAutoScroll(this, v) }
        autoSwitch.setPadding(0, px(14), 0, px(6))
        col.addView(autoSwitch)

        val barSwitch = Switch(this)
        barSwitch.text = "Show floating bar"
        barSwitch.setTextColor(0xFFE8EAED.toInt())
        barSwitch.isChecked = Prefs.showOverlay(this)
        barSwitch.setOnCheckedChangeListener { _, v -> Prefs.setShowOverlay(this, v) }
        barSwitch.setPadding(0, px(6), 0, px(6))
        col.addView(barSwitch)

        val hlSwitch = Switch(this)
        hlSwitch.text = "Highlight the text being read"
        hlSwitch.setTextColor(0xFFE8EAED.toInt())
        hlSwitch.isChecked = Prefs.highlight(this)
        hlSwitch.setOnCheckedChangeListener { _, v -> Prefs.setHighlight(this, v) }
        hlSwitch.setPadding(0, px(6), 0, px(6))
        col.addView(hlSwitch)

        val junkSwitch = Switch(this)
        junkSwitch.text = "Skip menus, buttons and toolbars"
        junkSwitch.setTextColor(0xFFE8EAED.toInt())
        junkSwitch.isChecked = Prefs.skipJunk(this)
        junkSwitch.setOnCheckedChangeListener { _, v -> Prefs.setSkipJunk(this, v) }
        junkSwitch.setPadding(0, px(6), 0, px(6))
        col.addView(junkSwitch)

        val dodgeSwitch = Switch(this)
        dodgeSwitch.text = "Move the bar off the sentence being read"
        dodgeSwitch.setTextColor(0xFFE8EAED.toInt())
        dodgeSwitch.isChecked = Prefs.dodgeHighlight(this)
        dodgeSwitch.setOnCheckedChangeListener { _, v -> Prefs.setDodgeHighlight(this, v) }
        dodgeSwitch.setPadding(0, px(6), 0, px(6))
        col.addView(dodgeSwitch)

        val rateLabel = label("", 16f)
        val rateNow = Prefs.rate(this)
        rateLabel.text = "Speed: " + String.format(Locale.US, "%.2f", rateNow) + "×"
        col.addView(rateLabel)
        val seek = SeekBar(this)
        seek.max = 150
        seek.progress = ((rateNow - 0.5f) * 100).toInt().coerceIn(0, 150)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val r = 0.5f + p / 100f
                rateLabel.text = "Speed: " + String.format(Locale.US, "%.2f", r) + "×"
                if (fromUser) Prefs.setRate(this@MainActivity, r)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(seek)

        col.addView(label("Voices", 22f))
        col.addView(
            label(
                "Download a natural voice once (over Wi-Fi). It then works offline and is used " +
                    "automatically. Kokoro is the most natural English voice but is a large download " +
                    "and a little slower to start each sentence.",
                14f
            )
        )
        for (d in NeuralVoices.all) addVoiceRow(col, d)

        col.addView(label("Images and scans (OCR)", 22f))
        col.addView(
            label(
                "For pages that are pictures or scanned PDFs. Download the reading data once " +
                    "(about 6 MB), then tap OCR on the floating bar.",
                14f
            )
        )
        ocrStatus = label("", 14f)
        col.addView(ocrStatus)
        ocrButton = button("") { onOcrButton() }
        col.addView(ocrButton)
        refreshOcr()

        col.addView(label("Pronunciation", 22f))
        col.addView(
            label(
                "Fix words the voice gets wrong. Enter the word and how it should sound. For the natural " +
                    "Arabic voice, type the word with full diacritics. You can also turn on Tap on the " +
                    "floating bar and long-press a word on screen to add it here.",
                14f
            )
        )
        pronList = LinearLayout(this)
        pronList.orientation = LinearLayout.VERTICAL
        col.addView(pronList)
        col.addView(button("Add a word") { showPronDialog(null, "", "", "") })
        val pronRow = LinearLayout(this)
        pronRow.orientation = LinearLayout.HORIZONTAL
        pronRow.addView(
            button("Export list") { exportPron() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        pronRow.addView(
            button("Import list") { importPron() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        col.addView(pronRow)
        refreshPron()

        col.addView(label("Translation", 22f))
        col.addView(
            label(
                "Reads each sentence, then its translation: Arabic to English and English to Arabic. " +
                    "You can also switch it on with the Tr button on the floating bar.",
                14f
            )
        )
        val trSwitch = Switch(this)
        trSwitch.text = "Translate while reading"
        trSwitch.setTextColor(0xFFE8EAED.toInt())
        trSwitch.isChecked = Prefs.translate(this)
        trSwitch.setOnCheckedChangeListener { _, v -> Prefs.setTranslate(this, v) }
        trSwitch.setPadding(0, px(8), 0, px(6))
        col.addView(trSwitch)
        trStatus = label("", 14f)
        col.addView(trStatus)
        trButton = button("Download translation data") { onTranslateDownload() }
        col.addView(trButton)
        col.addView(
            label(
                "Optional: a DeepL API key gives better quality. Leave it empty to use the offline translation.",
                14f
            )
        )
        val keyEdit = EditText(this)
        keyEdit.hint = "DeepL API key (optional)"
        keyEdit.setTextColor(0xFFE8EAED.toInt())
        keyEdit.setHintTextColor(0xFF9AA0A6.toInt())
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
        col.addView(keyEdit)
        refreshTranslate()

        // Everything about the built-in system voices lives in this collapsed section.
        val adv = LinearLayout(this)
        adv.orientation = LinearLayout.VERTICAL
        adv.visibility = View.GONE
        val advButton = button("Advanced: system voices  ▾") {}
        advButton.setOnClickListener {
            val open = adv.visibility == View.GONE
            adv.visibility = if (open) View.VISIBLE else View.GONE
            advButton.text = if (open) "Advanced: system voices  ▴" else "Advanced: system voices  ▾"
        }
        col.addView(advButton)
        col.addView(adv)

        val neuralSwitch = Switch(this)
        neuralSwitch.text = "Use natural voices when downloaded"
        neuralSwitch.setTextColor(0xFFE8EAED.toInt())
        neuralSwitch.isChecked = Prefs.neural(this)
        neuralSwitch.setOnCheckedChangeListener { _, v -> Prefs.setNeural(this, v) }
        neuralSwitch.setPadding(0, px(10), 0, px(6))
        adv.addView(neuralSwitch)

        adv.addView(label("System voices are used when a natural voice isn't installed.", 14f))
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
            label(
                "System voices come from the phone's voice engine. Google Speech Services usually " +
                    "sounds best.",
                14f
            )
        )
        adv.addView(button("Voice engine settings") {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        })

        val scroll = ScrollView(this)
        scroll.addView(col)
        setContentView(scroll)

        // Android 13+ needs permission to show the lock-screen / notification controls.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        tts = TextToSpeech(this) { ok -> if (ok == TextToSpeech.SUCCESS) runOnUiThread { populateVoices() } }
    }

    override fun onResume() {
        super.onResume()
        val on = ReaderService.instance != null
        status.text = if (on) {
            "● Reader is ON"
        } else {
            "○ Reader is OFF — enable \"Screen Reader\" under Installed apps in Accessibility settings."
        }
        status.setTextColor(if (on) 0xFF81C995.toInt() else 0xFFF6AD55.toInt())
        ReaderService.instance?.checkEngineChange()
        val sp = Prefs.sp(this)
        if (sp.getBoolean("pendingAdd", false)) {
            val w = sp.getString("pendingWord", "") ?: ""
            sp.edit().putBoolean("pendingAdd", false).remove("pendingWord").apply()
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

    private fun addVoiceRow(col: LinearLayout, d: NeuralVoices.Def) {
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
        if (d.kind == "kokoro") {
            val sw = Switch(this)
            sw.text = "Use Kokoro for English"
            sw.setTextColor(0xFFE8EAED.toInt())
            sw.isChecked = Prefs.enVoice(this) == "kokoro"
            sw.setOnCheckedChangeListener { _, v -> Prefs.setEnVoice(this, if (v) "kokoro" else "lessac") }
            sw.setPadding(0, px(6), 0, px(6))
            kokoroSwitch = sw
            col.addView(sw)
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
                }

                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
            col.addView(sp)
        }
        refreshVoice(d)
    }

    private var kokoroSwitch: Switch? = null

    private fun speakerLabel(n: String): String {
        val accent = if (n.startsWith("b")) "British" else "American"
        val sex = if (n.length > 1 && n[1] == 'f') "female" else "male"
        val who = if (n.contains('_')) n.substringAfter('_').replaceFirstChar { it.uppercase() } else "Default"
        return who + " – " + accent + " " + sex
    }

    private fun refreshVoice(d: NeuralVoices.Def) {
        val inst = NeuralVoices.installed(this, d)
        voiceStatus[d.dir]?.text =
            if (inst) "✓ Installed"
            else "Not downloaded yet (about ${d.sizeMb} MB)."
        val btn = voiceButton[d.dir] ?: return
        btn.text = if (inst) "Remove voice" else "Download natural voice"
        btn.isEnabled = true
    }

    private fun onVoiceButton(d: NeuralVoices.Def) {
        if (NeuralVoices.installed(this, d)) {
            NeuralVoices.delete(this, d)
            if (d.kind == "kokoro") {
                Prefs.setEnVoice(this, "lessac")
                kokoroSwitch?.isChecked = false
            }
            refreshVoice(d)
            return
        }
        val btn = voiceButton[d.dir] ?: return
        btn.isEnabled = false
        btn.text = "Downloading… 0%"
        Thread {
            val err = NeuralVoices.download(this, d) { p -> runOnUiThread { btn.text = "Downloading… $p%" } }
            runOnUiThread {
                refreshVoice(d)
                if (err != null) {
                    voiceStatus[d.dir]?.text = "✗ " + err
                } else if (d.kind == "kokoro") {
                    Prefs.setEnVoice(this, "kokoro")
                    kokoroSwitch?.isChecked = true
                }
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
