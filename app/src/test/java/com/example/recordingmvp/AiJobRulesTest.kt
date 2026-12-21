package com.example.recordingmvp

import com.example.recordingmvp.AiJobStatus.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AiJobRulesTest {
    @Test fun transitionMatrixAllowsOnlySupportedEdges() {
        val legal = mapOf(
            QUEUED to setOf(WAITING_RESOURCE, PROCESSING, CANCELLED),
            WAITING_RESOURCE to setOf(QUEUED, PROCESSING, CANCELLED),
            PROCESSING to setOf(SUCCEEDED, FAILED, CANCELLED),
            FAILED to setOf(QUEUED),
            SUCCEEDED to emptySet(),
            CANCELLED to emptySet()
        )
        for (from in AiJobStatus.entries) {
            for (to in AiJobStatus.entries) {
                assertEquals("$from -> $to", to in legal.getValue(from), AiJobRules.canTransition(from, to, 1, 3))
            }
        }
    }

    @Test fun exhaustedJobsCanNeitherRetryNorStart() {
        for (attempts in listOf(3, 4)) {
            assertTrue(!AiJobRules.canTransition(FAILED, QUEUED, attempts, 3))
            assertTrue(!AiJobRules.canTransition(QUEUED, PROCESSING, attempts, 3))
            assertTrue(!AiJobRules.canTransition(WAITING_RESOURCE, PROCESSING, attempts, 3))
        }
    }

    @Test fun retryDelayDoublesCapsAndCannotOverflow() {
        assertEquals(30_100L, AiJobRules.retryAvailableAt(100, 1, 3, true))
        assertEquals(60_100L, AiJobRules.retryAvailableAt(100, 2, 3, true))
        assertEquals(900_100L, AiJobRules.retryAvailableAt(100, 99, 100, true))
        assertEquals(Long.MAX_VALUE, AiJobRules.retryAvailableAt(Long.MAX_VALUE - 1, 1, 3, true))
        assertNull(AiJobRules.retryAvailableAt(100, 3, 3, true))
        assertNull(AiJobRules.retryAvailableAt(100, 1, 3, false))
    }

    @Test fun segmentSequencesAreContiguousFromZeroAndResultsAreSorted() {
        val first = TranscriptionSegmentDraft(0, 0, 10, "甲")
        val second = TranscriptionSegmentDraft(1, 10, 20, "乙")
        assertEquals(listOf(first, second), validatedSegments(listOf(second, first)))
        assertEquals(emptyList<TranscriptionSegmentDraft>(), validatedSegments(emptyList()))
        for (invalid in listOf(listOf(second), listOf(first, first), listOf(first, second.copy(sequence = 2)))) {
            assertThrows(IllegalArgumentException::class.java) { validatedSegments(invalid) }
        }
    }

    @Test fun segmentTimesCannotBeNegativeOrReversed() {
        val valid = TranscriptionSegmentDraft(0, 0, 0, "甲")
        assertEquals(listOf(valid), validatedSegments(listOf(valid)))
        assertThrows(IllegalArgumentException::class.java) {
            validatedSegments(listOf(valid.copy(startMs = -1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            validatedSegments(listOf(valid.copy(startMs = 10, endMs = 5)))
        }
    }
}
