package com.volna.player.catalog

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Short-lived, in-memory cache for public catalog metadata. Null/failed responses are not stored. */
internal class CatalogSnapshots<K, V>(
    private val capacity: Int,
    private val ttlMs: Long,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Entry<V>(val storedAtMs: Long, val value: V)
    private val entries = LinkedHashMap<K, Entry<V>>(capacity, 0.75f, true)

    suspend fun getOrLoad(key: K, load: suspend () -> V?): V? {
        synchronized(entries) {
            val current = entries[key]
            if (current != null) {
                if (clockMs() - current.storedAtMs < ttlMs) return current.value
                entries.remove(key)
            }
        }
        val value = load() ?: return null
        currentCoroutineContext().ensureActive()
        synchronized(entries) {
            entries[key] = Entry(clockMs(), value)
            if (entries.size > capacity) {
                val iterator = entries.entries.iterator()
                iterator.next()
                iterator.remove()
            }
        }
        return value
    }
}
