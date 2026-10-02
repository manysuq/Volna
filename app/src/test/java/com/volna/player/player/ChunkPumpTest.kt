package com.volna.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Сшивка кусков потока.
 *
 * Главный случай из отчёта: на первом мегабайте трек начиналcя заново —
 * как при обычном прослушивании, так и при перемотке. Причина в том, что конец
 * куска уезжал наружу как конец файла.
 */
class ChunkPumpTest {

    /** Кусок: сколько байт в нём и с какой позиции он начинается. */
    private class FakeStream(val total: Int, val chunk: Int) {
        val data = ByteArray(total) { (it % 251).toByte() }
        var chunkStart = 0
        private var chunkEnd = 0
        var opened = mutableListOf<Long>()

        fun open(position: Long) {
            opened += position
            chunkStart = position.toInt()
            chunkEnd = minOf(chunkStart + chunk, total)
        }

        /** Чтение из куска; -1 на его конце. Больше, чем кусок содержит, не отдаём. */
        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val available = chunkEnd - chunkStart
            if (available <= 0) return -1
            val n = minOf(available, length)
            System.arraycopy(data, chunkStart, buffer, offset, n)
            chunkStart += n
            return n
        }
    }

    private fun pumpFor(stream: FakeStream, startAt: Long = 0L): ChunkPump {
        val pump = ChunkPump(
            openChunk = { position -> stream.open(position) },
            readChunk = { buffer, offset, length -> stream.read(buffer, offset, length) },
        )
        pump.startAt(startAt)
        pump.total = stream.total.toLong()
        stream.open(startAt)
        return pump
    }

    private fun readAll(pump: ChunkPump, stream: FakeStream, block: Int = 16): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(block)
        while (true) {
            val n = pump.read(buffer, 0, block)
            if (n <= 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Главный случай: трек длиннее куска — и он не обрывается на мегабайте. */
    @Test
    fun `трек длиннее куска читается целиком`() {
        val stream = FakeStream(total = 5000, chunk = 1024)
        val pump = pumpFor(stream)

        val read = readAll(pump, stream)

        assertEquals(5000, read.size)
        assertArrayEqualsBytes(stream.data, read)
        // Куски должны идти подряд, без дыр и без повторов.
        assertEquals(listOf(0L, 1024L, 2048L, 3072L, 4096L), stream.opened)
    }

    /** Позиция, на которой открыли поток, — первая позиция первого куска. */
    @Test
    fun `после перемотки читаем с нужного места`() {
        val stream = FakeStream(total = 5000, chunk = 1024)
        val pump = pumpFor(stream, startAt = 3000L)

        val read = readAll(pump, stream)

        assertEquals(2000, read.size)
        assertEquals(listOf(3000L, 4024L), stream.opened)
    }

    /** Последний кусок короче остальных, и это нормально: EOS наступает по размеру потока. */
    @Test
    fun `последний кусок короче и заканчивает поток`() {
        val stream = FakeStream(total = 2500, chunk = 1024)
        val pump = pumpFor(stream)

        val read = readAll(pump, stream)

        assertEquals(2500, read.size)
        assertEquals(listOf(0L, 1024L, 2048L), stream.opened)
    }

    /** Размер потока неизвестен: конец куска считаем концом потока, как раньше. */
    @Test
    fun `без размера потока конец куска это конец потока`() {
        val stream = FakeStream(total = 5000, chunk = 1024)
        val pump = ChunkPump(
            openChunk = { position -> stream.open(position) },
            readChunk = { buffer, offset, length -> stream.read(buffer, offset, length) },
        )
        pump.startAt(0L)
        stream.open(0L)

        val read = readAll(pump, stream)

        assertEquals(1024, read.size)
        assertEquals(listOf(0L), stream.opened)
    }

    /**
     * Пустые куски при известном размере потока: крутить бесконечно нельзя.
     * Позиция не растёт — значит, отдаём честный конец потока.
     */
    @Test
    fun `пустые куски не крутят поток вечно`() {
        var opens = 0
        val pump = ChunkPump(
            openChunk = { opens++ },
            readChunk = { _, _, _ -> -1 },
        )
        pump.startAt(0L)
        pump.total = 1000L

        assertEquals(-1, pump.read(ByteArray(16), 0, 16))
        assertTrue("перебор кусков должен быть ограничен, а не бесконечен", opens <= 8)
    }

    private fun assertArrayEqualsBytes(expected: ByteArray, actual: ByteArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("байт №$i", expected[i].toInt(), actual[i].toInt())
        }
    }
}
