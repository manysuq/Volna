package com.volna.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор Content-Range.
 *
 * От него зависит, где кончается трек: без размера потока конец куска нельзя
 * отличить от конца песни, и сшивка превращается в кручение.
 */
class StreamChunksTest {

    private fun headers(vararg pairs: Pair<String, String>): Map<String, List<String>> =
        pairs.associate { it.first to listOf(it.second) }

    @Test
    fun `размер потока берётся из Content-Range`() {
        val h = headers("Content-Range" to "bytes 175454-1204029/1234567")
        assertEquals(1234567L, StreamChunks.totalFrom(h))
        assertEquals(175454L, StreamChunks.startFrom(h))
    }

    @Test
    fun `регистр заголовка и пробелы не важны`() {
        val h = headers("content-range" to "  BYTES 0-1048575/2097152 ")
        assertEquals(2097152L, StreamChunks.totalFrom(h))
        assertEquals(0L, StreamChunks.startFrom(h))
    }

    @Test
    fun `без заголовка размер неизвестен`() {
        assertNull(StreamChunks.totalFrom(headers("Accept" to "*/*")))
        assertNull(StreamChunks.startFrom(headers()))
    }

    /** Звёздочки вместо чисел (неизвестная длина) — тоже неизвестно. */
    @Test
    fun `неразобранный заголовок это неизвестный размер`() {
        assertNull(StreamChunks.totalFrom(headers("Content-Range" to "bytes */*")))
    }

    @Test
    fun `с позиции ноль ответ без Content-Range годен`() {
        assertFalse(StreamChunks.servedFromAnotherPlace(headers(), requested = 0L))
    }

    /**
     * Главный случай с перемоткой: сервер проигнорировал диапазон и отдал файл
     * с начала. Принять такое нельзя — плеер услышал бы начало вместо середины.
     */
    @Test
    fun `ответ с начала вместо середины отвергаем`() {
        val h = headers("Content-Range" to "bytes 0-1048575/1234567")
        assertTrue(StreamChunks.servedFromAnotherPlace(h, requested = 175454L))
        assertFalse(StreamChunks.servedFromAnotherPlace(h, requested = 0L))
    }

    /** Тот же случай без Content-Range: на позиции 0 это норма, в середине — нет. */
    @Test
    fun `ответ без Content-Range в середине отвергаем`() {
        assertTrue(StreamChunks.servedFromAnotherPlace(headers(), requested = 175454L))
    }
}
