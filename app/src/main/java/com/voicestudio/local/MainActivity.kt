package com.voicestudio.local

import android.app.Activity
import android.os.Bundle
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.view.View
import android.widget.*
import android.text.InputType
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.concurrent.Executors
import java.util.Locale

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val bg = Color.rgb(15,19,28)
    private val panel = Color.rgb(26,34,47)
    private val accent = Color.rgb(92,226,189)
    private val soft = Color.rgb(172,187,203)
    private lateinit var modelRoot: File
    private lateinit var editor: EditText
    private lateinit var voicePicker: Spinner
    private lateinit var state: TextView
    private lateinit var speedText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var buttons: List<Button>
    private lateinit var play: Button
    private lateinit var export: Button
    private var speed = 1f
    private var output: File? = null
    private var player: MediaPlayer? = null
    private var busy = false
    private var engine: OfflineTts? = null
    private var engineKey = ""
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int = 18) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    private fun label(text: String, size: Float = 15f, color: Int = Color.WHITE) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); gravity = android.view.Gravity.START
        setPadding(0, dp(6), 0, dp(6))
    }
    private fun button(text: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) bg else Color.WHITE)
        background = rounded(if (primary) accent else panel, 14)
        setOnClickListener { action() }
    }
    private fun LinearLayout.addSpace() { addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(12))) }
    private fun LinearLayout.addFull(view: View, height: Int = -2) {
        addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        modelRoot = File(filesDir, "models")
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(48), dp(20), dp(30))
        }
        scroll.addView(root); setContentView(scroll)
        root.addFull(label("VoiceStudio", 31f, accent).apply { typeface = Typeface.DEFAULT_BOLD })
        root.addFull(label("استوديو التعليق الصوتي المحلي · نسخة تجريبية", 15f, soft))
        root.addSpace()
        root.addFull(label("النموذج الصوتي", 17f))
        voicePicker = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, VoiceModels.voices.map { it.title })
            background = rounded(panel)
        }
        root.addFull(voicePicker, 52)
        root.addFull(label("الأصوات التجريبية تحتاج تقييم اللهجة، وللاستخدام الشخصي غير التجاري.", 13f, soft))
        val download = button("تحميل النموذج المختار") { install() }
        root.addFull(download, 48)
        root.addSpace()
        root.addFull(label("النص", 17f))
        editor = EditText(this).apply {
            setTextColor(Color.WHITE); setHintTextColor(soft); textSize = 18f
            hint = "اكتب نصك باللهجة السعودية هنا"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(dp(14), dp(14), dp(14), dp(14)); background = rounded(panel)
            setText("هلا والله، قد تساءلت يوم من الأيام كيف تشتغل الأشياء اللي حولك؟ اليوم عندنا سالفة غريبة، اسمع وش صار.")
        }
        root.addFull(editor, 205)
        speedText = label("سرعة الإلقاء: 1.00×", 15f, soft)
        root.addFull(speedText)
        root.addFull(SeekBar(this).apply {
            max = 100; progress = 50
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                    speed = 0.65f + value * 0.007f
                    speedText.text = String.format(Locale.US, "سرعة الإلقاء: %.2f×", speed)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        root.addSpace()
        val generate = button("توليد الصوت", true) { generate() }
        root.addFull(generate, 56)
        progress = ProgressBar(this).apply { visibility = View.GONE }
        root.addFull(progress, 40)
        state = label("جاهز · حمّل نموذجًا أولًا", 14f, soft)
        root.addFull(state)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        play = button("استماع / إيقاف") { preview() }
        export = button("حفظ WAV") { save() }
        row.addView(play, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        row.addView(export, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addFull(row)
        buttons = listOf(download, generate, play, export)
        play.isEnabled = false; export.isEnabled = false
        voicePicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!busy) state.text = if (VoiceModels.ready(modelRoot, selected())) "النموذج مثبت · يعمل بدون إنترنت" else "النموذج غير مثبت"
            }
        }
    }
    private fun selected() = VoiceModels.voices[voicePicker.selectedItemPosition.coerceAtLeast(0)]
    private fun status(s: String) = runOnUiThread { if (!isDestroyed) state.text = s }
    private fun setBusy(value: Boolean) {
        busy = value; progress.visibility = if (value) View.VISIBLE else View.GONE
        buttons.forEach { it.isEnabled = !value }
        voicePicker.isEnabled = !value
        play.isEnabled = !value && output?.isFile == true
        export.isEnabled = play.isEnabled
    }
    private fun task(block: () -> Unit) {
        if (busy) return
        setBusy(true)
        io.execute {
            try { block() }
            catch (e: Exception) { status("تعذر التنفيذ: " + (e.message ?: e.javaClass.simpleName)) }
            catch (e: LinkageError) { status("تعذر تشغيل المحرك: " + e.message) }
            finally { runOnUiThread { if (!isDestroyed) setBusy(false) } }
        }
    }
    private fun install() {
        val voice = selected()
        task { VoiceModels.install(modelRoot, voice, ::status); status("النموذج مثبت · جاهز للعمل بدون إنترنت") }
    }
    private fun generate() {
        val voice = selected()
        val text = editor.text.toString().trim()
        val rate = speed
        if (text.isEmpty() || text.length > 5000) { state.text = "اكتب نصًا من 1 إلى 5000 حرف"; return }
        if (!VoiceModels.ready(modelRoot, voice)) { state.text = "حمّل النموذج أولًا"; return }
        stopPlayer()
        task {
            status("جاري تجهيز المحرك المحلي")
            if (engineKey != voice.key || engine == null) {
                engine?.release(); engine = null; engineKey = ""
                val dir = File(modelRoot, voice.archive)
                engine = OfflineTts(config = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = File(dir, voice.key + ".onnx").absolutePath,
                            tokens = File(dir, "tokens.txt").absolutePath,
                            dataDir = File(dir, "espeak-ng-data").absolutePath
                        ), numThreads = 4, debug = false, provider = "cpu"
                    ), maxNumSentences = 1
                ))
                engineKey = voice.key
            }
            status("جاري توليد الصوت على الجهاز")
            val start = android.os.SystemClock.elapsedRealtime()
            val audio = requireNotNull(engine).generate(text = text, sid = 0, speed = rate)
            require(audio.samples.isNotEmpty()) { "لم ينتج المحرك صوتًا" }
            val file = File(cacheDir, "voice-" + System.currentTimeMillis() + ".wav")
            check(audio.save(file.absolutePath)) { "تعذر حفظ الصوت" }
            val elapsed = (android.os.SystemClock.elapsedRealtime() - start) / 1000.0
            val duration = audio.samples.size.toDouble() / audio.sampleRate
            val previous = output
            output = file
            previous?.delete()
            status(String.format(Locale.US, "جاهز · %.1f ثانية صوت · %.1f ثانية توليد", duration, elapsed))
        }
    }
    private fun stopPlayer() { player?.release(); player = null }
    private fun preview() {
        if (player?.isPlaying == true) { stopPlayer(); return }
        val file = output ?: return
        try {
            stopPlayer()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath); prepare(); setOnCompletionListener { stopPlayer() }; start()
            }
        } catch (e: Exception) { stopPlayer(); state.text = "تعذر تشغيل الصوت" }
    }
    private fun save() {
        if (output?.isFile != true) return
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "audio/wav"; putExtra(Intent.EXTRA_TITLE, "VoiceStudio.wav")
        }, 12)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 12 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val source = output ?: return
        task {
            val stream = contentResolver.openOutputStream(uri) ?: error("تعذر فتح الملف")
            stream.use { out -> source.inputStream().use { it.copyTo(out) } }
            status("تم حفظ ملف WAV")
        }
    }
    override fun onDestroy() {
        stopPlayer()
        io.execute { engine?.release(); engine = null }
        io.shutdown()
        super.onDestroy()
    }
}
