package com.volna.player.download

import android.content.Context
import com.ytdl.core.DownloadRequest
import com.ytdl.core.ProgressListener
import com.ytdl.core.YtDlp
import com.volna.player.R
import com.volna.player.search.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Менеджер скачиваний: обёртка над нашей Java-библиотекой.
 *
 * Отвечает за скачивание аудио в фоне, отслеживает прогресс по каждому
 * треку и умеет отменять загрузку.
 */
class DownloadManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(3)

    /** Публичное хранилище: общая папка Music/Volna + реестр скачанного. */
    val store = DownloadStore(context)

    private val _progress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = _progress.asStateFlow()

    private data class Active(val job: Job, val downloader: YtDlp)

    private val jobs = ConcurrentHashMap<String, Active>()

    /** Запускает скачивание аудио трека. */
    fun download(track: Track, audioOnly: Boolean = true, onDone: (Result<SavedTrack>) -> Unit) {
        val downloader = YtDlp()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var workingDir: File? = null
            var committed = false
            val result = try {
                slots.withPermit {
                    val dir = File(context.cacheDir, "volna-dl-" + java.util.UUID.randomUUID())
                    check(dir.mkdir()) { "Could not create download directory" }
                    workingDir = dir
                    val request = DownloadRequest(track.videoUrl)
                        .outputDir(dir)
                        .format(if (audioOnly) "bestaudio" else "bestvideo+bestaudio")
                        .outputTemplate("%(title)s.%(ext)s")
                        .overwrite(true)
                        .writeThumbnail(false)
                    val job = currentCoroutineContext()[Job]!!
                    val file = downloader.download(request, object : ProgressListener {
                        override fun onStart(totalBytes: Long, fileName: String) {
                            if (job.isActive) update(track.id) {
                                it.copy(state = DownloadState.DOWNLOADING, total = totalBytes, fileName = fileName)
                            }
                        }

                        override fun onProgress(downloadedBytes: Long, totalBytes: Long, bytesPerSecond: Double) {
                            if (job.isActive) update(track.id) {
                                it.copy(
                                    downloaded = downloadedBytes,
                                    total = if (totalBytes > 0) totalBytes else it.total,
                                    speed = bytesPerSecond,
                                )
                            }
                        }

                        override fun onFinish(file: File) = Unit
                        override fun onError(error: Exception) = Unit
                    })
                    job.ensureActive()
                    val uri = store.publish(file, track)
                        ?: error(context.getString(R.string.download_publish_failed))
                    val saved = try {
                        job.ensureActive()
                        store.remember(track, uri, file.length())
                    } catch (e: Exception) {
                        store.deletePublished(uri)
                        throw e
                    }
                    committed = true
                    update(track.id) { it.copy(state = DownloadState.DONE, path = uri, saved = true) }
                    Result.success(saved)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                update(track.id) { it.copy(state = DownloadState.FAILED, error = e.message ?: e.javaClass.simpleName) }
                Result.failure(e)
            } finally {
                workingDir?.deleteRecursively()
                if (!committed && currentCoroutineContext()[Job]?.isCancelled == true) {
                    _progress.update { it - track.id }
                }
            }
            onDone(result)
        }
        val active = Active(job, downloader)
        if (jobs.putIfAbsent(track.id, active) != null) {
            job.cancel()
            return
        }
        _progress.update { it + (track.id to DownloadProgress(track.id)) }
        job.invokeOnCompletion { error ->
            if (error is CancellationException) {
                _progress.update { current ->
                    if (current[track.id]?.saved == true) current else current - track.id
                }
            }
            jobs.remove(track.id, active)
        }
        job.start()
    }

    /** Отменяет только выбранную загрузку. */
    fun cancel(trackId: String) {
        val active = jobs[trackId] ?: return
        active.job.cancel()
        active.downloader.cancel()
    }

    fun isDownloading(trackId: String): Boolean = jobs[trackId]?.job?.isActive == true

    fun progressOf(trackId: String): DownloadProgress? = _progress.value[trackId]

    private fun update(trackId: String, block: (DownloadProgress) -> DownloadProgress) {
        _progress.update { current ->
            current + (trackId to block(current[trackId] ?: DownloadProgress(trackId)))
        }
    }
}
