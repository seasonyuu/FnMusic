package com.seasonyuu.fnmusic.core.automix

import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Tiny local archives exercise the real installer without downloading model weights. */
class AutoMixComponentManagerTest {
    private class Fixture {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "model-test-${UUID.randomUUID()}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requests = Collections.synchronizedList(mutableListOf<AutoMixComponent>())
        @Volatile var failSecond = false
        @Volatile var blockSecond = false
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val archives = AutoMixComponent.entries.associateWith { id ->
            val prefix = id.name.lowercase()
            val files = linkedMapOf("$prefix.onnx" to byteArrayOf(1, 2, 3), "$prefix.check.json" to "{}".toByteArray())
            val manifest = JSONObject().put("files", JSONArray().apply {
                files.forEach { (name, bytes) -> put(JSONObject().put("file", name).put("bytes", bytes.size).put("sha256", digest(bytes))) }
            }).toString().toByteArray()
            files["manifest.json"] = manifest
            files["LICENSE.txt"] = "Test fixture".toByteArray()
            val bytes = ByteArrayOutputStream().also { buffer ->
                ZipOutputStream(buffer).use { zip -> files.forEach { (name, data) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
                } }
            }.toByteArray()
            ModelAsset(id, "$prefix.zip", bytes.size.toLong(), digest(bytes), prefix, digest(manifest)) to bytes
        }
        val manager = AutoMixComponentManager(root, scope, true, archives.values.map { it.first },
            OkHttpClient.Builder().addInterceptor { chain ->
                val id = archives.entries.first { chain.request().url.encodedPath.endsWith(it.value.first.archive) }.key
                requests += id
                if (id == AutoMixComponent.Demucs && blockSecond) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (id == AutoMixComponent.Demucs && failSecond) 500 else 200).message("Fixture")
                    .body(archives.getValue(id).second.toResponseBody()).build()
            }.build())
        suspend fun idle() = withTimeout(10_000) { manager.operation.first { it == AutoMixModelOperation.Idle } }
        suspend fun close() {
            release.countDown()
            manager.cancelDownload()
            scope.coroutineContext.job.cancelAndJoin()
            root.deleteRecursively()
        }
        companion object {
            fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    @Test fun allDownloadsAreSerializedAndAllRemovalDeletesBothModels() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.manager.downloadAll()
            fixture.manager.downloadAll()
            fixture.idle()
            assertEquals(AutoMixComponent.entries, fixture.requests)
            assertTrue(fixture.manager.available())
            fixture.manager.removeAll()
            assertFalse(fixture.manager.available())
            fixture.idle()
            assertTrue(fixture.manager.components.value.all { it.phase == AutoMixComponentPhase.Missing })
            assertTrue(AutoMixComponent.entries.none { fixture.manager.directory(it).exists() })
        } finally { fixture.close() }
    }

    @Test fun retryCompletesThePairWithoutDownloadingTheInstalledModelAgain() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.failSecond = true
            fixture.manager.downloadAll()
            fixture.idle()
            assertFalse(fixture.manager.available())
            assertEquals(AutoMixComponentPhase.Installed, fixture.manager.components.value[0].phase)
            assertEquals(AutoMixComponentPhase.Error, fixture.manager.components.value[1].phase)
            fixture.failSecond = false
            fixture.manager.downloadAll()
            fixture.idle()
            assertTrue(fixture.manager.available())
            assertEquals(1, fixture.requests.count { it == AutoMixComponent.Beat })
        } finally { fixture.close() }
    }

    @Test fun cancelStopsTheBatchAndAllowsRetryWithoutConcurrentRemoval() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.blockSecond = true
            fixture.manager.downloadAll()
            assertTrue(fixture.entered.await(5, TimeUnit.SECONDS))
            fixture.manager.removeAll()
            assertEquals(AutoMixModelOperation.Downloading, fixture.manager.operation.value)
            fixture.manager.cancelDownload()
            fixture.release.countDown()
            fixture.idle()
            assertFalse(fixture.manager.available())
            assertEquals(AutoMixComponentPhase.Missing, fixture.manager.components.value[1].phase)
            assertTrue(fixture.root.listFiles().orEmpty().none { it.name.startsWith("staging-") })
            fixture.blockSecond = false
            fixture.manager.downloadAll()
            fixture.idle()
            assertTrue(fixture.manager.available())
            assertEquals(1, fixture.requests.count { it == AutoMixComponent.Beat })
        } finally { fixture.close() }
    }
}
