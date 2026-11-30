package com.olerast.suflyor

import com.olerast.suflyor.script.SpeechLang
import com.olerast.suflyor.script.ChineseVoiceCommands
import com.olerast.suflyor.speech.hotwordList
import com.olerast.suflyor.speech.recognitionHotwords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChineseHotwordsTest {
    @Test
    fun acceptsOnlyBoundedHanPhrasesAndCannotInjectDecoderScores() {
        val hints = hotwordList(SpeechLang.ZH, listOf("今天", "今天", "中文提示", "一", "中国 :99.0", "你好/重来", "English", "123", "这是一条超过八个字的提示"))
        assertEquals("今天/中文提示", hints)
    }

    @Test
    fun commandBiasAndScriptHintsAreIndependent() {
        val script = listOf("中文提示")
        assertEquals("", recognitionHotwords(SpeechLang.ZH, script, scriptHints = false, voiceCommands = false))
        assertEquals("中文提示", recognitionHotwords(SpeechLang.ZH, script, scriptHints = true, voiceCommands = false))
        val commands = recognitionHotwords(SpeechLang.ZH, script, scriptHints = false, voiceCommands = true)
        assertTrue(commands.contains("好的重新开始 :3.0"))
        assertFalse(commands.contains("中文提示"))
        val both = recognitionHotwords(SpeechLang.ZH, script, scriptHints = true, voiceCommands = true)
        assertTrue(both.contains("中文提示"))
        assertTrue(both.contains("好的重新开始 :3.0"))
    }

    @Test
    fun noChineseCommandBiasLeaksIntoOtherLanguages() {
        assertEquals("HELLO/WORLD", recognitionHotwords(SpeechLang.EN, listOf("hello", "world"), true, true))
        assertEquals("", recognitionHotwords(SpeechLang.EN, listOf("hello"), false, true))
    }

    @Test
    fun automaticCommandHintsContainOnlyTheCanonicalWakeAndActions() {
        assertEquals("好的", ChineseVoiceCommands.WAKE_PHRASE)
        assertEquals(listOf("好的重新开始", "好的从新开始", "好的重新来", "好的从新来", "好的从头开始", "好的返回开始"),
            ChineseVoiceCommands.restartPhrases)
        val commands = recognitionHotwords(SpeechLang.ZH, emptyList(), scriptHints = false, voiceCommands = true).split('/')
        assertEquals((ChineseVoiceCommands.restartPhrases + ChineseVoiceCommands.WAKE_PHRASE).map { "$it :3.0" }, commands)
        assertFalse(commands.any { it.startsWith("欧") || it.startsWith("哦") || it.startsWith("噢") })
    }

    @Test
    fun legacyCommandWordsRemainOrdinaryOptionalScriptHints() {
        val script = listOf("欧了重新开始", "好的重新开始")
        assertEquals("欧了重新开始/好的重新开始", recognitionHotwords(SpeechLang.ZH, script, true, false))
        assertFalse(recognitionHotwords(SpeechLang.ZH, script, false, true).contains("欧了"))
    }
}
