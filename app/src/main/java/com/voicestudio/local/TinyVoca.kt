package com.voicestudio.local

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.res.AssetManager
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs

internal class TinyVoca(private val assets: AssetManager, file: File, threads: Int) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private fun assetJson(name: String) = JSONObject(assets.open(name).bufferedReader().use { it.readText() })

    private val symbols = assetJson("tiny.json").getJSONArray("symbols").let { a ->
        (0 until a.length()).associateBy { a.getString(it) }
    }
    private val voice = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        environment.createSession(file.path, options)
    }
    private var vowels: OrtSession? = null
    private val inputMap by lazy { assetJson("input_id_map.json") }
    private val hintMap by lazy { assetJson("hint_id_map.json") }
    private val targetMap by lazy {
        val json = assetJson("target_id_map.json")
        json.keys().asSequence().associateBy { json.getInt(it) }
    }

    override fun close() {
        try { vowels?.close() } finally { voice.close() }
    }

    private fun ids(data: LongArray, matrix: Boolean = false) = OnnxTensor.createTensor(
        environment, LongBuffer.wrap(data), if (matrix) longArrayOf(1, data.size.toLong()) else longArrayOf(data.size.toLong())
    )

    private fun single(value: Float) = OnnxTensor.createTensor(environment, FloatBuffer.wrap(floatArrayOf(value)), longArrayOf(1))

    private fun <T> run(session: OrtSession, job: StudioJob, tensors: MutableMap<String, OnnxTensor>,
                        inputs: MutableMap<String, OnnxTensor>.() -> Unit, output: (OrtSession.Result) -> T): T {
        return try {
            tensors.inputs()
            OrtSession.RunOptions().use { options ->
                val termination = { runCatching { options.setTerminate(true) }; Unit }
                job.onCancel = termination
                try {
                    job.check()
                    session.run(tensors, options).use(output)
                } finally {
                    job.onCancel = null
                }
            }
        } finally {
            tensors.values.forEach(OnnxTensor::close)
        }
    }

    private fun shapeText(text: String, job: StudioJob): String {
        val session = vowels ?: OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            environment.createSession(assets.open("tashkeel.onnx").use { it.readBytes() }, options)
        }.also { vowels = it }
        val letters = parseLetters(text)
        val chars = LongArray(letters.size) { i -> inputMap.optLong(letters[i].base.toString(), 1) }
        val hints = LongArray(letters.size) { i -> hintMap.optLong(letters[i].marks, 1) }
        val predictions = run(session, job, linkedMapOf(), {
            put("char_inputs", ids(chars, true))
            put("diac_inputs", ids(hints, true))
            put("input_lengths", ids(longArrayOf(chars.size.toLong())))
        }) { out ->
            val buffer = (out[0] as OnnxTensor).byteBuffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
        require(predictions.size == letters.size) { "مخرجات التشكيل غير متوافقة" }
        return letters.mapIndexed { i, letter ->
            val predicted = targetMap[predictions[i].toInt() and 255].orEmpty()
            val marks = when {
                letter.base !in 'ء'..'ي' -> ""
                letter.marks.isNotEmpty() -> letter.marks
                else -> predicted.filter { it in MARKS }
            }
            letter.base + marks
        }.joinToString("")
    }

    fun speak(text: String, settings: SpeechSettings, job: StudioJob): FloatArray {
        val prepared = text.replace('ٱ', 'ا')
        val shaped = if (settings.diacritize) shapeText(prepared, job) else prepared
        val (tokens, stress) = phones(shaped, settings.dialect)
        require(tokens.size in 3..512) { "المقطع طويل أو ما فيه كلمات قابلة للنطق" }
        return run(voice, job, linkedMapOf(), {
            put("tokens", ids(tokens, true))
            put("stress", ids(stress, true))
            put("voice", ids(longArrayOf(0)))
            put("speed", single(settings.speed))
            put("pitch_shift", single(settings.pitch))
            put("pitch_range", single(1f))
        }) { out ->
            val buffer = (out[0] as OnnxTensor).floatBuffer
            val duration = (out[1] as OnnxTensor).longBuffer
            var frames = 0L
            while (duration.hasRemaining()) frames += duration.get()
            require(frames < 3000) { "المقطع يتجاوز مدة النموذج، قسّمه أو ارفع سرعة الإلقاء" }
            FloatArray(buffer.remaining()).also { result ->
                buffer.get(result)
                require(result.isNotEmpty() && result.all(Float::isFinite) && result.any { abs(it) > .0001f }) {
                    "النموذج لم ينتج صوتًا صالحًا"
                }
            }
        }
    }

    private fun phones(text: String, colloquial: Boolean): Pair<LongArray, LongArray> {
        val tokens = mutableListOf(1L)
        val stress = mutableListOf(0L)
        val terms = Regex("[ء-ي][ء-يًٌٍَُِّْٰ]*|[،,.؟?!:؛;…]").findAll(text).map { it.value }.toList()
        var previousWord = false
        for ((index, term) in terms.withIndex()) {
            val punctuation = punct[term] ?: term
            if (punctuation in symbols && punctuation.length == 1) {
                if (tokens.last() !in 5L..11L) {
                    tokens.add(symbols.getValue(punctuation).toLong())
                    stress.add(0)
                }
                previousWord = false
                continue
            }
            val nextWord = terms.getOrNull(index + 1)?.firstOrNull()?.let { it in 'ء'..'ي' } == true
            val spoken = wordPhones(term, !previousWord, colloquial || !nextWord)
            if (spoken.isEmpty()) continue
            if (previousWord) {
                tokens.add(3)
                stress.add(0)
            }
            val stressed = stressIndex(spoken)
            spoken.forEachIndexed { i, p ->
                tokens.add(symbols.getValue(p).toLong())
                stress.add(if (i == stressed) 1 else 0)
            }
            previousWord = true
        }
        tokens.add(2)
        stress.add(0)
        return tokens.toLongArray() to stress.toLongArray()
    }

    private fun wordPhones(word: String, initial: Boolean, pausal: Boolean): List<String> {
        val letters = parseLetters(word)
        val bare = letters.joinToString("") { it.base.toString() }
        if (bare == "الله") return (if (initial) listOf("ʔ", "a") else emptyList()) + listOf("lˤ", "lˤ", "ɑː", "h")
        if (bare == "والله") return listOf("w", "a", "lˤ", "lˤ", "ɑː", "h")
        val output = mutableListOf<String>()
        var start = 0
        val prefix = bare.length > 3 && bare[0] in "وفبك" && bare.substring(1).startsWith("ال")
        if (prefix) {
            output += consonants.getValue(bare[0])
            output += shortVowels[letters[0].marks.firstOrNull()] ?: if (bare[0] == 'ب') "i" else "a"
            start = 1
        }
        if (bare.startsWith("ال", start) && letters.size > start + 2) {
            if (initial && !prefix) output += listOf("ʔ", "a")
            val next = letters[start + 2]
            if (next.base in sunLetters) {
                if ('ّ' !in next.marks) next.marks += 'ّ'
            } else output += "l"
            start += 2
        } else if (start == 0 && letters.firstOrNull()?.base == 'ا') {
            if (initial) output += listOf("ʔ", shortVowels[letters[0].marks.firstOrNull()] ?: "i")
            start++
        }
        for (i in start until letters.size) {
            val (c, marks) = letters[i]
            val last = i == letters.lastIndex
            val short = marks.firstNotNullOfOrNull { shortVowels[it] }
            val prev = output.lastOrNull()
            when (c) {
                'آ' -> { output += listOf("ʔ", "aː"); continue }
                'ا', 'ى' -> {
                    if (prev == "a") output[output.lastIndex] = "aː"
                    else if (!(last && letters.getOrNull(i - 1)?.base == 'و' && c == 'ا')) output += "aː"
                    continue
                }
                'و', 'ي' -> if (short == null && 'ّ' !in marks && marks.none { it in "ًٌٍ" }) {
                    val vowel = if (c == 'و') "u" else "i"
                    if (vowel == prev) {
                        output[output.lastIndex] = "${vowel}ː"
                        continue
                    }
                    if (i > start && prev !in vowelsSet && marks.isEmpty()) {
                        output += "${vowel}ː"
                        continue
                    }
                }
                'ة' -> if (pausal) continue
            }
            val phone = consonants[c] ?: continue
            output += phone
            if ('ّ' in marks) output += phone
            if ('ٰ' in marks && letters.getOrNull(i + 1)?.base != 'ا') output += "aː"
            val caseVowel = marks.firstNotNullOfOrNull { tanween[it] }
            if (caseVowel != null) {
                if (!pausal) output += listOf(caseVowel, "n")
            } else if (short != null && !(last && pausal)) output += short
            else if (marks.isEmpty() && c in "أإ" && !last && letters[i + 1].base !in "اوي") output += if (c == 'إ') "i" else "a"
        }
        return output.mapIndexed { i, phone ->
            val before = output.getOrNull(i - 1)
            val after = output.getOrNull(i + 1)
            if (phone in listOf("a", "aː") && (before in backedAfter || after in emphatic)) {
                if (phone == "a") "ɑ" else "ɑː"
            } else phone
        }
    }

    private fun stressIndex(phones: List<String>): Int {
        val v = phones.indices.filter { phones[it] in vowelsSet }
        if (v.size < 2) return v.firstOrNull() ?: -1
        val last = v.last()
        val lastWeight = (if (phones[last].endsWith("ː")) 2 else 1) + phones.lastIndex - last
        if (lastWeight >= 3) return last
        val penultimate = v[v.lastIndex - 1]
        if (v.size == 2 || phones[penultimate].endsWith("ː") || last - penultimate > 2) return penultimate
        return v[v.lastIndex - 2]
    }

    private data class Letter(val base: Char, var marks: String = "")
    private fun parseLetters(text: String): List<Letter> {
        val letters = mutableListOf<Letter>()
        for (c in text) {
            if (c in MARKS) letters.lastOrNull()?.let { it.marks += c }
            else letters += Letter(c)
        }
        return letters
    }

    companion object {
        private const val MARKS = "ًٌٍَُِّْٰ"
        private const val sunLetters = "تثدذرزسشصضطظلن"
        private val shortVowels = mapOf('َ' to "a", 'ُ' to "u", 'ِ' to "i")
        private val tanween = mapOf('ً' to "a", 'ٌ' to "u", 'ٍ' to "i")
        private val punct = mapOf("،" to ",", "؟" to "?", "؛" to ";")
        private val emphatic = setOf("sˤ", "dˤ", "tˤ", "ðˤ", "q", "lˤ")
        private val backedAfter = emphatic + setOf("x", "ɣ", "r")
        private val vowelsSet = setOf("a", "i", "u", "aː", "iː", "uː", "ɑ", "ɑː")
        private val consonants = "ء أ إ ؤ ئ ب ت ث ج ح خ د ذ ر ز س ش ص ض ط ظ ع غ ف ق ك ل م ن ه و ي ة"
            .split(' ').map { it.single() }.zip("ʔ ʔ ʔ ʔ ʔ b t θ dʒ ħ x d ð r z s ʃ sˤ dˤ tˤ ðˤ ʕ ɣ f q k l m n h w j t".split(' ')).toMap()
    }
}
