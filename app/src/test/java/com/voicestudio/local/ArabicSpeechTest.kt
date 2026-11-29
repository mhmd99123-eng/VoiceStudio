package com.voicestudio.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArabicSpeechTest {
    @Test fun importsSrtWithoutTimestampsAndKeepsDialogue() {
        val file = "\uFEFF1\r\n00:00:00,000 --> 00:00:01,130\r\n<i>هلا والله</i>\r\n\r\n2\r\n00:00:01,250 --> 00:00:02,000\r\nأول سطر\r\nثاني سطر"
        assertEquals("هلا والله\nأول سطر ثاني سطر", ArabicSpeech.importText(file, true))
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsInvalidSrt() {
        ArabicSpeech.importText("00:99 ملف", true)
    }

    @Test fun naturalLawUsesArabicNumbersAndPreservesEnglishViaDictionary() {
        val source = "موعد OpenAI الساعة ٧:٠٥، والإصدار ٢.٥."
        val lexicon = ArabicSpeech.dictionary("OpenAI=أُوبَنْ إِيه آي")
        val output = ArabicSpeech.prepare(source, lexicon, true)
        assertTrue(output.contains("أُوبَنْ إِيه آي"))
        assertTrue(output.contains("سبعة وخمسة"))
        assertTrue(output.contains("اثنين فاصلة خمسة"))
        assertFalse(output.any(Char::isDigit))
    }

    @Test fun segmentsPreserveLineBreaksAndDecimals() {
        val parts = ArabicSpeech.segments("وش صار؟\nالنتيجة ٣.٥ من عشرة. تمام!")
        assertEquals(listOf("وش صار؟", "النتيجة ٣٫٥ من عشرة.", "تمام!"), parts)
    }

    @Test fun segmentsPreserveEveryWordInLongParagraph() {
        val input = (1..400).joinToString(" ") { "كلمة$it" }
        val segments = ArabicSpeech.segments(input)
        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.length <= 190 })
        assertEquals(input, segments.joinToString(" "))
    }
}
