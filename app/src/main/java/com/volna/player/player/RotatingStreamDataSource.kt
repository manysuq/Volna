package com.volna.player.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Источник данных, который просит поток кусками и сшивает их в непрерывный.
 *
 * Зачем куски: серверы googlevideo отдают 403 на запросы с открытым концом
 * диапазона. Ограниченный кусок (`bytes=0-1048575`) проходит, поэтому ссылку
 * спрашиваем куском — см. [StreamHeaders].
 *
 * Чего делать НЕЛЬЗЯ — отдавать наружу что-либо, кроме самого потока.
 *
 * Раньше `open()` возвращал длину ответа googlevideo, то есть ровно
 * мегабайт, и это ломало игру двумя способами сразу:
 *
 *  1. Плеер считал, что весь трек — это мегабайт. Дойдя до его конца, он
 *     объявлял поток законченным, и трек начинал заново. Ровно то, что
 *     было видно на телефоне: первый мегабайт играет, потом всё с начала.
 *  2. Плеер читал поток, зная его длину, и в последнем чтении куска
 *     запрашивал больше байт, чем оставалось. `DefaultHttpDataSource` на
 *     таком отвечает `POSITION_OUT_OF_RANGE` (он же 2008) — обрыв,
 *     который доходил до ViewModel и включал переподключение с позиции 0.
 *
 * Теперь наружу уходит длина всего потока, а не длина куска: её мы берём из
 * Content-Range, а если сервер её не сообщил — отдаём `C.LENGTH_UNSET`
 * («длины не знаю»). Куски сшиваются внутри [ChunkPump]: конец куска — наша
 * подробность, а не конец песни.
 */
internal class RotatingStreamDataSource(
    /** Создаёт источник под конкретный адрес. */
    private val createFor: (String) -> DataSource,
    private val sessionFor: (Uri) -> StreamSession?,
) : DataSource {

    private var upstream: DataSource? = null

    /** Сессия текущего открытого потока. */
    private var activeSession: StreamSession? = null

    /** Спецификация, по которой открыли поток: из неё берём заголовки и адрес. */
    private var base: DataSpec? = null

    /** Сшивальщик кусков; null, пока поток не открыт. */
    private var pump: ChunkPump? = null

    /** Сколько всего байт в потоке, если сервер сказал. */
    private var total: Long? = null

    /** Последняя причина, по которой адрес не открылся. */
    private var lastFailure: IOException? = null

    private companion object {
        const val TAG = "PlaybackService"
    }

    /**
     * Слушатели переноса данных.
     *
     * Их список храним сами: куски открываются заново прямо во время чтения,
     * и источник на куске должен получить того же слушателя, что и первый.
     * Иначе кэш и загрузчик перестают видеть байты и теряют счётчик
     * прочитанного — а он у нас определяет, когда пора менять ссылку.
     */
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        upstream?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closeUpstream()
        base = dataSpec
        total = null

        // Ссылка на поток живёт недолго: заранее обновляем её, если её объём
        // отработан. Это и есть главное отличие от прежнего поведения: отказа
        // не будет, потому что к моменту, когда старая кончится, новая уже
        // готова.
        activeSession = sessionFor(dataSpec.uri)
        activeSession?.let { it.refreshIfNeeded() }

        val started = ChunkPump(
            openChunk = { position -> openChunkAt(position) },
            readChunk = { buffer, offset, length -> readChunk(buffer, offset, length) },
        ).also { started ->
            pump = started
            started.startAt(dataSpec.position)
        }
        // Первый кусок открываем с той позиции, с которой попросил плеер:
        // при перемотке это середина трека, а не начало.
        openChunkAt(dataSpec.position)
        started.total = total

        // Наружу уходит длина всего потока, а не длина куска. Размер известен
        // из Content-Range; когда он есть, плеер знает настоящую длину трека
        // (это нужно для шкалы и конца песни). Когда размера нет — «не знаю»:
        // см. разбор в шапке класса.
        val total = total
        return if (total != null) (total - dataSpec.position).coerceAtLeast(0L)
        else C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val pump = pump ?: throw IOException("Источник не открыт")
        val read = pump.read(buffer, offset, length)
        if (read > 0) activeSession?.onRead(read.toLong())
        return read
    }

    override fun getUri(): Uri? = upstream?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        upstream?.responseHeaders ?: emptyMap()

    override fun close() {
        pump = null
        base = null
        activeSession = null
        closeUpstream()
    }

    /**
     * Открывает кусок, начиная с [position].
     *
     * Порядок тот же, что был у открытия потока: текущая ссылка, потом одна
     * свежая. Обе проверяются на то, что сервер отдал именно запрошенное
     * место: ответ с началом файла вместо середины хуже, чем отказ.
     */
    private fun openChunkAt(position: Long) {
        val spec = base ?: throw IOException("Источник не открыт")
        closeUpstream()

        var failure: IOException? = null
        val session = activeSession
        val first = session?.url ?: spec.uri.toString()
        if (openAt(spec, first, position)) return logChunk(position, spec.position)
        failure = lastFailure

        // Не открылось. Ссылка битая — берём новую и пробуем ещё раз, не
        // отдавая ошибку наружу: на улице слышно был бы обрыв.
        session?.let { it.refreshNow() }
        val second = session?.url
        if (second != null && second != first) {
            if (openAt(spec, second, position)) return logChunk(position, spec.position)
            failure = lastFailure ?: failure
        }

        // Причину отказа сохраняем: без неё Media3 отдаёт наружу
        // ERROR_CODE_IO_UNSPECIFIED, и в отчёте не остаётся НИЧЕГО — ни
        // кода ответа, ни адреса.
        val reason = failure?.message ?: "без причины"
        com.volna.player.LogBuffer.e(
            TAG,
            "поток не открылся: $reason (испытано ссылок: ${if (second == first) 1 else 2})",
        )
        throw IOException("Свежая ссылка на поток не открылась: $reason", failure)
    }

    /**
     * Отмечает в отчёте, что понадобился кусок с середины.
     *
     * Первое открытие не пишем: его и так видно по «старт: ...» в плеере.
     * А вот продолжение с середины — главный признак того, что сшивка
     * работает: раньше на этом месте был обрыв с позиции 0.
     */
    private fun logChunk(position: Long, streamStart: Long) {
        if (position == streamStart) return
        com.volna.player.LogBuffer.d(TAG, "кусок потока с позиции $position из ${total ?: "?"}б")
    }

    /** Открывает кусок по адресу [url]. true — открылся и начался с [position]. */
    private fun openAt(spec: DataSpec, url: String, position: Long): Boolean {
        val source = createFor(url)
        upstream = source
        listeners.forEach { source.addTransferListener(it) }
        return try {
            source.open(specFor(spec, url, position))
            val headers = source.responseHeaders
            if (StreamChunks.servedFromAnotherPlace(headers, position)) {
                throw IOException("сервер отдал не с позиции $position")
            }
            lastFailure = null
            // Размер потока обновляем на каждом куске: сшивке он нужен,
            // чтобы отличить конец куска от конца песни. Если сервер его не
            // сообщил — оставляем прежний, а не затираем.
            StreamChunks.totalFrom(headers)?.let { total = it }
            pump?.total = total
            activeSession?.onOpened(url)
            true
        } catch (e: IOException) {
            // Адрес не годен. Сбрасываем источник и пробуем следующий.
            // Причину запоминаем: она и есть ответ, что именно сломалось.
            lastFailure = e
            closeUpstream()
            activeSession?.onFailed(url)
            false
        }
    }

    /**
     * Спецификация для куска: та же, с которой открыли поток, но с позицией
     * куска и без чужого Range.
     *
     * Range из исходной спецификации убираем обязательно: он описывает
     * позицию, с которой начинал плеер, а мы сейчас хотим другую. Диапазон
     * заново ставит [RangeDataSource] — уже от нужной позиции.
     */
    private fun specFor(spec: DataSpec, url: String, position: Long): DataSpec {
        val filtered = spec.httpRequestHeaders
            .filterKeys { !it.equals(StreamHeaders.RANGE, ignoreCase = true) }
        val agent = activeSession?.userAgent
        val headers = if (agent != null) filtered + (StreamHeaders.USER_AGENT to agent) else filtered
        return spec.buildUpon()
            .setUri(url)
            .setPosition(position)
            .setLength(C.LENGTH_UNSET.toLong())
            .setHttpRequestHeaders(headers)
            .build()
    }

    /**
     * Читает из открытого куска, отличая его конец от конца потока.
     *
     * Возвращаем -1 на конце куска и бросаем всё остальное: дальше решает
     * [ChunkPump], у которого есть размер потока.
     *
     * Отдельный случай — `POSITION_OUT_OF_RANGE` от `DefaultHttpDataSource`:
     * он возникает, когда от куска осталось меньше, чем запросил плеер, и
     * выглядит как ошибка чтения, хотя означает простую вещь: кусок кончился.
     * Если отдать это наружу, получится ровно то, что было: обрыв на первом
     * мегабайте и трек с начала.
     */
    private fun readChunk(buffer: ByteArray, offset: Int, length: Int): Int {
        val source = upstream ?: throw IOException("Источник не открыт")
        return try {
            source.read(buffer, offset, length)
        } catch (e: DataSourceException) {
            if (e.reason == DataSourceException.POSITION_OUT_OF_RANGE) {
                -1
            } else {
                throw e
            }
        }
    }

    private fun closeUpstream() {
        try {
            upstream?.close()
        } catch (e: IOException) {
            // Закрытие не должно ронять воспроизведение: поток уже не нужен.
        }
        upstream = null
    }
}
