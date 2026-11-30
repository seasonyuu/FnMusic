package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModelArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun oversizedDownloadStopsBeforeWritingBeyondManifest() {
        val target = File(temp.root, "download")
        assertThrows(IllegalStateException::class.java) {
            ModelArchive.download(ByteArrayInputStream(ByteArray(1000)), target, 100, "invalid")
        }
        assertFalse(target.exists())
    }
    @Test fun corruptDigestAndCancellationRemovePartialFile() {
        val target = File(temp.root, "download")
        assertThrows(IllegalStateException::class.java) {
            ModelArchive.download(ByteArrayInputStream(ByteArray(100)), target, 100, "invalid")
        }
        assertFalse(target.exists())
        assertThrows(InterruptedException::class.java) {
            ModelArchive.download(ByteArrayInputStream(ByteArray(100)), target, 100, "invalid", { throw InterruptedException() })
        }
        assertFalse(target.exists())
    }
    @Test fun traversalAndZipBombCannotEscapeOrLeavePartialInstall() {
        for (name in listOf("../escape", "weights.onnx")) {
            val zip = temp.newFile()
            ZipOutputStream(zip.outputStream()).use { stream ->
                stream.putNextEntry(ZipEntry(name)); stream.write(ByteArray(10000)); stream.closeEntry()
            }
            val destination = File(temp.root, "staging")
            assertThrows(IllegalStateException::class.java) {
                ModelArchive.extract(zip, destination, setOf("weights.onnx"), 100)
            }
            assertFalse(destination.exists())
            assertFalse(File(temp.root, "escape").exists())
        }
    }
    @Test fun completeArchiveRoundTripsAndRequiresEveryFile() {
        val zip = temp.newFile()
        ZipOutputStream(zip.outputStream()).use { stream ->
            stream.putNextEntry(ZipEntry("weights.onnx")); stream.write(byteArrayOf(1,2,3)); stream.closeEntry()
        }
        val destination = File(temp.root, "staging")
        ModelArchive.extract(zip, destination, setOf("weights.onnx"), 3)
        assertArrayEquals(byteArrayOf(1,2,3), File(destination, "weights.onnx").readBytes())
        val downloaded = File(temp.root, "downloaded")
        zip.inputStream().use { ModelArchive.download(it, downloaded, zip.length(), ModelArchive.digest(zip)) }
        assertEquals(ModelArchive.digest(zip), ModelArchive.digest(downloaded))
    }
}
