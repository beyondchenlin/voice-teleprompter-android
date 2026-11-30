package com.olerast.suflyor

// Regression cases adapted from MeiQianDaRen/voice-teleprompter-android, commit 4c2162869eb2f10c211b94bc68cf001dfe98ee44.

import com.olerast.suflyor.doc.Paragraph
import com.olerast.suflyor.doc.ScriptDocument
import com.olerast.suflyor.script.ScriptLayout
import com.olerast.suflyor.script.SpeechLang
import com.olerast.suflyor.script.ChineseVoiceCommands
import com.olerast.suflyor.speech.recognitionHotwords
import com.olerast.suflyor.track.ScriptTracker
import org.junit.Assert.*
import org.junit.Test

class ChineseVoiceCommandTest {
    private val text = "今天我们介绍手机拍摄的操作方法随后调整镜头构图并且检查现场光线"
    private fun tracker() = ScriptLayout.build(ScriptDocument("", "test", listOf(Paragraph(text))),
        false, lang = SpeechLang.ZH).let { ScriptTracker(it.tokens, it.lang) }

    @Test fun allSixCommandsImmediatelyRestartIncludingSpacingAndPunctuation() {
        for (command in ChineseVoiceCommands.restartPhrases.flatMap { listOf(it, it.toList().joinToString(" "), it.replace("好的", "好的，") + "！") }) {
            val t = tracker()
            t.reset(t.size)
            val result = t.onTranscript(command, false, 0)
            assertEquals(command, 0, result.position)
            assertTrue(result.reason.startsWith("restart"))
            assertNull(t.confirmRetake(1000))
        }
    }

    @Test fun partialAndFinalDoNotRestartTheSameCommandTwice() {
        for (command in ChineseVoiceCommands.restartPhrases) {
            val t = tracker()
            t.reset(t.size)
            t.onTranscript(command, false, 0)
            for (end in 1..12) {
                assertEquals(command, end, t.onTranscript(command + text.take(end), false, end * 100L).position)
            }
            assertEquals(12, t.onTranscript(command + text.take(12), true, 1400).position)
            assertEquals(16, t.onTranscript(text.substring(12, 16), false, 1500).position)
        }
    }

    @Test fun aSecondCommandInTheSameUtteranceCanRestartAgain() {
        val t = tracker()
        val prefix = "好的重新开始" + text.take(8)
        assertEquals(8, t.onTranscript(prefix, false, 0).position)
        assertEquals(0, t.onTranscript(prefix + "好的重新来", false, 100).position)
        assertEquals(4, t.onTranscript(prefix + "好的重新来" + text.take(4), true, 200).position)
    }

    @Test fun revisingTheSpellingOfACommandDoesNotRestartFollowingTextAgain() {
        val t = tracker()
        t.reset(t.size)
        assertEquals(5, t.onTranscript("好的重新开始" + text.take(5), false, 0).position)
        assertEquals(8, t.onTranscript("好的从新开始" + text.take(8), false, 100).position)
        assertEquals(10, t.onTranscript("好的从新开始" + text.take(10), true, 200).position)
    }

    @Test fun allAliasesCanRestartAfterTextInTheSameUtterance() {
        for (command in ChineseVoiceCommands.restartPhrases) {
            val t = tracker()
            val prefix = "好的重新开始" + text.take(8)
            assertEquals(8, t.onTranscript(prefix, false, 0).position)
            assertEquals(0, t.onTranscript(prefix + command, false, 100).position)
            assertEquals(4, t.onTranscript(prefix + command + text.take(4), true, 200).position)
        }
    }

    @Test fun commandCanRestartAfterAnotherUtteranceAndCancelsRetake() {
        val t = tracker()
        t.reset(t.size)
        t.onTranscript(text.take(5), false, 0)
        assertEquals(0, t.onTranscript("好的重新来", true, 100).position)
        assertNull(t.confirmRetake(1000))
        t.onTranscript(text.take(12), true, 1100)
        assertEquals(0, t.onTranscript("好的重新来", true, 1200).position)
    }

    @Test fun commandRejectsMissingWakeUnknownWakeIncompleteActionAndArbitraryEdits() {
        for (phrase in listOf("重新开始", "我们重新来", "从新开始", "从头开始", "返回开始", "好的重新开", "好的重新走", "好的返回开", "好的重心开使")) {
            val t = tracker()
            t.reset(t.size)
            assertEquals(phrase, t.size, t.onTranscript(phrase, true, 0).position)
            assertNull(t.confirmRetake(1000))
        }
    }

    @Test fun exactWakeCannotBeBroadenedToCommonSimilarOrInterruptedPhrases() {
        for (phrase in listOf(
            "好", "好的", "好的重新开", "好得重新开始", "好地重新开始", "好滴重新开始",
            "好哒重新开始", "好嘞重新开始", "好吧重新开始", "好了重新开始",
            "好的不要重新开始", "好的请重新开始", "好的我们重新开始", "好的重新开会",
            "好啊的重新开始", "好的啊重新开始", "好的 English 重新开始",
        )) {
            val t = tracker().apply { reset(size) }
            assertEquals(phrase, t.size, t.onTranscript(phrase, false, 100).position)
            val final = t.onTranscript(phrase, true, 300)
            assertEquals(phrase, t.size, final.position)
            assertFalse(phrase, final.reason.startsWith("restart"))
            assertNull(t.confirmRetake(1000))
        }
    }

    @Test fun allLegacyWakesAndActionsAreRejectedIncludingSplitUtterances() {
        val actions = ChineseVoiceCommands.restartPhrases.map { it.removePrefix(ChineseVoiceCommands.WAKE_PHRASE) }
        for (wake in listOf("欧了", "欧乐", "欧勒", "哦了", "噢了")) for (action in actions) {
            val phrase = wake + action
            val t = tracker().apply { reset(size) }
            assertEquals(phrase, t.size, t.onTranscript(phrase, false, 100).position)
            assertEquals(phrase, t.size, t.onTranscript(phrase, true, 200).position)
            assertNull(t.confirmRetake(1000))
            for (split in 1 until phrase.length) {
                val separate = tracker().apply { reset(size) }
                separate.onTranscript(phrase.take(split), true, 100)
                val end = separate.onTranscript(phrase.drop(split), true, 500)
                assertEquals("$phrase split at $split", separate.size, end.position)
                assertFalse(end.reason.startsWith("restart"))
            }
        }
    }

    @Test fun anInterveningWordCancelsACarriedWakeButLeadingSpeechDoesNotHideACompleteCommand() {
        for (interruption in listOf("啊", "English", "请", "不要")) {
            val t = tracker().apply { reset(size) }
            t.onTranscript("好的", true, 100)
            t.onTranscript(interruption, true, 300)
            assertEquals(interruption, t.size, t.onTranscript("重新开始", true, 500).position)
        }
        val t = tracker().apply { reset(size) }
        val result = t.onTranscript("嗯 English 好的重新开始", true, 100)
        assertEquals(0, result.position)
        assertTrue(result.reason.startsWith("restart"))
    }

    @Test fun commandHotwordsSurviveTheVocabularyLimit() {
        val words = recognitionHotwords(SpeechLang.ZH, List(1600) { "中文" } + listOf("好的重新来"), true, true).split('/')
        val commands = (ChineseVoiceCommands.restartPhrases + ChineseVoiceCommands.WAKE_PHRASE).map { "$it :3.0" }
        assertEquals((commands + "中文").toSet(), words.toSet())
        assertEquals(commands.toSet(), recognitionHotwords(SpeechLang.ZH, listOf("正文"), false, true).split('/').toSet())
        val large = recognitionHotwords(SpeechLang.ZH, List(1600) { "专" + (0x4e00 + it).toChar() }, true, true).split('/')
        assertTrue(large.size <= 1500 + commands.size)
        assertTrue(large.containsAll(commands))
        assertFalse(recognitionHotwords(SpeechLang.EN, listOf("English"), true, true).contains("好的"))
        assertEquals("正文", recognitionHotwords(SpeechLang.ZH, listOf("正文"), true, false))
    }

    @Test fun homophoneCommandsAreAcceptedOnFinalWithoutBroadEditMatching() {
        for (phrase in listOf("好的重新莱", "好的重心开始", "好的重新开使", "好的反回开始")) {
            val t = tracker().apply { reset(size) }
            assertEquals(phrase, 0, t.onTranscript(phrase, true, 100).position)
        }
    }

    @Test fun weakPartialsNeedTwoDifferentHypothesesAndDoNotRestartAgainOnFinal() {
        val t = tracker().apply { reset(size) }
        assertEquals(t.size, t.onTranscript("好的重心开始", false, 100).position)
        assertEquals(t.size, t.onTranscript("好的重心开始", false, 200).position)
        val confirmed = t.onTranscript("好的重心开始" + text.take(4), false, 300)
        assertEquals(4, confirmed.position)
        assertTrue(confirmed.reason.startsWith("restart"))
        val final = t.onTranscript("好的重心开始" + text.take(8), true, 400)
        assertEquals(8, final.position)
        assertFalse(final.reason.startsWith("restart"))
    }

    @Test fun everyCommandCanBeSplitAcrossFinalBoundaries() {
        for (phrase in ChineseVoiceCommands.restartPhrases) for (split in 1 until phrase.length) {
            val t = tracker().apply { reset(size) }
            assertEquals(t.size, t.onTranscript(phrase.take(split), true, 100).position)
            val partial = t.onTranscript(phrase.drop(split) + text.take(4), false, 1100)
            assertEquals("$phrase at $split", 4, partial.position)
            assertTrue(partial.reason.startsWith("restart"))
            val final = t.onTranscript(phrase.drop(split) + text.take(8), true, 1300)
            assertEquals(8, final.position)
            assertFalse(final.reason.startsWith("restart"))
        }
    }

    @Test fun consecutiveCommandUtterancesDoNotSwallowTheSecondRestart() {
        for (phrase in ChineseVoiceCommands.restartPhrases) {
            val t = tracker().apply { reset(size) }
            assertEquals(5, t.onTranscript(phrase + text.take(5), true, 100).position)
            val again = t.onTranscript(phrase, true, 1200)
            assertEquals(0, again.position)
            assertTrue(again.reason.startsWith("restart"))
        }
    }

    @Test fun anAsrRevisionCannotRearmAnAlreadyHandledCommand() {
        val t = tracker().apply { reset(size) }
        assertEquals(5, t.onTranscript("好的重新开始" + text.take(5), false, 100).position)
        t.onTranscript("好吧重新开始" + text.take(5), false, 200)
        val corrected = t.onTranscript("好的重新开始" + text.take(8), false, 300)
        assertEquals(8, corrected.position)
        assertFalse(corrected.reason.startsWith("restart"))
    }

    @Test fun splitCommandsExpireAndManualSeeksClearTheirPrefix() {
        val expired = tracker().apply { reset(size) }
        expired.onTranscript("好的", true, 100)
        assertEquals(expired.size, expired.onTranscript("重新开始", true, 2101).position)
        val manual = tracker().apply { reset(size) }
        manual.onTranscript("好的", true, 100)
        manual.reset(manual.size)
        assertEquals(manual.size, manual.onTranscript("重新开始", true, 1100).position)
    }

    @Test fun commandPrefixCanSpanThreeShortUtterancesWithoutExtendingItsDeadline() {
        val t = tracker().apply { reset(size) }
        t.onTranscript("好的", true, 100)
        t.onTranscript("重新", true, 700)
        assertEquals(0, t.onTranscript("开始", true, 1400).position)
        val expired = tracker().apply { reset(size) }
        expired.onTranscript("好的", true, 100)
        expired.onTranscript("重新", true, 1700)
        assertEquals(expired.size, expired.onTranscript("开始", true, 2200).position)
    }

    @Test fun growingPartialsCannotExtendAnUnfinishedCarriedWakesDeadline() {
        val t = tracker().apply { reset(size) }
        t.onTranscript("好的", true, 100)
        assertEquals(t.size, t.onTranscript("重", false, 1000).position)
        assertEquals(t.size, t.onTranscript("重新开始", false, 4000).position)
        val final = t.onTranscript("重新开始", true, 4100)
        assertEquals(t.size, final.position)
        assertFalse(final.reason.startsWith("restart"))
    }

    @Test fun anAlreadyHandledSplitCommandStaysStrippedAfterItsOriginalDeadline() {
        val t = tracker().apply { reset(size) }
        t.onTranscript("好的", true, 100)
        assertEquals(4, t.onTranscript("重新开始" + text.take(4), false, 1000).position)
        val later = t.onTranscript("重新开始" + text.take(8), false, 4000)
        assertEquals(8, later.position)
        assertFalse(later.reason.startsWith("restart"))
        val final = t.onTranscript("重新开始" + text.take(12), true, 4100)
        assertEquals(12, final.position)
        assertFalse(final.reason.startsWith("restart"))
        assertEquals(16, t.onTranscript(text.substring(12, 16), true, 4500).position)
    }

    @Test fun systemPronunciationCanSupplyAnUnlistedActionHomophone() {
        val detector = ChineseVoiceCommands.Detector { if (it == "铠") "kai" else null }
        assertTrue(detector.consume("好的重新铠始".map(Char::toString), true, 0).restart)
    }

    @Test fun replacingAWordTemporarilyStillFollowsCorrectLaterWords() {
        for (replacement in listOf("相机", "设备", "智能相机")) {
            val t = tracker()
            val heard = text.replace("手机", replacement)
            var before = 0
            for (end in 1..heard.length) {
                val result = t.onTranscript(heard.take(end), false, end * 100L)
                assertTrue("$replacement at $end", result.position >= before)
                before = result.position
                if (end >= 20) assertTrue("correct suffix must keep up", result.position >= end - 3)
            }
            assertEquals(text.length, t.onTranscript(heard, true, 10000).position)
        }
    }
}
