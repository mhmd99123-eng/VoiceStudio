package com.voicestudio.local

import java.text.Normalizer
import java.util.Locale

object ArabicSpeech {
    private const val MARKS = "ًٌٍَُِّْٰ"
    private val word = Regex("[ء-يٱ][ء-يٱًٌٍَُِّْٰ]*")
    private val words = Regex("[\\p{L}\\p{M}]+(?:[’'][\\p{L}]+)?")
    private val sentence = Regex("[^.!؟?!…\\n]+(?:[.!؟?!…]+|$)|[^.!؟?!…\\n]+(?=\\n)")
    private val stamp = Regex("^\\s*\\d{1,3}:\\d{2}:\\d{2}[,.]\\d{3}\\s*-->\\s*\\d{1,3}:\\d{2}:\\d{2}[,.]\\d{3}.*$")
    const val MAX_TEXT = 20_000
    private val localWords = mapOf(
        "هلا" to "هَلَا", "والله" to "وَاللّٰه", "وش" to "وِشْ", "شلون" to "شْلُون",
        "الحين" to "الْحِين", "بكرة" to "بُكْرَه", "أبي" to "أَبِي", "أبغى" to "أَبْغَى",
        "ترى" to "تَرَى", "اللي" to "اللِّي", "هذا" to "هَاذَا", "سالفة" to "سَالْفَه",
        "زين" to "زَيْن", "كذا" to "كَذَا", "ليه" to "لَيْه", "مرّة" to "مَرَّه",
        "يعطيك" to "يَعْطِيك", "مب" to "مُبْ", "مو" to "مُو", "بس" to "بَسّ"
    )
    private val latinWords = mapOf(
        "youtube" to "يُوتْيُوب", "shorts" to "شُورْتْس", "samsung" to "سَامْسُونْج",
        "ultra" to "أَلْتْرَا", "galaxy" to "جَالَكْسِي", "android" to "أَنْدْرُويْد",
        "wifi" to "وَاي فَاي", "voice" to "فُوَيْس", "studio" to "سْتُودْيُو",
        "ai" to "إِيه آي", "usb" to "يُو إِسْ بِي", "usb-c" to "يُو إِسْ بِي سِي",
        "apk" to "إِيه بِي كَيْ", "mp3" to "إِمْ بِي ثَلَاثَه", "4k" to "فُور كَيْ",
        "onnx" to "أُونِكْس", "s23" to "إِسْ ثَلَاثَة وَعِشْرِين"
    )
    private val latinLetters = listOf("إِيه","بِي","سِي","دِي","إِي","إِفْ","جِي","إِتْش","آي","جَيْ","كَيْ","إِلْ","إِمْ","إِنْ","أُو","بِي","كْيُو","آر","إِسْ","تِي","يُو","فِي","دَبِل يُو","إِكْس","وَاي","زِي")

    fun importText(raw: String, srt: Boolean): String {
        val clean = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        if (!srt) return clean
        var cues = 0
        val result = clean.split(Regex("\\n[ \\t]*\\n")).mapNotNull { block ->
            val lines = block.lines()
            val start = lines.indexOfFirst(stamp::matches)
            if (start < 0) return@mapNotNull null
            cues++
            lines.drop(start + 1).joinToString(" ").replace(Regex("</?(?:b|i|u|font)(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE), "").trim()
        }.filter(String::isNotEmpty).joinToString("\n")
        require(cues > 0 && result.isNotBlank()) { "ملف الترجمة فارغ أو توقيته غير صالح" }
        return result
    }

    fun segments(text: String): List<String> {
        require(text.length <= MAX_TEXT) { "الحد الأقصى للمشروع ٢٠ ألف حرف" }
        // Keep decimal punctuation in the same segment.
        val protected = text.replace(Regex("(?<=\\p{Nd})\\.(?=\\p{Nd})"), "٫")
        return sentence.findAll(protected).flatMap { match ->
            val pieces = mutableListOf<String>()
            val current = StringBuilder()
            for (part in match.value.trim().split(Regex("\\s+")).filter(String::isNotEmpty)) {
                require(part.length <= 190) { "في النص كلمة أطول من حد المحرك، قسّمها أو عدّل نطقها" }
                if (current.isNotEmpty() && current.length + part.length + 1 > 190) {
                    pieces.add(current.toString())
                    current.clear()
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(part)
            }
            if (current.isNotEmpty()) pieces.add(current.toString())
            pieces.asSequence()
        }.toList()
    }

    fun dictionary(value: String): Map<String, String> = value.lineSequence().map(String::trim)
        .filter { it.isNotEmpty() }.associate { line ->
            val sides = line.split('=', limit = 2).map(String::trim)
            require(sides.size == 2 && sides[0].isNotEmpty() &&
                sides[1].matches(Regex("[ء-يًٌٍَُِّْٰ ]{1,100}"))) { "اكتب كل مدخل بصيغة الكلمة = النطق العربي" }
            sides[0].lowercase(Locale.ROOT) to sides[1]
        }

    private val units = listOf("صفر", "واحد", "اثنين", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة", "ثمانية", "تسعة", "عشرة")
    private val tens = listOf("", "", "عشرين", "ثلاثين", "أربعين", "خمسين", "ستين", "سبعين", "ثمانين", "تسعين")
    private val hundreds = listOf("", "مية", "ميتين", "ثلاثمية", "أربعمية", "خمسمية", "ستمية", "سبعمية", "ثمانمية", "تسعمية")
    private val scales = listOf(
        1_000_000_000L to listOf("مليار", "مليارين", "مليارات"),
        1_000_000L to listOf("مليون", "مليونين", "ملايين"),
        1_000L to listOf("ألف", "ألفين", "آلاف")
    )
    private fun cardinal(value: Long): String {
        if (value <= 10) return units[value.toInt()]
        if (value == 11L) return "أحدعش"
        if (value == 12L) return "اثنعش"
        if (value < 20) return units[(value - 10).toInt()] + " عشر"
        if (value < 100) {
            val remainder = (value % 10).toInt()
            return (if (remainder > 0) units[remainder] + " و" else "") + tens[(value / 10).toInt()]
        }
        if (value < 1000) return hundreds[(value / 100).toInt()] + rest(value % 100)
        val (divisor, names) = scales.first { value >= it.first }
        val count = value / divisor
        val head = when (count) {
            1L -> names[0]
            2L -> names[1]
            in 3L..10L -> "${cardinal(count)} ${names[2]}"
            else -> "${cardinal(count)} ${names[0]}"
        }
        return head + rest(value % divisor)
    }
    private fun rest(value: Long) = if (value == 0L) "" else " و" + cardinal(value)

    fun prepare(raw: String, custom: Map<String, String>, dialect: Boolean): String {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace("ـ", "")
            .map { c -> c.digitToIntOrNull()?.digitToChar() ?: c }.joinToString("")
        val voiceWords = latinWords + custom
        val keys = voiceWords.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        var text = Regex("(?<![\\p{L}\\p{N}\\p{M}])(?:$keys)(?![\\p{L}\\p{N}\\p{M}])", RegexOption.IGNORE_CASE)
            .replace(normalized) { voiceWords.getValue(it.value.lowercase(Locale.ROOT)) }
        fun number(s: String): String = if (s.length > 12 || s.startsWith('0') && s.length > 1)
            s.map { units[it.digitToInt()] }.joinToString(" ")
        else cardinal(s.toLong())
        text = Regex("(\\d{1,4})[/-](\\d{1,2})[/-](\\d{1,4})").replace(text) { m ->
            m.groupValues.drop(1).joinToString(" / ") { number(it) }
        }.replace(Regex("(\\d{1,2}):(\\d{2})(?!\\d)")) { m ->
            number(m.groupValues[1]) + (if (m.groupValues[2] == "00") " بالضبط" else " و" + number(m.groupValues[2].trimStart('0')))
        }.replace(Regex("[0-9]+(?:[.٫][0-9]+)?")) { m ->
            val parts = m.value.split('.', '٫')
            number(parts[0]) + if (parts.size == 2) " فاصلة " + parts[1].map { number(it.toString()) }.joinToString(" ") else ""
        }
        text = words.replace(text) { m ->
            val token = m.value
            if (token.all { it.lowercaseChar() in 'a'..'z' || it in "'’" }) {
                token.lowercase(Locale.ROOT).filter { it in 'a'..'z' }.map { latinLetters[it - 'a'] }.joinToString(" ")
            } else if (dialect) localWords[token] ?: token else token
        }.replace("%", " بالمئة").replace("٪", " بالمئة")
        require(word.containsMatchIn(text)) { "المقطع لا يحتوي على كلمات قابلة للنطق" }
        return text
    }
}
