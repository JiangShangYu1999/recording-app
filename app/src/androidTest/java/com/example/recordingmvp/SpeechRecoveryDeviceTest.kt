package com.example.recordingmvp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SpeechRecoveryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val files = TemporaryFolder(app.cacheDir)

    @Test fun bundledDetectorHandlesSilenceAndPreservesShortAndWellCoveredTracks() = runBlocking {
        val silence = FloatArray(16000 * 16)
        assertTrue(speechRanges(app.assets, silence, 1, 16000).isEmpty())
        val covered = listOf(SpeakerTurn(1, 0, 12000, 1))
        val short = listOf(SpeakerTurn(1, 0, 500, 1))
        // No inference should be needed at the 75% coverage boundary or for a short recording.
        assertSame(covered, recoverSpeech(app.assets, files.root, silence, 1, 16000, covered))
        assertSame(short, recoverSpeech(app.assets, files.root, silence, 1, 8000, short))
        assertSame(short, recoverSpeech(app.assets, files.root, silence, 1, 16000, short))
    }

    @Test fun detectsQuietSpeechWithoutModifyingAudio() = runBlocking {
        val file = File(files.root,"public.wav")
        app.assets.open("nature.wav").use { input -> file.outputStream().use { input.copyTo(it) } }
        val pcm = FloatArray(30000 * 16)
        decodeAudio(file) { samples, start, _ ->
            for (i in samples.indices) pcm[start.toInt()*16 + i] = samples[i] / 8f
        }
        val original = pcm.copyOf()
        val spans = speechRanges(app.assets, pcm, 42, 29320)
        assertTrue(coverage(spans) > 8000)
        assertTrue(spans.all { it.recordingId == 42L && it.endMs <= 29320 && it.startMs < it.endMs })
        assertTrue(spans.zipWithNext().all { (a,b) -> a.endMs <= b.startMs })
        assertArrayEquals(original, pcm, 0f)
    }
}
