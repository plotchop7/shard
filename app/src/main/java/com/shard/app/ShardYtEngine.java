package com.shard.app;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.channel.ChannelInfo;
import org.schabi.newpipe.extractor.channel.ChannelInfoItem;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem;
import org.schabi.newpipe.extractor.search.SearchInfo;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ShardYtEngine {
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final int CHUNK_SIZE = 512 * 1024;
    private static final int MUXER_BUFFER_SIZE = 1024 * 1024;
    private static final long STREAM_CACHE_TTL_MS = 10 * 60 * 1000L;

    private static final Pattern PAT_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");
    private static final Pattern PAT_PLAYLIST_ID = Pattern.compile("[?&]list=([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CHANNEL_ID = Pattern.compile("/channel/([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    private static final ShardYtEngine INSTANCE = new ShardYtEngine();

    public static ShardYtEngine getInstance() {
        return INSTANCE;
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    public static final class StreamCandidate {
        public final String url;
        public final boolean isOpus;
        public final int bitrate;

        public StreamCandidate(String url, boolean isOpus, int bitrate) {
            this.url = url;
            this.isOpus = isOpus;
            this.bitrate = bitrate;
        }
    }

    public static final class ResolvedStreamInfo {
        public final String title;
        public final String uploader;
        public final int durationSec;
        public final List<StreamCandidate> candidates;
        public final long expiresAt;

        ResolvedStreamInfo(String title, String uploader, int durationSec, List<StreamCandidate> candidates, long expiresAt) {
            this.title = title;
            this.uploader = uploader;
            this.durationSec = durationSec;
            this.candidates = candidates;
            this.expiresAt = expiresAt;
        }
    }

    private static final class SearchPageState {
        final SearchQueryHandler handler;
        final Page nextPage;
        final String kind;

        SearchPageState(SearchQueryHandler handler, Page nextPage, String kind) {
            this.handler = handler;
            this.nextPage = nextPage;
            this.kind = kind;
        }
    }

    private static final class PublishedTrack {
        final long mediaId;
        final String filePath;
        final String fileName;
        final String mime;
        final long size;

        PublishedTrack(long mediaId, String filePath, String fileName, String mime, long size) {
            this.mediaId = mediaId;
            this.filePath = filePath;
            this.fileName = fileName;
            this.mime = mime;
            this.size = size;
        }
    }

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    private volatile boolean initialized = false;
    private final ConcurrentHashMap<String, ResolvedStreamInfo> streamCache = new ConcurrentHashMap<>();
    private final Map<String, SearchPageState> searchPages = Collections.synchronizedMap(
            new LinkedHashMap<String, SearchPageState>(24, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SearchPageState> eldest) {
                    return size() > 40;
                }
            }
    );

    private ShardYtEngine() {
    }

    public synchronized void ensureInit() {
        if (initialized) return;
        NewPipe.init(new OkHttpNewPipeDownloader(httpClient));
        initialized = true;
    }

    public void resetConnections() {
        try {
            httpClient.connectionPool().evictAll();
        } catch (Throwable ignored) {
        }
    }

    private static final class OkHttpNewPipeDownloader extends Downloader {
        private final OkHttpClient client;

        OkHttpNewPipeDownloader(OkHttpClient client) {
            this.client = client;
        }

        @Override
        public Response execute(Request request) throws IOException, ReCaptchaException {
            okhttp3.Request.Builder builder = new okhttp3.Request.Builder().url(request.url());
            boolean hasUa = false;
            Map<String, List<String>> reqHeaders = request.headers();
            if (reqHeaders != null) {
                for (Map.Entry<String, List<String>> entry : reqHeaders.entrySet()) {
                    String name = entry.getKey();
                    if (name == null || name.equalsIgnoreCase("Accept-Encoding")
                            || name.equalsIgnoreCase("Connection")) {
                        continue;
                    }
                    List<String> values = entry.getValue();
                    if (values == null || values.isEmpty()) continue;
                    if (name.equalsIgnoreCase("User-Agent")) hasUa = true;
                    builder.removeHeader(name);
                    for (String val : values) builder.addHeader(name, val);
                }
            }
            if (!hasUa) builder.header("User-Agent", USER_AGENT);
            // Не переиспользуем старые keep-alive сокеты для метаданных YouTube — на VPN они часто протухают
            builder.header("Connection", "close");

            String method = request.httpMethod();
            byte[] data = request.dataToSend();
            RequestBody body = null;
            if ("POST".equalsIgnoreCase(method)
                    || "PUT".equalsIgnoreCase(method)
                    || "PATCH".equalsIgnoreCase(method)) {
                body = RequestBody.create(data != null ? data : new byte[0], null);
            }
            builder.method(method, body);

            try (okhttp3.Response resp = client.newCall(builder.build()).execute()) {
                String latestUrl = resp.request().url().toString();
                if (resp.code() == 429) {
                    throw new ReCaptchaException("reCaptcha Challenge requested", latestUrl);
                }
                String bodyStr = resp.body() != null ? resp.body().string() : "";
                return new Response(
                        resp.code(),
                        resp.message(),
                        resp.headers().toMultimap(),
                        bodyStr,
                        latestUrl
                );
            }
        }
    }

    // --- УТИЛИТЫ ---

    public File getRootMusicShardDir() {
        File ext = Environment.getExternalStorageDirectory();
        File musicLower = new File(ext, "music");
        File musicCap = new File(ext, "Music");
        File musicBase = musicLower.exists() ? musicLower : (musicCap.exists() ? musicCap : musicLower);
        return new File(musicBase, "shard");
    }

    public void ensureShardFolder() {
        try {
            File dir = getRootMusicShardDir();
            if (!dir.exists()) dir.mkdirs();
        } catch (Throwable ignored) {
        }
    }

    public static String cleanArtistName(String raw) {
        if (raw == null) return "Неизвестный исполнитель";
        String clean = raw.replaceAll("(?i)\\s*-\\s*Topic$", "").trim();
        if (clean.isEmpty() || "<unknown>".equalsIgnoreCase(clean)) {
            return "Неизвестный исполнитель";
        }
        return clean;
    }

    public static String sanitizeFileName(String raw, String fallback) {
        if (raw == null) return fallback;
        String clean = raw
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.\\.+", "_")
                .replaceAll("\\s+", " ")
                .trim();
        if (clean.length() > 90) clean = clean.substring(0, 90).trim();
        return clean.isEmpty() ? fallback : clean;
    }

    public static String safeMsg(Throwable t) {
        if (t == null) return "Ошибка";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    private String extractVideoId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^[A-Za-z0-9_-]{11}$")) return urlOrId;
        Matcher m = PAT_VIDEO_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    private String extractPlaylistId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^(?:OLAK|PL|RDCLAK|VL)[A-Za-z0-9_-]+$")) return urlOrId;
        Matcher m = PAT_PLAYLIST_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    private String extractChannelId(String urlOrId) {
        if (urlOrId == null) return null;
        if (urlOrId.matches("^UC[A-Za-z0-9_-]+$")) return urlOrId;
        Matcher m = PAT_CHANNEL_ID.matcher(urlOrId);
        return m.find() ? m.group(1) : null;
    }

    // --- ПОИСК, АЛЬБОМЫ, АВТОРЫ ---

    private JSONArray mapSearchInfoItems(List<InfoItem> rawItems, String kind) throws Exception {
        JSONArray out = new JSONArray();
        if (rawItems == null) return out;
        Set<String> seen = new HashSet<>();

        for (InfoItem item : rawItems) {
            if (item == null) continue;
            if ("tracks".equals(kind) && item instanceof StreamInfoItem) {
                StreamInfoItem s = (StreamInfoItem) item;
                if (s.getStreamType() == StreamType.LIVE_STREAM
                        || s.getStreamType() == StreamType.AUDIO_LIVE_STREAM
                        || s.getDuration() <= 0) {
                    continue;
                }
                String vid = extractVideoId(s.getUrl());
                if (vid == null || !seen.add(vid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "track");
                o.put("remoteId", vid);
                o.put("title", s.getName() != null ? s.getName().trim() : "Без названия");
                o.put("artist", cleanArtistName(s.getUploaderName()));
                o.put("duration", s.getDuration());
                out.put(o);
            } else if ("albums".equals(kind) && item instanceof PlaylistInfoItem) {
                PlaylistInfoItem p = (PlaylistInfoItem) item;
                String pid = extractPlaylistId(p.getUrl());
                if (pid == null) pid = p.getUrl();
                if (pid == null || pid.isEmpty() || !seen.add(pid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "album");
                o.put("id", pid);
                o.put("title", p.getName() != null ? p.getName().trim() : "Альбом");
                o.put("artist", cleanArtistName(p.getUploaderName()));
                o.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                out.put(o);
            } else if ("artists".equals(kind) && item instanceof ChannelInfoItem) {
                ChannelInfoItem c = (ChannelInfoItem) item;
                String cid = extractChannelId(c.getUrl());
                if (cid == null) cid = c.getUrl();
                if (cid == null || cid.isEmpty() || !seen.add(cid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "artist");
                o.put("id", cid);
                o.put("name", cleanArtistName(c.getName()));
                o.put("subs", c.getSubscriberCount() > 0 ? c.getSubscriberCount() : 0);
                out.put(o);
            }
        }
        return out;
    }

    public JSONObject search(String query, String kind, String source) throws Exception {
        ensureInit();
        boolean isYtm = !"yt".equalsIgnoreCase(source);
        String[] filters;
        if (isYtm) {
            if ("albums".equals(kind)) filters = new String[]{"music_albums", "music_playlists"};
            else if ("artists".equals(kind)) filters = new String[]{"music_artists", "channels"};
            else filters = new String[]{"music_songs", "music_videos"};
        } else {
            if ("albums".equals(kind)) filters = new String[]{"playlists"};
            else if ("artists".equals(kind)) filters = new String[]{"channels"};
            else filters = new String[]{"videos"};
        }

        JSONArray mapped = new JSONArray();
        SearchQueryHandler usedHandler = null;
        Page nextPage = null;
        String lastErr = null;

        for (String f : filters) {
            try {
                SearchQueryHandler handler = ServiceList.YouTube
                        .getSearchQHFactory()
                        .fromQuery(query.trim(), Collections.singletonList(f), "");
                SearchInfo info = SearchInfo.getInfo(ServiceList.YouTube, handler);
                JSONArray candidate = mapSearchInfoItems(info.getRelatedItems(), kind);
                if (candidate.length() > 0) {
                    mapped = candidate;
                    usedHandler = handler;
                    nextPage = info.getNextPage();
                    break;
                }
            } catch (Exception e) {
                lastErr = safeMsg(e);
            }
        }

        if (mapped.length() == 0 && lastErr != null) {
            throw new IOException("Поиск: " + lastErr);
        }

        String token = null;
        if (usedHandler != null && nextPage != null) {
            token = UUID.randomUUID().toString();
            searchPages.put(token, new SearchPageState(usedHandler, nextPage, kind));
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("items", mapped);
        res.put("nextToken", token != null ? token : JSONObject.NULL);
        return res;
    }

    public JSONObject searchMore(String token) throws Exception {
        SearchPageState state = searchPages.get(token);
        if (state == null || state.nextPage == null) {
            JSONObject empty = new JSONObject();
            empty.put("ok", true);
            empty.put("items", new JSONArray());
            empty.put("nextToken", JSONObject.NULL);
            return empty;
        }
        ensureInit();
        ListExtractor.InfoItemsPage<InfoItem> page = SearchInfo.getMoreItems(
                ServiceList.YouTube, state.handler, state.nextPage);
        JSONArray mapped = mapSearchInfoItems(page.getItems(), state.kind);
        Page next = page.getNextPage();
        String nextToken = null;
        if (next != null) {
            nextToken = UUID.randomUUID().toString();
            searchPages.put(nextToken, new SearchPageState(state.handler, next, state.kind));
        }
        searchPages.remove(token);

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("items", mapped);
        res.put("nextToken", nextToken != null ? nextToken : JSONObject.NULL);
        return res;
    }

    public JSONObject fetchAlbum(String id) throws Exception {
        ensureInit();
        String url = id.startsWith("http://") || id.startsWith("https://")
                ? id
                : "https://www.youtube.com/playlist?list=" + id;
        PlaylistInfo info = PlaylistInfo.getInfo(ServiceList.YouTube, url);
        String albumTitle = info.getName() != null && !info.getName().trim().isEmpty()
                ? info.getName().trim() : "Альбом";
        String albumArtist = cleanArtistName(info.getUploaderName());

        List<StreamInfoItem> allItems = new ArrayList<>();
        if (info.getRelatedItems() != null) allItems.addAll(info.getRelatedItems());
        Page page = info.getNextPage();
        int extraPages = 0;
        while (page != null && extraPages < 6) {
            try {
                ListExtractor.InfoItemsPage<StreamInfoItem> more =
                        PlaylistInfo.getMoreItems(ServiceList.YouTube, url, page);
                if (more.getItems() != null) allItems.addAll(more.getItems());
                page = more.getNextPage();
            } catch (Exception ignored) {
                break;
            }
            extraPages++;
        }

        JSONArray tracks = new JSONArray();
        Set<String> seen = new HashSet<>();
        int num = 1;
        for (StreamInfoItem st : allItems) {
            if (st == null) continue;
            String vid = extractVideoId(st.getUrl());
            if (vid == null || !seen.add(vid)) continue;
            JSONObject t = new JSONObject();
            t.put("remoteId", vid);
            t.put("title", st.getName() != null ? st.getName().trim() : "Без названия");
            String uploader = st.getUploaderName();
            t.put("artist", (uploader != null && !uploader.trim().isEmpty())
                    ? cleanArtistName(uploader) : albumArtist);
            t.put("trackNumber", num++);
            t.put("duration", st.getDuration() > 0 ? st.getDuration() : 0);
            tracks.put(t);
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("id", id);
        res.put("title", albumTitle);
        res.put("artist", albumArtist);
        res.put("tracks", tracks);
        return res;
    }

    public JSONObject fetchArtist(String id, String fallbackName) throws Exception {
        ensureInit();
        String url = id.startsWith("http://") || id.startsWith("https://")
                ? id
                : "https://www.youtube.com/channel/" + id;
        ChannelInfo info = ChannelInfo.getInfo(ServiceList.YouTube, url);
        String artistName = cleanArtistName(
                (info.getName() != null && !info.getName().trim().isEmpty())
                        ? info.getName()
                        : fallbackName
        );

        JSONArray albums = new JSONArray();
        JSONArray tracks = new JSONArray();
        Set<String> seenAlbums = new HashSet<>();
        Set<String> seenTracks = new HashSet<>();

        List<ListLinkHandler> tabs = info.getTabs();
        if (tabs != null) {
            for (ListLinkHandler tab : tabs) {
                if (tab == null) continue;
                List<String> cfs = tab.getContentFilters();
                String tabType = (cfs != null && !cfs.isEmpty()) ? cfs.get(0).toLowerCase(Locale.ROOT) : "";
                boolean wantAlbums = tabType.contains("album")
                        || tabType.contains("playlist")
                        || tabType.contains("release");
                boolean wantTracks = tabType.contains("track")
                        || tabType.contains("video");
                if (!wantAlbums && !wantTracks) continue;

                try {
                    ChannelTabInfo tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, tab);
                    List<InfoItem> items = tabInfo.getRelatedItems();
                    if (items == null) continue;
                    for (InfoItem it : items) {
                        if (it instanceof PlaylistInfoItem) {
                            PlaylistInfoItem p = (PlaylistInfoItem) it;
                            String pid = extractPlaylistId(p.getUrl());
                            if (pid == null) pid = p.getUrl();
                            if (pid == null || !seenAlbums.add(pid)) continue;
                            JSONObject a = new JSONObject();
                            a.put("id", pid);
                            a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                            a.put("artist", artistName);
                            a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                            albums.put(a);
                        } else if (it instanceof StreamInfoItem) {
                            StreamInfoItem s = (StreamInfoItem) it;
                            if (s.getDuration() <= 0) continue;
                            String vid = extractVideoId(s.getUrl());
                            if (vid == null || !seenTracks.add(vid)) continue;
                            JSONObject tr = new JSONObject();
                            tr.put("remoteId", vid);
                            tr.put("title", s.getName() != null ? s.getName().trim() : "Без названия");
                            tr.put("artist", artistName);
                            tr.put("duration", s.getDuration());
                            tracks.put(tr);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (albums.length() == 0 && !artistName.equals("Неизвестный исполнитель")) {
            try {
                SearchQueryHandler handler = ServiceList.YouTube
                        .getSearchQHFactory()
                        .fromQuery(artistName, Collections.singletonList("music_albums"), "");
                SearchInfo sInfo = SearchInfo.getInfo(ServiceList.YouTube, handler);
                if (sInfo.getRelatedItems() != null) {
                    for (InfoItem it : sInfo.getRelatedItems()) {
                        if (it instanceof PlaylistInfoItem) {
                            PlaylistInfoItem p = (PlaylistInfoItem) it;
                            String pid = extractPlaylistId(p.getUrl());
                            if (pid == null) pid = p.getUrl();
                            if (pid == null || !seenAlbums.add(pid)) continue;
                            JSONObject a = new JSONObject();
                            a.put("id", pid);
                            a.put("title", p.getName() != null ? p.getName().trim() : "Релиз");
                            a.put("artist", cleanArtistName(
                                    p.getUploaderName() != null && !p.getUploaderName().isEmpty()
                                            ? p.getUploaderName() : artistName));
                            a.put("count", p.getStreamCount() > 0 ? p.getStreamCount() : 0);
                            albums.put(a);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("id", id);
        res.put("name", artistName);
        res.put("albums", albums);
        res.put("tracks", tracks);
        return res;
    }

    // --- РАЗРЕШЕНИЕ АУДИОПОТОКОВ С КЭШЕМ ---

    public void evictStreamCache(String videoId) {
        if (videoId != null) streamCache.remove(videoId);
    }

    public ResolvedStreamInfo resolveAudioInfo(String videoId, boolean forceFresh) throws Exception {
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            throw new IOException("Неверный videoId");
        }
        long now = System.currentTimeMillis();
        if (!forceFresh) {
            ResolvedStreamInfo cached = streamCache.get(videoId);
            if (cached != null && cached.expiresAt > now && !cached.candidates.isEmpty()) {
                return cached;
            }
        }

        ensureInit();
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=" + videoId);
        List<StreamCandidate> candidates = extractStreamCandidates(info);
        if (candidates.isEmpty()) {
            throw new IOException("Нет доступных аудиопотоков");
        }

        if (streamCache.size() > 120) streamCache.clear();
        ResolvedStreamInfo resolved = new ResolvedStreamInfo(
                info.getName() != null ? info.getName().trim() : "Без названия",
                cleanArtistName(info.getUploaderName()),
                (int) Math.max(0, info.getDuration()),
                candidates,
                now + STREAM_CACHE_TTL_MS
        );
        streamCache.put(videoId, resolved);
        return resolved;
    }

    private List<StreamCandidate> extractStreamCandidates(StreamInfo info) {
        List<StreamCandidate> m4a = new ArrayList<>();
        List<StreamCandidate> opus = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();

        List<AudioStream> audios = info.getAudioStreams();
        if (audios != null) {
            for (AudioStream a : audios) {
                if (a == null || !a.isUrl()) continue;
                if (a.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
                String u = a.getContent();
                if (u == null || u.isEmpty() || !seenUrls.add(u)) continue;

                MediaFormat fmt = a.getFormat();
                String codec = a.getCodec() != null ? a.getCodec().toLowerCase(Locale.ROOT) : "";
                String mime = (fmt != null && fmt.getMimeType() != null) ? fmt.getMimeType().toLowerCase(Locale.ROOT) : "";
                int br = a.getAverageBitrate();

                if (fmt == MediaFormat.M4A || mime.contains("mp4") || codec.contains("mp4a")) {
                    m4a.add(new StreamCandidate(u, false, br));
                } else if (fmt == MediaFormat.WEBMA_OPUS
                        || fmt == MediaFormat.OPUS
                        || codec.contains("opus")
                        || mime.contains("webm")) {
                    opus.add(new StreamCandidate(u, true, br));
                }
            }
        }

        Comparator<StreamCandidate> byBitrateDesc = (a, b) -> Integer.compare(b.bitrate, a.bitrate);
        Collections.sort(m4a, byBitrateDesc);
        Collections.sort(opus, byBitrateDesc);

        List<StreamCandidate> ordered = new ArrayList<>(m4a.size() + opus.size() + 2);
        ordered.addAll(m4a);
        ordered.addAll(opus);

        if (ordered.isEmpty() && info.getVideoStreams() != null) {
            List<VideoStream> vids = new ArrayList<>();
            for (VideoStream v : info.getVideoStreams()) {
                if (v == null || !v.isUrl()) continue;
                if (v.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP) continue;
                if (v.getContent() == null || v.getContent().isEmpty()) continue;
                if (v.getFormat() == MediaFormat.MPEG_4) vids.add(v);
            }
            Collections.sort(vids, (a, b) -> Integer.compare(parseHeight(a.getResolution()), parseHeight(b.getResolution())));
            for (VideoStream v : vids) {
                if (seenUrls.add(v.getContent())) {
                    ordered.add(new StreamCandidate(v.getContent(), false, 128));
                }
            }
        }
        return ordered;
    }

    private int parseHeight(String res) {
        if (res == null) return 9999;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < res.length(); i++) {
            char c = res.charAt(i);
            if (Character.isDigit(c)) sb.append(c);
            else break;
        }
        if (sb.length() == 0) return 9999;
        try {
            return Integer.parseInt(sb.toString());
        } catch (NumberFormatException e) {
            return 9999;
        }
    }

    // --- НАДЁЖНОЕ ЧАНКОВОЕ СКАЧИВАНИЕ С ПРОВЕРКОЙ ЦЕЛОСТНОСТИ ---

    private long downloadStreamVerified(
            String streamUrl,
            File targetFile,
            CancelCheck cancelCheck,
            AtomicReference<Call> activeCall
    ) throws IOException {
        long offset = 0;
        long totalLen = -1;

        try (FileOutputStream fos = new FileOutputStream(targetFile, false)) {
            byte[] ioBuf = new byte[16384];
            while (totalLen < 0 || offset < totalLen) {
                if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");

                long rangeEnd = offset + CHUNK_SIZE - 1;
                if (totalLen > 0 && rangeEnd >= totalLen) rangeEnd = totalLen - 1;

                IOException lastErr = null;
                boolean chunkWritten = false;

                for (int attempt = 0; attempt < 3 && !chunkWritten; attempt++) {
                    if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");
                    if (attempt > 0) {
                        try {
                            Thread.sleep(attempt * 500L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("CANCELLED");
                        }
                    }

                    okhttp3.Request req = new okhttp3.Request.Builder()
                            .url(streamUrl)
                            .header("User-Agent", USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Accept-Encoding", "identity")
                            .header("Range", "bytes=" + offset + "-" + rangeEnd)
                            .build();

                    Call call = httpClient.newCall(req);
                    activeCall.set(call);
                    try (okhttp3.Response resp = call.execute()) {
                        int code = resp.code();
                        if (code == 416 && offset > 0) {
                            totalLen = offset;
                            chunkWritten = true;
                            break;
                        }
                        if (code == 403 || code == 404 || code == 410) {
                            throw new IOException("HTTP " + code);
                        }
                        if (code != 200 && code != 206) {
                            throw new IOException("HTTP " + code);
                        }
                        String ct = resp.header("Content-Type");
                        if (ct != null && (ct.toLowerCase(Locale.ROOT).contains("text/html")
                                || ct.toLowerCase(Locale.ROOT).contains("application/json"))) {
                            throw new IOException("Сервер отдал не аудио");
                        }
                        if (resp.body() == null) throw new IOException("Пустой ответ");

                        if (code == 206) {
                            String cr = resp.header("Content-Range");
                            long expectedChunk = -1;
                            if (cr != null) {
                                Matcher m = PAT_CONTENT_RANGE.matcher(cr);
                                if (m.find()) {
                                    long crStart = Long.parseLong(m.group(1));
                                    long crEnd = Long.parseLong(m.group(2));
                                    long crTotal = Long.parseLong(m.group(3));
                                    if (crStart != offset) {
                                        throw new IOException("Сбилось смещение чанка");
                                    }
                                    totalLen = crTotal;
                                    expectedChunk = crEnd - crStart + 1;
                                }
                            }
                            if (expectedChunk < 0) {
                                long cl = resp.body().contentLength();
                                if (cl > 0) expectedChunk = cl;
                            }

                            ByteArrayOutputStream mem = new ByteArrayOutputStream(
                                    expectedChunk > 0 && expectedChunk <= CHUNK_SIZE + 65536
                                            ? (int) expectedChunk : CHUNK_SIZE
                            );
                            try (InputStream is = resp.body().byteStream()) {
                                int n;
                                while ((n = is.read(ioBuf)) != -1) {
                                    if (cancelCheck.isCancelled()) {
                                        call.cancel();
                                        throw new IOException("CANCELLED");
                                    }
                                    mem.write(ioBuf, 0, n);
                                }
                            }
                            int got = mem.size();
                            if (got <= 0) {
                                if (offset > 0 && totalLen > 0 && offset >= totalLen) {
                                    chunkWritten = true;
                                    break;
                                }
                                throw new IOException("Пустой фрагмент");
                            }
                            if (expectedChunk > 0 && got != expectedChunk) {
                                throw new IOException("Обрыв фрагмента (" + got + "/" + expectedChunk + ")");
                            }

                            mem.writeTo(fos);
                            offset += got;
                            chunkWritten = true;
                        } else {
                            if (offset > 0) throw new IOException("Сервер сбросил Range");
                            long expectedTotal = resp.body().contentLength();
                            long readTotal = 0;
                            try (InputStream is = resp.body().byteStream()) {
                                int n;
                                while ((n = is.read(ioBuf)) != -1) {
                                    if (cancelCheck.isCancelled()) {
                                        call.cancel();
                                        throw new IOException("CANCELLED");
                                    }
                                    fos.write(ioBuf, 0, n);
                                    readTotal += n;
                                }
                            }
                            if (expectedTotal > 0 && readTotal != expectedTotal) {
                                throw new IOException("Файл оборвался (" + readTotal + "/" + expectedTotal + ")");
                            }
                            offset = readTotal;
                            totalLen = readTotal;
                            chunkWritten = true;
                        }
                    } catch (IOException e) {
                        if ("CANCELLED".equals(e.getMessage()) || cancelCheck.isCancelled()) {
                            throw new IOException("CANCELLED");
                        }
                        if (e.getMessage() != null && (e.getMessage().contains("HTTP 403")
                                || e.getMessage().contains("HTTP 404")
                                || e.getMessage().contains("HTTP 410"))) {
                            throw e;
                        }
                        if (offset == 0 && targetFile.length() > 0) throw e;
                        lastErr = e;
                    } finally {
                        activeCall.compareAndSet(call, null);
                    }
                }

                if (!chunkWritten) {
                    throw lastErr != null ? lastErr : new IOException("Сбой загрузки фрагмента");
                }
            }
            fos.flush();
        }

        if (offset < 4096 || (totalLen > 0 && offset != totalLen)) {
            throw new IOException("Неполный аудиофайл");
        }
        return offset;
    }

    private boolean validateAudioFile(File file) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            extractor.release();
        }
    }

    private void remuxAudio(File source, File target, boolean isOpus) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(source.getAbsolutePath());
            int audioTrack = -1;
            android.media.MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    trackFormat = fmt;
                    break;
                }
            }
            if (audioTrack < 0 || trackFormat == null) throw new IOException("Аудиодорожка не найдена");
            extractor.selectTrack(audioTrack);
            int outputFormat = (isOpus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                    : MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;

            muxer = new MediaMuxer(target.getAbsolutePath(), outputFormat);
            int outTrack = muxer.addTrack(trackFormat);
            muxer.start();

            ByteBuffer buffer = ByteBuffer.allocate(MUXER_BUFFER_SIZE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastPts = 0;
            while (true) {
                int sampleSize = extractor.readSampleData(buffer, 0);
                if (sampleSize < 0) break;
                long pts = extractor.getSampleTime();
                if (pts < 0) break;
                if (pts < lastPts) pts = lastPts;
                lastPts = pts;
                int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                info.set(0, sampleSize, pts, flags);
                muxer.writeSampleData(outTrack, buffer, info);
                extractor.advance();
            }
            muxer.stop();
        } finally {
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
            extractor.release();
        }
    }

    private PublishedTrack publishToShardRoot(
            Context ctx, File readyFile, String fileName, String mime, String title, String artist
    ) throws IOException {
        long size = readyFile.length();
        ensureShardFolder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = ctx.getContentResolver();
            Uri collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String[] relCandidates = new String[]{"music/shard", Environment.DIRECTORY_MUSIC + "/shard"};
            for (String rel : relCandidates) {
                try {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
                    values.put(MediaStore.Audio.Media.TITLE, title);
                    values.put(MediaStore.Audio.Media.ARTIST, artist);
                    values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
                    values.put(MediaStore.Audio.Media.RELATIVE_PATH, rel);
                    values.put(MediaStore.Audio.Media.IS_PENDING, 1);

                    Uri uri = cr.insert(collection, values);
                    if (uri == null) continue;
                    try (OutputStream os = cr.openOutputStream(uri);
                         FileInputStream fis = new FileInputStream(readyFile)) {
                        if (os == null) throw new IOException("Не удалось открыть поток записи");
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) != -1) os.write(buf, 0, n);
                        os.flush();
                    } catch (Exception e) {
                        try {
                            cr.delete(uri, null, null);
                        } catch (Exception ignored) {
                        }
                        throw e;
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                    cr.update(uri, done, null, null);

                    long mediaId = ContentUris.parseId(uri);
                    return new PublishedTrack(mediaId, null, fileName, mime, size);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        File rootDir = getRootMusicShardDir();
        if (!rootDir.exists()) rootDir.mkdirs();
        File target = new File(rootDir, fileName);
        int copy = 1;
        String nameNoExt = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
        String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.')) : "";
        while (target.exists()) {
            target = new File(rootDir, nameNoExt + " (" + (copy++) + ")" + ext);
        }
        try (FileInputStream fis = new FileInputStream(readyFile);
             FileOutputStream fos = new FileOutputStream(target)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
            fos.flush();
        }
        MediaScannerConnection.scanFile(ctx, new String[]{target.getAbsolutePath()}, new String[]{mime}, null);
        return new PublishedTrack(-1L, target.getAbsolutePath(), target.getName(), mime, target.length());
    }

    public JSONObject downloadAndPublish(
            Context ctx,
            String videoId,
            String reqTitle,
            String reqArtist,
            int reqDuration,
            boolean forceFresh,
            CancelCheck cancelCheck,
            AtomicReference<Call> activeCall
    ) throws Exception {
        File workDir = new File(ctx.getCacheDir(), "shard-dl");
        if (!workDir.exists()) workDir.mkdirs();
        File srcFile = new File(workDir, videoId + ".src");
        File muxFile = new File(workDir, videoId + ".mux");

        try {
            ResolvedStreamInfo info = resolveAudioInfo(videoId, forceFresh);
            if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");

            String title = (reqTitle != null && !reqTitle.trim().isEmpty()) ? reqTitle.trim() : info.title;
            String artist = cleanArtistName((reqArtist != null && !reqArtist.trim().isEmpty()) ? reqArtist : info.uploader);

            StreamCandidate downloaded = null;
            StringBuilder errs = new StringBuilder();
            for (StreamCandidate cand : info.candidates) {
                if (cancelCheck.isCancelled()) throw new IOException("CANCELLED");
                if (srcFile.exists()) srcFile.delete();
                try {
                    downloadStreamVerified(cand.url, srcFile, cancelCheck, activeCall);
                    if (!validateAudioFile(srcFile)) {
                        throw new IOException("Повреждённый контейнер");
                    }
                    downloaded = cand;
                    break;
                } catch (IOException e) {
                    if ("CANCELLED".equals(e.getMessage())) throw e;
                    if (errs.length() > 0) errs.append("; ");
                    errs.append(safeMsg(e));
                }
            }

            if (downloaded == null) {
                evictStreamCache(videoId);
                throw new IOException(errs.length() > 0 ? errs.toString() : "Не удалось скачать поток");
            }

            File readyFile = srcFile;
            String ext = downloaded.isOpus ? "webm" : "m4a";
            String mime = downloaded.isOpus ? "audio/webm" : "audio/mp4";

            boolean canRemux = !downloaded.isOpus || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
            if (canRemux) {
                if (muxFile.exists()) muxFile.delete();
                try {
                    remuxAudio(srcFile, muxFile, downloaded.isOpus);
                    if (muxFile.exists() && muxFile.length() > 4096 && validateAudioFile(muxFile)) {
                        readyFile = muxFile;
                        if (downloaded.isOpus) {
                            ext = "ogg";
                            mime = "audio/ogg";
                        } else {
                            ext = "m4a";
                            mime = "audio/mp4";
                        }
                    }
                } catch (Exception ignored) {
                    readyFile = srcFile;
                }
            }

            String base = artist.equals("Неизвестный исполнитель")
                    ? sanitizeFileName(title, videoId)
                    : sanitizeFileName(artist + " - " + title, videoId);
            String fileName = base + "." + ext;

            PublishedTrack saved = publishToShardRoot(ctx, readyFile, fileName, mime, title, artist);

            JSONObject res = new JSONObject();
            res.put("id", saved.mediaId > 0 ? ("m_" + saved.mediaId) : ("f_" + videoId));
            res.put("remoteId", videoId);
            res.put("mediaId", saved.mediaId);
            res.put("filePath", saved.filePath != null ? saved.filePath : "");
            res.put("fileName", saved.fileName);
            res.put("mime", saved.mime);
            res.put("size", saved.size);
            res.put("title", title);
            res.put("artist", artist);
            res.put("playlist", "");
            res.put("duration", reqDuration > 0 ? reqDuration : info.durationSec);
            res.put("addedAt", System.currentTimeMillis());
            return res;
        } finally {
            if (srcFile.exists()) srcFile.delete();
            if (muxFile.exists()) muxFile.delete();
        }
    }
}
