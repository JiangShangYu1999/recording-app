package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test

class SpeakerRulesTest {
    private fun turn(start: Long, end: Long, who: Int, manual: Boolean = false) =
        SpeakerTurn(1, start, end, who, manual)

    @Test fun dominantOverlapAndUncertain() {
        val a = turn(0, 2000, 1)
        val b = turn(2000, 4000, 2)
        val turns = listOf(a, b)
        assertEquals(1, turns.speakerAt(300, 2300))
        assertEquals(0, turns.speakerAt(1000, 3000))
        assertEquals(0, turns.speakerAt(4000, 6000))
        assertEquals(0, listOf(a, b.copy(startMs = 500)).speakerAt(0, 2000))
        assertEquals(0, listOf(turn(0, 100, 1)).speakerAt(0, 2000))
    }

    @Test fun correctionsFollowTimeNotSegmentId() {
        val turns = listOf(turn(0, 5000, 1), turn(0, 2000, 2, true), turn(2000, 4000, 0, true))
        val names = mapOf(2 to "小张")
        assertEquals("小张", names.label(turns.speakerAt(100, 2100)))
        assertEquals(0, turns.speakerAt(2100, 4100))
        assertEquals(1, turns.speakerAt(4000, 5000))
        assertEquals(0, turns.speakerAt(6000, 7000))
        assertEquals("说话人不确定", names.label(0))
    }
}
