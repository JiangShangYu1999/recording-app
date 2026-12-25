package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test

class WordTimingTest {
    @Test fun realTimestampsAndEnglishSubwords() {
        val words = alignWords("明天，hello!", arrayOf("明","天","，","▁hel","lo","!"),
            floatArrayOf(.12f,.3f,.4f,.6f,.7f,.9f), 8000, 9100)
        assertEquals(8120L, words.atOffset(0)?.ms)
        assertEquals(8300L, words.atOffset(1)?.ms)
        assertEquals(8600L, words.atOffset(7)?.ms)
        assertEquals(3, words.size)
        assertTrue(alignWords("今天", arrayOf("明","天"), floatArrayOf(.1f,.2f), 0, 500).isEmpty())
        assertTrue(alignWords("今天", arrayOf("今","天"), floatArrayOf(.3f,.2f), 0, 500).isEmpty())
    }

    @Test fun demoUsesTimedTextForEveryLine() {
        assertEquals(3, demoSegments.size)
        demoSegments.forEach { line ->
            assertEquals(line.text.count { it.isLetterOrDigit() }, line.words().size)
            assertTrue(line.endMs <= demoRecording.durationMs)
        }
    }

    @Test fun speakerChangesSplitWithoutRewritingText() {
        val line = TranscriptSegmentEntity(1, 2, 0, 0, 6000, "你好。再见。", 0, "0,1,100;1,2,500;3,4,3000;4,5,4000")
        val turns = listOf(SpeakerTurn(1,0,3000,1),SpeakerTurn(1,3000,6000,2))
        val pieces = line.bySpeaker(turns)
        assertEquals(listOf("你好。","再见。"), pieces.map { it.text })
        assertEquals(listOf(1,2), pieces.map { turns.speakerAt(it.startMs,it.endMs) })
        assertEquals(3000L, pieces.last().words().first().ms)
        assertEquals(1, line.bySpeaker(turns + SpeakerTurn(1,3000,6000,1,true)).size)
        assertEquals(1, line.copy(timings = "").bySpeaker(turns).size)
        assertTrue(line.copy(timings = "0,999,100").words().isEmpty())
    }

    @Test fun registrationUsesFreshIntervals() {
        val turn = SpeakerTurn(1,0,24000,1)
        val used = windows(listOf(turn),1).map { VoiceSample(it,floatArrayOf(1f)).template(1,false,1) }
        assertEquals(16000L, windows(listOf(turn),1,used).first().startMs)
        assertTrue(windows(listOf(turn.copy(endMs=16000)),1,used).isEmpty())
    }
}
