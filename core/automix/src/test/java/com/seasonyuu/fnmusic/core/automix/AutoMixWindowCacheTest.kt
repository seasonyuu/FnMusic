package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.File

class AutoMixWindowCacheTest {
    @Test fun pinsSurviveEvictionAndReleaseIsIdempotent() {
        val root = Files.createTempDirectory("automix-cache").toFile()
        try {
            val cache = AutoMixWindowCache(root)
            val plan = AutoMixArrangement(AutoMixCandidate(0.0, 0.0, 4000.0, 1.0, AutoMixStrategy.Bridge),
                List(8) { StemEnvelope(0.0, 4000.0) })
            fun install(key: String): PreparedAutoMix {
                val directory = cache.begin()
                val a = File(directory, "a").apply { writeBytes(ByteArray(32)) }
                val b = File(directory, "b").apply { writeBytes(ByteArray(32)) }
                return cache.install(key, directory, plan, PreparedStemWindow(a, 0.0, 1, 1.0), PreparedStemWindow(b, 0.0, 1, 1.0))
            }
            val first = install("first")
            repeat(6) { install("$it").close() }
            assertTrue(first.outgoing.file.exists())
            val secondLease = cache.acquire("first")!!
            first.close(); first.close()
            repeat(6) { install("again-$it").close() }
            assertTrue(secondLease.outgoing.file.exists())
            secondLease.close()
            repeat(6) { install("last-$it").close() }
            assertFalse(secondLease.outgoing.file.exists())
            assertNull(cache.acquire("first"))
        } finally { root.deleteRecursively() }
    }
}
