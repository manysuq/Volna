package com.volna.player.player

/**
 * Заголовки сетевого запроса к аудиопотоку.
 *
 * Вынесено отдельно от [RangeDataSource], чтобы правило можно было проверить
 * тестом без Android-классов.
 */
internal object StreamHeaders {

    const val RANGE = "Range"

    const val USER_AGENT = "User-Agent"

    /**
     * Размер одного куска потока.
     *
     * Замеры на живых ссылках (сделаны после того, как игру портили «трек
     * начинается заново на первом мегабайте»):
     *
     *  - открытый конец диапазона `bytes=N-` YouTube отдаёт не всегда, кусок
     *    нужен всегда;
     *  - размер куска YouTube тоже ограничивает: у ответа на аудио itag 251
     *    запрос мегабайта даёт 403, а 512 КБ проходит; у itag 249 и itag 599
     *    проходит только 256 КБ;
     *  - 256 КБ проходят **всегда** — и у ограниченных ссылок, и у обычных,
     *    поэтому кусок столько и берём. Меньше — значит больше запросов на
     *    трек; больше — рискуем нарваться на тот самый отказ.
     *
     * Отдельно: ссылка на аудио YouTube отдаёт только первые ~1 МБ файла
     * (см. [com.volna.player.stream.StreamResolver] — такая ссылка
     * отвергается проверкой, до плеера не доходит).
     */
    const val CHUNK_BYTES = 262144L

    /**
     * Диапазон для запроса с позиции.
     *
     * Всегда ограниченный, всегда отсюда: продолжение трека с позиции N
     * обязано просить с N, а не с нуля — иначе сервер отдаст начало, а плеер
     * ждёт середину, и поток не соберётся.
     */
    fun rangeFor(position: Long): String =
        "bytes=$position-${position + CHUNK_BYTES - 1}"

    /**
     * Добавляет [RANGE], если его ещё нет.
     *
     * Нужен из-за особенности YouTube: на запрос **без** Range он отвечает 403,
     * на запрос с Range — 206. ExoPlayer при первом открытии файла Range не
     * формирует (`buildRangeRequestHeader` для позиции 0 возвращает null),
     * а при продолжении с позиции N — формирует открытый `bytes=N-`, который
     * тоже даёт 403. Поэтому подставляем свой ограниченный кусок.
     *
     * Если ExoPlayer уже задал свой диапазон (перемотка), его не трогаем.
     */
    fun withRange(headers: Map<String, String>, position: Long = 0L): Map<String, String> {
        val existing = headers.keys.firstOrNull { it.equals(RANGE, ignoreCase = true) }
        if (existing != null) {
            // Свой диапазон ExoPlayer задаёт редко (перемотка), и он бывает
            // открытым `bytes=N-`, а открытый конец даёт 403. Поэтому открытый
            // конец ужимаем до своего куска с той же позиции.
            val value = headers[existing] ?: return headers
            val open = Regex("^bytes=(\\d+)-$").find(value.trim())
            if (open == null) return headers
            val from = open.groupValues[1].toLongOrNull() ?: return headers
            return headers + (existing to rangeFor(from))
        }
        return headers + (RANGE to rangeFor(position))
    }
}