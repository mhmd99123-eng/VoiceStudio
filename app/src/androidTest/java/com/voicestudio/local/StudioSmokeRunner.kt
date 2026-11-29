package com.voicestudio.local

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** Runs against Android codecs and the same offline model used by the studio. */
class StudioSmokeRunner : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            runSmoke()
            result.putString("stream", "\nVOICE_STUDIO_SMOKE_PASS\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "\nVOICE_STUDIO_SMOKE_FAILED\n" + failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun runSmoke() {
        val context = targetContext
        val voice = VoiceModels.voices.first()
        val models = File(context.filesDir, "models")
        val job = StudioJob {}
        val corrupted = runCatching {
            ByteArrayInputStream(ByteArray(64)).use { VoiceModels.install(models, voice, job, it) }
        }
        check(corrupted.isFailure && !VoiceModels.ready(models, voice)) { "Corrupt import became playable" }
        File(context.cacheDir, "smoke-input.onnx").inputStream().use {
            VoiceModels.install(models, voice, job, it)
        }
        check(VoiceModels.ready(models, voice))

        val text = "هلا والله، قد فكرت وش يصير لو اختفت الأزرار من جوالك؟ خلّني أقول لك السالفة."
        val segments = ArabicSpeech.segments(text)
        check(segments.size == 2)
        Synthesis(context).use { engine ->
            val (first, metrics) = engine.render(voice, segments, SpeechSettings(), job, benchmark = true)
            check(metrics.rate == 24_000 && metrics.seconds > 1 && metrics.seconds < 30)
            check(metrics.sampledPss > 0 && metrics.first <= metrics.elapsed)
            check(WaveFile.envelope(first).any { it > .10f })
            val (faster, _) = engine.render(voice, segments, SpeechSettings(speed = 1.3f, pitch = 2f), job)
            check(faster.length() < first.length()) { "Speed control did not shorten the wave" }
            val cancelled = StudioJob {}.apply { cancel() }
            check(runCatching { engine.render(voice, segments, SpeechSettings(), cancelled) }.exceptionOrNull()
                is CancellationException)
            for (format in WaveFile.Format.entries) {
                val file = File(context.cacheDir, "smoke.${format.extension}")
                WaveFile.export(first, file, format, 96, job)
                check(file.length() > 100) { "Empty ${format.name} export" }
                if (format == WaveFile.Format.FLAC) {
                    val header = ByteArray(4)
                    file.inputStream().use { check(it.read(header) == 4) }
                    check(header.contentEquals("fLaC".toByteArray())) { "Missing FLAC stream metadata" }
                }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    check(extractor.trackCount == 1) { "Invalid ${format.name} track count" }
                    val track = extractor.getTrackFormat(0)
                    check(track.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 24_000) { "Unexpected sample rate in ${format.name}" }
                    check(track.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1) { "Unexpected channels in ${format.name}" }
                    if (track.containsKey(MediaFormat.KEY_DURATION)) {
                        val seconds = track.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
                        check(abs(seconds - metrics.seconds) < .45) { "Duration mismatch in ${format.name}: $seconds" }
                    }
                    extractor.selectTrack(0)
                    check(extractor.readSampleData(java.nio.ByteBuffer.allocate(64 * 1024), 0) > 0) { "No audio in ${format.name}" }
                } finally {
                    extractor.release()
                    file.delete()
                }
            }
            first.delete()
            faster.delete()
        }

        val app = startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        tap("النماذج")
        find("مثبّت", partial = true)
        tap("الاستوديو")
        tap("توليد التعليق")
        find("ثانية صوت", partial = true, timeout = 80_000)
        tap("السجل")
        find("Tiny Voca · صوت سعودي رجالي")
        val generated = File(context.filesDir, "history").listFiles().orEmpty().filter { it.extension == "wav" }
        check(generated.size == 1 && WaveFile.rate(generated.single()) == 24_000)
        runOnMainSync { app.finish() }
    }

    private fun tap(text: String) {
        val node = find(text)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot click $text" }
    }

    private fun find(text: String, partial: Boolean = false, timeout: Long = 15_000): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            val root = uiAutomation.rootInActiveWindow
            val candidates = root?.findAccessibilityNodeInfosByText(text).orEmpty()
            candidates.firstOrNull {
                val label = it.text?.toString()
                if (partial) label?.contains(text) == true else label == text
            }?.let { return it }
            SystemClock.sleep(250)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Missing UI text: $text")
    }
}
