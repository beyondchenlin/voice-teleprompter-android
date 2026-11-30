package com.olerast.suflyor

import com.olerast.suflyor.doc.Paragraph
import com.olerast.suflyor.doc.ScriptDocument
import com.olerast.suflyor.script.ChineseNorm
import com.olerast.suflyor.script.ScriptLayout
import com.olerast.suflyor.script.SpeechLang
import com.olerast.suflyor.script.biasWords
import com.olerast.suflyor.track.ScriptTracker
import org.junit.Assert.*
import org.junit.Test

/** The Chinese extension must share the multilingual model without changing its original display coordinates. */
class ChineseIntegrationTest {
    private fun doc(text: String) = ScriptDocument("", "test", listOf(Paragraph(text)))
    private fun model(text: String, phrase: Boolean = false, length: Int = 14) =
        ScriptLayout.build(doc(text), phrase, length, SpeechLang.ZH)

    @Test fun allUpstreamLanguagesStillHaveRulesAndRoundTripByCode() {
        assertEquals(listOf("ru", "en", "tr", "pt", "es", "de", "fr", "it", "nl", "sv", "he", "ar", "ko", "zh"),
            SpeechLang.entries.map { it.code })
        for (lang in SpeechLang.entries) assertEquals(lang, SpeechLang.fromCode(lang.code))
        assertEquals(1.7f, SpeechLang.ZH.unitsPerWord, 0f)
        assertEquals(3f, SpeechLang.KO.unitsPerWord, 0f)
    }

    @Test fun supplementaryCharactersAndChineseStageDirectionsDoNotConfuseLanguageDetection() {
        assertEquals(SpeechLang.ZH, SpeechLang.detect(doc("𠀀𠀁")))
        assertEquals(SpeechLang.EN, SpeechLang.detect(doc("［中文舞台说明中文舞台说明］Hello everyone")))
        assertEquals(SpeechLang.RU, SpeechLang.detect(doc("")))
    }

    @Test fun phraseLineBreaksDoNotChangeContextualNumberReadings() {
        val source = "编号2026，时长3:20，比例3:20。"
        val plain = model(source)
        for (length in 1..14) {
            val split = model(source, true, length)
            assertEquals(source, split.displayText.replace("\n", ""))
            assertEquals("length $length", plain.tokens.map { it.norm }, split.tokens.map { it.norm })
            assertEquals(plain.spokenWords, split.spokenWords)
        }
    }

    @Test fun phraseBreaksPreserveEmphasisNotesAndSurrogatePairs() {
        val source = "𠀀中，温度３６．５℃。[停顿25℃]湿度25%请继续。"
        val original = Paragraph(source, emphasis = listOf(0..1, 5..10))
        val split = ScriptLayout.build(ScriptDocument("", "test", listOf(original)), true, 3, SpeechLang.ZH)
        assertEquals(source, split.displayText.replace("\n", ""))
        for ((before, after) in original.emphasis.zip(split.emphasis)) {
            assertEquals(source.substring(before), split.displayText.substring(after).replace("\n", ""))
        }
        assertEquals("𠀀", split.displayText.substring(split.tokens.first().start, split.tokens.first().end))
        assertFalse(split.displayText.substringAfter('[').substringBefore(']').contains('\n'))
        assertTrue(split.tokens.filter { !it.spoken }.any { it.norm == "二十五摄氏度" })
    }

    @Test fun disablingCommandsReadsTheirWordsAsOrdinaryManuscript() {
        val text = "今天演示好的重新开始随后继续说明"
        val m = model(text)
        val tracker = ScriptTracker(m.tokens, m.lang, voiceCommandsEnabled = false)
        for (end in 1..text.length) {
            val result = tracker.onTranscript(text.take(end), false, end * 100L)
            assertFalse(result.reason.startsWith("restart"))
        }
        assertEquals(m.spokenTokens, tracker.onTranscript(text, true, 5000).position)
    }

    @Test fun legacyWakeWordsAreOrdinaryManuscriptEvenWithCommandsEnabled() {
        for (wake in listOf("欧了", "欧乐", "欧勒", "哦了", "噢了")) {
            val text = "今天演示${wake}重新开始随后继续说明"
            val m = model(text)
            val tracker = ScriptTracker(m.tokens, m.lang, voiceCommandsEnabled = true)
            for (end in 1..text.length) {
                val result = tracker.onTranscript(text.take(end), false, end * 100L)
                assertFalse(wake, result.reason.startsWith("restart"))
            }
            assertEquals(wake, m.spokenTokens, tracker.onTranscript(text, true, 5000).position)
        }
    }

    @Test fun changingTheCommandSettingClearsAnUnfinishedWakePhrase() {
        val m = model("今天我们介绍手机拍摄的方法")
        val t = ScriptTracker(m.tokens, m.lang)
        t.reset(t.size)
        t.onTranscript("好的", true, 100)
        t.setVoiceCommandsEnabled(false)
        t.setVoiceCommandsEnabled(true)
        assertEquals(t.size, t.onTranscript("重新开始", true, 500).position)
        assertEquals(0, t.onTranscript("好的重新开始", true, 700).position)
    }

    @Test fun aDifferentObservationConfirmsRetakesWithoutATimer() {
        val first = "今天我们介绍手机拍摄的方法"
        val second = "随后请看镜头并保持自然语速"
        val m = model(first + second)
        val t = ScriptTracker(m.tokens, m.lang)
        t.onTranscript(first, true, 100)
        t.onTranscript(second, true, 200)
        assertEquals(t.size, t.onTranscript(first.take(5), false, 300).position)
        assertEquals(6, t.onTranscript(first.take(6), false, 400).position)
        assertEquals(first.length, t.onTranscript(first, true, 500).position)
    }

    @Test fun resettingAtAnInteractionBoundaryCancelsPendingRetakesAndCommands() {
        val m = model("今天我们介绍手机拍摄的方法随后请看镜头并保持自然语速")
        val t = ScriptTracker(m.tokens, m.lang)
        t.reset(t.size)
        t.onTranscript("今天我们", false, 100)
        t.reset(t.position)
        assertNull(t.confirmRetake(1000))
        t.onTranscript("好的", true, 1100)
        t.reset(t.position)
        assertEquals(t.size, t.onTranscript("重新开始", true, 1200).position)
    }

    @Test fun phraseHotwordsAreBoundedAndExcludeNotesForeignWordsAndPunctuation() {
        val m = model("中文提词器[请微笑]离线识别 Android。温度25℃。")
        val phrases = m.biasWords()
        assertTrue(phrases.containsAll(listOf("中文", "中文提词", "离线识别")))
        assertTrue(phrases.all { ChineseNorm.isHan(it) && it.codePointCount(0, it.length) in 2..8 })
        assertFalse(phrases.any { "微笑" in it || "器离" in it || "别温" in it })
        assertTrue(phrases.size <= 1500)
    }
}
