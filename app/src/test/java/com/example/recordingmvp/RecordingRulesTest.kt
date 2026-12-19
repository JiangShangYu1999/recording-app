package com.example.recordingmvp

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingRulesTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = LocalDateTime.of(2026, 12, 19, 9, 5, 43).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val yesterday = now - 86400000
    private fun clip(time: Long, duration: Long) = RecordingEntity(time, "", "", "", "", duration, 1, time, time, "Saved", "")

    @Test fun scanWaitsUntilSavedResultDismissed() {
        val saved = Session(Stage.Saved, result = clip(1, 2), recovering = true)
        assertSame(saved, saved.beginScan())
        val finalizing = Session(Stage.Finalizing)
        assertSame(finalizing, finalizing.beginScan())
        assertSame(finalizing, finalizing.leaveSaved())
        assertEquals(Session(), saved.leaveSaved())
        assertEquals(Stage.Starting, saved.leaveSaved().beginScan().stage)
    }

    @Test fun staleDiscardCannotOverwriteNewOperation() {
        val target = java.io.File("123.m4a")
        val busy = Session(Stage.Failed, file = target, deleting = true)
        for (state in listOf(busy.copy(deleting = false), busy.copy(file = java.io.File("456.m4a")),
            Session(Stage.Finalizing, file = target), Session(Stage.Starting))) {
            assertSame(state, state.discardFailed(target, 3, 3))
        }
        assertSame(busy, busy.discardFailed(target, 2, 3))
        val failed = busy.discardFailed(target, 3, 3)
        assertFalse(failed.deleting)
        assertEquals(target, failed.file)
        assertTrue(failed.message.contains("删除失败"))
    }

    @Test fun titleStoredAtCompletionDoesNotDrift() {
        val record = clip(yesterday, 5000).copy(title = defaultTitle(yesterday, yesterday + 5000))
        assertEquals("录音 09:05", record.title)
        assertNotEquals(defaultTitle(record.createdAt, now), record.title)
        assertFalse(record.titleIsCustom)
    }

    @Test fun migrationOnlyAddsDefaultFlag() {
        assertEquals("ALTER TABLE RecordingEntity ADD COLUMN titleIsCustom INTEGER NOT NULL DEFAULT 0",
            TITLE_MIGRATION_SQL)
    }

    @Test fun discardIsRepeatableAndProtectsSavedFiles() {
        val pending = temp.newFile("10.m4a")
        val saved = temp.newFile("11.m4a")
        val names = setOf(saved.name)
        assertTrue(discardPending(temp.root, pending, names))
        assertFalse(pending.exists())
        assertTrue(discardPending(temp.root, pending, names))
        assertFalse(discardPending(temp.root, saved, names))
        assertTrue(saved.exists())
        val invalid = temp.newFile("hello.m4a")
        assertFalse(discardPending(temp.root, invalid, names))
        assertTrue(invalid.exists())
    }

    @Test fun settingsGrantClearsOnlyPermissionErrorsAndKeepsPendingFiles() {
        val denied = Session(Stage.Failed, permissionIssue = true)
        assertSame(denied, denied.afterPermissionCheck(false))
        assertEquals(Stage.Idle, denied.afterPermissionCheck(true).stage)
        val otherFailure = Session(Stage.Failed, message = "保存失败")
        assertSame(otherFailure, otherFailure.afterPermissionCheck(true))
        val file = temp.newFile("1234.m4a")
        val pending = denied.copy(file = file).afterPermissionCheck(true)
        assertEquals(file, pending.file)
        assertEquals(Stage.Failed, pending.stage)
        assertFalse(pending.permissionIssue)
        assertEquals("录音已中断，请重试保存。", pending.message)
    }

    @Test fun titleFollowsDay() {
        assertEquals("录音 09:05", defaultTitle(now, now))
        assertEquals("录音 12月18日 09:05", defaultTitle(yesterday, now))
    }

    @Test fun duplicateSaveKeepsOriginalTitleAndMetadata() = kotlinx.coroutines.runBlocking {
        var stored: RecordingEntity? = null
        val dao = object : Recordings {
            override fun watch() = kotlinx.coroutines.flow.emptyFlow<List<RecordingEntity>>()
            override suspend fun names() = listOfNotNull(stored?.fileName)
            override suspend fun byName(name: String) = stored?.takeIf { it.fileName == name }
            override suspend fun insert(item: RecordingEntity): Long {
                check(stored == null)
                stored = item
                return item.id
            }
        }
        val original = clip(yesterday, 5000).copy(fileName = "$yesterday.m4a", title = "采访", titleIsCustom = true)
        dao.saveOnce(original)
        val repeat = original.copy(title = defaultTitle(yesterday, now), titleIsCustom = false, updatedAt = now)
        assertEquals(original, dao.saveOnce(repeat))
        assertEquals(original, stored)
    }

    @Test fun sumsBeforeTruncatingAndExcludesYesterday() {
        val items = listOf(clip(now, 10999), clip(now - 10, 13001), clip(yesterday, 80000))
        assertEquals(Today(2, 24000), todayStats(items, now))
        assertEquals(Today(0, 0), todayStats(emptyList(), now))
    }

    @Test fun minuteBoundary() {
        assertEquals(0L to "秒", overviewTime(0))
        assertEquals(59L to "秒", overviewTime(59999))
        assertEquals(1L to "分钟", overviewTime(60000))
        assertEquals("00:05", clock(5999))
        assertEquals("不足 1 秒", durationText(999))
        assertEquals("1分5秒", durationText(65999))
    }

    @Test fun onlyPendingLocalFilesInOrder() {
        val dir = temp.root
        val later = temp.newFile("100.m4a")
        val first = temp.newFile("20.m4a")
        val saved = temp.newFile("1.m4a")
        temp.newFile("0001.m4a")
        temp.newFolder("2.m4a")
        val names = setOf(saved.name)
        assertFalse(isPending(dir, saved, names))
        assertFalse(isPending(dir, temp.newFolder("other").resolve("3.m4a").apply { createNewFile() }, names))
        assertEquals(first, nextPending(dir, names))
        assertTrue(first.delete())
        assertEquals(later, nextPending(dir, names))
        assertNull(nextPending(dir, names + later.name))
    }

    @Test fun waveformSettlesAtRest() {
        var levels = sampleLevels(emptyList(), 99999)
        assertTrue(levels.single() in .1f..0.9f)
        repeat(24) { levels = sampleLevels(levels, 10) }
        assertEquals(List(15) { 0f }, levels)
        assertTrue(sampleLevels(levels, -1).isEmpty())
    }
}
