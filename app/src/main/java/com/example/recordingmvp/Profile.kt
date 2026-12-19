package com.example.recordingmvp

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.text.BreakIterator
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Profile(val name: String = "录音用户", val avatar: String? = null) {
    fun resetAvatar() = copy(avatar = null)
    fun normalized() = copy(name = name.trim())
    fun changed(saved: Profile) = normalized() != saved
}

fun nicknameError(name: String) = when (titleLength(name)) {
    0 -> "请输入昵称"
    in 1..12 -> null
    else -> "昵称最多 12 个字"
}

fun initial(name: String): String {
    val text = name.trim().ifEmpty { Profile().name }
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    return text.substring(0, iterator.next())
}

// The manifest is replaced only after the selected image is fully written.
class ProfileStore(private val dir: File) {
    private val avatarName = Regex("avatar-[a-zA-Z0-9-]+[.]png")
    private val manifest = File(dir, "current")
    private val state = MutableStateFlow(Profile())
    val saved = state.asStateFlow()

    fun load() {
        if (manifest.isFile) {
            manifest.inputStream().buffered().let { java.io.DataInputStream(it) }.use {
                val name = it.readUTF()
                val image = it.readUTF().takeIf { value -> value.matches(avatarName) }
                state.value = Profile(name, image)
            }
        }
    }

    fun finish(editor: Editor, save: Boolean, clean: () -> Unit = { cleanup() }): Editor? {
        if (save) try {
            save(editor.draft)
        } catch (_: Exception) {
            return editor.copy(busy = false, error = "保存失败，修改已保留。")
        }
        runCatching { clean() }
        return null
    }

    fun cleanup(selected: String? = null) {
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (file in files) {
            if (file.name.matches(avatarName) && file.name != saved.value.avatar && file.name != selected) {
                runCatching { if (file.isFile) file.delete() }
            }
        }
    }

    fun save(draft: Profile) {
        val profile = draft.normalized()
        require(nicknameError(profile.name) == null)
        profile.avatar?.let { require(it.matches(avatarName) && File(dir, it).isFile) }
        dir.mkdirs()
        val temp = File(dir, "next")
        temp.outputStream().use { stream ->
            val data = java.io.DataOutputStream(stream)
            data.writeUTF(profile.name)
            data.writeUTF(profile.avatar.orEmpty())
            data.flush()
            stream.fd.sync()
        }
        Files.move(temp.toPath(), manifest.toPath(), ATOMIC_MOVE)
        state.value = profile
    }
}

data class Editor(val draft: Profile, val busy: Boolean = false, val error: String? = null)

class ProfileModel(private val app: Application) : AndroidViewModel(app) {
    private val dir = File(app.noBackupFilesDir, "profile")
    private val store = ProfileStore(dir)
    val saved = store.saved
    private val editing = MutableStateFlow<Editor?>(null)
    val editor = editing.asStateFlow()
    private val loaded = viewModelScope.async(Dispatchers.IO) {
        runCatching { store.load() }.isSuccess
    }
    private val readFailure = MutableStateFlow(false)
    val unreadable = readFailure.asStateFlow()

    fun begin() {
        viewModelScope.launch {
            val success = loaded.await() || withContext(Dispatchers.IO) { runCatching { store.load() }.isSuccess }
            readFailure.value = !success
            if (success && editing.value == null) editing.value = Editor(saved.value)
        }
    }

    fun change(profile: Profile) {
        if (editing.value?.busy == false) editing.value = Editor(profile)
    }

    fun pickerUnavailable() {
        editing.value = editing.value?.copy(error = "暂时无法打开系统相册，请稍后重试。")
    }

    fun select(uri: Uri) {
        val current = editing.value ?: return
        if (current.busy) return
        editing.value = current.copy(busy = true)
        viewModelScope.launch {
            editing.value = try {
                val name = withContext(Dispatchers.IO) {
                    val source = ImageDecoder.createSource(app.contentResolver, uri)
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val w = info.size.width
                        val h = info.size.height
                        val scale = minOf(1f, 384f / maxOf(w, h))
                        decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    try {
                        dir.mkdirs()
                        val file = File.createTempFile("avatar-", ".png", dir)
                        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        store.cleanup(file.name)
                        file.name
                    } finally {
                        bitmap.recycle()
                    }
                }
                Editor(current.draft.copy(avatar = name))
            } catch (_: Exception) {
                current.copy(error = "无法读取这张照片，请重新选择。")
            }
        }
    }

    fun avatarFile(name: String) = File(dir, name)

    fun finish(save: Boolean) {
        val current = editing.value ?: return
        if (current.busy) return
        editing.value = current.copy(busy = true)
        viewModelScope.launch {
            editing.value = withContext(Dispatchers.IO) { store.finish(current, save) }
        }
    }
}
