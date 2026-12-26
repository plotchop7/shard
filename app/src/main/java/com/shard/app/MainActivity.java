package com.shard.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;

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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final String VIRTUAL_HOST = "shard.local";
    private static final int REQ_PERMS = 1001;
    private static final int CHUNK_SIZE = 1024 * 1024;
    private static final int MUXER_BUFFER_SIZE = 1024 * 1024;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern PAT_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");
    private static final Pattern PAT_PLAYLIST_ID = Pattern.compile("[?&]list=([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CHANNEL_ID = Pattern.compile("/channel/([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    private static volatile boolean newPipeInitialized = false;

    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    private WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final AtomicInteger downloadGen = new AtomicInteger(0);
    private final AtomicReference<Call> activeDownloadCall = new AtomicReference<>(null);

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

    private static final class StreamCandidate {
        final String url;
        final boolean isOpus;
        final int bitrate;

        StreamCandidate(String url, boolean isOpus, int bitrate) {
            this.url = url;
            this.isOpus = isOpus;
            this.bitrate = bitrate;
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

    private final Map<String, SearchPageState> searchPages = Collections.synchronizedMap(
            new LinkedHashMap<String, SearchPageState>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SearchPageState> eldest) {
                    return size() > 24;
                }
            }
    );

    private final ShardPlaybackService.Callback playbackCallback = new ShardPlaybackService.Callback() {
        @Override
        public void onStateChanged(boolean playing, double posSec, double durSec) {
            evalJs("window.onShardNativeState && window.onShardNativeState(" + playing + "," + posSec + "," + durSec + ")");
        }

        @Override
        public void onTrackEnded() {
            evalJs("window.onShardNativeEnded && window.onShardNativeEnded()");
        }

        @Override
        public void onNextRequested() {
            evalJs("window.onShardNativeNext && window.onShardNativeNext()");
        }

        @Override
        public void onPrevRequested() {
            evalJs("window.onShardNativePrev && window.onShardNativePrev()");
        }

        @Override
        public void onShuffleToggled(boolean shuffle) {
            evalJs("window.onShardNativeShuffle && window.onShardNativeShuffle(" + shuffle + ")");
        }

        @Override
        public void onError(String message) {
            String safe = message != null ? message.replace("'", "") : "Ошибка воспроизведения";
            evalJs("window.onShardNativeError && window.onShardNativeError('" + safe + "')");
        }
    };

    private void showCrashScreen(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        final String trace = "SHARD CRASH:\n\n" + sw.toString();
        mainHandler.post(() -> {
            try {
                ScrollView scroll = new ScrollView(this);
                scroll.setBackgroundColor(Color.BLACK);
                TextView tv = new TextView(this);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(12);
                tv.setPadding(32, 64, 32, 64);
                tv.setTextIsSelectable(true);
                tv.setText(trace);
                scroll.addView(tv);
                setContentView(scroll);
            } catch (Throwable ignored) {
            }
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            ShardPlaybackService.setCallback(playbackCallback);
            ensureShardFolder();

            webView = new WebView(this);
            webView.setBackgroundColor(Color.BLACK);
            webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
            webView.setVerticalScrollBarEnabled(false);
            webView.setHorizontalScrollBarEnabled(false);

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setTextZoom(100);
            settings.setSupportZoom(false);
            settings.setBuiltInZoomControls(false);

            webView.addJavascriptInterface(new ShardBridge(), "ShardNative");
            webView.setWebViewClient(new ShardWebViewClient());
            setContentView(webView);
            setupSystemBars();
            webView.loadUrl("https://" + VIRTUAL_HOST + "/index.html");
        } catch (Throwable t) {
            showCrashScreen(t);
        }
    }

    private void setupSystemBars() {
        try {
            Window window = getWindow();
            window.setBackgroundDrawableResource(android.R.color.black);
            window.setStatusBarColor(Color.BLACK);
            window.setNavigationBarColor(Color.BLACK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(true);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(
                            0,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    );
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                View decor = window.getDecorView();
                int flags = decor.getSystemUiVisibility();
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
    }

    private void evalJs(String script) {
        if (webView == null) return;
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    // --- ПАПКА music/shard ---

    private File getRootMusicShardDir() {
        File ext = Environment.getExternalStorageDirectory();
        File musicLower = new File(ext, "music");
        File musicCap = new File(ext, "Music");
        File musicBase = musicLower.exists() ? musicLower : (musicCap.exists() ? musicCap : musicLower);
        return new File(musicBase, "shard");
    }

    private void ensureShardFolder() {
        try {
            File dir = getRootMusicShardDir();
            if (!dir.exists()) dir.mkdirs();
        } catch (Throwable ignored) {
        }
    }

    private String sanitizeFileName(String raw, String fallback) {
        if (raw == null) return fallback;
        String clean = raw
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.\\.+", "_")
                .replaceAll("\\s+", " ")
                .trim();
        if (clean.length() > 90) clean = clean.substring(0, 90).trim();
        return clean.isEmpty() ? fallback : clean;
    }

    private String cleanArtistName(String raw) {
        if (raw == null) return "Неизвестный исполнитель";
        String clean = raw.replaceAll("(?i)\\s*-\\s*Topic$", "").trim();
        if (clean.isEmpty() || "<unknown>".equalsIgnoreCase(clean)) {
            return "Неизвестный исполнитель";
        }
        return clean;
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

    // --- NEWPIPE EXTRACTOR НА OKHTTP (АНОНИМНО) ---

    private synchronized void ensureNewPipeInit() {
        if (newPipeInitialized) return;
        NewPipe.init(new OkHttpNewPipeDownloader(httpClient));
        newPipeInitialized = true;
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
                    if (name == null || name.equalsIgnoreCase("Accept-Encoding")) continue;
                    List<String> values = entry.getValue();
                    if (values == null || values.isEmpty()) continue;
                    if (name.equalsIgnoreCase("User-Agent")) hasUa = true;
                    builder.removeHeader(name);
                    for (String val : values) {
                        builder.addHeader(name, val);
                    }
                }
            }
            if (!hasUa) builder.header("User-Agent", USER_AGENT);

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

    // --- ПОИСК (С ПЕРЕКЛЮЧАТЕЛЕМ YTM / YT) ---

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

    private WebResourceResponse handleYtSearchRequest(Uri uri) {
        String q = uri.getQueryParameter("q");
        String kind = uri.getQueryParameter("kind");
        String source = uri.getQueryParameter("source");
        if (kind == null || kind.isEmpty()) kind = "tracks";
        boolean isYtm = !"yt".equalsIgnoreCase(source);
        if (q == null || q.trim().isEmpty()) {
            return jsonResponse(200, "{\"ok\":true,\"items\":[],\"nextToken\":null}");
        }
        try {
            ensureNewPipeInit();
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
                            .fromQuery(q.trim(), Collections.singletonList(f), "");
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
                return errorJson(502, "Поиск: " + lastErr);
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
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, "Ошибка поиска: " + safeMsg(t));
        }
    }

    private WebResourceResponse handleYtSearchMoreRequest(Uri uri) {
        String token = uri.getQueryParameter("token");
        if (token == null || token.isEmpty()) {
            return jsonResponse(200, "{\"ok\":true,\"items\":[],\"nextToken\":null}");
        }
        SearchPageState state = searchPages.get(token);
        if (state == null || state.nextPage == null) {
            return jsonResponse(200, "{\"ok\":true,\"items\":[],\"nextToken\":null}");
        }
        try {
            ensureNewPipeInit();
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
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, "Не удалось подгрузить ещё: " + safeMsg(t));
        }
    }

    private WebResourceResponse handleYtAlbumRequest(Uri uri) {
        String id = uri.getQueryParameter("id");
        if (id == null || id.trim().isEmpty()) {
            return errorJson(400, "Пустой ID альбома");
        }
        try {
            ensureNewPipeInit();
            String url = id.startsWith("http://") || id.startsWith("https://")
                    ? id
                    : "https://www.youtube.com/playlist?list=" + id;
            PlaylistInfo info = PlaylistInfo.getInfo(ServiceList.YouTube, url);
            String albumTitle = info.getName() != null && !info.getName().trim().isEmpty()
                    ? info.getName().trim()
                    : "Альбом";
            String albumArtist = cleanArtistName(info.getUploaderName());

            List<StreamInfoItem> allItems = new ArrayList<>();
            if (info.getRelatedItems() != null) allItems.addAll(info.getRelatedItems());
            Page page = info.getNextPage();
            int extraPages = 0;
            while (page != null && extraPages < 3) {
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
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, "Не удалось открыть альбом: " + safeMsg(t));
        }
    }

    private WebResourceResponse handleYtArtistRequest(Uri uri) {
        String id = uri.getQueryParameter("id");
        String fallbackName = uri.getQueryParameter("name");
        if (id == null || id.trim().isEmpty()) {
            return errorJson(400, "Пустой ID автора");
        }
        try {
            ensureNewPipeInit();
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
                    boolean wantAlbums = tabType.contains("album") || tabType.contains("playlist");
                    boolean wantTracks = tabType.contains("track") || tabType.contains("video");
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
                            } else if (it instanceof StreamInfoItem && tracks.length() < 40) {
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
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, "Не удалось открыть автора: " + safeMsg(t));
        }
    }

    // --- СКАЧИВАНИЕ СТРОГО В КОРЕНЬ music/shard ---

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

    private long downloadStreamChunked(String streamUrl, File targetFile, int myGen) throws IOException {
        long offset = 0;
        long totalLen = -1;

        try (FileOutputStream fos = new FileOutputStream(targetFile, false)) {
            byte[] buf = new byte[16384];
            while (totalLen < 0 || offset < totalLen) {
                if (downloadGen.get() != myGen) throw new IOException("CANCELLED");
                long rangeEnd = offset + CHUNK_SIZE - 1;
                if (totalLen > 0 && rangeEnd >= totalLen) rangeEnd = totalLen - 1;

                IOException lastErr = null;
                boolean chunkOk = false;

                for (int attempt = 0; attempt < 2 && !chunkOk; attempt++) {
                    if (downloadGen.get() != myGen) throw new IOException("CANCELLED");
                    okhttp3.Request req = new okhttp3.Request.Builder()
                            .url(streamUrl)
                            .header("User-Agent", USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Range", "bytes=" + offset + "-" + rangeEnd)
                            .build();

                    Call call = httpClient.newCall(req);
                    activeDownloadCall.set(call);
                    try (okhttp3.Response resp = call.execute()) {
                        int code = resp.code();
                        if (code == 416 && offset > 0) {
                            totalLen = offset;
                            chunkOk = true;
                            break;
                        }
                        if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                        String ct = resp.header("Content-Type");
                        if (ct != null && (ct.toLowerCase(Locale.ROOT).contains("text/html")
                                || ct.toLowerCase(Locale.ROOT).contains("application/json"))) {
                            throw new IOException("Сервер отдал не аудио");
                        }
                        if (code == 206) {
                            String cr = resp.header("Content-Range");
                            if (cr != null) {
                                Matcher m = PAT_CONTENT_RANGE.matcher(cr);
                                if (m.find()) totalLen = Long.parseLong(m.group(3));
                            }
                        }
                        if (resp.body() == null) throw new IOException("Пустой ответ");

                        long readChunk = 0;
                        try (InputStream is = resp.body().byteStream()) {
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                if (downloadGen.get() != myGen) {
                                    call.cancel();
                                    throw new IOException("CANCELLED");
                                }
                                fos.write(buf, 0, n);
                                readChunk += n;
                            }
                        }
                        offset += readChunk;
                        if (code == 200 || readChunk == 0) totalLen = offset;
                        chunkOk = true;
                    } catch (IOException e) {
                        if ("CANCELLED".equals(e.getMessage()) || downloadGen.get() != myGen) {
                            throw new IOException("CANCELLED");
                        }
                        if (e.getMessage() != null && (e.getMessage().contains("HTTP 403") || e.getMessage().contains("HTTP 410"))) {
                            throw e;
                        }
                        lastErr = e;
                    } finally {
                        activeDownloadCall.compareAndSet(call, null);
                    }
                }
                if (!chunkOk) throw lastErr != null ? lastErr : new IOException("Сбой загрузки");
            }
            fos.flush();
        }
        if (offset < 1024) throw new IOException("Пустой аудиофайл");
        return offset;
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

    private PublishedTrack publishToShardRoot(File readyFile, String fileName, String mime, String title, String artist)
            throws IOException {
        long size = readyFile.length();
        ensureShardFolder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = getContentResolver();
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
                    // Android может требовать регистр Music/shard в MediaStore — пробуем второй вариант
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
        MediaScannerConnection.scanFile(this, new String[]{target.getAbsolutePath()}, new String[]{mime}, null);
        return new PublishedTrack(-1L, target.getAbsolutePath(), target.getName(), mime, target.length());
    }

    private WebResourceResponse handleYtDownloadRequest(Uri uri) {
        String videoId = uri.getQueryParameter("id");
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            return errorJson(400, "Неверный videoId");
        }
        int myGen = downloadGen.get();
        File workDir = new File(getCacheDir(), "shard-dl");
        if (!workDir.exists()) workDir.mkdirs();
        File srcFile = new File(workDir, videoId + ".src");
        File muxFile = new File(workDir, videoId + ".mux");

        try {
            ensureNewPipeInit();
            StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=" + videoId);
            if (downloadGen.get() != myGen) return errorJson(499, "Загрузка отменена");

            List<StreamCandidate> candidates = extractStreamCandidates(info);
            if (candidates.isEmpty()) return errorJson(502, "Нет доступных аудиопотоков");

            String reqTitle = uri.getQueryParameter("title");
            String reqArtist = uri.getQueryParameter("artist");

            String title = (reqTitle != null && !reqTitle.trim().isEmpty())
                    ? reqTitle.trim()
                    : (info.getName() != null ? info.getName().trim() : "Без названия");
            String artist = cleanArtistName(
                    (reqArtist != null && !reqArtist.trim().isEmpty())
                            ? reqArtist
                            : info.getUploaderName()
            );

            StreamCandidate downloaded = null;
            StringBuilder dlErrs = new StringBuilder();
            for (StreamCandidate cand : candidates) {
                if (downloadGen.get() != myGen) return errorJson(499, "Загрузка отменена");
                if (srcFile.exists()) srcFile.delete();
                try {
                    downloadStreamChunked(cand.url, srcFile, myGen);
                    downloaded = cand;
                    break;
                } catch (IOException e) {
                    if ("CANCELLED".equals(e.getMessage())) return errorJson(499, "Загрузка отменена");
                    if (dlErrs.length() > 0) dlErrs.append("; ");
                    dlErrs.append(safeMsg(e));
                }
            }
            if (downloaded == null) {
                return errorJson(502, dlErrs.length() > 0 ? dlErrs.toString() : "Не удалось скачать поток");
            }

            File readyFile = srcFile;
            String ext = downloaded.isOpus ? "webm" : "m4a";
            String mime = downloaded.isOpus ? "audio/webm" : "audio/mp4";

            boolean canRemux = !downloaded.isOpus || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
            if (canRemux) {
                if (muxFile.exists()) muxFile.delete();
                try {
                    remuxAudio(srcFile, muxFile, downloaded.isOpus);
                    if (muxFile.exists() && muxFile.length() > 1024) {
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

            PublishedTrack saved = publishToShardRoot(readyFile, fileName, mime, title, artist);

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("mediaId", saved.mediaId);
            res.put("filePath", saved.filePath != null ? saved.filePath : "");
            res.put("fileName", saved.fileName);
            res.put("mime", saved.mime);
            res.put("size", saved.size);
            res.put("title", title);
            res.put("artist", artist);
            res.put("playlist", "");
            res.put("duration", (int) Math.max(0, info.getDuration()));
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, safeMsg(t));
        } finally {
            if (srcFile.exists()) srcFile.delete();
            if (muxFile.exists()) muxFile.delete();
        }
    }

    // --- ПРАВА И СКАНИРОВАНИЕ music/shard ---

    private String getAudioPermissionName() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return checkSelfPermission(getAudioPermissionName()) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNeededPermissions() {
        List<String> perms = new ArrayList<>();
        if (!hasAudioPermission()) perms.add(getAudioPermissionName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (perms.isEmpty()) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(true)");
        } else {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(" + hasAudioPermission() + ")");
        }
    }

    private String extractShardPlaylistFromRelPath(String relPath) {
        if (relPath == null) return null;
        String norm = relPath.replace('\\', '/');
        String low = norm.toLowerCase(Locale.ROOT);
        if (!low.startsWith("music/shard")) return null;
        if (low.equals("music/shard") || low.equals("music/shard/")) return "";
        if (!low.startsWith("music/shard/")) return null;
        String rest = norm.substring("music/shard/".length());
        while (rest.startsWith("/")) rest = rest.substring(1);
        while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        if (rest.isEmpty()) return "";
        int slash = rest.indexOf('/');
        return slash > 0 ? rest.substring(0, slash) : rest;
    }

    private String extractShardPlaylistFromFullPath(String fullPath) {
        if (fullPath == null) return null;
        String norm = fullPath.replace('\\', '/');
        String low = norm.toLowerCase(Locale.ROOT);
        int idx = low.indexOf("/music/shard/");
        if (idx < 0) return null;
        String rest = norm.substring(idx + "/music/shard/".length());
        int lastSlash = rest.lastIndexOf('/');
        if (lastSlash <= 0) return "";
        String subDir = rest.substring(0, lastSlash);
        int firstSlash = subDir.indexOf('/');
        return firstSlash > 0 ? subDir.substring(0, firstSlash) : subDir;
    }

    private void scanShardFolderAsync() {
        ensureShardFolder();
        if (!hasAudioPermission()) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(false)");
            return;
        }
        ioExecutor.execute(() -> {
            JSONArray tracksArr = new JSONArray();
            Set<String> playlistsSet = new HashSet<>();

            // Подхватываем папки напрямую (включая пустые), если ОС позволяет их увидеть
            try {
                File root = getRootMusicShardDir();
                File[] dirs = root.listFiles(File::isDirectory);
                if (dirs != null) {
                    for (File d : dirs) {
                        String name = d.getName();
                        if (name != null && !name.startsWith(".")) playlistsSet.add(name);
                    }
                }
            } catch (Throwable ignored) {
            }

            ContentResolver resolver = getContentResolver();
            Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            List<String> projList = new ArrayList<>();
            projList.add(MediaStore.Audio.Media._ID);
            projList.add(MediaStore.Audio.Media.TITLE);
            projList.add(MediaStore.Audio.Media.ARTIST);
            projList.add(MediaStore.Audio.Media.DURATION);
            projList.add(MediaStore.Audio.Media.DISPLAY_NAME);
            projList.add(MediaStore.Audio.Media.SIZE);
            projList.add(MediaStore.Audio.Media.DATE_ADDED);
            projList.add(MediaStore.Audio.Media.DATA);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                projList.add(MediaStore.Audio.Media.RELATIVE_PATH);
            }

            String sortOrder = MediaStore.Audio.Media.DATE_ADDED + " DESC";
            try (Cursor cursor = resolver.query(uri, projList.toArray(new String[0]), null, null, sortOrder)) {
                if (cursor != null) {
                    int colId = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                    int colTitle = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
                    int colArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                    int colDur = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);
                    int colName = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                    int colSize = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE);
                    int colAdded = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
                    int colData = cursor.getColumnIndex(MediaStore.Audio.Media.DATA);
                    int colRel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH) : -1;

                    while (cursor.moveToNext()) {
                        String playlist = null;
                        if (colRel >= 0) {
                            playlist = extractShardPlaylistFromRelPath(cursor.getString(colRel));
                        }
                        if (playlist == null && colData >= 0) {
                            playlist = extractShardPlaylistFromFullPath(cursor.getString(colData));
                        }
                        if (playlist == null) continue;

                        long size = colSize >= 0 ? cursor.getLong(colSize) : 0;
                        if (size <= 0) continue;

                        long id = colId >= 0 ? cursor.getLong(colId) : 0;
                        long durMs = colDur >= 0 ? cursor.getLong(colDur) : 0;
                        String title = colTitle >= 0 ? cursor.getString(colTitle) : "";
                        String artist = colArtist >= 0 ? cursor.getString(colArtist) : "";
                        String displayName = colName >= 0 ? cursor.getString(colName) : "";
                        long addedSec = colAdded >= 0 ? cursor.getLong(colAdded) : 0;

                        if (artist != null && "<unknown>".equalsIgnoreCase(artist.trim())) artist = "";
                        if (!playlist.isEmpty()) playlistsSet.add(playlist);

                        JSONObject item = new JSONObject();
                        item.put("mediaId", id);
                        item.put("title", title != null ? title : "");
                        item.put("artist", artist != null ? artist : "");
                        item.put("playlist", playlist);
                        item.put("duration", durMs > 0 ? Math.max(1, (int) (durMs / 1000L)) : 0);
                        item.put("fileName", displayName != null ? displayName : ("track_" + id));
                        item.put("size", size);
                        item.put("addedAt", addedSec > 0 ? addedSec * 1000L : System.currentTimeMillis());
                        tracksArr.put(item);
                    }
                }
            } catch (Exception ignored) {
            }

            List<String> sortedPls = new ArrayList<>(playlistsSet);
            Collections.sort(sortedPls, String.CASE_INSENSITIVE_ORDER);
            JSONArray plsArr = new JSONArray();
            for (String p : sortedPls) plsArr.put(p);

            try {
                JSONObject payload = new JSONObject();
                payload.put("playlists", plsArr);
                payload.put("tracks", tracksArr);
                String b64 = Base64.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                mainHandler.post(() -> evalJs("window.onShardLibraryScanned && window.onShardLibraryScanned('" + b64 + "')"));
            } catch (Exception ignored) {
            }
        });
    }

    // --- ВСПОМОГАТЕЛЬНЫЕ ---

    private String safeMsg(Throwable t) {
        if (t == null) return "Ошибка";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }

    private WebResourceResponse jsonResponse(int status, String json) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-store");
        byte[] body = (json != null ? json : "{}").getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse(
                "application/json",
                "UTF-8",
                status,
                status >= 200 && status < 300 ? "OK" : "Error",
                headers,
                new ByteArrayInputStream(body)
        );
    }

    private WebResourceResponse errorJson(int status, String msg) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", false);
            obj.put("error", msg != null ? msg : "Ошибка");
            return jsonResponse(status, obj.toString());
        } catch (Exception e) {
            return jsonResponse(status, "{\"ok\":false,\"error\":\"Error\"}");
        }
    }

    private WebResourceResponse notFoundResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
    }

    @Override
    public void onBackPressed() {
        if (webView == null) {
            moveTaskToBack(true);
            return;
        }
        webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : false", value -> {
            if (!"true".equals(value)) {
                moveTaskToBack(true);
            }
        });
    }

    @Override
    protected void onDestroy() {
        downloadGen.incrementAndGet();
        Call active = activeDownloadCall.getAndSet(null);
        if (active != null) {
            try {
                active.cancel();
            } catch (Exception ignored) {
            }
        }
        ShardPlaybackService.setCallback(null);
        ioExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private class ShardWebViewClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri == null || !VIRTUAL_HOST.equals(uri.getHost())) {
                return super.shouldInterceptRequest(view, request);
            }
            String path = uri.getPath();
            if (path == null || path.equals("/")) path = "/index.html";

            if (path.equals("/ytsearch")) return handleYtSearchRequest(uri);
            if (path.equals("/ytsearchmore")) return handleYtSearchMoreRequest(uri);
            if (path.equals("/ytalbum")) return handleYtAlbumRequest(uri);
            if (path.equals("/ytartist")) return handleYtArtistRequest(uri);
            if (path.equals("/ytdownload")) return handleYtDownloadRequest(uri);

            String assetPath = path.startsWith("/") ? path.substring(1) : path;
            if (assetPath.contains("..")) return notFoundResponse();

            try {
                InputStream is = getAssets().open(assetPath);
                String mime = "application/octet-stream";
                if (assetPath.endsWith(".html")) mime = "text/html";
                else if (assetPath.endsWith(".css")) mime = "text/css";
                else if (assetPath.endsWith(".js")) mime = "application/javascript";
                else if (assetPath.endsWith(".json")) mime = "application/json";
                else if (assetPath.endsWith(".svg")) mime = "image/svg+xml";
                else if (assetPath.endsWith(".png")) mime = "image/png";
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, is);
            } catch (Exception e) {
                return notFoundResponse();
            }
        }
    }

    private class ShardBridge {
        @JavascriptInterface
        public boolean hasPermission() {
            return hasAudioPermission();
        }

        @JavascriptInterface
        public void requestPermission() {
            mainHandler.post(MainActivity.this::requestNeededPermissions);
        }

        @JavascriptInterface
        public void scanLibrary() {
            scanShardFolderAsync();
        }

        @JavascriptInterface
        public void cancelDownload() {
            downloadGen.incrementAndGet();
            Call active = activeDownloadCall.getAndSet(null);
            if (active != null) {
                try {
                    active.cancel();
                } catch (Exception ignored) {
                }
            }
        }

        @JavascriptInterface
        public void playTrack(long mediaId, String filePath, String title, String artist, int startMs, boolean autoplay, boolean shuffle) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_PLAY_TRACK)
                    .putExtra("mediaId", mediaId)
                    .putExtra("filePath", filePath != null ? filePath : "")
                    .putExtra("title", title != null ? title : "")
                    .putExtra("artist", artist != null ? artist : "")
                    .putExtra("startMs", startMs)
                    .putExtra("autoplay", autoplay)
                    .putExtra("shuffle", shuffle);
            if (autoplay && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        }

        @JavascriptInterface
        public void setPlaying(boolean play) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(play ? ShardPlaybackService.ACTION_PLAY : ShardPlaybackService.ACTION_PAUSE);
            startService(i);
        }

        @JavascriptInterface
        public void seekTo(int posMs) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SEEK)
                    .putExtra("posMs", posMs);
            startService(i);
        }

        @JavascriptInterface
        public void setShuffle(boolean shuffle) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_SET_SHUFFLE)
                    .putExtra("shuffle", shuffle);
            startService(i);
        }

        @JavascriptInterface
        public void stopPlayback() {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_STOP);
            startService(i);
        }

        @JavascriptInterface
        public void haptic(int level) {
            mainHandler.post(() -> {
                if (webView == null) return;
                int effect = level >= 2
                        ? HapticFeedbackConstants.VIRTUAL_KEY
                        : HapticFeedbackConstants.CLOCK_TICK;
                webView.performHapticFeedback(effect, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            });
        }
    }
}
