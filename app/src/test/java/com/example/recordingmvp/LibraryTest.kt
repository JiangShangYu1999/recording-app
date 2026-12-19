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
            override fun search(pattern: String) = emptyFlow<List<RecordingEntity>>()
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
}
