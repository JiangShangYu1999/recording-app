package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class EnhancementTest {
    @Test fun lowCutPreservesTimingAndSource() {
        fun gain(hz: Int): Double {
            val input = FloatArray(16000) { (.25 * sin(2 * PI * hz * it / 16000)).toFloat() }
            val copy = input.copyOf()
            val output = reduceRumble(input)
            assertArrayEquals(copy, input, 0f)
            assertEquals(input.size, output.size)
            assertTrue(output.all { it in -1f..1f })
            return sqrt(output.sumOf { it.toDouble() * it } / input.sumOf { it.toDouble() * it })
        }
        assertTrue(gain(30) < .2)
        assertTrue(gain(1000) > .9)
        assertTrue(reduceRumble(FloatArray(100)).all { it == 0f })
    }

    @Test fun unavailableEngineUsesLowCutAndDoesNotSwallowCancellation() {
        val input = floatArrayOf(.1f, .2f, -.2f)
        assertArrayEquals(reduceRumble(input), enhanceSpeech(input, null), 0f)
        assertNull(tryDenoise<FloatArray> { throw UnsatisfiedLinkError() })
        assertNull(tryDenoise<FloatArray> { error("invalid output") })
        try {
            tryDenoise<Unit> { throw kotlinx.coroutines.CancellationException() }
            fail()
        } catch (_: kotlinx.coroutines.CancellationException) { }
    }

    @Test fun unknownAndCandidatesNeverHidden() {
        val turn = SpeakerTurn(1, 0, 5000, 1)
        fun detail(source: String) = SpeakerDetail(turns = listOf(turn), matches = listOf(
            NamedMatch(SpeakerPersonMatch(1, 1, 1, source, null, 1), "甲", "IGNORE")))
        assertEquals("IGNORE", detail("MANUAL").preferenceFor(0, 2000))
        assertEquals("NORMAL", detail("CANDIDATE").preferenceFor(0, 2000))
        assertEquals("NORMAL", detail("AUTO").preferenceFor(6000, 7000))
        assertEquals("NORMAL", detail("MANUAL").copy(turns = listOf(turn, turn.copy(speaker = 2)))
            .preferenceFor(0, 2000))
    }
}
