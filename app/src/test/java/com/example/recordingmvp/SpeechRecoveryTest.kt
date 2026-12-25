package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test

class SpeechRecoveryTest {
    private fun sample(start: Long, label: Int) = VoiceSample(
        SpeakerTurn(42, start, start + 2000, 0), FloatArray(3) { if (it == label) 1f else 0f }
    )

    @Test fun overlapDoesNotCountTwice() {
        val a = SpeakerTurn(1,100,4000,1)
        val b = SpeakerTurn(1,1000,2000,2)
        val c = SpeakerTurn(1,3000,5000,3)
        assertEquals(4900L, coverage(listOf(a,b,c)))
        assertEquals(0L, coverage(emptyList()))
    }

    @Test fun groupsRecurringVoicesAndKeepsPauses() {
        val samples = listOf(sample(0,0), sample(2000,0), sample(4000,1), sample(6000,2),
            sample(8000,0), sample(12000,0))
        assertEquals(listOf(
            SpeakerTurn(42,0,4000,1), SpeakerTurn(42,4000,6000,2),
            SpeakerTurn(42,6000,8000,3), SpeakerTurn(42,8000,10000,1),
            SpeakerTurn(42,12000,14000,1)
        ), regroup(samples,.4f))
    }

    @Test fun longRecordingKeepsOneTimelineAndStableLabels() {
        val samples = List(600) { sample(it*2000L,(it/10)%3) }
        val turns = regroup(samples,.4f)
        assertEquals(60, turns.size)
        turns.forEachIndexed { i,turn ->
            assertEquals(SpeakerTurn(42,i*20000L,(i+1)*20000L,i%3+1),turn)
        }
    }

    @Test fun onlyReassignIsolatedWindowIfOtherSpeechSupportsTheMatch() {
        val samples = listOf(0,0,0,2,1,1,1).mapIndexed { i,label -> sample(i*2000L,label) }
        val unrelated = regroup(samples,.4f)
        assertEquals(3, unrelated.size)
        assertSame(unrelated,checkFragments(samples,unrelated))
        val fragmented = samples.toMutableList()
        fragmented[3] = samples[3].copy(values = floatArrayOf(.35f,0f,kotlin.math.sqrt(1f-.35f*.35f)))
        val initial = regroup(fragmented,.4f)
        assertEquals(3, initial.size)
        assertEquals(listOf(SpeakerTurn(42,0,8000,1), SpeakerTurn(42,8000,14000,2)),
            checkFragments(fragmented,initial))
    }

    @Test fun keepThreeRepeatedVoicesAndRefuseWeakEvidence() {
        val samples = listOf(0,1,2,0,1,2).mapIndexed { i,label -> sample(i*2000L,label) }
        val original = regroup(samples,.4f)
        assertSame(original,checkFragments(samples,original))
        val short = samples.take(3)
        val first = regroup(short,.4f)
        assertSame(first,checkFragments(short,first))
        val long = List(150) { sample(it*2000L,it%3) }
        val turns = regroup(long,.4f)
        assertSame(turns,checkFragments(long,turns))
    }

    @Test fun singleVoiceIsNotSplit() {
        val samples = List(25) { sample(it*2000L,0) }
        assertEquals(listOf(SpeakerTurn(42,0,50000,1)),regroup(samples,.4f))
        assertTrue(regroup(emptyList(),.4f).isEmpty())
    }
}
