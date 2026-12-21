package com.example.recordingmvp

import java.io.File
import java.security.MessageDigest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalTranscriptionTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun modelDownloadViewUsesActualProgressAndOffersRetry() {
        assertEquals("下载模型", ModelState.Missing.downloadUi().action)
        assertFalse(ModelState.Downloading(256, null).downloadUi().text.contains('%'))
        assertTrue(ModelState.Downloading(256, 1024).downloadUi().text.contains("25%"))
        assertEquals("重新下载", ModelState.Failed("校验失败").downloadUi().action)
        assertNull(ModelState.Ready.downloadUi().action)
    }

    @Test fun downloadVerificationRequiresBothLengthAndDigest() {
        val bytes = "official test artifact".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val expected = digest.joinToString("") { "%02x".format(it) }
        verifyModelDownload(bytes.size.toLong(), digest, bytes.size.toLong(), expected)
        assertThrows(ModelArchiveMismatch::class.java) {
            verifyModelDownload(bytes.size.toLong() + 1, digest, bytes.size.toLong(), expected)
        }
        assertThrows(ModelArchiveMismatch::class.java) {
            verifyModelDownload(bytes.size.toLong(), ByteArray(32), bytes.size.toLong(), expected)
        }
        assertFalse(hasModelFiles(files.root))
    }

    @Test fun modelArchiveExtractsOnlyRequiredFilesAndKeepsLicense() {
        val archive = fixture("model.int8.onnx", "tokens.txt", "LICENSE", "README.md", "test_wavs/zh.wav")
        val target = files.newFolder()
        extractModelArchive(archive, target)
        assertTrue(hasModelFiles(target))
        assertEquals(setOf("model.int8.onnx", "tokens.txt", "LICENSE", "README.md"), target.list()?.toSet())
        assertEquals("LICENSE contents", File(target, "LICENSE").readText())
    }

    @Test fun incompleteModelArchiveCannotBeUsed() {
        val archive = fixture("model.int8.onnx", "LICENSE")
        val target = files.newFolder()
        assertThrows(IllegalStateException::class.java) { extractModelArchive(archive, target) }
        assertFalse(hasModelFiles(target))
    }

    @Test fun resamplingPreservesSampleRangeAndDuration() {
        val pcm = FloatArray(48_000) { it.toFloat() / 48_000 }
        val result = resampleMono(pcm, 12_000, 36_000, 48_000)
        assertEquals(8_000, result.size)
        assertEquals(.25f, result.first(), .00001f)
        assertEquals(.7499375f, result.last(), .00001f)
    }

    private fun fixture(vararg names: String): File = files.newFile().also { archive ->
        TarArchiveOutputStream(BZip2CompressorOutputStream(archive.outputStream())).use { tar ->
            for (name in names) {
                val bytes = "$name contents".toByteArray()
                val entry = TarArchiveEntry("${LocalTranscriptionModel.ARCHIVE_FOLDER}/$name").apply {
                    size = bytes.size.toLong()
                }
                tar.putArchiveEntry(entry)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
    }
}
