package com.volna.player.catalog

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val MAX_CATALOG_BYTES = 2 * 1024 * 1024

/** This reader runs on Dispatchers.IO; check cancellation between blocking reads. */
internal suspend fun readCatalogBody(input: InputStream, maxBytes: Int = MAX_CATALOG_BYTES): String {
    val context = currentCoroutineContext()
    val buffer = ByteArray(8 * 1024)
    val result = ByteArrayOutputStream()
    while (true) {
        context.ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        if (count > maxBytes - result.size()) throw IOException("Catalog response is too large")
        result.write(buffer, 0, count)
    }
    context.ensureActive()
    return result.toString(Charsets.UTF_8.name())
}
