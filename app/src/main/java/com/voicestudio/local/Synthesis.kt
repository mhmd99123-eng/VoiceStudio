package com.voicestudio.local

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class Measurement(val elapsed: Long, val first: Long, val seconds: Double, val sampledPss: Int, val rate: Int)

internal class Synthesis(private val context: Context) : AutoCloseable {
    private var key: String? = null
    private var tiny: TinyVoca? = null
    private var sherpa: OfflineTts? = null
    private val modelRoot = File(context.filesDir, "models")
    private val chunks = File(context.cacheDir, "segments")
    private val history = File(context.filesDir, "history")

    override fun close() {
        try { tiny?.close() } finally {
            try { sherpa?.release() } finally {
                tiny = null
                sherpa = null
                key = null
            }
        }
    }

    private fun load(voice: Voice) {
        if (key == voice.key) return
        close()
        val model = VoiceModels.model(modelRoot, voice)
        if (voice.tiny) tiny = TinyVoca(context.assets, model, 3)
        else sherpa = OfflineTts(config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(model = model.path,
                    tokens = File(model.parentFile, "tokens.txt").path,
                    dataDir = File(model.parentFile, "espeak-ng-data").path),
                numThreads = 3, provider = "cpu"
            ),
            maxNumSentences = 1
        ))
        key = voice.key
    }

    fun render(voice: Voice, segments: List<String>, options: SpeechSettings, job: StudioJob,
               regenerate: Int? = null, benchmark: Boolean = false): Pair<File, Measurement> {
        require(VoiceModels.ready(modelRoot, voice)) { "ثبّت النموذج من تبويب النماذج" }
        require(segments.isNotEmpty()) { "اكتب نصًا قابلًا للنطق" }
        val started = SystemClock.elapsedRealtime()
        if (benchmark) close()
        load(voice)
        val dictionary = ArabicSpeech.dictionary(options.dictionary)
        history.mkdirs()
        chunks.mkdirs()
        val rate = if (voice.tiny) 24_000 else requireNotNull(sherpa).sampleRate()
        require(rate in 8000..96000)
        val name = "${voice.key}--${System.currentTimeMillis()}--${UUID.randomUUID().toString().take(8)}"
        val temporary = File(history, "$name.tmp")
        val output = File(history, "$name.wav")
        var first = 0L
        var pss = 0
        try {
            var frames = 0L
            WaveFile.writer(temporary, rate).use { stream ->
                for ((index, segment) in segments.withIndex()) {
                    context.coolEnough(job)
                    job.check()
                    job.report("${voice.title} · المقطع ${index + 1} من ${segments.size}")
                    val prepared = ArabicSpeech.prepare(segment, dictionary, options.dialect)
                    val hash = hash(listOf("0.2.0", voice.sha256, prepared, options.speed, options.pitch,
                        options.dialect, options.diacritize, options.trim, options.normalize).joinToString("\u0000"))
                    val cached = File(chunks, "$hash.pcm")
                    val data = if (!benchmark && regenerate != index && cached.isFile && cached.length() in 2..(rate * 70L)) {
                        cached.setLastModified(System.currentTimeMillis())
                        cached.readBytes()
                    } else {
                        val samples = if (voice.tiny) requireNotNull(tiny).speak(prepared, options, job)
                            else requireNotNull(sherpa).generate(prepared, 0, options.speed).samples
                        job.check()
                        val pcm = encode(samples, rate, options)
                        if (!benchmark) {
                            val temp = File(chunks, "$hash.tmp")
                            try {
                                temp.writeBytes(pcm)
                                check(temp.renameTo(cached)) { "تعذر حفظ المقطع" }
                            } finally {
                                temp.delete()
                            }
                        }
                        pcm
                    }
                    stream.write(data)
                    frames += data.size / 2
                    if (index != segments.lastIndex) {
                        val silence = rate * options.pause / 1000
                        stream.write(ByteArray(silence * 2))
                        frames += silence
                    }
                    if (index == 0) first = SystemClock.elapsedRealtime() - started
                    if (benchmark) pss = maxOf(pss, Debug.getPss().toInt())
                }
            }
            WaveFile.finish(temporary)
            job.check()
            check(temporary.renameTo(output)) { "تعذر حفظ الصوت" }
            trimCache()
            return output to Measurement(SystemClock.elapsedRealtime() - started, first, frames.toDouble() / rate, pss, rate)
        } finally {
            temporary.delete()
        }
    }

    private fun trimCache() {
        var used = 0L
        for (file in chunks.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            used += file.length()
            if (used > 96L * 1024 * 1024 || file.extension == "tmp") file.delete()
        }
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun encode(samples: FloatArray, rate: Int, options: SpeechSettings): ByteArray {
        val peak = samples.maxOfOrNull { abs(it) } ?: 0f
        require(peak.isFinite() && peak > .0001f) { "الصوت الناتج صامت أو تالف" }
        val threshold = maxOf(.0025f, .012f * peak)
        val pad = rate / 30
        val start = if (options.trim) (samples.indexOfFirst { abs(it) >= threshold } - pad).coerceAtLeast(0) else 0
        val end = if (options.trim) (samples.indexOfLast { abs(it) >= threshold } + pad + 1).coerceAtMost(samples.size) else samples.size
        require(end > start)
        val gain = minOf(if (options.normalize) 3f else 1f, .89f / peak)
        val fade = minOf(rate / 200, (end - start) / 2).coerceAtLeast(1)
        val bytes = ByteArray((end - start) * 2)
        for (i in start until end) {
            val edge = minOf(i - start, end - 1 - i, fade).toFloat() / fade
            val sample = (samples[i] * edge * gain * 32767).roundToInt().coerceIn(-32768, 32767)
            val offset = (i - start) * 2
            bytes[offset] = sample.toByte()
            bytes[offset + 1] = (sample shr 8).toByte()
        }
        return bytes
    }
}
