package com.voicestudio.local

import java.io.File
import java.net.URL
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

data class Voice(val title: String, val key: String) {
    val archive get() = "vits-piper-" + key
    val url get() = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" + archive + ".tar.bz2"
}
object VoiceModels {
    val voices = listOf(Voice("Miro · رجالي تجريبي", "ar_JO-SA_miro-high"), Voice("Dii · نسائي تجريبي", "ar_JO-SA_dii-high"))
    fun ready(root: File, voice: Voice): Boolean {
        val dir = File(root, voice.archive)
        return File(dir, voice.key + ".onnx").isFile && File(dir, "tokens.txt").isFile && File(dir, "espeak-ng-data").isDirectory
    }
    fun install(root: File, voice: Voice, progress: (String) -> Unit) {
        if (ready(root, voice)) return
        root.mkdirs()
        val temp = File(root, ".download-" + voice.archive)
        temp.deleteRecursively()
        temp.mkdirs()
        val connection = URL(voice.url).openConnection().apply {
            connectTimeout = 30000; readTimeout = 60000
        }
        try {
            progress("جاري تحميل النموذج وفك ضغطه")
            val base = temp.canonicalFile
            var total = 0L
            connection.getInputStream().buffered().use { raw ->
                TarArchiveInputStream(BZip2CompressorInputStream(raw)).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        if (!entry.isFile && !entry.isDirectory) continue
                        val dest = File(base, entry.name).canonicalFile
                        require(dest.path.startsWith(base.path + File.separator)) { "Unsafe model path" }
                        if (entry.isDirectory) dest.mkdirs() else {
                            total += entry.size
                            require(total in 0..600_000_000L) { "Model exceeds limit" }
                            dest.parentFile?.mkdirs()
                            dest.outputStream().buffered().use { tar.copyTo(it) }
                        }
                    }
                }
            }
            require(ready(temp, voice)) { "ملفات النموذج غير مكتملة" }
            val finalDir = File(root, voice.archive)
            finalDir.deleteRecursively()
            check(File(temp, voice.archive).renameTo(finalDir)) { "تعذر تثبيت النموذج" }
        } finally {
            temp.deleteRecursively()
            (connection as? java.net.HttpURLConnection)?.disconnect()
        }
    }
}
