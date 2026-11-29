package com.voicestudio.local

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal object WaveFile {
    private const val HEADER = 44
    fun writer(file: File, rate: Int) = file.outputStream().buffered().apply {
        val header = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(0).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(0)
        write(header.array())
    }

    fun finish(file: File) = RandomAccessFile(file, "rw").use {
        val length = it.length()
        require(length in 46..Int.MAX_VALUE.toLong()) { "حجم ملف WAV غير صالح" }
        it.seek(4)
        it.writeInt(Integer.reverseBytes((length - 8).toInt()))
        it.seek(40)
        it.writeInt(Integer.reverseBytes((length - HEADER).toInt()))
    }

    fun rate(file: File): Int = RandomAccessFile(file, "r").use {
        require(it.length() >= HEADER)
        require(it.readInt() == 0x52494646)
        it.seek(24)
        Integer.reverseBytes(it.readInt())
    }

    fun envelope(file: File): FloatArray = RandomAccessFile(file, "r").use { source ->
        val count = ((source.length() - HEADER) / 2).coerceAtLeast(1)
        FloatArray(112) { bucket ->
            var peak = 0
            val start = count * bucket / 112
            val end = count * (bucket + 1) / 112
            val step = ((end - start) / 112).coerceAtLeast(1)
            var i = start
            while (i < end) {
                source.seek(HEADER + i * 2)
                peak = maxOf(peak, abs(java.lang.Short.reverseBytes(source.readShort()).toInt()))
                i += step
            }
            peak / 32768f
        }
    }

    enum class Format(val extension: String, val mime: String) {
        WAV("wav", "audio/wav"), FLAC("flac", "audio/flac"), AAC("m4a", "audio/mp4"), MP3("mp3", "audio/mpeg")
    }

    fun export(source: File, destination: File, format: Format, quality: Int, job: StudioJob) {
        when (format) {
            Format.WAV -> source.inputStream().use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.check()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            Format.MP3 -> mp3(source, destination, quality, job)
            Format.AAC, Format.FLAC -> codec(source, destination, format, quality, job)
        }
    }

    private fun codec(source: File, destination: File, kind: Format, quality: Int, job: StudioJob) {
        val rate = rate(source)
        val flac = kind == Format.FLAC
        val mime = if (flac) MediaFormat.MIMETYPE_AUDIO_FLAC else MediaFormat.MIMETYPE_AUDIO_AAC
        val format = MediaFormat.createAudioFormat(mime, rate, 1).apply {
            if (flac) setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, if (quality == 128) 8 else 4)
            else {
                setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, quality * 1000)
            }
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: error("الجهاز لا يدعم ترميز ${kind.name} بمعدل عينات هذا النموذج")
        val encoder = MediaCodec.createByCodecName(name)
        var muxer: MediaMuxer? = null
        var track = -1
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            if (!flac) muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            source.inputStream().buffered().use { input ->
                require(input.skip(HEADER.toLong()) == HEADER.toLong())
                destination.takeIf { flac }?.outputStream()?.buffered().use { output ->
                    var frames = 0L
                    var ended = false
                    var flacHeader = false
                    val flacMagic = byteArrayOf(0x66, 0x4c, 0x61, 0x43)
                    val info = MediaCodec.BufferInfo()
                    val pcm = ByteArray(8192)
                    var lastProgress = android.os.SystemClock.elapsedRealtime()
                    while (true) {
                        job.check()
                        if (!ended) {
                            val i = encoder.dequeueInputBuffer(10_000)
                            if (i >= 0) {
                                val buffer = requireNotNull(encoder.getInputBuffer(i))
                                buffer.clear()
                                val limit = minOf(pcm.size, buffer.remaining()) and -2
                                require(limit > 0)
                                val bytes = readPcm(input, pcm, limit)
                                if (bytes > 0) buffer.put(pcm, 0, bytes)
                                ended = bytes == 0
                                encoder.queueInputBuffer(i, 0, bytes.coerceAtLeast(0), frames * 1_000_000L / rate,
                                    if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                                frames += bytes.coerceAtLeast(0) / 2
                                lastProgress = android.os.SystemClock.elapsedRealtime()
                            }
                        }
                        val index = encoder.dequeueOutputBuffer(info, 10_000)
                        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (muxer != null) {
                                track = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                            } else {
                                encoder.outputFormat.getByteBuffer("csd-0")?.duplicate()?.let { data ->
                                    val header = ByteArray(data.remaining()).also { data.get(it) }
                                    if (!flacHeader) {
                                        if (header.size == 34) {
                                            output?.write(flacMagic)
                                            output?.write(byteArrayOf(0x80.toByte(), 0, 0, 34))
                                            output?.write(header)
                                            flacHeader = true
                                        } else if (header.size >= 42 && header.copyOfRange(0, 4).contentEquals(flacMagic)) {
                                            output?.write(header)
                                            flacHeader = true
                                        }
                                    }
                                }
                            }
                        } else if (index >= 0) {
                            val buffer = requireNotNull(encoder.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            if (info.size > 0) {
                                if (flac) {
                                    val bytes = ByteArray(info.size).also { buffer.get(it) }
                                    val fullHeader = bytes.size >= 42 && bytes.copyOfRange(0, 4).contentEquals(flacMagic)
                                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                    if (!flacHeader && (config || fullHeader)) {
                                        if (!fullHeader && bytes.size == 34) {
                                            output?.write(flacMagic)
                                            output?.write(byteArrayOf(0x80.toByte(), 0, 0, 34))
                                        } else {
                                            check(fullHeader) { "رأس FLAC غير مدعوم من مرمّز الجهاز" }
                                        }
                                        output?.write(bytes)
                                        flacHeader = true
                                    } else if (!config && !fullHeader) {
                                        check(flacHeader) { "مرمّز الجهاز لم ينتج رأس FLAC" }
                                        output?.write(bytes)
                                    }
                                } else if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    check(track >= 0) { "المرمّز لم يفتح مسار الصوت" }
                                    muxer?.writeSampleData(track, buffer, info)
                                }
                            }
                            encoder.releaseOutputBuffer(index, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                            lastProgress = android.os.SystemClock.elapsedRealtime()
                        }
                        check(android.os.SystemClock.elapsedRealtime() - lastProgress < 10_000) { "ترميز الصوت توقف عن الاستجابة" }
                    }
                }
            }
            muxer?.stop()
            if (flac) writeFlacSampleCount(destination, (source.length() - HEADER) / 2)
        } finally {
            try { encoder.release() } finally { muxer?.release() }
        }
        require(destination.length() > 16) { "الملف الناتج فارغ" }
    }

    private fun writeFlacSampleCount(file: File, samples: Long) {
        require(samples in 1 until (1L shl 36))
        RandomAccessFile(file, "rw").use { stream ->
            check(stream.readInt() == 0x664c6143) { "ملف FLAC يفتقد ترويسة البث" }
            val metadata = stream.readInt()
            check(metadata and 0x7fffffff == 34) { "بيانات STREAMINFO في FLAC غير صالحة" }
            // STREAMINFO packs the sample count into the lowest 36 bits of this field.
            stream.seek(18)
            val header = stream.readLong()
            stream.seek(18)
            stream.writeLong((header and (-1L shl 36)) or samples)
        }
    }

    private fun readPcm(source: java.io.InputStream, buffer: ByteArray, limit: Int): Int {
        var offset = 0
        while (offset < limit) {
            val count = source.read(buffer, offset, limit - offset)
            if (count < 0) break
            offset += count
        }
        require(offset % 2 == 0) { "عينات WAV غير مكتملة" }
        return offset
    }

    interface Lame : Library {
        fun lame_init(): Pointer?
        fun lame_set_in_samplerate(state: Pointer, rate: Int): Int
        fun lame_set_out_samplerate(state: Pointer, rate: Int): Int
        fun lame_set_num_channels(state: Pointer, channels: Int): Int
        fun lame_set_brate(state: Pointer, kbps: Int): Int
        fun lame_set_bWriteVbrTag(state: Pointer, enable: Int): Int
        fun lame_init_params(state: Pointer): Int
        fun lame_encode_buffer(state: Pointer, left: ShortArray, right: ShortArray, frames: Int, result: ByteArray, capacity: Int): Int
        fun lame_encode_flush(state: Pointer, result: ByteArray, capacity: Int): Int
        fun lame_close(state: Pointer): Int
    }

    private fun mp3(source: File, destination: File, bitrate: Int, job: StudioJob) {
        val lame = Native.load("mp3lame", Lame::class.java)
        val handle = requireNotNull(lame.lame_init())
        val rate = rate(source)
        try {
            check(lame.lame_set_in_samplerate(handle, rate) == 0)
            val supported = listOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
            val outRate = supported.minBy { abs(it - rate) }
            check(lame.lame_set_out_samplerate(handle, outRate) == 0)
            check(lame.lame_set_num_channels(handle, 1) == 0)
            check(lame.lame_set_brate(handle, if (outRate < 16000) minOf(bitrate, 64) else bitrate) == 0)
            lame.lame_set_bWriteVbrTag(handle, 0)
            check(lame.lame_init_params(handle) >= 0) { "إعدادات MP3 غير مدعومة" }
            val input = ByteArray(8192)
            val samples = ShortArray(input.size / 2)
            val encoded = ByteArray(16000)
            source.inputStream().buffered().use { pcm ->
                require(pcm.skip(HEADER.toLong()) == HEADER.toLong())
                destination.outputStream().buffered().use { out ->
                    while (true) {
                        job.check()
                        val count = readPcm(pcm, input, input.size)
                        if (count == 0) break
                        require(count % 2 == 0)
                        for (i in 0 until count / 2) samples[i] = ((input[i * 2].toInt() and 255) or (input[i * 2 + 1].toInt() shl 8)).toShort()
                        val size = lame.lame_encode_buffer(handle, samples, samples, count / 2, encoded, encoded.size)
                        check(size >= 0) { "تعذر ترميز MP3" }
                        out.write(encoded, 0, size)
                    }
                    val size = lame.lame_encode_flush(handle, encoded, encoded.size)
                    check(size >= 0) { "تعذر إنهاء MP3" }
                    out.write(encoded, 0, size)
                }
            }
        } finally {
            lame.lame_close(handle)
        }
    }
}
