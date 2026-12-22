package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Test

class SpeechRulesTest {
    @Test fun ignoresNoiseAndNumbersOnlyKeptSegments() {
        val drafts = mutableListOf<TranscriptionSegmentDraft>()
        listOf("", "。", "嗯。", " ，！？ ", "abc.", "🎶", "3。", "𠀀", "こんにちは").forEachIndexed { i, text ->
            drafts.appendSpeech(i.toLong(), i + 1L, text)
        }
        assertEquals(listOf("嗯。", "abc.", "3。", "𠀀", "こんにちは"), validatedSegments(drafts).map { it.text })
        assertEquals(listOf(2L, 4L, 6L, 7L, 8L), drafts.map { it.startMs })
    }

    @Test fun usesChineseUnlessAutoWasSelected() {
        for (code in listOf(null, "zh", "unknown")) assertEquals("zh", SpeechLanguage.fromCode(code).code)
        assertEquals("auto", SpeechLanguage.fromCode("auto").code)
    }

    @Test fun shortOrEmptySpeechGetsSpecificAdvice() {
        val short = speakerFailure(2000, IllegalStateException())
        assertTrue(short.contains("人声不足"))
        assertEquals(short, speakerFailure(60000, InsufficientSpeech()))
        assertFalse(speakerFailure(60000, IllegalStateException()).contains("较短"))
        assertFalse(speakerFailure(2000, LinkageError()).contains("较短"))
    }
}
