package com.example.recordingmvp

import java.io.IOException
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceRulesTest {
    private val query = windows(listOf(SpeakerTurn(1, 0, 8000, 1)), 1).map {
        VoiceSample(it, floatArrayOf(1f, 0f))
    }
    private fun refs(score: Float, person: Long = 7) = query.map {
        it.copy(turn = it.turn.copy(recordingId = 2),
            values = floatArrayOf(score, kotlin.math.sqrt(1 - score * score))).template(person, false, 1)
    }

    @Test fun consensusAndMargin() {
        assertEquals("AUTO", predict(query, refs(.85f))?.source)
        assertEquals("CANDIDATE", predict(query, refs(.6f))?.source)
        assertEquals("CANDIDATE", predict(query, refs(.9f).take(1))?.source)
        assertNull(predict(query, refs(.3f)))
        assertNull(predict(query, refs(.9f) + refs(.86f, 8)))
        assertNull(predict(query, emptyList()))
        assertNull(predict(query, refs(1f).map { it.copy(modelVersion = "old") }))
        assertNull(predict(query, refs(1f).map { it.copy(dimension = 3) }))
        assertNull(predict(query, refs(1f).map { it.copy(recordingId = 1) }))
        assertNull(predict(listOf(query.first().copy(turn = SpeakerTurn(1, 0, 2000, 1))), refs(1f)))
        assertNull(normalized(floatArrayOf(Float.NaN)))
        assertNull(normalized(floatArrayOf(0f)))
        assertArrayEquals(floatArrayOf(.6f, .8f), normalized(floatArrayOf(3f, 4f)), .0001f)
    }

    @Test fun rejectsOverlapAndCapsWindows() {
        val turn = SpeakerTurn(1, 0, 3000, 1)
        assertTrue(windows(listOf(turn.copy(endMs = 1000)), 1).isEmpty())
        for (manual in listOf(true, false)) {
            assertTrue(windows(listOf(turn, turn.copy(speaker = 2, manual = manual)), 1).isEmpty())
        }
        assertEquals(4, windows(listOf(turn.copy(endMs = 90000)), 1).size)
        val samples = (1L..35L).map { refs(.8f).first().copy(id = it, createdAt = it,
            recordingId = if (it == 1L) 99 else 2) }
        assertEquals((2L..6L).toSet(), excessTemplates(samples).map { it.id }.toSet())
        assertEquals("MANUAL_CORRECTION", query.first().template(3, true, 2).source)
    }

    @Test fun correctionCanReplaceOneWrongClusterButNotMixedSpeech() {
        val original = SpeakerTurn(1, 0, 3000, 1)
        val corrected = original.copy(speaker = 2, manual = true)
        val turns = listOf(original, corrected)
        assertEquals(listOf(corrected), correctionWindows(turns, corrected))
        assertTrue(correctionWindows(turns + original.copy(speaker = 3), corrected).isEmpty())
        assertTrue(correctionWindows(turns + original.copy(manual = true), corrected).isEmpty())
        assertTrue(correctionWindows(listOf(original), corrected).isEmpty())
    }

    @Test fun localNameWinsAndCandidateNeverLabels() {
        fun match(who: Int, source: String) = NamedMatch(SpeakerPersonMatch(1, who, who.toLong(), source, null, 1), "同名")
        val rows = listOf(match(1, "MANUAL"), match(2, "AUTO"), match(3, "CANDIDATE"))
        val names = speakerLabels(listOf(SpeakerName(1, 1, "本地")), rows)
        assertEquals("本地", names.label(1))
        assertEquals("同名", names.label(2))
        assertEquals("说话人 C", names.label(3))
        assertEquals(2, speakerLabels(emptyList(), rows).size)
    }

    @Test fun restrictsHostsAndRedirects() {
        assertTrue(allowedModelUrl(URL(modelSources.first()), true, true))
        assertTrue(allowedModelUrl(URL(modelSources.last()), false, true))
        for (host in listOf("cdn-lfs-cn-1.modelscope.cn", "modelscope.cn")) {
            assertTrue(allowedModelUrl(URL("https://$host"), true, false))
            assertFalse(allowedModelUrl(URL("https://$host"), true, true))
        }
        for (url in listOf("http://www.modelscope.cn", "https://modelscope.cn.evil.com",
            "https://me@www.modelscope.cn", "https://badmodelscope.cn", "https://github.com"))
            assertFalse(allowedModelUrl(URL(url), true, false))
        assertTrue(allowedModelUrl(URL("https://release-assets.githubusercontent.com"), false, false))
        assertFalse(allowedModelUrl(URL("https://evil.github.com"), false, false))
    }

    @Test fun verifiedFallbackOnly() = runBlocking {
        for (failure in listOf(IOException(), IOException("503"), ModelArchiveMismatch())) {
            val order = mutableListOf<String>()
            withModelFallback { order.add(it); if (order.size == 1) throw failure }
            assertEquals(modelSources, order)
        }
        try {
            withModelFallback { verifyModelDownload(1, byteArrayOf(1), 1, "00") }
            fail()
        } catch (_: ModelArchiveMismatch) { }
    }

    @Test fun packagedModels() {
        assertEquals(listOf("sherpa-onnx-pyannote-segmentation-3-0.tar.bz2", "camp.onnx", "LICENSE-campplus.txt"),
            speakerAssets.map { it.first })
        assertEquals(listOf(6958444L, 28281139L, 11358L), speakerAssets.map { it.second })
        assertEquals(listOf("24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488",
            "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
            "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"), speakerAssets.map { it.third })
        assertEquals("安装模型", ModelState.Missing.speakerInstallUi().action)
        assertFalse(ModelState.Missing.speakerInstallUi().text.contains("35 MB"))
    }
}

