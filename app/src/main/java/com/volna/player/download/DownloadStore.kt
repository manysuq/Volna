package com.volna.player.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import java.io.FileNotFoundException
import com.volna.player.search.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Один сохранённый трек: всё, что нужно, чтобы открыть его без сети. */
data class SavedTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val uri: String,
    /** Ссылка на трек в YouTube: в «Поделиться» уходит она, а не content://. */
    val sourceUrl: String,
    val durationSeconds: Int,
    val thumbnailUrl: String,
    val sizeBytes: Long,
    val savedAt: Long,
)

/**
 * Хранилище скачанных треков.
 *
 * Куда класть файл — единственное решение, в котором легко ошибиться, и
 * ошибка выглядит не как баг, а как «ничего не произошло». Поэтому:
 *
 *  - На Android 10+ (API 29+) файл уходит в общую папку Music/Volna через
 *    MediaStore. Раньше он попадал в `context.filesDir/music` — во внутреннее
 *    хранилище приложения: файла не видно ни в одном файловом менеджере, он не
 *    попадает в музыкальную библиотеку и исчезает при удалении приложения.
 *  - На Android 7-9 (API 24-28) общей папки через MediaStore ещё нет, пишем
 *    прямо в Music/Volna — там нужен доступ к внешнему хранилищу.
 *
 * Реестр лежит в своём файле, потому что прогресс жил только в памяти: после
 * перезапуска приложение забывало, что вообще скачано, и галочка исчезала.
 */
class DownloadStore(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val registry = AtomicFile(File(appContext.filesDir, "downloads.json"))

    private companion object {
        val registryLock = Any()
        val legacyPublishLock = Any()
    }

    /** Публичная папка с треками; на старых версиях — она же корень записи. */
    val publicDirName: String = "${Environment.DIRECTORY_MUSIC}/Volna"

    // ── Реестр ────────────────────────────────────────────────────────────

    fun list(): List<SavedTrack> = synchronized(registryLock) {
        runCatching { readRegistry() }.getOrDefault(emptyList()).filter { exists(it.uri) }
    }

    private fun readRegistry(): List<SavedTrack> {
        return try {
            val array = JSONArray(registry.readFully().toString(Charsets.UTF_8))
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                SavedTrack(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    album = o.optString("album"),
                    uri = o.optString("uri"),
                    sourceUrl = o.optString("sourceUrl"),
                    durationSeconds = o.optInt("duration"),
                    thumbnailUrl = o.optString("thumb"),
                    sizeBytes = o.optLong("size"),
                    savedAt = o.optLong("savedAt"),
                ).takeIf { it.id.isNotEmpty() && it.uri.isNotEmpty() }
            }
        } catch (e: FileNotFoundException) {
            if (registry.baseFile.exists()) throw e
            emptyList()
        }
    }

    private fun save(items: List<SavedTrack>) {
        val array = JSONArray()
        items.forEach { t ->
            array.put(
                JSONObject().apply {
                    put("id", t.id); put("title", t.title); put("artist", t.artist)
                    put("album", t.album); put("uri", t.uri); put("sourceUrl", t.sourceUrl)
                    put("duration", t.durationSeconds)
                    put("thumb", t.thumbnailUrl); put("size", t.sizeBytes); put("savedAt", t.savedAt)
                },
            )
        }
        val stream = registry.startWrite()
        try {
            stream.write(array.toString().toByteArray(Charsets.UTF_8))
            registry.finishWrite(stream)
        } catch (e: Exception) {
            registry.failWrite(stream)
            throw e
        }
    }

    fun find(trackId: String): SavedTrack? = list().firstOrNull { it.id == trackId }

    fun isSaved(trackId: String): Boolean = find(trackId) != null

    // ── Публикация файла в общую папку ─────────────────────────────────────

    /**
     * Кладёт готовый файл в общую папку и возвращает uri для воспроизведения.
     *
     * Сначала вставляем запись с IS_PENDING: до конца копирования файл не виден
     * ни медиатеке, ни другим приложениям, поэтому прерванная загрузка не
     * оставит half-файла в Music.
     */
    fun publish(source: File, track: Track): String? {
        if (source.length() <= 0L) return null
        val type = SavedAudioType.fromExtension(source.extension) ?: return null
        val name = com.ytdl.core.FileUtils.sanitizeName(track.title) + "." + type.extension
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishViaMediaStore(source, name, type.mime)
        } else {
            publishLegacy(source, name)
        }
    }

    private fun publishViaMediaStore(source: File, name: String, mime: String): String? {
        var pending: Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, publicDirName)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            pending = uri
            val out = resolver.openOutputStream(uri) ?: return null
            out.use { stream -> source.inputStream().use { it.copyTo(stream) } }
            if (resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                    null, null,
                ) != 1
            ) return null
            pending = null
            uri.toString()
        } catch (e: Exception) {
            null
        } finally {
            pending?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(source: File, name: String): String? {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Volna",
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        var staged: File? = null
        return try {
            val partial = File.createTempFile(".volna-", ".part", dir)
            staged = partial
            source.inputStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
            synchronized(legacyPublishLock) {
                val stem = name.substringBeforeLast('.')
                val ext = name.substringAfterLast('.')
                var target = File(dir, name)
                var suffix = 2
                while (target.exists()) target = File(dir, "$stem (${suffix++}).$ext")
                if (partial.renameTo(target)) Uri.fromFile(target).toString() else null
            }
        } catch (_: Exception) {
            null
        } finally {
            staged?.delete()
        }
    }

    /** Регистрирует трек в реестре. */
    fun remember(track: Track, uri: String, sizeBytes: Long): SavedTrack {
        val item = SavedTrack(
            id = track.id,
            title = track.title,
            artist = track.musicArtist.ifBlank { track.channel },
            album = track.album,
            uri = uri,
            sourceUrl = track.videoUrl,
            durationSeconds = track.durationSeconds,
            thumbnailUrl = track.thumbnailUrl,
            sizeBytes = sizeBytes,
            savedAt = System.currentTimeMillis(),
        )
        synchronized(registryLock) {
            save(readRegistry().filterNot { it.id == item.id } + item)
        }
        return item
    }

    /** Удаляет файл и запись реестра. */
    fun remove(trackId: String): Boolean = synchronized(registryLock) {
        val items = runCatching { readRegistry() }.getOrElse { return false }
        val item = items.firstOrNull { it.id == trackId } ?: return false
        if (!deletePublished(item.uri)) return false
        runCatching { save(items.filterNot { it.id == trackId }) }.isSuccess
    }

    internal fun deletePublished(uriString: String): Boolean = runCatching {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            uri.path?.let { File(it).delete() } == true
        } else {
            resolver.delete(uri, null, null) > 0
        }
    }.getOrDefault(false)

    /** Файл на месте? Иначе запись протухла — её надо выкинуть из реестра. */
    private fun exists(uriString: String): Boolean = try {
        val uri = Uri.parse(uriString)
        when (uri.scheme) {
            "file" -> uri.path?.let { File(it).exists() } == true
            else -> resolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        }
    } catch (e: Exception) {
        false
    }

    /** Суммарный размер сохранённого — показываем в настройках. */
    fun totalSizeBytes(): Long = list().sumOf { it.sizeBytes }
}
