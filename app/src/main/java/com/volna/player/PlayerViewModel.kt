package com.volna.player

import com.volna.player.R
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import com.volna.player.catalog.MusicCatalog
import com.volna.player.download.DownloadManager
import com.volna.player.download.SavedTrack
import com.volna.player.library.LibraryStore
import com.volna.player.library.Playlist
import com.volna.player.download.DownloadProgress
import com.volna.player.player.ArtistQueue
import com.volna.player.player.LatestWork
import com.volna.player.player.PlaybackService
import com.volna.player.player.ReconnectPolicy
import com.volna.player.player.StreamSession
import com.volna.player.player.adjacentQueueIndex
import com.volna.player.search.Track
import com.volna.player.search.RecommendationClient
import com.volna.player.search.SearchMode
import com.volna.player.search.FallbackSearch
import com.volna.player.search.TrackRepository
import com.volna.player.stream.StreamResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.random.Random

/**
 * ViewModel приложения: поиск, стриминг и состояние плеера.
 */
class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val repository = TrackRepository()
    private val resolver = StreamResolver()
    private val catalogSearch = FallbackSearch()
    private val playback = LatestWork()
    private val regularSearch = LatestWork()
    private val artistSearch = LatestWork()
    private val catalogDetails = LatestWork()
    private val recommendationSearch = LatestWork()
    private val savedRefresh = LatestWork()

    val downloads = DownloadManager(app)

    /** «Нравится» и свои плейлисты. */
    private val library = LibraryStore(app)

    private val _favorites = MutableStateFlow<List<Track>>(emptyList())
    val favorites: StateFlow<List<Track>> = _favorites.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    /** Треки открытого плейлиста; null — открыт список плейлистов. */
    private val _openPlaylist = MutableStateFlow<Playlist?>(null)
    val openPlaylist: StateFlow<Playlist?> = _openPlaylist.asStateFlow()

    private val _playlistTracks = MutableStateFlow<List<Track>>(emptyList())
    val playlistTracks: StateFlow<List<Track>> = _playlistTracks.asStateFlow()

    /** Скачанные треки: читается из реестра, переживает перезапуск. */
    private val _savedTracks = MutableStateFlow<List<SavedTrack>>(emptyList())
    val savedTracks: StateFlow<List<SavedTrack>> = _savedTracks.asStateFlow()
    val searchState = repository.state

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Что ищем: треки или видео. Сохраняется между запусками. */
    private val _searchMode = MutableStateFlow(SearchMode.Tracks)
    val searchMode: StateFlow<SearchMode> = _searchMode.asStateFlow()

    /** Что сейчас играет. */
    private val _nowPlaying = MutableStateFlow<Track?>(null)
    val nowPlaying: StateFlow<Track?> = _nowPlaying.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    /** Состояние подготовки потока: пусто, грузим или ошибка. */
    private val _streamState = MutableStateFlow<StreamState>(StreamState.Idle)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    /** Позиция и длительность для полоски прогресса. */
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    /** Плеер догружает поток: показываем индикатор, а не «играет». */
    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    /** Текст последнего обрыва: раньше он просто терялся и трек «молча» не играл. */
    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    /** Player.REPEAT_MODE_OFF / ALL / ONE. */
    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    /** Перемешан ли альбом. */
    private val _shuffle = MutableStateFlow(false)
    val shuffle: StateFlow<Boolean> = _shuffle.asStateFlow()

    init {
        val app = getApplication<Application>()
        // Режим поиска восстанавливаем сразу, иначе переключатель мигнёт
        // с «треков» на «видео» уже после первого кадра.
        _searchMode.value = SearchMode.load(app)
        viewModelScope.launch {
            PlaybackService.buffering.collect { _isBuffering.value = it }
        }
        viewModelScope.launch {
            PlaybackService.isPlayingState.collect { _isPlaying.value = it }
        }
        viewModelScope.launch {
            PlaybackService.error.collect { message ->
                if (message != null && PlaybackService.currentMediaId.value != _nowPlaying.value?.id) return@collect
                _playbackError.value = message
                if (message != null) _streamState.value = StreamState.Error(message)
            }
        }
        viewModelScope.launch {
            // Поток отвалился: молча берём свежую ссылку и переподключаемся
            PlaybackService.faults.collect { interruption ->
                val track = _nowPlaying.value ?: return@collect
                if (track.id == interruption.mediaId) reconnect(app, interruption.positionMs)
            }
        }
        viewModelScope.launch {
            // Плеер стоит, хотя играть должен. В фоне сеть для приложения
            // режется, буфер доигрывает и всё: ошибки при этом нет — плеер
            // просто молча стоит. Лечится тем же, чем обрыв, — свежей ссылкой.
            PlaybackService.stalled.collect { interruption ->
                val track = _nowPlaying.value ?: return@collect
                if (track.id != interruption.mediaId || playingLocalFile || _streamState.value != StreamState.Ready) return@collect
                val positionMs = interruption.positionMs
                com.volna.player.LogBuffer.w(
                    "PlayerViewModel",
                    "зависание на ${positionMs / 1000}с, перезапускаем поток оттуда же",
                )
                recoverFromStall(track, positionMs)
            }
        }
        viewModelScope.launch {
            // Трек доиграл: переключаемся так же, как по кнопке «вперёд».
            // Событие приходит с id доигравшего трека: если пользователь за это
            // время нажал другой трек, переключаться нельзя — иначе нажатие
            // «Спящая красавица» уводило в ранее открытый альбом.
            PlaybackService.trackFinished.collect { finishedId ->
                onTrackFinished(finishedId)
            }
        }
        viewModelScope.launch {
            // ExoPlayer сам перешёл на следующий MediaItem (автоплей очереди).
            // _nowPlaying до этого показывал предыдущий трек — отсюда и баг
            // «играет Столетняя война, а в мини-плеере Вселенная».
            PlaybackService.currentMediaId.collect { mediaId ->
                if (mediaId == null || _streamState.value != StreamState.Ready) return@collect
                val queued = streamQueue.firstOrNull { it.first.id == mediaId }?.first
                if (queued != null && queued.id != _nowPlaying.value?.id) {
                    _nowPlaying.value = queued
                    _playbackError.value = null
                    _streamState.value = StreamState.Ready
                    loadRecommendations(queued)
                }
            }
        }
    }

    /** Сколько раз подряд переподключаемся, прежде чем показать «Повторить». */
    private var retryAttempts = 0

    private var reconnectJob: Job? = null
    private var playingLocalFile = false
    private var localSource: Pair<String, String>? = null

    private fun requestPlayback(work: suspend (Long) -> Unit) {
        reconnectJob?.cancel()
        playback.launch(viewModelScope, work)
    }

    fun onQueryChange(value: String) {
        _query.value = value
        runSearch(value, _searchMode.value, debounce = true)
    }

    /**
     * Переключение «треки / видео». Результаты перезапрашиваются сразу:
     * оставлять старую выдачу путающе — она из другого источника.
     */
    fun onSearchModeChange(mode: SearchMode) {
        if (_searchMode.value == mode) return
        _searchMode.value = mode
        SearchMode.save(getApplication(), mode)
        val current = _query.value
        runSearch(current, mode, debounce = false)
    }

    private fun runSearch(query: String, mode: SearchMode, debounce: Boolean) {
        if (query.isBlank()) {
            regularSearch.cancel()
            repository.clear()
            return
        }
        regularSearch.launch(viewModelScope) {
            if (debounce) delay(250)
            repository.doSearch(query, mode)
        }
    }

    /**
     * Главное действие: получить прямую ссылку на аудио и отдать её плееру.
     * Файл не скачивается целиком — ExoPlayer читает поток по мере надобности.
     */
    fun playStream(track: Track, queue: List<Track>) = play(track, queue, album = null)

    /**
     * Запуск трека. [album] не пустой, если играем из альбома: тогда «вперёд»
     * идёт по его треклисту, а не по результатам поиска.
     */
    private fun play(track: Track, queue: List<Track>, album: AlbumContext?) {
        albumContext = album
        localSource = null
        _nowPlaying.value = track
        _streamState.value = StreamState.Resolving
        _playbackError.value = null
        retryAttempts = 0
        val rest = queue.filter { it.id != track.id }
        // В альбоме очередь ExoPlayer собирается нами, а не подгружается заранее,
        // поэтому повтор «всё» ведём сами: иначе плевер зациклит один трек.
        if (album != null && _repeatMode.value == Player.REPEAT_MODE_ALL) {
            PlaybackService.setRepeatMode(getApplication(), Player.REPEAT_MODE_OFF)
        }

        requestPlayback update@ { token ->
            // Резолвим только текущий трек: предзагрузка всей очереди
            // занимала секунды и откладывала начало playback.
            val resolved = resolver.resolve(track)
            if (!playback.owns(token)) return@update
            if (resolved == null) {
                _streamState.value = StreamState.Error(getApplication<Application>().getString(R.string.error_no_url))
                return@update
            }
            if (!startPlayback(track, resolved.url, userAgent = resolved.userAgent)) return@update
            loadRecommendations(track)

            // Остальные треки подтягиваем уже во время игры — по одному,
            // чтобы следующий был готов к моменту переключения.
            for (next in rest.take(QUEUE_PRELOAD)) {
                if (!playback.owns(token)) return@update
                val nextResolved = resolver.resolve(next)
                if (nextResolved != null && playback.owns(token)) {
                    streamQueue.add(next to nextResolved.url)
                    attachRotatingLink(next, nextResolved.url, nextResolved.userAgent)
                    PlaybackService.appendToQueue(getApplication(), next, nextResolved.url)
                }
            }
        }
    }

    /** Отдаёт готовую ссылку плееру. [resetQueue]=false — сохраняем очередь. */
    private suspend fun startPlayback(
        track: Track,
        url: String,
        resetQueue: Boolean = true,
        resumeMs: Long = 0L,
        userAgent: String? = null,
        linkRotates: Boolean = true,
    ): Boolean {
        val nextQueue = if (resetQueue) mutableListOf(track to url) else streamQueue.toMutableList()
        if (!resetQueue) {
            val index = nextQueue.indexOfFirst { it.first.id == track.id }
            if (index >= 0) nextQueue[index] = track to url else nextQueue.add(0, track to url)
        }
        if (!PlaybackService.playStream(
                getApplication(), track, url, nextQueue, resumeMs, userAgent,
                beforePrepare = {
                    if (resetQueue) PlaybackService.clearStreamSessions()
                    if (linkRotates) attachRotatingLink(track, url, userAgent)
                },
            )
        ) {
            val message = getApplication<Application>().getString(R.string.error_player_unavailable)
            _playbackError.value = message
            _streamState.value = StreamState.Error(message)
            return false
        }
        playingLocalFile = !linkRotates
        streamQueue = nextQueue
        _playbackError.value = null
        _streamState.value = StreamState.Ready
        if (resetQueue) retryAttempts = 0
        return true
    }

    /**
     * Авто-переподключение после обрыва: ссылка YouTube живёт несколько часов
     * и привязана к IP, поэтому при 403/таймауте её нужно взять заново.
     */
    private fun reconnect(app: Application, resumeMs: Long) {
        val track = _nowPlaying.value ?: return
        if (track.isLive || playingLocalFile) return
        if (PlaybackService.player(app)?.playWhenReady != true) return
        val myGeneration = playback.token()
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            // Ссылка может не получиться с первого раза — тогда повторяем
            // внутри того же цикла, а не ждём новой ошибки от плеера: ошибки
            // уже не будет, некому её породить.
            while (playback.owns(myGeneration) && PlaybackService.player(app)?.playWhenReady == true) {
                retryAttempts++
                val attempt = retryAttempts
                _streamState.value = StreamState.Resolving
                // Номер попытки в логе: раньше здесь всегда было «1/3», и по
                // отчёту нельзя было понять, растёт ли пауза.
                com.volna.player.LogBuffer.w(
                    "PlayerViewModel",
                    "переподключение №$attempt: «${track.title}»",
                )
                delay(ReconnectPolicy.delayMs(attempt))
                if (!playback.owns(myGeneration) || PlaybackService.player(app)?.playWhenReady != true) return@launch
                val resolved = resolver.resolve(track)
                if (!playback.owns(myGeneration) || PlaybackService.player(app)?.playWhenReady != true) return@launch
                if (resolved != null) {
                    startPlayback(track, resolved.url, resetQueue = false, resumeMs = resumeMs, userAgent = resolved.userAgent)
                    return@launch
                }
                com.volna.player.LogBuffer.e(
                    "PlayerViewModel",
                    "ссылку взять не удалось, пробуем снова (попытка $attempt)",
                )
            }
        }
    }


    /** Очередь стрима: трек и его рабочая ссылка. */
    private var streamQueue: MutableList<Pair<Track, String>> = mutableListOf()

    /**
     * Треклист альбома и позиция в нём.
     *
     * Нужен, чтобы «вперёд» шёл по альбому, а не по результатам поиска. Пока
     * играет трек из поиска, контекст равен null и работает старая логика очереди.
     */
    private var albumContext: AlbumContext? = null

    /** Скачать трек в общую папку Music/Volna. */
    fun download(track: Track) {
        downloads.download(track) { refreshSaved() }
    }

    fun cancelDownload(trackId: String) = downloads.cancel(trackId)

    /** Перечитывает реестр: он меняется и при загрузке, и при удалении. */
    fun refreshSaved() {
        savedRefresh.launch(viewModelScope) { token ->
            val saved = withContext(Dispatchers.IO) { downloads.store.list() }
            if (savedRefresh.owns(token)) _savedTracks.value = saved
        }
    }

    /**
     * Играет сохранённый трек с диска, без обращения к сети.
     *
     * Отдельный путь, а не playStream: тот идёт в YouTube за ссылкой, а здесь
     * уже есть готовый локальный uri. Плейлист при этом сбрасывается — соседних
     * локальных треков в очереди не строим, «вперёд» уйдёт в радио.
     */
    fun playSaved(item: SavedTrack) {
        val track = Track(
            id = item.id,
            title = item.title,
            channel = item.artist,
            durationSeconds = item.durationSeconds,
            thumbnailUrl = item.thumbnailUrl,
            // Именно ссылка на YouTube, а не локальный content://: иначе
            // «Поделиться» отдаёт слушателю нерабочую ссылку на файл.
            videoUrl = item.sourceUrl,
            isOfficialMusic = true,
            musicArtist = item.artist,
            album = item.album,
        )
        albumContext = null
        localSource = track.id to item.uri
        retryAttempts = 0
        _nowPlaying.value = track
        _streamState.value = StreamState.Resolving
        _playbackError.value = null
        recommendationSearch.cancel()
        lastRecommendationsFor = null
        _recommendations.value = emptyList()
        _recommendationsLoading.value = false
        requestPlayback { startPlayback(track, item.uri, linkRotates = false) }
    }

    // ── Библиотека: «нравится» и плейлисты ────────────────────────────────

    fun refreshLibrary() {
        _favorites.value = library.favorites()
        _playlists.value = library.playlists()
        _openPlaylist.value?.let { _playlistTracks.value = library.tracksOf(it.id) }
    }

    /** Переключает «нравится» у трека. */
    fun toggleFavorite(track: Track) {
        library.toggleFavorite(track)
        refreshLibrary()
    }

    fun createPlaylist(name: String): Playlist {
        val playlist = library.createPlaylist(name)
        refreshLibrary()
        return playlist
    }

    fun openPlaylist(playlist: Playlist) {
        _openPlaylist.value = playlist
        _playlistTracks.value = library.tracksOf(playlist.id)
    }

    fun closePlaylist() {
        _openPlaylist.value = null
        _playlistTracks.value = emptyList()
    }

    fun deletePlaylist(playlist: Playlist) {
        if (_openPlaylist.value?.id == playlist.id) closePlaylist()
        library.deletePlaylist(playlist.id)
        refreshLibrary()
    }

    fun addToPlaylist(playlistId: String, track: Track) {
        library.addToPlaylist(playlistId, track)
        refreshLibrary()
    }

    fun removeFromPlaylist(playlistId: String, trackId: String) {
        library.removeFromPlaylist(playlistId, trackId)
        refreshLibrary()
    }

    fun moveInPlaylist(playlistId: String, trackId: String, delta: Int) {
        library.moveInPlaylist(playlistId, trackId, delta)
        refreshLibrary()
    }

    fun isInPlaylist(playlistId: String, trackId: String): Boolean =
        library.contains(playlistId, trackId)

    fun isFavorite(trackId: String): Boolean = _favorites.value.any { it.id == trackId }

    /** Удаляет файл с диска и запись из реестра. */
    fun deleteSaved(trackId: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { downloads.store.remove(trackId) }
            refreshSaved()
        }
    }

    /**
     * Разрешает источнику данных брать свежую ссылку на ходу.
     *
     * Ссылка выдаётся с ограничением по объёму, и на середине трека YouTube
     * начинает отдавать 403. Раньше ошибка доходила до плеера, и трек
     * начинался заново — слышно было и паузу, и повтор. Теперь источник сам
     * меняет ссылку и продолжает с той же позиции.
     *
     * [runBlocking] здесь не изящно, но вынужденно: источник данных
     * работает на потоке загрузки ExoPlayer и опрашивает адрес синхронно.
     * Блокируется именно этот поток, а не главный, так что интерфейс не
     * замирает. Изменения состояния идут с главного потока.
     */
    private fun attachRotatingLink(track: Track, url: String, userAgent: String? = null) {
        val session = StreamSession(
            refreshBlocking = {
                val fresh = runBlocking { resolver.resolve(track) }
                if (fresh == null) {
                    LogBuffer.d("PlayerViewModel", "свежую ссылку взять не удалось")
                    null
                } else {
                    LogBuffer.d(
                        "PlayerViewModel",
                        "ссылка обновлена на ходу: «${track.title}»",
                    )
                    fresh.url
                }
            },
            userAgent = userAgent,
        ).also { it.adopt(url) }
        PlaybackService.attachStreamSession(url, session)
    }

    /** Готовая ссылка на трек в YouTube для «Поделиться». */
    fun savedSourceUrl(trackId: String): String =
        _savedTracks.value.firstOrNull { it.id == trackId }?.sourceUrl
            ?: "https://www.youtube.com/watch?v=$trackId"

    fun togglePlayPause() {
        val player = PlaybackService.player(getApplication()) ?: run {
            // Сервис ещё не поднялся (или был убит): начинаем заново.
            // Контекст альбома сохраняем, иначе «вперёд» потерял бы треклист.
            _nowPlaying.value?.let { play(it, emptyList(), albumContext) }
            return
        }
        if (player.playWhenReady) {
            reconnectJob?.cancel()
            _playbackError.value?.let { _streamState.value = StreamState.Error(it) }
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_IDLE && _streamState.value is StreamState.Error) {
                retryStream()
            } else {
                player.play()
            }
        }
        _isPlaying.value = player.isPlaying
    }

    fun seekTo(positionMs: Long) {
        PlaybackService.seekTo(getApplication(), positionMs)
    }

    /** Перемотка на ±[deltaMs]: кнопки «15 назад / 15 вперёд». */
    fun skipBy(deltaMs: Long) {
        PlaybackService.skipBy(getApplication(), deltaMs)
    }

    /**
     * Трек закончился сам.
     *
     * [finishedId] — id доигравшего трека. Если он не совпадает с тем, что
     * сейчас играет, событие устарело: пользователь успел нажать другой трек,
     * и переключаться нельзя.
     *
     * Повтор одного трека ExoPlayer делает сам, поэтому сюда мы попадаем только
     * когда надо идти дальше. Иначе песня просто замолкала на последнем треке.
     */
    private fun onTrackFinished(finishedId: String?) {
        val current = _nowPlaying.value ?: return
        if (_streamState.value != StreamState.Ready || !AlbumOrder.isFresh(finishedId, current.id)) return
        if (!AlbumOrder.shouldAdvance(_repeatMode.value)) return
        com.volna.player.LogBuffer.d(
            "PlayerViewModel",
            "доиграл «${current.title}», берём следующий",
        )
        step(1)
    }

    /**
     * Перезапуск потока после зависания.
     *
     * Отдельный метод, а не вызов reconnect, потому что reconnect начинает с
     * нуля: при обрыве это верно (игра прервалась), а при зависании нет — трек
     * надо продолжить с того же места. Иначе песня каждые полминуты
     * начинается заново.
     *
     * Счётчик попыток не трогаем: зависание не связано со ссылкой, и тратить
     * на него лимит бессмысленно — тут их и так нет.
     */
    private fun recoverFromStall(track: Track, positionMs: Long) {
        if (reconnectJob?.isActive == true) return
        val token = playback.token()
        reconnectJob = viewModelScope.launch {
            val resolved = resolver.resolve(track)
            if (!playback.owns(token) || _nowPlaying.value?.id != track.id ||
                PlaybackService.player(getApplication())?.playWhenReady != true
            ) return@launch
            if (resolved == null) {
                com.volna.player.LogBuffer.e(
                    "PlayerViewModel",
                    "зависание: ссылку взять не удалось, ждём дальше",
                )
                return@launch
            }
            startPlayback(
                track, resolved.url, resetQueue = false,
                resumeMs = positionMs, userAgent = resolved.userAgent,
            )
        }
    }

    fun nextTrack() = step(1)

    fun previousTrack() = step(-1)

    /**
     * Куда идти дальше.
     *
     * Раньше «вперёд» всегда шёл по `streamQueue` — очереди результатов поиска.
     * Именно поэтому включённый с альбома трек уводил на что-то похожее, а не на
     * следующий трек альбома: очередь собиралась из выдачи поиска *по одной
     * песне*, и её вторым элементом был чужой результат.
     *
     * Теперь приоритет такой:
     *  1. альбом — идём по его треклисту;
     *  2. репит «всё» — возвращаемся на первый трек альбома;
     *  3. конец альбома или трек из поиска — радио YouTube Music;
     *  4. иначе — обычная очередь поиска.
     */
    private fun step(delta: Int) {
        val current = _nowPlaying.value ?: return
        val album = albumContext
        if (album != null) {
            val target = AlbumOrder.target(
                size = album.tracks.size,
                index = album.index,
                delta = delta,
                repeatMode = _repeatMode.value,
                shuffled = _shuffle.value,
                random = { Random.nextInt(it) },
            )
            when (target) {
                // Репит альбома: с конца возвращаемся к началу, с начала — в конец.
                is AlbumOrder.Target.Track -> playAlbumTrack(target.index)
                // Конец альбома: продолжаем похожим, как это делает любой плеер.
                // Но не для сингла из одного трека: там молчаливый переход на
                // чужой трек выглядит как «включилось не то, что я нажал».
                AlbumOrder.Target.Radio ->
                    if (album.tracks.size > 1 || delta < 0) playFromRadio()
                    else com.volna.player.LogBuffer.d(
                        "PlayerViewModel",
                        "сингл из одного трека: автопереход отменён",
                    )
                // Назад на первом треке — как обычно, в начало текущего.
                AlbumOrder.Target.Restart -> PlaybackService.seekTo(getApplication(), 0L)
            }
            return
        }
        val size = streamQueue.size
        if (size <= 1) {
            // Одиночный трек из поиска: следующий — из радио.
            if (delta > 0 && size == 1) playFromRadio() else PlaybackService.seekTo(getApplication(), 0L)
            return
        }
        val index = streamQueue.indexOfFirst { it.first.id == current.id }
        val nextIndex = adjacentQueueIndex(index, size, delta) ?: return
        val (track, _) = streamQueue[nextIndex]
        if (PlaybackService.seekToQueuedTrack(getApplication(), track.id)) {
            reconnectJob?.cancel()
            retryAttempts = 0
            _nowPlaying.value = track
            _position.value = 0L
            _playbackError.value = null
            _streamState.value = StreamState.Ready
            loadRecommendations(track)
        } else {
            // The service may have been destroyed; don't throw away the rest of the queue.
            playStream(track, streamQueue.map { it.first })
        }
    }

    /** Играет трек альбома по индексу: ищет его на YouTube и запускает. */
    private fun playAlbumTrack(index: Int) {
        val album = albumContext ?: return
        val track = album.tracks.getOrNull(index) ?: return
        resolveCatalogSelection(track, AlbumContext(album.tracks, index))
    }

    /**
     * Продолжение по похожим.
     *
     * Раньше здесь брался [_recommendations] без проверки, чей это список.
     * Если человек до этого слушал другой трек, в списке лежали похожие на
     * *него* — и нажатие «вперёд» включало чужой трек (так и вышло «Пчёлы
     * слов» вместо «Спящей красавицы»). Теперь список используется только
     * если он загружен именно для текущего трека, иначе берём радио заново.
     */
    private fun playFromRadio() {
        val track = _nowPlaying.value ?: return
        val mine = if (lastRecommendationsFor == track.id) {
            _recommendations.value.filter { it.id != track.id }
        } else {
            emptyList()
        }
        if (mine.isNotEmpty()) {
            play(mine.first(), mine, album = null)
            return
        }
        requestPlayback update@ { token ->
            _streamState.value = StreamState.Resolving
            val similar = RecommendationClient.similar(track.id)
            if (!playback.owns(token) || _nowPlaying.value?.id != track.id) return@update
            _recommendations.value = similar
            lastRecommendationsFor = track.id
            val next = similar.firstOrNull { it.id != track.id }
            if (next == null) {
                _streamState.value = StreamState.Ready
                return@update
            }
            play(next, similar, album = null)
        }
    }

    /**
     * Перемешать: включает режим и сразу уводит на случайный трек альбома.
     *
     * Перемешивание само по себе ничего не меняет, пока не выбран трек —
     * поэтому сразу прыгаем, иначе нажатие выглядит как «ничего не сделал».
     */
    /**
     * Кнопка перемешивания.
     *
     * Раньше включение перемешивания сразу прыгало на случайный трек, и
     * слушатель терял полминуты песни. В нормальных сервисах так не работает:
     * флаг только запоминается, а текущий трек доигрывается как обычно, и
     * перемешивание вступает в силу со следующего перехода.
     *
     * Поэтому здесь намеренно нет вызова playAlbumTrack: переход вперёд
     * (AlbumOrder.target со shuffled = true) сам возьмёт случайный трек, когда
     * текущий доиграет.
     */
    fun toggleShuffle() {
        if (albumContext == null) return          // мешать нечего
        _shuffle.value = !_shuffle.value
    }

    /** Режим повтора: OFF → ALL → ONE → OFF. */
    fun cycleRepeat() {
        val next = when (_repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        // В альбоме очередь ведём сами, поэтому «всё» отдаём ViewModel, а не ExoPlayer:
        // иначе тот зациклит единственный MediaItem и до второго трека не дойдёт.
        val handOver = albumContext != null && next == Player.REPEAT_MODE_ALL
        PlaybackService.setRepeatMode(
            getApplication(),
            if (handOver) Player.REPEAT_MODE_OFF else next,
        )
        _repeatMode.value = next
    }

    fun onProgress(positionMs: Long, durationMs: Long) {
        _position.value = positionMs
        _duration.value = durationMs
    }

    // ---- Рекомендации и каталог ----

    private val _recommendations = MutableStateFlow<List<Track>>(emptyList())
    val recommendations: StateFlow<List<Track>> = _recommendations.asStateFlow()

    private val _recommendationsLoading = MutableStateFlow(false)
    val recommendationsLoading: StateFlow<Boolean> = _recommendationsLoading.asStateFlow()

    private val _artistQuery = MutableStateFlow("")
    val artistQuery: StateFlow<String> = _artistQuery.asStateFlow()

    private val _artists = MutableStateFlow<List<MusicCatalog.Artist>>(emptyList())
    val artists: StateFlow<List<MusicCatalog.Artist>> = _artists.asStateFlow()

    private val _artistsLoading = MutableStateFlow(false)
    val artistsLoading: StateFlow<Boolean> = _artistsLoading.asStateFlow()

    private val _albums = MutableStateFlow<List<MusicCatalog.Album>>(emptyList())
    val albums: StateFlow<List<MusicCatalog.Album>> = _albums.asStateFlow()

    private val _albumTracks = MutableStateFlow<List<MusicCatalog.CatalogTrack>>(emptyList())
    val albumTracks: StateFlow<List<MusicCatalog.CatalogTrack>> = _albumTracks.asStateFlow()

    /**
     * Можно ли перемешивать: треков в альбоме должно быть больше одного.
     * Отдельно от контекста воспроизведения — кнопка должна отвечать на
     * «открыт ли альбом», а не на «что сейчас играет».
     */
    val shuffleAvailable: StateFlow<Boolean> = _albumTracks
        .map { it.size > 1 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _catalogLoading = MutableStateFlow(false)
    val catalogLoading: StateFlow<Boolean> = _catalogLoading.asStateFlow()

    private var lastRecommendationsFor: String? = null
    private var albumsFor: Long? = null

    private fun loadRecommendations(track: Track) {
        if (lastRecommendationsFor == track.id) return
        lastRecommendationsFor = null
        _recommendations.value = emptyList()
        _recommendationsLoading.value = true
        recommendationSearch.launch(viewModelScope) { token ->
            try {
                val result = RecommendationClient.similar(track.id)
                if (recommendationSearch.owns(token) && _nowPlaying.value?.id == track.id) {
                    _recommendations.value = result
                    lastRecommendationsFor = track.id
                }
            } finally {
                if (recommendationSearch.owns(token)) _recommendationsLoading.value = false
            }
        }
    }

    fun onArtistQueryChange(value: String) {
        _artistQuery.value = value
        val query = value.trim()
        if (query.length < 2) {
            artistSearch.cancel()
            _artists.value = emptyList()
            _artistsLoading.value = false
            return
        }
        _artistsLoading.value = true
        artistSearch.launch(viewModelScope) { token ->
            try {
                delay(300)
                val result = MusicCatalog.searchArtists(query)
                if (artistSearch.owns(token)) _artists.value = result
            } finally {
                if (artistSearch.owns(token)) _artistsLoading.value = false
            }
        }
    }

    fun openArtist(artist: MusicCatalog.Artist) {
        _catalogLoading.value = true
        _albums.value = emptyList()
        albumsFor = null
        catalogDetails.launch(viewModelScope) { token ->
            try {
                val result = MusicCatalog.albumsOf(artist)
                if (catalogDetails.owns(token)) {
                    _albums.value = result
                    albumsFor = artist.id
                }
            } finally {
                if (catalogDetails.owns(token)) _catalogLoading.value = false
            }
        }
    }

    fun playAllArtist(artist: MusicCatalog.Artist) {
        requestPlayback update@ { token ->
            _streamState.value = StreamState.Resolving
            val knownAlbums = if (albumsFor == artist.id) _albums.value else emptyList()
            val albums = knownAlbums.ifEmpty { MusicCatalog.albumsOf(artist) }
            // Bound parallel metadata requests while keeping result order.
            val perAlbum = coroutineScope {
                albums.chunked(4).flatMap { batch ->
                    batch.map { album -> async { MusicCatalog.tracksOf(album) } }.awaitAll()
                }
            }
            val all = ArtistQueue.build(perAlbum)
            if (!playback.owns(token)) return@update
            if (all.isEmpty()) {
                _streamState.value = StreamState.Error(
                    getApplication<Application>().getString(R.string.error_artist_no_tracks),
                )
                return@update
            }
            resolveCatalogSelection(all.first(), AlbumContext(all, 0))
        }
    }

    fun openAlbum(album: MusicCatalog.Album) {
        _catalogLoading.value = true
        _albumTracks.value = emptyList()
        catalogDetails.launch(viewModelScope) { token ->
            try {
                val result = MusicCatalog.tracksOf(album)
                if (catalogDetails.owns(token)) _albumTracks.value = result
            } finally {
                if (catalogDetails.owns(token)) _catalogLoading.value = false
            }
        }
    }

    fun playCatalogTrack(catalogTrack: MusicCatalog.CatalogTrack) {
        val tracks = _albumTracks.value
        val index = tracks.indexOf(catalogTrack)
        resolveCatalogSelection(catalogTrack, if (index >= 0) AlbumContext(tracks, index) else null)
    }

    private fun resolveCatalogSelection(catalogTrack: MusicCatalog.CatalogTrack, context: AlbumContext?) {
        requestPlayback update@ { token ->
            _streamState.value = StreamState.Resolving
            val (found, needsNotice) = findCatalogTrack(catalogTrack)
            if (!playback.owns(token)) return@update
            if (found == null) {
                _streamState.value = StreamState.Error(
                    getApplication<Application>().getString(
                        R.string.error_not_found_on_youtube, catalogTrack.title,
                    ),
                )
                return@update
            }
            if (needsNotice) {
                _notice.value = getApplication<Application>().getString(
                    R.string.notice_not_in_music, catalogTrack.title,
                )
            }
            play(found, emptyList(), context)
        }
    }

    /**
     * Подбор трека альбома в выдаче YouTube: возвращает лучшее совпадение
     * или null, если совпадений нет.
     *
     * Порог обязателен: без него при любом запросе возвращался «лучший из
     * плохих» — то есть чужой трек вместо нужного, и человек не понимал,
     * что произошло. Сейчас это единственная причина подмены трека.
     */
    /**
     * Одноразовое уведомление для пользователя (например, «в каталоге трека
     * нет, ищем в видео»). Отдельный канал, а не ошибка плеера: ошибка
     * показывает кнопку «Повторить», а тут всё уже играет.
     */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun clearNotice() {
        _notice.value = null
    }

    /**
     * Ищет трек каталога, а если в YouTube Music его нет — ищет в видео.
     *
     * Строгий [CatalogMatch.pick] отказывается брать чужой трек: так вместо
     * «Атлантиды» от Noize MC играла одноимённая песня группы Atlantida
     * Project. Но и тишины быть не должно, поэтому вторым шагом идём в
     * обычный YouTube и берём там лучшее совпадение по названию, предупредив
     * пользователя, что это неподтверждённый вариант.
     *
     * Возвращает найденный трек либо null, если не нашлось ничего.
     */
    private suspend fun findCatalogTrack(
        catalogTrack: MusicCatalog.CatalogTrack,
    ): Pair<Track?, Boolean> {
        suspend fun results(mode: SearchMode): List<Track> = try {
            catalogSearch.search(catalogTrack.searchQuery, 25, mode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }

        val strict = CatalogMatch.pick(catalogTrack.title, catalogTrack.artistName, results(SearchMode.Tracks))
        if (strict != null) return strict to false
        val loose = CatalogMatch.pickLoose(catalogTrack.title, results(SearchMode.Videos))
        return loose to (loose != null)
    }

    /** Повторная попытка после обрыва: ссылка могла протухнуть. */
    fun retryStream() {
        val track = _nowPlaying.value ?: return
        retryAttempts = 0
        localSource?.takeIf { it.first == track.id }?.let { (_, uri) ->
            _streamState.value = StreamState.Resolving
            requestPlayback { startPlayback(track, uri, linkRotates = false) }
            return
        }
        // Контекст альбома сохраняем: обрыв не должен сбрасывать треклист.
        play(track, emptyList(), albumContext)
    }
}

/** Состояние подготовки потока. */
/** Треклист альбома, по которому идёт воспроизведение, и текущая позиция. */
private data class AlbumContext(
    val tracks: List<MusicCatalog.CatalogTrack>,
    val index: Int,
)

/**
 * Куда «вперёд»/«назад» ведёт внутри альбома.
 *
 * Вынесено отдельно от ViewModel, чтобы можно было проверить тестами: правило
 * «вперёд идёт по треклисту, а похожее — только после конца альбома» — это ровно
 * тот баг, из-за которого кнопка «вперёд» уводила на чужой трек.
 */
internal object AlbumOrder {

    sealed interface Target {
        /** Трек альбома под указанным индексом. */
        data class Track(val index: Int) : Target

        /** Продолжить радио YouTube Music. */
        data object Radio : Target

        /** Начать текущий трек сначала. */
        data object Restart : Target
    }

    /**
     * [size] — сколько треков в альбоме, [index] — текущий (0-based),
     * [delta] — +1 «вперёд» или -1 «назад», [repeatMode] — Player.REPEAT_MODE_*,
     * [shuffled] — включено ли перемешивание, [random] — выбор случайного трека.
     *
     * Перемешивание действует на весь переход вперёд, а не один раз: раньше
     * [com.volna.player.PlayerViewModel.toggleShuffle] прыгала на случайный трек
     * единожды, после чего [target] снова считал `index + 1` — и дальше шёл
     * порядок, от того трека, куда бросило. Функция [random] внедрена, чтобы
     * правило можно было проверить тестом, а не только на глаз.
     */
    fun target(
        size: Int,
        index: Int,
        delta: Int,
        repeatMode: Int,
        shuffled: Boolean = false,
        random: (Int) -> Int = { 0 },
    ): Target {
        if (size <= 0) return Target.Restart
        if (shuffled && delta > 0) return Target.Track(randomOtherIndex(size, index, random))
        val next = index + delta
        if (next in 0 until size) return Target.Track(next)
        if (repeatMode == Player.REPEAT_MODE_ALL) {
            // Репит альбома: с конца — на начало, с начала — в конец.
            return Target.Track(if (delta > 0) 0 else size - 1)
        }
        return if (delta > 0) Target.Radio else Target.Restart
    }

    /**
     * Случайный трек альбома, отличный от текущего.
     *
     * Требование «не бросать на тот же трек» оказалось нетривиальным: одно
     * условие вида «если выпало то же — пробуем ещё раз» зацикливается, если
     * генератор выдаёт одно и то же. Поэтому сравниваем результат с текущим
     * индексом и отступаем на шаг, а не крутим цикл.
     */
    fun randomOtherIndex(size: Int, current: Int, random: (Int) -> Int): Int {
        if (size <= 1) return current
        val picked = random(size)
        if (picked == current) return (current + 1) % size
        return picked
    }

    /**
     * Нужно ли переключаться, когда трек доиграл сам.
     *
     * При [Player.REPEAT_MODE_ONE] переключаться нельзя: ExoPlayer повторяет
     * трек сам, и наш шаг вперёд его прервал бы. Это отдельный вопрос от
     * [target] — раньше проверяли только target, поэтому повтор одного трека
     * ломал автопереход незаметно.
     */
    fun shouldAdvance(repeatMode: Int): Boolean = repeatMode != Player.REPEAT_MODE_ONE

    /**
     * Свежее ли событие «трек доиграл».
     *
     * Событие приходит из плеера с небольшим запозданием. Если за это время
     * пользователь нажал другой трек, переключаться нельзя: так нажатие на
     * трек альбома уводило в ранее открытый альбом — слышно было будто
     * включилось не то.
     *
     * [finishedId] == null — плеер не смог определить трек, тогда доверяем
     * событию: отказ от перехода сломал бы обычное доигрывание.
     */
    fun isFresh(finishedId: String?, currentId: String?): Boolean =
        finishedId == null || currentId == null || finishedId == currentId
}

/** Сколько треков готовим заранее во время игры. */
private const val QUEUE_PRELOAD = 3

sealed interface StreamState {
    data object Idle : StreamState
    data object Resolving : StreamState
    data object Ready : StreamState
    data class Error(val message: String) : StreamState
}

/** Трек, скачанный на устройство. */
data class DownloadedTrack(val track: Track, val file: java.io.File)
