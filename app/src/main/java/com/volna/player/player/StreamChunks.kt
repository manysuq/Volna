package com.volna.player.player

/**
 * Разбор ответа сервера о том, какую часть потока он отдал.
 *
 * Нужен, чтобы отличить конец куска (наша внутренняя подробность) от конца
 * потока (реальный EOS). Ответ приходит в Content-Range вида
 * `bytes 175454-1204029/1234567`: первое число — с чего начали, последнее —
 * сколько байт во всём потоке.
 *
 * Отдельный объект без Android, потому что проверяется тестом напрямую.
 */
internal object StreamChunks {

    private val CONTENT_RANGE = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+)$", RegexOption.IGNORE_CASE)

    private const val CONTENT_RANGE_HEADER = "Content-Range"

    /**
     * Всего байт в потоке по заголовку ответа.
     *
     * `null`, если заголовка нет или он не разобран (например, вместо чисел
     * стоят звёздочки). Тогда размер потока неизвестен, и конец куска приходится
     * считать концом потока — как и было до появления [ChunkPump].
     */
    fun totalFrom(headers: Map<String, List<String>>): Long? =
        header(headers, CONTENT_RANGE_HEADER)
            ?.let { CONTENT_RANGE.matchEntire(it.trim()) }
            ?.groupValues?.get(3)
            ?.toLongOrNull()

    /** С какой позиции сервер начал выдачу: 0, 175454 и так далее. */
    fun startFrom(headers: Map<String, List<String>>): Long? =
        header(headers, CONTENT_RANGE_HEADER)
            ?.let { CONTENT_RANGE.matchEntire(it.trim()) }
            ?.groupValues?.get(1)
            ?.toLongOrNull()

    /**
     * Сервер начал не с той позиции, которую просили.
     *
     * Случается, когда запрос с диапазоном сервер проигнорировал и отдал файл
     * с начала (статус 200 вместо 206): Content-Range тогда нет вовсе, а
     * данные начинаются с нуля. Если такое принять, плеер получит начало
     * потока вместо середины: при перемотке это тихий сдвиг песни на начало.
     * Лучше отвергнуть такой кусок и взять другой.
     *
     * С позиции 0 отсутствие Content-Range — норма: это может быть и ответ
     * без диапазона, и он верный.
     */
    fun servedFromAnotherPlace(headers: Map<String, List<String>>, requested: Long): Boolean {
        val start = startFrom(headers) ?: return requested > 0L
        return start != requested
    }

    private fun header(headers: Map<String, List<String>>, name: String): String? =
        headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
}
