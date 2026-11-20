package com.seth.screenreader

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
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
                    "next sentence, ↻ read this screen from the start, ■ stop. Drag the ⋮⋮ handle to move it.",
                14f
            )
        )

        col.addView(button("1. Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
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

        col.addView(label("Natural offline voices", 20f))
        col.addView(
            label(
                "More human-sounding than the system voice, work without internet, and pause and " +
                    "resume at the exact spot. Download once over Wi-Fi.",
                14f
            )
        )
        val neuralSwitch = Switch(this)
        neuralSwitch.text = "Use natural voices when downloaded"
        neuralSwitch.setTextColor(0xFFE8EAED.toInt())
        neuralSwitch.isChecked = Prefs.neural(this)
        neuralSwitch.setOnCheckedChangeListener { _, v -> Prefs.setNeural(this, v) }
        neuralSwitch.setPadding(0, px(6), 0, px(6))
        col.addView(neuralSwitch)
        for (d in NeuralVoices.all) addVoiceRow(col, d)

        col.addView(label("System voices (used when no natural voice is installed)", 20f))
        col.addView(label("English voice"))
        enSpinner = Spinner(this)
        col.addView(enSpinner)
        col.addView(button("Test English voice") { test("en") })

        col.addView(label("Arabic voice"))
        arSpinner = Spinner(this)
        col.addView(arSpinner)
        arHint = label("", 13f)
        arHint.setTextColor(0xFFF6AD55.toInt())
        arHint.visibility = View.GONE
        col.addView(arHint)
        col.addView(button("Test Arabic voice") { test("ar") })

        col.addView(
            label(
                "Voices come from the system voice engine. For the most natural sound, set Google " +
                    "Speech Services as the engine and download its English and Arabic voices.",
                14f
            )
        )
        col.addView(button("Voice engine settings") {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        })

        val scroll = ScrollView(this)
        scroll.addView(col)
        setContentView(scroll)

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

    private val neuralEngine by lazy { NeuralEngine(applicationContext) }
    private val voiceStatus = HashMap<String, TextView>()
    private val voiceButton = HashMap<String, Button>()

    private fun addVoiceRow(col: LinearLayout, d: NeuralVoices.Def) {
        val st = label("", 15f)
        voiceStatus[d.lang] = st
        col.addView(st)
        val btn = button("") { onVoiceButton(d) }
        voiceButton[d.lang] = btn
        col.addView(btn)
        refreshVoice(d)
    }

    private fun refreshVoice(d: NeuralVoices.Def) {
        val inst = NeuralVoices.installed(this, d)
        voiceStatus[d.lang]?.text = d.label + (if (inst) "   ✓ installed" else "   (about ${d.sizeMb} MB)")
        val btn = voiceButton[d.lang] ?: return
        btn.text = if (inst) "Remove " + d.label else "Download " + d.label
        btn.isEnabled = true
    }

    private fun onVoiceButton(d: NeuralVoices.Def) {
        if (NeuralVoices.installed(this, d)) {
            NeuralVoices.delete(this, d)
            refreshVoice(d)
            return
        }
        val btn = voiceButton[d.lang] ?: return
        btn.isEnabled = false
        btn.text = "Downloading… 0%"
        Thread {
            val err = NeuralVoices.download(this, d) { p -> runOnUiThread { btn.text = "Downloading… $p%" } }
            runOnUiThread {
                refreshVoice(d)
                if (err != null) voiceStatus[d.lang]?.text = d.label + "   ✗ " + err
            }
        }.start()
    }

    private fun test(lang: String) {
        val sample = if (lang == "ar") "مرحبا، هذا اختبار للصوت." else "Hello, this is a test of the reading voice."
        if (Prefs.neural(this) && NeuralVoices.installed(this, NeuralVoices.forLang(lang))) {
            Thread {
                val a = neuralEngine.synth(lang, sample, Prefs.rate(this))
                if (a != null) {
                    neuralEngine.play(a.samples, a.rate) {}
                } else {
                    runOnUiThread { voiceStatus[lang]?.text = "Could not start the natural voice" }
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
