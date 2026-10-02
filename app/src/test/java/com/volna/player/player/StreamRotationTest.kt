package com.volna.player.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Порядок смены ссылки на поток.
 *
 * Замеры, на которых стояло правило «менять ссылку заранее», были неверными:
 * ссылка не умирает на мегабайте, а отдаёт только первые ~1 МБ файла, и
 * обновление ссылки не помогает. Теперь такие ссылки отсекаются проверкой, а
 * здесь осталась страховка от протухшей ссылки.
 */
class StreamRotationTest {

    @Test
    fun `свежая ссылка не трогается`() {
        assertFalse(StreamRotation.shouldRotate(consumedBytes = 0, forced = false))
        assertFalse(StreamRotation.shouldRotate(consumedBytes = 100_000, forced = false))
    }

    /**
     * Порог больше не охраняет границу 403.
     *
     * Раньше он стоял ниже мегабайта, потому что ссылка «умирала» на мегабайте.
     * Замер был неверный: ссылка отдаёт только первые ~1 МБ файла, и новая
     * ссылка отдаёт то же самое окно — ротацией это не лечится. Такие ссылки
     * теперь отвергаются проверкой до плеера, а порог остался страховкой от
     * протухшей ссылки и стоит на несколько мегабайт.
     */
    @Test
    fun `порог не привязан к границе мегабайта`() {
        assertTrue(
            "ссылка перестала умирать на мегабайте: порог должен быть выше него",
            StreamRotation.ROTATE_AFTER_BYTES > 1024L * 1024,
        )
        assertTrue(
            "мегабайт — это около минуты звука, и раньше порог был на этом уровне",
            StreamRotation.ROTATE_AFTER_BYTES >= 1024L * 1024,
        )
        assertFalse(
            "мегабайт звука ссылку уже не трогает",
            StreamRotation.shouldRotate(consumedBytes = 1024L * 1024, forced = false),
        )
        assertFalse(
            "до порога ссылку не трогаем",
            StreamRotation.shouldRotate(
                consumedBytes = StreamRotation.ROTATE_AFTER_BYTES - 1, forced = false,
            ),
        )
    }

    /**
     * Отказ адреса НЕ должен вызывать немедленное обновление.
     *
     * Из ночного отчёта: ссылка менялась каждые 2-3 секунды, при битрейте
     * opus это в десять раз быстрее, чем позволяет порог в 400 КБ. Значит
     * новую ссылку брали не по объёму, а по факту неудачного открытия — и
     * так выедался лимит запросов к YouTube, после чего не открывалась уже
     * никакая. Пока не открылась ни одна ссылка, брать следующую бессмысленно.
     */
    @Test
    fun `отказ адреса не вызывает немедленного обновления`() {
        assertFalse(
            "при отказе ждём порога по объёму, а не гонимся за новой ссылкой",
            StreamRotation.shouldRotate(consumedBytes = 10, forced = true),
        )
    }

    /** Порог по объёму работает независимо от отказа. */
    @Test
    fun `исчерпанная квота обновляет и без отказа`() {
        assertTrue(
            StreamRotation.shouldRotate(
                consumedBytes = StreamRotation.ROTATE_AFTER_BYTES,
                forced = false,
            ),
        )
    }
}
