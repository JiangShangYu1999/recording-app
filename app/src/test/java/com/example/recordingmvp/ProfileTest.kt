package com.example.recordingmvp

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun successfulSaveSurvivesCleanupException() {
        val store = ProfileStore(temp.root)
        val draft = Profile("新昵称", temp.newFile("avatar-new.png").name)
        assertNull(store.finish(Editor(draft), true) { throw SecurityException() })
        assertEquals(draft, store.saved.value)
    }

    @Test fun discardClosesEvenWhenCleanupThrows() {
        val store = ProfileStore(temp.root)
        assertNull(store.finish(Editor(Profile("草稿")), false) { throw SecurityException() })
        assertEquals(Profile(), store.saved.value)
        assertFalse(java.io.File(temp.root, "current").exists())
    }

    @Test fun cleanupProtectsSavedAndSelectedFiles() {
        val store = ProfileStore(temp.root)
        val old = temp.newFile("avatar-old.png")
        val draft = temp.newFile("avatar-new.png")
        val unused = temp.newFile("avatar-unused.png")
        val other = temp.newFile("avatar-data.txt")
        store.save(Profile("原名", old.name))
        store.cleanup(draft.name)
        assertTrue(old.exists() && draft.exists() && other.exists())
        assertFalse(unused.exists())
        assertNull(store.finish(Editor(Profile("新名", draft.name)), false))
        assertTrue(old.exists() && !draft.exists())
        val next = temp.newFile("avatar-next.png")
        assertNull(store.finish(Editor(Profile("新名", next.name)), true))
        assertTrue(next.exists() && !old.exists())
    }

    @Test fun failedSaveKeepsSelectedDraftForRetry() {
        val store = ProfileStore(temp.root)
        val draft = Profile("重试", temp.newFile("avatar-retry.png").name)
        temp.newFolder("next")
        val failed = requireNotNull(store.finish(Editor(draft), true))
        assertEquals(draft, failed.draft)
        assertTrue(!failed.busy && failed.error != null)
        assertTrue(java.io.File(temp.root, draft.avatar!!).exists())
    }

    @Test fun defaultsAndBlanks() {
        assertEquals("录音用户", Profile().name)
        assertEquals("录", initial("  "))
        assertEquals("请输入昵称", nicknameError(""))
        assertEquals("请输入昵称", nicknameError(" 　"))
        assertFalse(Profile(" 录音用户 ").changed(Profile()))
    }

    @Test fun unicodeBoundaries() {
        assertNull(nicknameError("录".repeat(12)))
        assertEquals("昵称最多 12 个字", nicknameError("录".repeat(13)))
        assertNull(nicknameError("👩‍💻".repeat(12)))
        assertEquals("👩‍💻", initial(" 👩‍💻测试"))
        assertEquals("e\u0301", initial("e\u0301cho"))
    }

    @Test fun resetIsDraftOnly() {
        val saved = Profile("小林", "avatar-123.png")
        val draft = saved.resetAvatar()
        assertEquals("小林", draft.name)
        assertTrue(draft.changed(saved))
        assertEquals("avatar-123.png", saved.avatar)
        assertFalse(draft.resetAvatar().changed(draft))
    }

    @Test fun persistNameAndAvatar() {
        temp.newFile("avatar-123.png")
        ProfileStore(temp.root).save(Profile("  小林 ", "avatar-123.png"))
        val reopened = ProfileStore(temp.root)
        reopened.load()
        assertEquals(Profile("小林", "avatar-123.png"), reopened.saved.value)
    }

    @Test fun failedWriteKeepsPreviousProfile() {
        val store = ProfileStore(temp.root)
        val original = Profile("小林")
        store.save(original)
        temp.newFolder("next")
        assertTrue(runCatching { store.save(Profile("小雨")) }.isFailure)
        assertEquals(original, store.saved.value)
        val reopened = ProfileStore(temp.root)
        reopened.load()
        assertEquals(original, reopened.saved.value)
    }
}
