package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test

class VoiceQualityTest {
    private val turn = SpeakerTurn(1, 0, 7000, 1)

    @Test fun salvageCleanSpeechOnBothSidesOfOverlap() {
        val pieces = windows(listOf(turn, SpeakerTurn(1,2600,4100,2), SpeakerTurn(1,3000,4500,0)),1)
        assertEquals(listOf(turn.copy(endMs=2600),turn.copy(startMs=4500)),pieces)
    }

    @Test fun rejectClippingAndSilenceAndPreferHigherSpeechCoverage() {
        val good = FloatArray(48000) { .05f }
        val distant = FloatArray(48000) { if (it % 10 == 0) .008f else 0f }
        val sparse = FloatArray(48000) { if (it < 26000) .1f else 0f }
        assertEquals(0,sampleQuality(FloatArray(48000)))
        assertEquals(0,sampleQuality(FloatArray(48000) { 1f }))
        assertEquals(0,sampleQuality(good.copyOf().also { it[1] = Float.NaN }))
        assertTrue(sampleQuality(distant)>0)
        val map = (1..5).associate { i -> turn.copy(startMs=i.toLong()) to if (i==1) sparse else good }
        assertEquals(listOf(2L,3L,4L,5L), bestSamples(map).map { it.startMs })
    }

    @Test fun retryOnlyFragmentedSpeechAndRejectCollapse() = kotlinx.coroutines.runBlocking {
        val fragments = (0..3).map { ClusterTurn(it*1000L,it*1000L+900,it,.8f) }
        val stable = fragments.take(3)
        assertEquals(stable.toTurns(1,4000),stable.adaptiveTurns(1,4000) { error("unexpected retry") })
        val original = fragments.toTurns(1,4000)
        assertEquals(original,fragments.adaptiveTurns(1,4000) { error("engine unavailable") })
        assertEquals(original,fragments.adaptiveTurns(1,4000) { emptyList() })
        assertEquals(original,fragments.adaptiveTurns(1,4000) { listOf(ClusterTurn(0,4000,0,-2f)) })
        assertEquals(original,fragments.adaptiveTurns(1,4000) { stable.take(2) })
        val merged = fragments.map { it.copy(label=it.label%2) }
        assertEquals(merged.toTurns(1,4000),fragments.adaptiveTurns(1,4000) { merged })
    }

    @Test fun balanceRecordingsAndConfirmedCorrections() {
        val query = windows(listOf(turn),1).map { VoiceSample(it,floatArrayOf(1f,0f)) }
        fun ref(id: Long, cosine: Float, corrected: Boolean=false) = VoiceSample(
            turn.copy(recordingId=id),floatArrayOf(cosine,kotlin.math.sqrt(1-cosine*cosine))
        ).template(9,corrected,1)
        val low = List(4) { ref(2,.4f).copy(startMs=it*100L) }
        assertNull(predict(query,low + ref(2,.9f)))
        assertEquals("CANDIDATE",predict(query,low + ref(2,.9f,true))?.source)
        assertEquals("CANDIDATE",predict(query,low + ref(3,.9f))?.source)
        assertNull(predict(query,low + ref(1,.9f,true)))
    }
}
