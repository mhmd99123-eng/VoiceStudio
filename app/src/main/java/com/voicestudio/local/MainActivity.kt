package com.voicestudio.local

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import java.io.File
import java.nio.charset.CodingErrorAction
import java.util.Locale

class MainActivity : Activity() {
    private val bg = Color.rgb(17, 21, 16)
    private val panel = Color.rgb(34, 41, 32)
    private val accent = Color.rgb(209, 239, 154)
    private val muted = Color.rgb(183, 195, 174)
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("studio", MODE_PRIVATE) }
    private val modelRoot by lazy { File(filesDir, "models") }
    private val history by lazy { File(filesDir, "history") }
    private val voices = VoiceModels.voices
    private lateinit var page: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var cancel: Button
    private lateinit var tabs: List<Button>
    private val actions = mutableListOf<View>()
    private var tab = 0
    private var editor: EditText? = null
    private var text = ""
    private var editStart: String? = null
    private var changing = false
    private val undo = ArrayDeque<String>()
    private val redo = ArrayDeque<String>()
    private var voiceIndex = 0
    private var sound: File? = null
    private var shown: File? = null
    private var playback: MediaPlayer? = null
    private var playbackReady = false
    private var playingControl: Button? = null
    private var seeking: SeekBar? = null
    private var clock: TextView? = null
    private var waveform: Wave? = null
    private var dragging = false
    private var pendingImport: Voice? = null
    private var exportSource: File? = null
    private var exportFormat = WaveFile.Format.WAV
    private var exportQuality = 96
    private var received: Intent? = null

    private val save = Runnable { persistText() }
    private val rememberEdit = Runnable { finishEdit() }
    private val tick = object : Runnable {
        override fun run() {
            val player = playback ?: return
            if (!playbackReady) return
            val at = player.currentPosition
            if (!dragging) seeking?.progress = at
            clock?.text = "${time(at)}  /  ${time(player.duration)}"
            waveform?.fraction = at.toFloat() / player.duration.coerceAtLeast(1)
            if (player.isPlaying) main.postDelayed(this, 130)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = prefs.getString("text", "هلا والله، قد فكرت وش يصير لو اختفت الأزرار من جوالك؟ خلّني أقول لك السالفة.")!!
        voiceIndex = prefs.getInt("voice", 0).coerceIn(voices.indices)
        sound = prefs.getString("last_sound", null)?.let { File(history, it) }?.takeIf(File::isFile)
        pendingImport = voices.find { it.key == savedInstanceState?.getString("import") }
        exportSource = savedInstanceState?.getString("export")?.let { File(history, it) }
        exportFormat = WaveFile.Format.valueOf(savedInstanceState?.getString("format") ?: "WAV")
        exportQuality = savedInstanceState?.getInt("quality") ?: 96
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        val root = column().apply { setBackgroundColor(bg) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (Build.VERSION.SDK_INT >= 30)
                insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            else android.graphics.Insets.of(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            val keyboard = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            view.setPadding(bars.left + dp(18), bars.top + dp(10), bars.right + dp(18), maxOf(bars.bottom, keyboard) + dp(8))
            insets
        }
        root.addView(label("VoiceStudio AI", 28, accent, true))
        val navigation = row()
        tabs = listOf("الاستوديو", "النماذج", "المختبر", "السجل").mapIndexed { index, title ->
            control(title) { show(index) }.also { navigation.weighted(it) }
        }
        root.addView(navigation)
        scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        page = column().apply { setPadding(0, dp(10), 0, dp(12)) }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = row().apply { gravity = Gravity.CENTER_VERTICAL }
        status = label("", 13, muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        footer.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        cancel = control("إلغاء") { StudioWork.cancel() }
        footer.addView(cancel)
        root.addView(footer)
        setContentView(root)
        show(savedInstanceState?.getInt("tab") ?: 0)
        if (savedInstanceState == null) accept(intent)
    }

    override fun onStart() {
        super.onStart()
        StudioWork.observer = { busy, message ->
            val path = prefs.getString("last_sound", null)?.let { File(history, it) }?.takeIf(File::isFile)
            if (!busy && path != sound) {
                sound = path
                show(tab)
            } else if (!busy && tab != 0) {
                show(tab)
            }
            updateBusy(busy, message)
            if (!busy) received?.also { received = null; accept(it) }
        }
        updateBusy(StudioWork.busy, StudioWork.message)
    }

    override fun onStop() {
        persistText()
        StudioWork.observer = null
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopPlayer()
        super.onDestroy()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("tab", tab)
        out.putString("import", pendingImport?.key)
        out.putString("export", exportSource?.name)
        out.putString("format", exportFormat.name)
        out.putInt("quality", exportQuality)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun shape(color: Int, radius: Int = 15) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }
    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }
    private fun LinearLayout.weighted(view: View) {
        addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
    }
    private fun label(value: String, size: Int = 15, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(5), dp(4), dp(5))
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    private fun control(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 13f
        isAllCaps = false
        minimumHeight = dp(46)
        minHeight = dp(46)
        minimumWidth = 0
        minWidth = 0
        setPadding(dp(7), dp(3), dp(7), dp(3))
        tint(this, primary)
        setOnClickListener { action() }
    }
    private fun tint(button: Button, selected: Boolean) {
        button.background = RippleDrawable(ColorStateList.valueOf(0x337f9573), shape(if (selected) accent else panel), null)
        button.setTextColor(if (selected) bg else Color.WHITE)
    }
    private fun action(value: String, primary: Boolean = false, callback: () -> Unit) =
        control(value, primary, callback).also { actions += it }

    private fun card(): LinearLayout = column().apply {
        background = shape(panel)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        page.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }
    private fun section(container: LinearLayout, title: String) {
        container.addView(label(title, 18, Color.WHITE, true))
    }

    private fun show(index: Int) {
        finishEdit()
        tab = index.coerceIn(tabs.indices)
        editor = null
        stopPlayer()
        playingControl = null
        seeking = null
        waveform = null
        clock = null
        actions.clear()
        page.removeAllViews()
        tabs.forEachIndexed { i, button -> tint(button, i == tab) }
        when (tab) {
            0 -> studio()
            1 -> models()
            2 -> lab()
            3 -> recordings()
        }
        scroll.scrollTo(0, 0)
        updateBusy(StudioWork.busy, StudioWork.message)
    }

    private fun updateBusy(busy: Boolean, message: String) {
        actions.forEach { view ->
            view.isEnabled = !busy
            view.alpha = if (busy) .5f else 1f
        }
        cancel.visibility = if (busy) View.VISIBLE else View.GONE
        status.text = message.ifBlank { "التوليد محلي على الجهاز" }
    }

    private fun studio() {
        val top = card()
        section(top, "النص")
        val entry = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(ArabicSpeech.MAX_TEXT))
            setText(text)
            hint = "اكتب نص التعليق الصوتي"
            setTextColor(Color.WHITE)
            setHintTextColor(muted)
            gravity = Gravity.TOP or Gravity.START
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL
            textSize = 19f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = shape(bg)
        }
        editor = entry
        top.addView(entry, LinearLayout.LayoutParams(-1, dp(155)))
        val count = label("", 12, muted)
        top.addView(count)
        fun countText() { count.text = "${text.length} / ${ArabicSpeech.MAX_TEXT} حرف" }
        countText()
        entry.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                if (!changing && editStart == null) editStart = text
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                text = s.toString()
                countText()
                if (!changing) {
                    main.removeCallbacks(rememberEdit)
                    main.postDelayed(rememberEdit, 700)
                }
                main.removeCallbacks(save)
                main.postDelayed(save, 400)
            }
        })
        top.addView(row().apply {
            weighted(action("استيراد") { open(101, "text/*", arrayOf("text/*", "application/x-subrip", "application/octet-stream")) })
            weighted(control("تراجع") { restore(undo, redo) })
            weighted(control("إعادة") { restore(redo, undo) })
        })
        val settings = card()
        section(settings, "الصوت")
        settings.addView(action(voices[voiceIndex].title) { chooseVoice() })
        settings.addView(row().apply {
            weighted(action("ضبط الإلقاء") { speechSettings() })
            weighted(action("قاموس النطق") { dictionary() })
        })
        page.addView(row().apply {
            weighted(action("توليد التعليق", true) { generate() })
            weighted(action("المقاطع") { segmentMenu() })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        sound?.let { playerCard(it) }
    }

    private fun persistText() { prefs.edit().putString("text", text).apply() }
    private fun finishEdit() {
        main.removeCallbacks(rememberEdit)
        val start = editStart ?: return
        editStart = null
        if (start != text) {
            push(undo, start)
            redo.clear()
        }
    }
    private fun push(stack: ArrayDeque<String>, value: String) {
        stack.addLast(value)
        if (stack.size > 60) stack.removeFirst()
    }
    private fun restore(from: ArrayDeque<String>, to: ArrayDeque<String>) {
        finishEdit()
        val value = from.removeLastOrNull() ?: return
        push(to, text)
        replaceText(value, false)
    }
    private fun replaceText(value: String, track: Boolean = true) {
        if (track) {
            finishEdit()
            push(undo, text)
            redo.clear()
        }
        text = value
        changing = true
        editor?.setText(value)
        changing = false
        persistText()
    }

    private fun chooseVoice() {
        AlertDialog.Builder(this).setTitle("اختر الصوت")
            .setSingleChoiceItems(voices.map { it.title }.toTypedArray(), voiceIndex) { dialog, i ->
                setDefault(i)
                dialog.dismiss()
                show(0)
            }.setNegativeButton("إغلاق", null).show()
    }
    private fun setDefault(index: Int) {
        voiceIndex = index
        prefs.edit().putInt("voice", index).apply()
    }
    private fun options() = SpeechSettings(
        prefs.getFloat("speed", 1f), prefs.getFloat("pitch", 0f), prefs.getInt("pause", 160),
        prefs.getBoolean("dialect", true), prefs.getBoolean("diacritize", true),
        prefs.getBoolean("trim", true), prefs.getBoolean("normalize", true), prefs.getString("dict", "")!!
    )

    private fun speechSettings() {
        val settings = options()
        val view = column().apply { setPadding(dp(18), 0, dp(18), dp(10)) }
        fun slider(title: (Int) -> String, maxValue: Int, initial: Int): SeekBar {
            val description = label(title(initial))
            view.addView(description)
            return SeekBar(this).apply {
                max = maxValue
                progress = initial
                contentDescription = description.text
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                        description.text = title(value)
                        contentDescription = description.text
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
                view.addView(this)
            }
        }
        val speed = slider({ "سرعة الإلقاء · %.2f×".format(Locale.US, .65 + it / 100.0) }, 85, ((settings.speed - .65f) * 100).toInt())
        val pitch = if (voices[voiceIndex].tiny) slider({ "طبقة الصوت · ${(it - 12) / 2f} نصف نغمة" }, 24,
            ((settings.pitch + 6) * 2).toInt()) else null
        val pause = slider({ "وقفة المقاطع · ${it * 10} مللي ثانية" }, 120, settings.pause / 10)
        fun toggle(title: String, value: Boolean) = CheckBox(this).apply {
            text = title
            isChecked = value
            view.addView(this)
        }
        val dialect = toggle("قاموس الكلمات السعودية", settings.dialect)
        val vowels = if (voices[voiceIndex].tiny) toggle("تشكيل سياقي محلي", settings.diacritize) else null
        val trim = toggle("قص الصمت من أطراف المقاطع", settings.trim)
        val normalize = toggle("تسوية الذروة وتخفيف التشويش عند الوصل", settings.normalize)
        val body = ScrollView(this).apply { addView(view) }
        AlertDialog.Builder(this).setTitle("ضبط الإلقاء").setView(body).setPositiveButton("حفظ") { _, _ ->
            prefs.edit().putFloat("speed", .65f + speed.progress / 100f)
                .putFloat("pitch", pitch?.let { (it.progress - 12) / 2f } ?: settings.pitch)
                .putInt("pause", pause.progress * 10).putBoolean("dialect", dialect.isChecked)
                .putBoolean("diacritize", vowels?.isChecked ?: settings.diacritize)
                .putBoolean("trim", trim.isChecked).putBoolean("normalize", normalize.isChecked).apply()
        }.setNegativeButton("إلغاء", null).show()
    }

    private fun dictionary() {
        val input = EditText(this).apply {
            setText(options().dictionary)
            hint = "مثال: OpenAI = أُوبَنْ إِيه آي"
            setMinLines(6)
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(InputFilter.LengthFilter(8_000))
        }
        val dialog = AlertDialog.Builder(this).setTitle("قاموس النطق").setView(input)
            .setMessage("كل سطر فيه الكلمة، ثم علامة = ثم نطقها بالعربي. التعديل يخص الإلقاء فقط.")
            .setPositiveButton("حفظ", null).setNegativeButton("إلغاء", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    ArabicSpeech.dictionary(input.text.toString())
                    prefs.edit().putString("dict", input.text.toString()).apply()
                    dialog.dismiss()
                } catch (error: IllegalArgumentException) { input.error = error.message }
            }
        }
        dialog.show()
    }

    private fun segments(): List<String>? = try {
        ArabicSpeech.segments(text).also { require(it.isNotEmpty()) { "اكتب نصًا أولًا" } }
    } catch (error: IllegalArgumentException) {
        status.text = error.message
        null
    }

    private fun segmentMenu() {
        val segments = segments() ?: return
        AlertDialog.Builder(this).setTitle("اختر مقطعًا")
            .setItems(segments.mapIndexed { i, s -> "${i + 1} · $s" }.toTypedArray()) { _, index ->
                AlertDialog.Builder(this).setTitle("المقطع ${index + 1}").setMessage(segments[index])
                    .setItems(arrayOf("معاينة هذا المقطع", "إعادة توليده داخل التعليق")) { _, choice ->
                        if (choice == 0) generate(listOf(segments[index]), 0) else generate(segments, index)
                    }.show()
            }.setNegativeButton("إغلاق", null).show()
    }

    private fun generate(segments: List<String>? = segments(), selected: Int? = null) {
        val parts = segments ?: return
        val voice = voices[voiceIndex]
        if (!VoiceModels.ready(modelRoot, voice)) {
            show(1)
            status.text = "ثبّت ${voice.title} أولًا"
            return
        }
        val settings = options().let { if (voice.tiny) it else it.copy(pitch = 0f) }
        editor?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(page.windowToken, 0)
        start { context, job ->
            val (file, result) = StudioWork.engine(context).render(voice, parts, settings, job, selected)
            context.getSharedPreferences("studio", MODE_PRIVATE).edit().putString("last_sound", file.name).apply()
            "جاهز · %.1f ثانية صوت · %.2f ثانية توليد".format(Locale.US, result.seconds, result.elapsed / 1000.0)
        }
    }

    private fun start(operation: (android.content.Context, StudioJob) -> String) {
        stopPlayer()
        StudioWork.start(this, operation)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("asked_notifications", false)) {
            prefs.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 105)
        }
    }

    private fun models() {
        for (voice in voices) {
            val card = card()
            section(card, voice.title)
            val ready = VoiceModels.ready(modelRoot, voice)
            card.addView(label("${voice.description}\n${voice.license}", 13, muted))
            val benchmark = prefs.getString("bench_${voice.key}", null)?.lines()?.firstOrNull()
            card.addView(label("%.1f MB · %s".format(Locale.US, voice.bytes / 1_000_000.0, if (ready) "مثبّت" else "متاح للتنزيل") +
                (benchmark?.let { "\n$it" } ?: ""), 13, accent))
            card.addView(row().apply {
                weighted(action(if (ready) "إعادة تثبيت" else "تحميل / استئناف", !ready) {
                    start { context, job ->
                        StudioWork.releaseEngine()
                        VoiceModels.install(File(context.filesDir, "models"), voice, job)
                        "تم التحقق من النموذج وتثبيته"
                    }
                })
                weighted(action("استيراد") {
                    pendingImport = voice
                    open(102, "*/*")
                })
                weighted(control("المصدر") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(voice.source))) }
                })
            })
            if (ready) card.addView(action("حذف النموذج") {
                AlertDialog.Builder(this).setTitle("حذف ${voice.title}؟").setPositiveButton("حذف") { _, _ ->
                    start { context, _ ->
                        StudioWork.releaseEngine()
                        VoiceModels.remove(File(context.filesDir, "models"), voice)
                        "تم حذف النموذج"
                    }
                }.setNegativeButton("إلغاء", null).show()
            })
        }
    }

    private fun lab() {
        val card = card()
        section(card, "مقارنة النماذج")
        card.addView(label("يستخدم المختبر نص الاستوديو نفسه. القياسات تشمل تحميل النموذج وأول مقطع جاهز وذاكرة العملية بعد المقاطع.", 14, muted))
        val installed = voices.filter { VoiceModels.ready(modelRoot, it) }
        if (installed.isNotEmpty()) card.addView(action("اختبار النماذج المثبّتة", true) {
            val parts = segments() ?: return@action
            val settings = options()
            start { context, job ->
                val data = context.getSharedPreferences("studio", MODE_PRIVATE)
                val errors = mutableListOf<String>()
                for (voice in installed) {
                    job.check()
                    val result = runCatching {
                        val adjusted = if (voice.tiny) settings else settings.copy(pitch = 0f)
                        StudioWork.engine(context).render(voice, parts, adjusted, job, benchmark = true)
                    }
                    job.check()
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        if (failure is Error) throw failure
                        errors += voice.title
                        continue
                    }
                    val (file, measured) = result.getOrThrow()
                    val report = "RTF %.3f · ذاكرة العملية %.0f MB\n%.2f ث توليد · %.2f ث لأول مقطع · %.2f ث صوت".format(
                        Locale.US, measured.elapsed / 1000.0 / measured.seconds, measured.sampledPss / 1024.0,
                        measured.elapsed / 1000.0, measured.first / 1000.0, measured.seconds)
                    data.edit().putString("bench_${voice.key}", report).putString("bench_file_${voice.key}", file.name).apply()
                }
                if (errors.isEmpty()) "اكتمل الاختبار" else "تعذّر اختبار " + errors.joinToString("، ")
            }
        })
        if (installed.isEmpty()) card.addView(control("اذهب إلى النماذج") { show(1) })
        for ((index, voice) in voices.withIndex()) {
            val report = prefs.getString("bench_${voice.key}", null) ?: continue
            val result = card()
            section(result, voice.title)
            result.addView(label(report + "\nحجم التحميل %.1f MB".format(Locale.US, voice.bytes / 1_000_000.0), 14, muted))
            for ((key, title) in listOf("natural" to "طبيعية الإلقاء", "saudi" to "دقة النطق السعودي")) {
                val ratingKey = "${voice.key}_$key"
                val caption = label(title, 13, muted)
                result.addView(caption)
                result.addView(RatingBar(this, null, android.R.attr.ratingBarStyleSmall).apply {
                    layoutParams = LinearLayout.LayoutParams(-2, dp(42))
                    numStars = 5
                    stepSize = 1f
                    setIsIndicator(false)
                    rating = prefs.getFloat(ratingKey, 0f)
                    contentDescription = title
                    setOnRatingBarChangeListener { _, score, user ->
                        if (user) prefs.edit().putFloat(ratingKey, score).apply()
                    }
                })
            }
            result.addView(row().apply {
                prefs.getString("bench_file_${voice.key}", null)?.let { File(history, it) }?.takeIf(File::isFile)?.let { output ->
                    weighted(control("استمع") { listen(output) })
                }
                if (voice in installed) weighted(control("اعتماد افتراضي") {
                    setDefault(index)
                    status.text = "تم اختيار ${voice.title}"
                })
            })
        }
    }

    private fun recordings() {
        val files = history.listFiles { f -> f.extension == "wav" }.orEmpty().sortedByDescending(File::lastModified)
        if (files.isEmpty()) card().addView(label("بتظهر التسجيلات هنا بعد أول توليد.", 15, muted))
        for (file in files) {
            val result = card()
            val title = voices.find { file.name.startsWith(it.key + "--") }?.title ?: "تعليق صوتي"
            section(result, title)
            result.addView(label(java.text.DateFormat.getDateTimeInstance().format(file.lastModified()), 13, muted))
            result.addView(row().apply {
                weighted(control("معاينة") { listen(file) })
                weighted(action("تصدير") { chooseExport(file) })
                weighted(control("مشاركة") { share(file) })
                weighted(action("حذف") {
                    AlertDialog.Builder(this@MainActivity).setTitle("حذف هذا التسجيل؟")
                        .setPositiveButton("حذف") { _, _ ->
                            stopPlayer()
                            if (file.delete()) {
                                if (sound == file) {
                                    prefs.edit().remove("last_sound").apply()
                                    sound = null
                                }
                                show(3)
                            } else status.text = "تعذر حذف التسجيل"
                        }.setNegativeButton("إلغاء", null).show()
                })
            })
        }
    }

    private fun playerCard(file: File) {
        val card = card()
        section(card, "معاينة الصوت")
        shown = file
        waveform = Wave().also { wave ->
            card.addView(wave, LinearLayout.LayoutParams(-1, dp(51)))
            Thread({
                val data = runCatching { WaveFile.envelope(file) }.getOrDefault(FloatArray(0))
                main.post { if (wave === waveform) { wave.values = data; wave.invalidate() } }
            }, "waveform").start()
        }
        clock = label("0:00", 13, muted).also { card.addView(it) }
        seeking = SeekBar(this).also { bar ->
            bar.layoutDirection = View.LAYOUT_DIRECTION_LTR
            bar.contentDescription = "موضع تشغيل الصوت"
            bar.isEnabled = false
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                    if (user && playbackReady) playback?.seekTo(value)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar?) { dragging = false }
            })
            card.addView(bar)
        }
        card.addView(row().apply {
            playingControl = control("تشغيل") { listen(file) }.also { weighted(it) }
            weighted(action("تصدير") { chooseExport(file) })
            weighted(control("مشاركة") { share(file) })
        })
    }

    private fun time(milliseconds: Int) = "%d:%02d".format(Locale.US, milliseconds / 60000, (milliseconds / 1000) % 60)
    private var playingFile: File? = null
    private fun listen(file: File) {
        val current = playback
        if (current != null && playingFile == file) {
            if (!playbackReady) return
            if (current.isPlaying) {
                current.pause()
                playingControl?.text = "متابعة"
                main.removeCallbacks(tick)
            } else {
                current.start()
                if (shown == file) playingControl?.text = "إيقاف مؤقت"
                main.post(tick)
            }
            return
        }
        stopPlayer()
        try {
            val player = MediaPlayer()
            playback = player
            playingFile = file
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setDataSource(file.path)
            player.setOnPreparedListener {
                if (it !== playback) return@setOnPreparedListener
                playbackReady = true
                if (shown == file) {
                    seeking?.max = it.duration
                    seeking?.isEnabled = true
                    playingControl?.text = "إيقاف مؤقت"
                }
                it.start()
                main.post(tick)
            }
            player.setOnCompletionListener {
                main.removeCallbacks(tick)
                it.seekTo(0)
                seeking?.progress = 0
                waveform?.fraction = 0f
                playingControl?.text = "تشغيل"
            }
            player.setOnErrorListener { _, _, _ -> stopPlayer(); status.text = "تعذر تشغيل التسجيل"; true }
            player.prepareAsync()
            if (tab != 0) status.text = "جاري الاستماع · اضغط مرة ثانية للإيقاف"
        } catch (_: Exception) {
            stopPlayer()
            status.text = "تعذر تشغيل التسجيل"
        }
    }

    private fun stopPlayer() {
        main.removeCallbacks(tick)
        playback?.release()
        playback = null
        playingFile = null
        playbackReady = false
        dragging = false
        seeking?.isEnabled = false
        seeking?.progress = 0
        playingControl?.text = "تشغيل"
    }

    private fun share(file: File) {
        val uri = Uri.parse("content://$packageName.audio/${file.name}")
        val send = Intent(Intent.ACTION_SEND).setType("audio/wav").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("WAV", uri) }
        startActivity(Intent.createChooser(send, "مشاركة التعليق الصوتي"))
    }

    private fun chooseExport(file: File) {
        val formats = WaveFile.Format.entries
        AlertDialog.Builder(this).setTitle("صيغة التصدير")
            .setItems(arrayOf("WAV · جودة المصدر", "FLAC · ضغط بلا فقد", "AAC · ملف M4A", "MP3")) { _, chosen ->
                val format = formats[chosen]
                if (format == WaveFile.Format.WAV) destination(file, format, 96)
                else AlertDialog.Builder(this).setTitle(if (format == WaveFile.Format.FLAC) "مستوى الضغط" else "معدل البت")
                    .setItems(if (format == WaveFile.Format.FLAC) arrayOf("متوازن", "أعلى ضغط") else arrayOf("96 kbps", "128 kbps")) { _, quality ->
                        destination(file, format, if (quality == 0) 96 else 128)
                    }.setNegativeButton("إلغاء", null).show()
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun destination(file: File, format: WaveFile.Format, quality: Int) {
        exportSource = file
        exportFormat = format
        exportQuality = quality
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(format.mime)
            .putExtra(Intent.EXTRA_TITLE, "VoiceStudio.${format.extension}"), 103)
    }

    private fun open(code: Int, mime: String, choices: Array<String>? = null) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
            .apply { choices?.let { putExtra(Intent.EXTRA_MIME_TYPES, it) } }, code)
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (result != RESULT_OK) return
        val uri = data?.data ?: return
        when (code) {
            101 -> importText(uri)
            102 -> {
                val voice = pendingImport ?: return
                pendingImport = null
                start { context, job ->
                    StudioWork.releaseEngine()
                    requireNotNull(context.contentResolver.openInputStream(uri)).use {
                        VoiceModels.install(File(context.filesDir, "models"), voice, job, it)
                    }
                    "تم استيراد النموذج والتحقق منه"
                }
            }
            103 -> {
                val file = exportSource ?: return
                val format = exportFormat
                val quality = exportQuality
                exportSource = null
                start { context, job ->
                    val temporary = File(context.cacheDir, "export.${format.extension}")
                    try {
                        job.report("جاري ترميز ${format.name}")
                        WaveFile.export(file, temporary, format, quality, job)
                        job.check()
                        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out ->
                            temporary.inputStream().use { src -> src.copyTo(out) }
                        }
                        "تم تصدير ${format.name}"
                    } finally { temporary.delete() }
                }
            }
        }
    }

    private fun accept(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (StudioWork.busy) {
            received = intent
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        if (uri != null) importText(uri)
        else intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let { value ->
            show(0)
            if (value.length > ArabicSpeech.MAX_TEXT) status.text = "النص يتجاوز ٢٠ ألف حرف"
            else if (value.isNotBlank()) replaceText(value)
        }
    }

    private fun importText(uri: Uri) {
        val resolver = contentResolver
        val activity = java.lang.ref.WeakReference(this)
        start { context, job ->
            job.report("جاري قراءة الملف")
            require(uri.scheme == "content") { "افتح الملف من منتقي ملفات Android" }
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            val raw = requireNotNull(resolver.openInputStream(uri)).use {
                val bytes = java.io.ByteArrayOutputStream().also { buffer ->
                    val chunk = ByteArray(8192)
                    while (true) {
                        job.check()
                        val count = it.read(chunk)
                        if (count < 0) break
                        require(buffer.size() + count <= 256_000) { "الملف أكبر من الحد المدعوم" }
                        buffer.write(chunk, 0, count)
                    }
                }.toByteArray()
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            }
            val srt = name?.endsWith(".srt", true) == true || resolver.getType(uri) == "application/x-subrip" ||
                raw.contains(Regex("\\d{2}:\\d{2}:\\d{2}[,.]\\d{3}\\s*-->"))
            val data = ArabicSpeech.importText(raw, srt)
            require(data.isNotBlank() && data.length <= ArabicSpeech.MAX_TEXT) { "الملف فارغ أو يتجاوز ٢٠ ألف حرف" }
            job.check()
            val saved = context.getSharedPreferences("studio", MODE_PRIVATE)
            saved.edit().putString("text", data).apply()
            Handler(Looper.getMainLooper()).post {
                activity.get()?.takeUnless { it.isDestroyed }?.let {
                    it.show(0)
                    it.replaceText(data)
                }
            }
            "تم استيراد ${if (srt) "نص الترجمة" else "النص"}"
        }
    }

    private inner class Wave : View(this) {
        var values = FloatArray(0)
        var fraction = 0f
            set(value) { field = value; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (values.isEmpty()) return
            val mid = height / 2f
            for (i in values.indices) {
                val f = i.toFloat() / values.size
                val x = width * f + 2
                val h = (mid - dp(5)) * values[i].coerceIn(.045f, 1f)
                paint.color = if (f <= fraction) accent else 0xff789069.toInt()
                canvas.drawLine(x, mid - h, x, mid + h, paint)
            }
        }
    }
}
