package com.example.recordingmvp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val clip = RecordingEntity(1, "原名", "1.m4a", "", "audio/mp4", 9000, 20, 1, 1, "Saved", "")
    private val positions = PlaybackPositions()

    @Test fun positionUsesActualDurationAndRestoresPaused() {
        val resume = positions.forRecording(clip)
        resume.save(Playback(9000, 5300, playing = true))
        assertEquals(Playback(6000, 5300), resume.restore(6000))
        assertEquals(Playback(5000), resume.restore(5000))
        resume.save(Playback(9000, -1))
        assertEquals(0L, resume.restore(9000).position)
        resume.save(Playback(9000, Long.MAX_VALUE))
        assertEquals(0L, resume.restore(9000).position)
    }

    @Test fun bothIdentityFieldsIsolatePositions() {
        positions.forRecording(clip).save(Playback(9000, 1800))
        assertEquals(0L, positions.forRecording(clip.copy(id = 2)).restore(9000).position)
        assertEquals(0L, positions.forRecording(clip.copy(fileName = "2.m4a")).restore(9000).position)
    }

    @Test fun renameKeepsPosition() {
        positions.forRecording(clip).save(Playback(9000, 2300))
        val renamed = clip.copy(title = "新标题", updatedAt = 5)
        assertEquals(2300L, positions.forRecording(renamed).restore(9000).position)
    }

    @Test fun deletionDetachesLateRelease() {
        val old = positions.forRecording(clip)
        old.save(Playback(9000, 2600))
        positions.remove(clip)
        old.save(Playback(9000, 3000))
        assertEquals(0L, positions.forRecording(clip).restore(9000).position)
    }

    @Test fun completedClipRestartsAtZero() {
        val resume = positions.forRecording(clip)
        resume.save(Playback(9000, 7800))
        resume.save(Playback(9000).end())
        assertEquals(Playback(9000), resume.restore(9000))
    }

    @Test fun invalidMediaClearsPreviousPosition() {
        val resume = positions.forRecording(clip)
        for (bad in listOf(preparedPlayback(0), preparedPlayback(-1), preparedPlayback(9000, false))) {
            resume.save(Playback(9000, 1700))
            resume.save(bad)
            assertEquals(0L, resume.restore(9000).position)
        }
        assertFalse(resume.restore(-1).ready)
    }

    @Test fun stepDependsOnlyOnTotalDuration() {
        assertEquals(3000L, preparedPlayback(299999).seek(299990).step)
        assertEquals(15000L, preparedPlayback(300000).step)
        assertEquals(15000L, preparedPlayback(300001).seek(1).step)
    }

    @Test fun scrubAndSkipClampAtBothEnds() {
        val short = preparedPlayback(2100)
        assertEquals(0L, short.seek(-short.step).position)
        assertEquals(2100L, short.seek(short.step).position)
        assertEquals(0L, short.seek(Long.MIN_VALUE).position)
        assertEquals(2100L, short.seek(Long.MAX_VALUE).position)
    }

    @Test fun seekPreservesPlayingAndPaused() {
        val paused = preparedPlayback(12000)
        assertFalse(paused.seek(4500).playing)
        assertTrue(paused.copy(playing = true).seek(4500).playing)
    }

    @Test fun completionStopsAndCanRewind() {
        val end = preparedPlayback(8400).copy(playing = true).end()
        assertFalse(end.playing)
        assertEquals(8400L, end.position)
        assertEquals(0L, end.seek(0).position)
    }

    @Test fun invalidMediaCannotPlay() {
        for (state in listOf(preparedPlayback(-1), preparedPlayback(0), preparedPlayback(100, false))) {
            assertFalse(state.ready || state.playing)
            assertNotNull(state.error)
        }
    }

    @Test fun captureAndFinalizingBlockPlayback() {
        for (stage in listOf(Stage.RequestingPermission, Stage.Starting, Stage.Recording, Stage.Paused, Stage.Finalizing))
            assertTrue(stage.blocksPlayback())
        assertFalse(Stage.Idle.blocksPlayback())
        assertFalse(Stage.RecoverableInterrupted.blocksPlayback())
    }

    @Test fun detailTracksRenameAndClosesOnlyOnConfirmedAbsence() = runBlocking {
        val item = RecordingEntity(1, "原名", "1.m4a", "", "audio/mp4", 4000, 20, 1, 1, "Saved", "")
        val renamed = item.copy(title = "新标题")
        val dao = object : LibraryDao {
            override fun detail(id: Long): Flow<RecordingEntity?> = if (id == 1L)
                flowOf(item, renamed, null) else flow { error("read failed") }
            override fun search(pattern: String) = emptyFlow<List<RecordingEntity>>()
            override suspend fun remove(id: Long, name: String): Int = error("unexpected")
            override suspend fun rename(id: Long, name: String, title: String, now: Long): Int = error("unexpected")
        }
        val results = dao.observeDetail(1).toList()
        assertEquals("新标题", results[1].record?.title)
        assertTrue(item.sameRecording(results[1].record))
        assertFalse(item.sameRecording(renamed.copy(fileName = "2.m4a")))
        assertFalse(item.sameRecording(renamed.copy(id = 2)))
        assertTrue(results.last().missing)
        assertFalse(dao.observeDetail(2).single().missing)
    }

    @Test fun detailPropagatesUpstreamCancellation() {
        val cancellation = CancellationException("detail collection cancelled")
        val dao = object : LibraryDao {
            override fun detail(id: Long): Flow<RecordingEntity?> = flow { throw cancellation }
            override fun search(pattern: String) = emptyFlow<List<RecordingEntity>>()
            override suspend fun remove(id: Long, name: String): Int = error("unexpected")
            override suspend fun rename(id: Long, name: String, title: String, now: Long): Int = error("unexpected")
        }
        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking {
                dao.observeDetail(1).collect { fail("Cancellation emitted a detail state") }
            }
        }
        assertSame(cancellation, thrown)
    }
}
