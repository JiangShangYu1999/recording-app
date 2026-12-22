package com.example.recordingmvp

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryTest {
    @Test fun onlyBodyHitsRequestPlaybackAndValidTimesSurviveReplacement() {
        assertEquals("录音详情/42", detailRoute(42))
        assertEquals("录音详情/42?segmentId=7&startMs=500", detailRoute(42, SearchHit(7, 500, "原文")))
        val segments = listOf(TranscriptSegmentEntity(8, 2, 0, 400, 800, "新稿", 1))
        assertEquals(500L, SearchTarget(7, 500).resolve(segments, 900))
        assertEquals(400L, SearchTarget(8, 500).resolve(segments, 900))
        assertNull(SearchTarget(7, -1).resolve(segments, 900))
        assertNull(SearchTarget(7, 900).resolve(segments, 900))
        assertTrue(searchExcerpt("前".repeat(200) + "关键信息", "关键").startsWith("…"))
    }

    @get:Rule val temp = TemporaryFolder()
    private fun clip(file: File) = RecordingEntity(123, "旧标题", file.name, file.path, "audio/mp4",
        5000, 12, 123, 456, "Saved", "系统默认设备")

    @Test fun identityIgnoresMutableMetadata() {
        val item = clip(File("123.m4a"))
        assertTrue(item.sameRecording(item.copy(title = "改名", updatedAt = 999, durationMs = 8, status = "changed")))
        assertFalse(item.sameRecording(item.copy(id = 124)))
        assertFalse(item.sameRecording(item.copy(fileName = "124.m4a")))
        assertFalse(item.sameRecording(null))
    }

    @Test fun busyAndRetryKeepSnapshotWithoutList() {
        for (panel in listOf(Panel.Delete, Panel.Rename)) {
            val item = clip(File("123.m4a"))
            val action = Management(item, panel)
            val submitting = requireNotNull(action.beginSubmit())
            assertTrue(submitting.busy)
            assertNull(submitting.beginSubmit())
            assertFalse(submitting.checkMissing(emptyList()))
            val failed = submitting.copy(busy = false, error = "失败")
            assertFalse(failed.checkMissing(emptyList()))
            assertEquals(submitting, failed.beginSubmit())
            assertEquals(item, failed.record)
            assertTrue(action.checkMissing(emptyList()))
            assertFalse(action.checkMissing(listOf(item.copy(title = "新标题"))))
        }
        assertNull(Management(clip(File("123.m4a")), Panel.Info).beginSubmit())
    }

    @Test fun titleLimits() {
        assertEquals("请输入录音标题", titleError(" 　"))
        assertEquals("标题最多 30 个字", titleError("你".repeat(31)))
        assertNull(titleError("  标题  "))
        assertNull(titleError("🎤".repeat(30)))
        assertEquals(1, titleLength("e\u0301"))
        assertEquals(1, titleLength("👩‍💻"))
    }

    @Test fun literalLike() {
        assertEquals("%!%!!a!_b'%", searchPattern(" %!a_b' "))
    }

    @Test fun midnightBoundaries() {
        val today = LocalDate.of(2026, 1, 1)
        fun start(day: LocalDate) = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("今天", dayGroup(start(today), today))
        assertEquals("昨天", dayGroup(start(today) - 1, today))
        assertEquals("昨天", dayGroup(start(today.minusDays(1)), today))
        assertEquals("更早", dayGroup(start(today.minusDays(1)) - 1, today))
    }

    @Test fun sizeUnits() {
        assertEquals("21 B", fileSize(21))
        assertEquals("1.5 KB", fileSize(1536))
        assertEquals("2.0 MB", fileSize(2097152))
    }

    @Test fun renameTargetsOnlyOneRecord() = runBlocking {
        val original = clip(temp.newFile("123.m4a"))
        var row = original
        val dao = object : LibraryDao {
            override fun detail(id: Long) = emptyFlow<RecordingEntity?>()
            override fun search(pattern: String) = emptyFlow<List<SearchResult>>()
            override suspend fun remove(id: Long, name: String): Int = error("unexpected delete")
            override suspend fun rename(id: Long, name: String, title: String, now: Long): Int {
                if (id != row.id || name != row.fileName) return 0
                row = row.copy(title = title, titleIsCustom = true, updatedAt = now)
                return 1
            }
        }
        dao.renameRecording(original, " 采访 ", 999)
        assertEquals(original.copy(title = "采访", titleIsCustom = true, updatedAt = 999), row)
    }

    @Test fun deleteSuccessAndAlreadyMissing() {
        val file = temp.newFile("123.m4a")
        val row = clip(file)
        assertTrue(removeSavedAudio(temp.root, row))
        assertFalse(file.exists())
        assertTrue(removeSavedAudio(temp.root, row))
    }

    @Test fun failedDeletionProtectsOtherFiles() {
        val file = temp.newFile("124.m4a")
        assertFalse(removeSavedAudio(temp.root, clip(file)))
        assertTrue(file.exists())
        val folder = temp.newFolder("123.m4a")
        assertFalse(removeSavedAudio(temp.root, clip(folder)))
        assertTrue(folder.exists())
    }

    @Test fun deletionChecksIdentityBeforeTouchingFile() = runBlocking {
        val file = temp.newFile("123.m4a")
        val item = clip(file)
        val error = deleteRecording(temp.root, item, { item.copy(id = 124) },
            { _, _ -> error("unexpected row deletion") }, { error("unexpected cleanup") })
        assertEquals(DELETE_FAILED, error)
        assertTrue(file.exists())
    }

    @Test fun missingFileStillDeletesDatabaseRow() = runBlocking {
        val item = clip(temp.root.resolve("123.m4a"))
        val calls = mutableListOf<String>()
        val error = deleteRecording(temp.root, item, {
            calls += "lookup"
            item
        }, { id, name ->
            assertEquals(item.id, id)
            assertEquals(item.fileName, name)
            calls += "remove"
            1
        }, { calls += "cleanup" })
        assertNull(error)
        assertEquals(listOf("lookup", "remove", "cleanup"), calls)
    }

    @Test fun rowFailureKeepsSavedAndPlaybackUntilMissingFileRetrySucceeds() = runBlocking {
        for (throws in listOf(false, true)) {
            val dir = temp.newFolder()
            val file = dir.resolve("123.m4a").apply { writeText("fixture") }
            val item = clip(file)
            val positions = PlaybackPositions()
            val position = positions.forRecording(item).apply { save(Playback(5000, 2000)) }
            val saved = Session(Stage.Saved, result = item)
            var session = saved
            var row: RecordingEntity? = item
            val cleanup = {
                assertNull(row)
                positions.remove(item)
                session = session.afterSavedDeletion(item)
            }
            val failure = deleteRecording(dir, item, { row }, { _, _ ->
                assertFalse(file.exists())
                if (throws) error("database unavailable")
                0
            }, cleanup)
            assertEquals("录音文件已移除，记录删除失败，请重试。", failure)
            assertSame(saved, session)
            assertSame(position, positions.forRecording(item))
            assertEquals(2000L, position.restore(5000).position)

            val retry = deleteRecording(dir, item, { row }, { _, _ ->
                assertFalse(file.exists())
                row = null
                1
            }, cleanup)
            assertNull(retry)
            assertEquals(Session(), session)
            assertEquals(0L, positions.forRecording(item).restore(5000).position)
        }
    }

    @Test fun savedSessionChangesOnlyForMatchingIdentity() {
        val item = clip(File("123.m4a"))
        val saved = Session(Stage.Saved, result = item, recovering = true)
        val otherId = item.copy(id = 124)
        val otherFile = item.copy(fileName = "124.m4a")
        for (other in listOf(otherId, otherFile)) {
            assertSame(saved, saved.afterSavedDeletion(other))
            assertSame(saved, saved.afterSavedRename(other, "新标题", 999))
        }
        val renamed = saved.afterSavedRename(item, " 采访 ", 999)
        assertEquals(saved.copy(result = item.copy(title = "采访", titleIsCustom = true, updatedAt = 999)), renamed)
        assertEquals(Session(), renamed.afterSavedDeletion(item))
    }
}
