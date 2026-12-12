package com.ytdl.core;

import com.ytdl.json.JsonWriter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Точка входа библиотеки: получить метаданные, выбрать формат, скачать,
 * склеить и сохранить.
 *
 * Пример:
 * <pre>
 * YtDlp ytdlp = new YtDlp(new MediaMuxerMuxer());
 * VideoInfo info = ytdlp.getInfo("https://youtu.be/...");
 * File file = ytdlp.download(new DownloadRequest(url).outputDir(dir), listener);
 * </pre>
 *
 * Не блокируйте поток интерфейса: вызывайте из Executor/WorkManager.
 */
public final class YtDlp {

    public static final String VERSION = "0.3.0";
    private static final int MAX_URL_ATTEMPTS = 5;
    private static final String DEFAULT_USER_AGENT =
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";

    private final InnerTubeClient client;
    private final Muxer muxer;
    private volatile Downloader activeDownloader;
    private volatile String lastVideoId;

    public YtDlp() {
        this(new MediaMuxerMuxer());
    }

    public YtDlp(Muxer muxer) {
        this.client = new InnerTubeClient();
        this.muxer = muxer;
    }

    /** Метаданные и список форматов без скачивания. */
    public VideoInfo getInfo(String url) throws IOException {
        String videoId = VideoIdExtractor.extract(url);
        Map<String, Object> response = client.player(videoId);
        lastVideoId = videoId;
        return VideoInfo.fromPlayerResponse(videoId, response);
    }

    /**
     * Проверенная ссылка на аудиопоток для стриминга.
     *
     * Ссылка YouTube привязана к IP клиента (параметр "ip="), поэтому при
     * смене адреса (VPN, прокси, мобильная сеть) старая ссылка отдаёт 403.
     * Метод проверяет ссылку тем же способом, каким её будет читать плеер,
     * и при неудаче берёт новую.
     *
     * @return рабочая ссылка или null
     */
    /**
     * С какого смещения проверять, что ссылка держит поток целиком.
     *
     * 256 КБ — это несколько секунд звука: столько успевает проиграть плеер,
     * прежде чем у него кончится первый кусок и он пойдёт за следующим.
     */
    private static final long PROBE_OFFSET_BYTES = 256L * 1024L;

    /**
     * Граница окна, за которым ссылка YouTube начинает отдавать 403.
     *
     * Замерено на живых ссылках (см. [getVerifiedStreamUrl]): ссылка отдаёт
     * первые ~1 МБ файла, а дальше 403 — сколько её ни обновляй. Проба
     * берётся заведомо за этой границей, чтобы ограниченная ссылка была
     * отвергнута, а не дошла до плеера.
     */
    private static final long PROBE_FAR_MIN_BYTES = 1_500_000L;

    /**
     * Ссылка на поток вместе с User-Agent, которым её надо открывать.
     *
     * Пара неразделима: подпись ссылки привязана к InnerTube-клиенту, который
     * её выдал, и открыть её чужим User-Agent'ом — значит получить 403.
     * Возвращать только ссылку значит отдать вызывающему зашитый где-то UA и
     * гадать, совпал ли.
     *
     * [note] — человеческое объяснение выбора: какие форматы и почему были
     * отвергнуты. Без него в отчёте видно только itag, а историю «аудио не
     * годилось, взяли прогрессивный» приходится восстанавливать по косвенным
     * признакам — и это стоило нескольких дней разбора.
     */
    public static final class ResolvedStream {
        public final String url;
        public final String userAgent;
        public final String note;

        public ResolvedStream(String url, String userAgent) {
            this(url, userAgent, "");
        }

        public ResolvedStream(String url, String userAgent, String note) {
            this.url = url;
            this.userAgent = userAgent;
            this.note = note == null ? "" : note;
        }
    }

    /**
     * Годная с нуля ссылка может быть ограничена первым мегабайтом.
     *
     * Замерено на живых ссылках InnerTube (клиенты ANDROID и IOS, itag 251 —
     * opus/webm): ссылка отдаёт первые ~896 КБ файла, дальше 403. Обновление
     * ссылки не помогает — новая отдаёт то же самое окно, а не следующую его
     * часть. Так же ведут себя itag 249 и 139 (окно 512 КБ) и itag 140
     * (1 МБ). У прогрессивного формата (itag 18, видео+аудио вместе) такого
     * ограничения нет: файл на 18 МБ читается целиком, кусками по 128 КБ.
     *
     * Раньше проверка смотрела только на ноль и на 256 КБ, поэтому такая
     * ссылка проходила и доходила до плеера. Плеер играл первую минуту, потом
     * уходил за следующим мегабайтом, получал 403 — и трек начинался заново.
     *
     * Теперь ссылка проверяется ещё и с середины файла, а негодная отвергается
     * в пользу следующего формата, а если не помогло — следующего клиента.
     */
    public ResolvedStream getVerifiedStreamUrl(DownloadRequest request) throws IOException {
        IOException lastError = null;
        StringBuilder rejected = new StringBuilder();
        String videoId = VideoIdExtractor.extract(request.url);
        for (int attempt = 1; attempt <= MAX_URL_ATTEMPTS; attempt++) {
            // Клиенты перебираются все, а не только первый: годная ссылка может
            // оказаться ограниченной, и тогда нужен другой InnerTube-клиент,
            // а не повтор того же самого.
            InnerTubeClient.Answers answers = client.players(videoId);
            // Два прохода, а не один: сначала аудио **всех** клиентов, и только
            // потом прогрессивное. Иначе первый же клиент, у которого аудио
            // ограничено, отдаст нам своё тяжёлое прогрессивное, и более
            // экономный вариант от другого клиента мы даже не посмотрим.
            for (int pass = 0; pass < 2; pass++) {
                for (InnerTubeClient.Answer answer : answers) {
                    if (pass == 0 && cappedAudioRecently(answer.profile.name)) {
                        // Проверяли этот клиент недавно, и его аудио-ссылка
                        // отдавала только начало файла. Повторная проверка стоит
                        // запроса к InnerTube и почти наверняка даст то же.
                        continue;
                    }
                    VideoInfo info = VideoInfo.fromPlayerResponse(videoId, answer.response);
                    String ua = answer.profile.userAgent;
                    for (Format candidate : candidateFormats(info, pass)) {
                        String url = candidate.url;
                        if (url == null || url.isEmpty()) {
                            continue;
                        }
                        int atZero = Http.probeRange(url, ua);
                        if (!usable(atZero)) {
                            lastError = new IOException("itag " + candidate.itag
                                    + " не отдаёт данные с нуля, HTTP " + atZero);
                            remember(rejected, lastError.getMessage());
                            continue;
                        }
                        int near = Http.probeRange(url, ua, PROBE_OFFSET_BYTES);
                        if (!usable(near)) {
                            lastError = new IOException("itag " + candidate.itag
                                    + " обрывается со смещения " + PROBE_OFFSET_BYTES
                                    + " байт, HTTP " + near);
                            remember(rejected, lastError.getMessage());
                            continue;
                        }
                        long far = farProbeOffset(url);
                        int farStatus = Http.probeRange(url, ua, far);
                        if (!usable(farStatus)) {
                            lastError = new IOException("itag " + candidate.itag
                                    + " отдаёт только начало файла: проба с " + far
                                    + " байт дала HTTP " + farStatus);
                            remember(rejected, lastError.getMessage());
                            continue;
                        }
                        return new ResolvedStream(url, ua, note(rejected));
                    }
                    if (pass == 0 && lastError != null) {
                        // Ни один аудиоформат этого клиента не прошёл проверку:
                        // запоминаем, чтобы следующий трек не платил за ту же проверку.
                        markCappedAudio(answer.profile.name);
                    }
                }
            }
            // Клиенты кончились и ни одна ссылка не годится. Повторять тот же
            // перебор бессмысленно: ограничение на стороне YouTube, а не у нас.
            if (lastError != null) {
                break;
            }
        }
        throw new YtDlpException(
                "Не удалось получить рабочую ссылку на поток за " + MAX_URL_ATTEMPTS + " попыток"
                        + (rejected.length() == 0 ? "" : ": " + rejected),
                lastError);
    }

    /**
     * Клиенты, у которых аудио-ссылка отдаёт только начало файла.
     *
     * Ограничение держится на стороне YouTube и от трека к треку не меняется,
     * поэтому результат запоминается на [CAPPED_CLIENT_MINUTES] минут: иначе
     * каждый трек платил бы лишние запросы к InnerTube, зная ответ заранее.
     */
    private static final Map<String, Long> cappedAudio = new ConcurrentHashMap<String, Long>();

    private static final long CAPPED_CLIENT_MINUTES = 15L * 60L * 1000L;

    private static void markCappedAudio(String client) {
        cappedAudio.put(client, System.currentTimeMillis() + CAPPED_CLIENT_MINUTES);
    }

    private static boolean cappedAudioRecently(String client) {
        Long until = cappedAudio.get(client);
        return until != null && until > System.currentTimeMillis();
    }

    /**
     * Коды ответа, которыми проба признаётся годной.
     *
     * 416 — «за концом файла». Для пробы это не отказ, а значит, что весь файл
     * уместился в читаемое окно и ссылка годна целиком.
     */
    private static boolean usable(int status) {
        return status == 200 || status == 206 || status == 416;
    }

    /**
     * Смещение для пробы «середины»: заведомо за окном в мегабайт и, если
     * размер известен, примерно посередине файла.
     */
    private static long farProbeOffset(String url) {
        long clen = Http.contentLength(url);
        if (clen <= 0L) {
            return PROBE_FAR_MIN_BYTES;
        }
        long far = Math.max(PROBE_FAR_MIN_BYTES, clen / 2L);
        return Math.min(far, Math.max(0L, clen - Http.PROBE_CHUNK_BYTES));
    }

    /**
     * Форматы одного клиента для стриминга.
     *
     * [pass] 0 — лучшее аудио (трафика в разы меньше), 1 — самый лёгкий
     * прогрессивный поток. Прогрессивный тяжелее в разы, зато отдаётся целиком:
     * на аудио-ссылках YouTube ставит ограничение в первые ~1 МБ файла, и на
     * прогрессивных — нет.
     */
    private List<Format> candidateFormats(VideoInfo info, int pass) {
        if (pass == 1) {
            List<Format> out = new ArrayList<Format>();
            Format progressive = FormatSelector.bestProgressive(info.formats());
            if (progressive != null) {
                out.add(progressive);
            }
            return out;
        }
        List<Format> out = new ArrayList<Format>();
        List<Format> all = info.formats();
        for (int i = 0; i < all.size(); i++) {
            Format f = all.get(i);
            if (!f.hasVideo && f.hasAudio) {
                out.add(f);
            }
        }
        Collections.sort(out, new Comparator<Format>() {
            @Override
            public int compare(Format a, Format b) {
                if (a.bitrate != b.bitrate) {
                    return a.bitrate > b.bitrate ? -1 : 1;
                }
                if (a.audioChannels != b.audioChannels) {
                    return a.audioChannels > b.audioChannels ? -1 : 1;
                }
                return 0;
            }
        });
        return out;
    }

    /** Пометка для отчёта: что отвергли, прежде чем взять рабочую ссылку. */
    private static String note(StringBuilder rejected) {
        return rejected.toString();
    }

    private static void remember(StringBuilder rejected, String message) {
        if (rejected.length() > 0) {
            rejected.append("; ");
        }
        rejected.append(message);
    }

    /**
     * User-Agent клиента, выдавшего ссылку.
     *
     * Раньше проверка шла зашитым UA из запроса, и если ссылку отдал не тот
     * клиент, проверка сама ломалась: правильным UA она проходила, а
     * воспроизведение с неправильным — нет.
     */
    private String streamUserAgent(InnerTubeClient client, DownloadRequest request) {
        InnerTubeClient.ClientProfile profile = client.lastProfile();
        if (profile != null && profile.userAgent != null) {
            return profile.userAgent;
        }
        return userAgentOf(request);
    }

    private String userAgentOf(DownloadRequest request) {
        return request.userAgent != null ? request.userAgent : DEFAULT_USER_AGENT;
    }

    /** Прямые URL выбранных потоков, если нужно отдать их системному загрузчику. */
    public List<String> getStreamUrls(DownloadRequest request) throws IOException {
        VideoInfo info = getInfo(request.url);
        FormatSelector.Selection selection = selectFor(request, info);
        List<String> urls = new ArrayList<String>();
        if (selection.video != null) {
            urls.add(selection.video.url);
        }
        if (selection.audio != null) {
            urls.add(selection.audio.url);
        }
        return urls;
    }

    /** Скачивает видео и возвращает итоговый файл. */
    public File download(DownloadRequest request) throws IOException {
        return download(request, null);
    }

    public File download(DownloadRequest request, ProgressListener listener)
            throws IOException {
        if (request.url == null || request.url.trim().isEmpty()) {
            throw new YtDlpException("Не задан URL");
        }
        VideoInfo info = getInfo(request.url);
        final FormatSelector.Selection selection = selectFor(request, info);

        if (!selection.isProgressiveOnly() && request.keepSeparateStreams
                && !muxer.isAvailable()) {
            throw new YtDlpException("Нужен m��ксер для склейки потоков");
        }

        File target = resolveTarget(request, info, selection);
        FileUtils.mkdirs(target.getParentFile());
        String userAgent = request.userAgent != null ? request.userAgent : DEFAULT_USER_AGENT;
        Downloader downloader = new Downloader(request.rateLimit);
        activeDownloader = downloader;
        // ссылки googlevideo привязаны к IP: при 403 перезапрашиваем player
        downloader.setUrlRefresher(new Downloader.UrlRefresher() {
            @Override
            public String refresh(String staleUrl) {
                return refreshUrl(staleUrl, selection);
            }
        });

        File videoPart = null;
        File audioPart = null;
        try {
            if (selection.video != null && selection.audio != null) {
                // без ".part" на конце: Downloader сам добавит суффикс при докачке
                videoPart = new File(target.getParentFile(),
                        FileUtils.stem(target.getName()) + ".video." + selection.video.container);
                audioPart = new File(target.getParentFile(),
                        FileUtils.stem(target.getName()) + ".audio." + selection.audio.container);

                fetch(downloader, selection.video.url, videoPart, userAgent, listener);
                fetch(downloader, selection.audio.url, audioPart, userAgent, listener);

                if (request.keepSeparateStreams) {
                    File separateVideo = new File(target.getParentFile(),
                            FileUtils.stem(target.getName()) + ".video." + selection.video.container);
                    File separateAudio = new File(target.getParentFile(),
                            FileUtils.stem(target.getName()) + ".audio." + selection.audio.container);
                    FileUtils.move(videoPart, separateVideo);
                    FileUtils.move(audioPart, separateAudio);
                    videoPart = null;
                    audioPart = null;
                    saveThumbnail(request, info, separateVideo);
                    return separateVideo;
                }

                if (!muxer.isAvailable()) {
                    throw new YtDlpException("Мьюксер недоступен: нельзя склеить видео и аудио");
                }
                muxer.merge(videoPart, audioPart, target, selection.container);
            } else {
                Format only = selection.video != null ? selection.video : selection.audio;
                if (request.audioFormat != null) {
                    // качаем во временное имя: итоговое расширение ещё не наше
                    File raw = new File(target.getParentFile(),
                            FileUtils.stem(target.getName()) + ".source." + only.container);
                    fetch(downloader, only.url, raw, userAgent, listener);
                    File result = new File(target.getParentFile(),
                            FileUtils.stem(target.getName()) + "." + request.audioFormat);
                    muxer.extractAudio(raw, result, request.audioFormat);
                    FileUtils.deleteQuietly(raw);
                    writeTags(result, info);
                    saveThumbnail(request, info, result);
                    return result;
                }
                fetch(downloader, only.url, target, userAgent, listener);
            }

            File result = target;
            if (request.audioFormat != null) {
                result = new File(target.getParentFile(),
                        FileUtils.stem(target.getName()) + "." + request.audioFormat);
                muxer.extractAudio(target, result, request.audioFormat);
                FileUtils.deleteQuietly(target);
                target = null;
            }

            writeTags(result, info);
            saveThumbnail(request, info, result);
            return result;
        } finally {
            activeDownloader = null;
            if (videoPart != null) {
                FileUtils.deleteQuietly(videoPart);
            }
            if (audioPart != null) {
                FileUtils.deleteQuietly(audioPart);
            }
        }
    }

    /** Прерывает текущую загрузку (поток, вызвавший download, увидит YtDlpException). */
    public void cancel() {
        Downloader downloader = activeDownloader;
        if (downloader != null) {
            downloader.cancel();
        }
    }

    private FormatSelector.Selection selectFor(DownloadRequest request, VideoInfo info) {
        String spec = request.audioOnly
                ? "bestaudio" : (request.format == null ? "bestvideo+bestaudio" : request.format);
        FormatSelector.Selection selection = FormatSelector.select(info, spec);
        if (!request.audioOnly) {
            return selection;
        }
        // Скачивание аудио имеет ту же проблему, что и стриминг: ссылка на
        // opus/m4a отдаёт только первые ~1 МБ файла, и загрузка обрывается на
        // середине трека. Проверяем ссылку с середины и, если она limited,
        // берём самый лёгкий прогрессивный поток — он отдаётся целиком.
        Format audio = selection.audio;
        if (audio == null || audio.url == null || audio.url.isEmpty()) {
            return selection;
        }
        String ua = streamUserAgent(client, request);
        if (usable(Http.probeRange(audio.url, ua, farProbeOffset(audio.url)))) {
            return selection;
        }
        Format progressive = FormatSelector.bestProgressive(info.formats());
        if (progressive == null) {
            return selection;
        }
        return new FormatSelector.Selection(progressive, null, progressive.container);
    }

    private File resolveTarget(DownloadRequest request, VideoInfo info,
                               FormatSelector.Selection selection) {
        String extension;
        if (request.audioFormat != null) {
            extension = request.audioFormat;
        } else if (selection.container != null && !selection.container.isEmpty()) {
            extension = selection.container;
        } else {
            extension = "mp4";
        }
        String template = request.outputTemplate != null
                ? request.outputTemplate : "%(title)s.%(ext)s";
        String base = template
                .replace("%(title)s", FileUtils.sanitizeName(info.title()))
                .replace("%(id)s", info.id())
                .replace("%(uploader)s", FileUtils.sanitizeName(info.uploader()))
                .replace("%(ext)s", extension);
        String name = FileUtils.sanitizeName(base);
        if (FileUtils.extension(name).isEmpty()) {
            name = name + "." + extension;   // шаблон без %(ext)s
        }
        File dir = request.outputDir != null ? request.outputDir : new File(".");
        if (request.overwrite) {
            return new File(dir, name);
        }
        // уникальное имя: "Название (1).mp4"
        return FileUtils.uniqueFile(dir, FileUtils.stem(name), FileUtils.extension(name));
    }

    /** Обёртка: прерывание из UI превращаем в YtDlpException. */
    private static void fetch(Downloader downloader, String url, File target,
                              String userAgent, ProgressListener listener) {
        try {
            downloader.download(url, target, userAgent, listener);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new YtDlpException("Загрузка прервана", e);
        } catch (IOException e) {
            throw new YtDlpException("Скачивание не удалось: " + e.getMessage(), e);
        }
    }

    private void writeTags(File media, VideoInfo info) {
        if (media == null) {
            return;
        }
        Map<String, String> tags = new LinkedHashMap<String, String>();
        tags.put("title", info.title());
        tags.put("artist", info.uploader());
        tags.put("album_artist", info.uploader());
        tags.put("comment", info.webPageUrl());
        tags.put("genre", "YouTube");
        try {
            muxer.writeTags(media, tags);
        } catch (RuntimeException ignored) {
            // теги необязательны
        }
    }

    private void saveThumbnail(DownloadRequest request, VideoInfo info, File target) {
        if (!request.writeThumbnail || info.thumbnailUrl() == null || target == null) {
            return;
        }
        // расширение берём из URL: ANDROID-клиент отдаёт webp, а не jpg
        String coverExtension = imageExtension(info.thumbnailUrl());
        File cover = new File(target.getParentFile(),
                FileUtils.stem(target.getName()) + "." + coverExtension);
        if (cover.isFile()) {
            return;
        }
        try {
            byte[] bytes = Http.getBytes(info.thumbnailUrl(), null);
            java.io.FileOutputStream out = new java.io.FileOutputStream(cover);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
            // обложка необязательна
        }
    }

    /**
     * Перезапрашивает player-ответ и ищет тот же формат (itag) с новым URL.
     * Нужно, когда ссылка протухла: у googlevideo в URL зашит IP клиента,
     * поэтому при смене адреса (сотовая сеть, VPN, прокси) приходит 403.
     */
    private String refreshUrl(String staleUrl, FormatSelector.Selection selection) {
        try {
            VideoInfo fresh = getInfo(staleVideoId(staleUrl, selection));
            if (selection.video != null) {
                Format f = FormatSelector.findByItag(fresh.formats(), selection.video.itag);
                if (f != null) {
                    return f.url;
                }
            }
            if (selection.audio != null) {
                Format f = FormatSelector.findByItag(fresh.formats(), selection.audio.itag);
                if (f != null) {
                    return f.url;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return null;
    }

    /** Video id для перезапроса: из старого URL или из текущей сессии. */
    private String staleVideoId(String staleUrl, FormatSelector.Selection selection) {
        if (lastVideoId != null) {
            return lastVideoId;
        }
        throw new YtDlpException("Невозможно обновить ссылку: неизвестен video id");
    }

    /** Расширение картинки из URL; по умолчанию jpg. */
    private static String imageExtension(String url) {
        String ext = FileUtils.extension(url == null ? "" : url);
        if (ext.isEmpty() || ext.length() > 4) {
            return "jpg";
        }
        return ext;
    }

    /** Метаданные в JSON (аналог --dump-json). */
    public String toJson(VideoInfo info) {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("id", info.id());
        root.put("title", info.title());
        root.put("uploader", info.uploader());
        root.put("duration", info.durationSeconds());
        root.put("webpage_url", info.webPageUrl());
        root.put("thumbnail", info.thumbnailUrl());

        List<Object> formats = new ArrayList<Object>();
        List<Format> sorted = info.formatsForDisplay();
        for (int i = 0; i < sorted.size(); i++) {
            Format f = sorted.get(i);
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("format_id", Integer.toString(f.itag));
            item.put("ext", f.container);
            item.put("height", f.height);
            item.put("fps", f.fps);
            item.put("vcodec", f.hasVideo ? f.codecs : "none");
            item.put("acodec", f.hasAudio ? f.codecs : "none");
            item.put("abr", f.bitrate);
            item.put("filesize", f.contentLength);
            item.put("url", f.url);
            formats.add(item);
        }
        root.put("formats", formats);
        return JsonWriter.write(root);
    }

    /** Список форматов таблицей (аналог -F). */
    public String formatList(VideoInfo info) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(java.util.Locale.US, "%-6s %-12s %-8s %-8s %-30s %s%n",
                "itag", "kind", "quality", "ext", "codecs", "info"));
        List<Format> sorted = info.formatsForDisplay();
        for (int i = 0; i < sorted.size(); i++) {
            sb.append(sorted.get(i).describe()).append('\n');
        }
        return sb.toString();
    }
}
