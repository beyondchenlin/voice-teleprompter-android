package com.olerast.suflyor

import com.olerast.suflyor.doc.Paragraph
import com.olerast.suflyor.doc.ScriptDocument
import com.olerast.suflyor.script.ScriptLayout
import com.olerast.suflyor.script.SpeechLang
import com.olerast.suflyor.track.ScriptTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replays real decoder output for the official 0.wav sample through the same entry point used by SessionEngine. */
class ChineseAudioReplayTest {
    @Test fun officialSampleReachesTheEndWithoutBacktrackingOrAFalseCommand() {
        val manuscript = "对我做了介绍，那么我想说的是，大家如果对我的研究感兴趣。"
        val model = ScriptLayout.build(ScriptDocument("", "official sample", listOf(Paragraph(manuscript))),
            true, 14, SpeechLang.ZH)
        val tracker = ScriptTracker(model.tokens, model.lang, voiceCommandsEnabled = true)
        val events = requireNotNull(javaClass.getResourceAsStream("/chinese/official-0.tsv"))
            .bufferedReader(Charsets.UTF_8).use { it.readLines() }
            .filter { it.isNotBlank() && !it.startsWith('#') }
        var previousPosition = 0
        var previousTime = -1L
        var sawFinal = false
        for (line in events) {
            val fields = line.split('\t', limit = 3)
            val at = fields[0].toLong()
            val final = fields[1].toBooleanStrict()
            assertTrue("event time must increase", at >= previousTime)
            val update = tracker.onTranscript(fields[2], final, at)
            assertTrue("backtracking at $at: ${update.reason}", update.position >= previousPosition)
            assertFalse("false voice command at $at", update.reason.startsWith("restart"))
            assertTrue(update.nextToken in 0..model.tokens.size)
            previousPosition = update.position
            previousTime = at
            sawFinal = sawFinal || final
        }
        assertEquals(12, events.size)
        assertTrue("the endpoint must emit a final utterance", sawFinal)
        assertEquals(model.spokenTokens, tracker.position)
        assertEquals(model.tokens.size, tracker.nextTokenIndex())
    }
}
