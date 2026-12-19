package com.volna.player.library

import android.content.Context
import com.volna.player.search.Track
import org.json.JSONArray
import org.json.JSONObject

/** Плейлист пользователя: свои треки в своём порядке. */
data class Playlist(
    val id: String,
    val name: String,
    val createdAt: Long,
)

/**
 * «Нравится» и свои плейлисты.
 *
 * Хранится в SharedPreferences целиком, в JSON: треков мало, меняются они
 * редко, а отдельная база ради списка строк была бы лишней. Состояние
 * переживает перезапуск процесса, поэтому при запуске ничего не теряется.
 */
class LibraryStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private data class TrackSnapshot(val json: String, val tracks: List<Track>) {
        val ids: Set<String> = tracks.mapTo(HashSet(tracks.size)) { it.id }
    }

    private val snapshots = object : LinkedHashMap<String, TrackSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrackSnapshot>?): Boolean =
            size > MAX_TRACK_SNAPSHOTS
    }
    private var playlistSnapshot: Pair<String, List<Playlist>>? = null

    // ── «Нравится» ─────────────────────────────────────────────────────────

    fun favorites(): List<Track> = readTracks(KEY_FAVORITES)

    fun isFavorite(trackId: String): Boolean = trackId in readSnapshot(KEY_FAVORITES).ids

    /** Переключает «нравится»; возвращает новое состояние. */
    fun toggleFavorite(track: Track): Boolean = synchronized(prefsLock) {
        val current = readSnapshot(KEY_FAVORITES)
        val isFav = track.id in current.ids
        val updated = if (isFav) current.tracks.filterNot { it.id == track.id } else current.tracks + track
        writeTracks(KEY_FAVORITES, updated)
        !isFav
    }

    // ── Плейлисты ──────────────────────────────────────────────────────────

    fun playlists(): List<Playlist> = synchronized(prefsLock) {
        val raw = prefs.getString(KEY_PLAYLISTS, null) ?: "[]"
        playlistSnapshot?.let { (json, items) -> if (json == raw) return items }
        val items = try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isEmpty()) return@mapNotNull null
                Playlist(id, o.optString("name"), o.optLong("createdAt"))
            }
        } catch (e: Exception) {
            emptyList()
        }
        playlistSnapshot = raw to items
        items
    }

    fun tracksOf(playlistId: String): List<Track> = readTracks(keyTracks(playlistId))

    fun trackCount(playlistId: String): Int = tracksOf(playlistId).size

    fun createPlaylist(name: String): Playlist = synchronized(prefsLock) {
        val playlist = Playlist(
            id = "pl_" + java.util.UUID.randomUUID(),
            name = name.trim().ifEmpty { "—" },
            createdAt = System.currentTimeMillis(),
        )
        writePlaylists(playlists() + playlist)
        playlist
    }

    fun renamePlaylist(playlistId: String, name: String) = synchronized(prefsLock) {
        writePlaylists(playlists().map { if (it.id == playlistId) it.copy(name = name.trim()) else it })
    }

    fun deletePlaylist(playlistId: String) = synchronized(prefsLock) {
        val trackKey = keyTracks(playlistId)
        val editor = prefs.edit().remove(trackKey)
        writePlaylists(playlists().filterNot { it.id == playlistId }, editor)
        snapshots.remove(trackKey)
        Unit
    }

    fun contains(playlistId: String, trackId: String): Boolean =
        trackId in readSnapshot(keyTracks(playlistId)).ids

    /** Добавляет трек в плейлист. false — трек там уже был. */
    fun addToPlaylist(playlistId: String, track: Track): Boolean = synchronized(prefsLock) {
        val key = keyTracks(playlistId)
        val current = readSnapshot(key)
        if (track.id in current.ids) return false
        writeTracks(key, current.tracks + track)
        true
    }

    fun removeFromPlaylist(playlistId: String, trackId: String) = synchronized(prefsLock) {
        writeTracks(keyTracks(playlistId), tracksOf(playlistId).filterNot { it.id == trackId })
    }

    /** Переносит трек внутри плейлиста — для кнопок «выше»/«ниже». */
    fun moveInPlaylist(playlistId: String, trackId: String, delta: Int) = synchronized(prefsLock) {
        val current = tracksOf(playlistId).toMutableList()
        val from = current.indexOfFirst { it.id == trackId }
        if (from < 0) return
        val to = (from + delta).coerceIn(0, current.lastIndex)
        if (from == to) return
        current.add(to, current.removeAt(from))
        writeTracks(keyTracks(playlistId), current)
    }

    // ── Сериализация ───────────────────────────────────────────────────────

    private fun readTracks(key: String): List<Track> = readSnapshot(key).tracks

    private fun readSnapshot(key: String): TrackSnapshot = synchronized(prefsLock) {
        val raw = prefs.getString(key, null) ?: "[]"
        snapshots[key]?.let { if (it.json == raw) return it }
        val tracks = try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i -> array.optJSONObject(i)?.toTrack() }
        } catch (e: Exception) {
            emptyList()
        }
        TrackSnapshot(raw, tracks).also { snapshots[key] = it }
    }

    private fun writeTracks(key: String, tracks: List<Track>) {
        val array = JSONArray()
        tracks.forEach { array.put(it.toJson()) }
        val raw = array.toString()
        prefs.edit().putString(key, raw).apply()
        snapshots[key] = TrackSnapshot(raw, tracks)
    }

    private fun writePlaylists(
        items: List<Playlist>,
        editor: android.content.SharedPreferences.Editor = prefs.edit(),
    ) {
        val array = JSONArray()
        items.forEach {
            array.put(
                JSONObject().apply {
                    put("id", it.id); put("name", it.name); put("createdAt", it.createdAt)
                },
            )
        }
        val raw = array.toString()
        editor.putString(KEY_PLAYLISTS, raw).apply()
        playlistSnapshot = raw to items
    }

    private fun keyTracks(playlistId: String) = "$KEY_PREFIX_TRACKS$playlistId"

    private fun Track.toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("title", title); put("channel", channel)
        put("durationSeconds", durationSeconds); put("thumbnailUrl", thumbnailUrl)
        put("videoUrl", videoUrl); put("isOfficialMusic", isOfficialMusic)
        put("musicArtist", musicArtist); put("album", album)
    }

    private fun JSONObject.toTrack(): Track? {
        val id = optString("id")
        if (id.isEmpty()) return null
        return Track(
            id = id,
            title = optString("title"),
            channel = optString("channel"),
            durationSeconds = optInt("durationSeconds", -1),
            thumbnailUrl = optString("thumbnailUrl"),
            videoUrl = optString("videoUrl"),
            isOfficialMusic = optBoolean("isOfficialMusic", false),
            musicArtist = optString("musicArtist"),
            album = optString("album"),
        )
    }

    private companion object {
        val prefsLock = Any()
        const val MAX_TRACK_SNAPSHOTS = 24
        const val PREFS = "volna_library"
        const val KEY_FAVORITES = "favorites"
        const val KEY_PLAYLISTS = "playlists"
        const val KEY_PREFIX_TRACKS = "playlist_tracks_"
    }
}
