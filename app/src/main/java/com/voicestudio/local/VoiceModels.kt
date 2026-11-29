package com.voicestudio.local

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

data class Voice(val title: String, val key: String, val bytes: Long, val sha256: String) {
    val tiny get() = key == "tiny-saudi"
    val archive get() = if (tiny) key else "vits-piper-$key"
    val source get() = if (tiny) "https://huggingface.co/Messam174/tiny-voca-arabic-TTS-saudi"
        else "https://huggingface.co/Phoonnx/phoonnx_${if (key.contains("miro")) "ar_miro" else "ar_dii"}_espeak"
    val url get() = if (tiny) "$source/resolve/6ec34ec160c4c1d9aed056ea3bcbaaeabb570312/onnx/model.onnx"
        else "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$archive.tar.bz2"
    val license get() = if (tiny) "Apache 2.0 · حقوق التسجيل الأصلي تحتاج تحققًا للنشر التجاري"
        else "CC BY-NC-ND 4.0 · تقييم شخصي غير تجاري"
    val description get() = if (tiny) "عربي سعودي · رجل · ONNX CPU FP32 · 24 kHz"
        else "عربي · JO/SA بحسب الناشر · Sherpa-ONNX CPU FP32"
}

object VoiceModels {
    val voices = listOf(
        Voice("Tiny Voca · صوت سعودي رجالي", "tiny-saudi", 21_358_121, "e9bee7ebe5ef07b7488e58fd201da6ba9c810c1f36262920066a0d128ea564fb"),
        Voice("Miro · صوت رجالي للتقييم", "ar_JO-SA_miro-high", 66_907_333, "2933174b5ca4e4d12690c3970e1c4a3828e9edf3df85b4cff189c34b1519866a"),
        Voice("Dii · صوت نسائي للتقييم", "ar_JO-SA_dii-high", 66_982_233, "9098ae5b3785a5f0fd3edd1ba5f8bd4d212915bd5a1bcd08cc012a4c818103ba")
    )

    fun model(root: File, voice: Voice) = File(File(root, voice.archive), if (voice.tiny) "model.onnx" else "${voice.key}.onnx")

    fun ready(root: File, voice: Voice): Boolean {
        if (voice.tiny) return model(root, voice).length() == voice.bytes
        val dir = File(root, voice.archive)
        return model(root, voice).length() > 0 && File(dir, "tokens.txt").length() > 0 &&
            File(dir, "espeak-ng-data").isDirectory
    }

    fun remove(root: File, voice: Voice) {
        check(File(root, voice.archive).deleteRecursively()) { "تعذر حذف النموذج" }
        File(root, ".${voice.key}.part").delete()
    }

    fun install(root: File, voice: Voice, job: StudioJob, input: InputStream? = null) {
        root.mkdirs()
        val part = File(root, ".${voice.key}.part")
        val payload = if (input == null) part else File(root, ".${voice.key}.import")
        try {
            if (input != null) payload.outputStream().buffered().use { copy(input, it, voice.bytes, 0, job) }
            else download(voice, part, job)
            require(payload.length() == voice.bytes && digest(payload, job) == voice.sha256) {
                payload.delete()
                "الملف تالف أو بصمته لا تطابق إصدار النموذج"
            }
            job.check()
            if (voice.tiny) {
                val destination = model(root, voice)
                destination.parentFile?.mkdirs()
                check(payload.renameTo(destination)) { "تعذر تثبيت النموذج" }
            } else {
                unpack(root, voice, payload, job)
                payload.delete()
            }
        } finally {
            if (input != null) payload.delete()
        }
    }

    private fun download(voice: Voice, part: File, job: StudioJob) {
        if (part.length() == voice.bytes) return
        if (part.length() > voice.bytes) part.delete()
        val offset = part.length()
        val connection = (URL(voice.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        val abort = { connection.disconnect() }
        job.onCancel = abort
        try {
            job.check()
            val code = connection.responseCode
            require(code == 200 || code == 206) { "مصدر النموذج رد برمز $code" }
            val contentRange = connection.getHeaderField("Content-Range")
            if (code == 206) require(contentRange == "bytes $offset-${voice.bytes - 1}/${voice.bytes}") {
                part.delete()
                "مدى التنزيل لا يطابق الملف، أعد التحميل"
            }
            val start = if (code == 206) offset else 0L
            connection.inputStream.buffered().use { input ->
                part.outputStream(start > 0).use { copy(input, it, voice.bytes, start, job) }
            }
        } finally {
            job.onCancel = null
            connection.disconnect()
        }
    }

    private fun File.outputStream(append: Boolean) = java.io.FileOutputStream(this, append).buffered()

    private fun copy(input: InputStream, output: java.io.OutputStream, size: Long, start: Long, job: StudioJob) {
        val buffer = ByteArray(64 * 1024)
        var total = start
        var shown = -1L
        while (true) {
            job.check()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= size) { "حجم الملف أكبر من الحجم المنشور" }
            output.write(buffer, 0, count)
            val percent = total * 100 / size
            if (percent != shown) {
                shown = percent
                job.report("نقل النموذج · $percent٪")
            }
        }
        check(total == size) { "توقف النقل، يمكنك استئنافه" }
    }

    private fun digest(file: File, job: StudioJob): String {
        job.report("التحقق من SHA-256")
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                job.check()
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 255) }
    }

    private fun unpack(root: File, voice: Voice, payload: File, job: StudioJob) {
        val temp = File(root, ".extract-${voice.key}")
        temp.deleteRecursively()
        temp.mkdirs()
        job.report("فك ضغط النموذج")
        try {
            var total = 0L
            TarArchiveInputStream(BZip2CompressorInputStream(payload.inputStream().buffered())).use { tar ->
                while (true) {
                    job.check()
                    val entry = tar.nextEntry ?: break
                    if (!entry.isDirectory && (!entry.isFile || entry.isLink || entry.isSymbolicLink)) continue
                    val dest = File(temp, entry.name).canonicalFile
                    require(dest.path.startsWith(temp.canonicalPath + File.separator)) { "مسار نموذج غير صالح" }
                    if (entry.isDirectory) {
                        dest.mkdirs()
                    } else {
                        total += entry.size
                        require(total in 0..300_000_000L) { "حجم النموذج يتجاوز الحد" }
                        dest.parentFile?.mkdirs()
                        dest.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                job.check()
                                val count = tar.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
            }
            require(ready(temp, voice)) { "ملفات النموذج غير مكتملة" }
            val destination = File(root, voice.archive)
            // The verified catalog is immutable. A working installation of the same revision can be reused.
            if (!ready(root, voice)) {
                destination.deleteRecursively()
                check(File(temp, voice.archive).renameTo(destination)) { "تعذر تثبيت النموذج" }
            }
        } finally {
            temp.deleteRecursively()
        }
    }
}
