package com.volna.player.catalog

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CatalogSnapshotsTest {
    @Test
    fun reopeningSameAlbumUsesOneRequestUntilExpiry() = runBlocking {
        var clock = 0L
        var requests = 0
        val cache = CatalogSnapshots<Long, List<String>>(2, 10) { clock }
        suspend fun load() = cache.getOrLoad(42L) {
            requests++
            listOf("song")
        }

        assertEquals(listOf("song"), load())
        assertEquals(listOf("song"), load())
        assertEquals(listOf("song"), load()) // 3 opens, exactly 1 lookup
        assertEquals(1, requests)
        clock = 10
        assertEquals(listOf("song"), load())
        assertEquals(2, requests)
    }

    @Test
    fun failedResponsesAreNotCachedAndOldestUnusedKeyIsEvicted() = runBlocking {
        val cache = CatalogSnapshots<Int, String>(2, 100) { 0 }
        assertNull(cache.getOrLoad(1) { null })
        assertEquals("first", cache.getOrLoad(1) { "first" })
        assertEquals("second", cache.getOrLoad(2) { "second" })
        assertEquals("first", cache.getOrLoad(1) { "incorrect" })
        cache.getOrLoad(3) { "third" }
        assertEquals("second updated", cache.getOrLoad(2) { "second updated" })
    }

    @Test
    fun catalogReaderPreservesUtf8AndRejectsOversizedResponses() {
        val bytes = "тест".toByteArray(Charsets.UTF_8)
        assertEquals("тест", runBlocking { readCatalogBody(ByteArrayInputStream(bytes), bytes.size) })
        assertThrows(IOException::class.java) {
            runBlocking { readCatalogBody(ByteArrayInputStream(bytes), bytes.size - 1) }
        }
    }
}
