package com.shard.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMuxer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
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
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final int REQ_AUDIO_PERM = 1001;
    private static final int CHUNK_SIZE = 1024 * 1024; // 1 МБ на чанк
    private static final int MUXER_BUFFER_SIZE = 1024 * 1024;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern PAT_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");
    private static final Pattern PAT_PLAYLIST_ID = Pattern.compile("[?&]list=([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CHANNEL_ID = Pattern.compile("/channel/([A-Za-z0-9_-]+)");
    private static final Pattern PAT_RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");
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
    private boolean noisyRegistered = false;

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

    private static final class SavedAsset {
        final String nativePath;
        final String relPath;
        final String folderPath;
        final String fileName;
        final String mime;
        final long size;

        SavedAsset(String nativePath, String relPath, String folderPath, String fileName, String mime, long size) {
            this.nativePath = nativePath;
            this.relPath = relPath;
            this.folderPath = folderPath;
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

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                evalJs("window.onShardPauseRequest && window.onShardPauseRequest()");
            }
        }
    };

    private static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private final Closeable extraCloseable;
        private long remaining;

        BoundedInputStream(InputStream delegate, long limit, Closeable extraCloseable) {
            this.delegate = delegate;
            this.remaining = Math.max(0L, limit);
            this.extraCloseable = extraCloseable;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = delegate.read();
            if (b != -1) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                delegate.close();
            } finally {
                if (extraCloseable != null) {
                    try {
                        extraCloseable.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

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
            try {
                IntentFilter noisyFilter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(noisyReceiver, noisyFilter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(noisyReceiver, noisyFilter);
                }
                noisyRegistered = true;
            } catch (Throwable ignored) {
            }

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

    // --- СЕТЬ И ХРАНИЛИЩЕ ---

    private boolean isOnlineInternal() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isWifiConnectedInternal() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return false;
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private File getShardMusicRoot() {
        File base = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        if (base == null) base = getFilesDir();
        File root = new File(base, "Shard");
        if (!root.exists()) root.mkdirs();
        return root;
    }

    private String sanitizePathPart(String raw, String fallback) {
        if (raw == null) return fallback;
        String clean = raw
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\.\\.+", "_")
                .replaceAll("\\s+", " ")
                .trim();
        if (clean.length() > 80) clean = clean.substring(0, 80).trim();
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

    // --- NEWPIPE EXTRACTOR НА OKHTTP (СТРОГО АНОНИМНО) ---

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
            if (!hasUa) {
                builder.header("User-Agent", USER_AGENT);
            }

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
                o.put("album", "Синглы");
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
        if (kind == null || kind.isEmpty()) kind = "tracks";
        if (q == null || q.trim().isEmpty()) {
            return jsonResponse(200, "{\"ok\":true,\"items\":[],\"nextToken\":null}");
        }
        try {
            ensureNewPipeInit();
            String[] filters;
            if ("albums".equals(kind)) {
                filters = new String[]{"music_albums", "music_playlists", "playlists"};
            } else if ("artists".equals(kind)) {
                filters = new String[]{"music_artists", "channels"};
            } else {
                filters = new String[]{"music_songs", "videos"};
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
                return errorJson(502, "Поиск YouTube: " + lastErr);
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
            if (info.getRelatedItems() != null) {
                allItems.addAll(info.getRelatedItems());
            }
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
                t.put("album", albumTitle);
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
                    String tabType = (cfs != null && !cfs.isEmpty()) ? cfs.get(0).toLowerCase() : "";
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
                                tr.put("album", "Синглы");
                                tr.put("trackNumber", 0);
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

    // --- ОТБОР ПОТОКОВ, ЧАНК-СКАЧИВАНИЕ, РЕМУКС И ПУБЛИКАЦИЯ ---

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
                String codec = a.getCodec() != null ? a.getCodec().toLowerCase() : "";
                String mime = (fmt != null && fmt.getMimeType() != null) ? fmt.getMimeType().toLowerCase() : "";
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

        // Запасной прогрессивный MP4 (минимальное разрешение), если аудиопотоки закрыты po_token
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
                if (downloadGen.get() != myGen) {
                    throw new IOException("CANCELLED");
                }
                long rangeEnd = offset + CHUNK_SIZE - 1;
                if (totalLen > 0 && rangeEnd >= totalLen) {
                    rangeEnd = totalLen - 1;
                }

                IOException lastErr = null;
                boolean chunkOk = false;

                for (int attempt = 0; attempt < 2 && !chunkOk; attempt++) {
                    if (downloadGen.get() != myGen) {
                        throw new IOException("CANCELLED");
                    }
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
                        if (code == 403 || code == 410 || code == 404) {
                            throw new IOException("HTTP " + code);
                        }
                        if (code != 200 && code != 206) {
                            throw new IOException("HTTP " + code);
                        }
                        String ct = resp.header("Content-Type");
                        if (ct != null && (ct.toLowerCase().contains("text/html") || ct.toLowerCase().contains("application/json"))) {
                            throw new IOException("Сервер отдал не аудио");
                        }
                        if (code == 206) {
                            String cr = resp.header("Content-Range");
                            if (cr != null) {
                                Matcher m = PAT_CONTENT_RANGE.matcher(cr);
                                if (m.find()) {
                                    totalLen = Long.parseLong(m.group(3));
                                }
                            }
                        }

                        if (resp.body() == null) {
                            throw new IOException("Пустой ответ");
                        }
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
                        if (code == 200 || readChunk == 0) {
                            totalLen = offset;
                        }
                        chunkOk = true;
                    } catch (IOException e) {
                        if ("CANCELLED".equals(e.getMessage()) || downloadGen.get() != myGen) {
                            throw new IOException("CANCELLED");
                        }
                        // При 403/410 не тратим время на повтор — сразу отдаём наверх для переключения потока
                        if (e.getMessage() != null && (e.getMessage().contains("HTTP 403") || e.getMessage().contains("HTTP 410"))) {
                            throw e;
                        }
                        lastErr = e;
                    } finally {
                        activeDownloadCall.compareAndSet(call, null);
                    }
                }
                if (!chunkOk) {
                    throw lastErr != null ? lastErr : new IOException("Сбой загрузки фрагмента");
                }
            }
            fos.flush();
        }

        if (offset < 1024) {
            throw new IOException("Пустой аудиофайл");
        }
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
            if (audioTrack < 0 || trackFormat == null) {
                throw new IOException("Аудиодорожка не найдена");
            }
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
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME
                        : 0;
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

    private SavedAsset publishAudioFile(File readyFile, String artistDir, String albumDir, String fileName, String mime)
            throws IOException {
        long size = readyFile.length();
        String folderPath = artistDir + "/" + albumDir;

        // На Android 10+ сохраняем прямо в общую Music/Shard/Автор/Альбом через MediaStore
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentResolver cr = getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.Audio.Media.DISPLAY_NAME, fileName);
                values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
                values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Shard/" + folderPath);
                values.put(MediaStore.Audio.Media.IS_PENDING, 1);

                Uri uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                if (uri != null) {
                    try (OutputStream os = cr.openOutputStream(uri);
                         FileInputStream fis = new FileInputStream(readyFile)) {
                        if (os == null) throw new IOException("Не удалось открыть поток записи");
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) != -1) {
                            os.write(buf, 0, n);
                        }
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
                    String nativeUrl = "https://" + VIRTUAL_HOST + "/media/" + mediaId;
                    return new SavedAsset(nativeUrl, "media:" + mediaId, folderPath, fileName, mime, size);
                }
            } catch (Exception ignored) {
                // Фоллбэк в папку приложения ниже
            }
        }

        File targetDir = new File(new File(getShardMusicRoot(), artistDir), albumDir);
        if (!targetDir.exists()) targetDir.mkdirs();
        File finalFile = new File(targetDir, fileName);
        if (finalFile.exists()) finalFile.delete();
        if (!readyFile.renameTo(finalFile)) {
            try (FileInputStream fis = new FileInputStream(readyFile);
                 FileOutputStream fos = new FileOutputStream(finalFile)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
            }
        }
        String relPath = folderPath + "/" + fileName;
        String nativeUrl = "https://" + VIRTUAL_HOST + "/file?p=" + URLEncoder.encode(relPath, "UTF-8");
        return new SavedAsset(nativeUrl, relPath, folderPath, fileName, mime, finalFile.length());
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
            if (downloadGen.get() != myGen) {
                return errorJson(499, "Загрузка отменена");
            }

            List<StreamCandidate> candidates = extractStreamCandidates(info);
            if (candidates.isEmpty()) {
                return errorJson(502, "Нет доступных аудиопотоков");
            }

            String reqTitle = uri.getQueryParameter("title");
            String reqArtist = uri.getQueryParameter("artist");
            String reqAlbum = uri.getQueryParameter("album");
            int trackNum = parseClampedInt(uri.getQueryParameter("num"), 0, 0, 9999);

            String title = (reqTitle != null && !reqTitle.trim().isEmpty())
                    ? reqTitle.trim()
                    : (info.getName() != null ? info.getName().trim() : "Без названия");
            String artist = cleanArtistName(
                    (reqArtist != null && !reqArtist.trim().isEmpty())
                            ? reqArtist
                            : info.getUploaderName()
            );
            String album = (reqAlbum != null && !reqAlbum.trim().isEmpty())
                    ? reqAlbum.trim()
                    : "Синглы";

            String artistDir = sanitizePathPart(artist, "Unknown");
            String albumDir = sanitizePathPart(album, "Синглы");
            String numPrefix = trackNum > 0 ? String.format("%02d - ", trackNum) : "";
            String baseName = numPrefix + sanitizePathPart(title, videoId);

            StreamCandidate downloadedCandidate = null;
            StringBuilder dlErrs = new StringBuilder();

            // Перебираем ВСЕ потоки, как в Aurora: при 403/сбое сразу берём следующий
            for (StreamCandidate cand : candidates) {
                if (downloadGen.get() != myGen) {
                    return errorJson(499, "Загрузка отменена");
                }
                if (srcFile.exists()) srcFile.delete();
                try {
                    downloadStreamChunked(cand.url, srcFile, myGen);
                    downloadedCandidate = cand;
                    break;
                } catch (IOException e) {
                    if ("CANCELLED".equals(e.getMessage())) {
                        return errorJson(499, "Загрузка отменена");
                    }
                    if (dlErrs.length() > 0) dlErrs.append("; ");
                    dlErrs.append(safeMsg(e));
                }
            }

            if (downloadedCandidate == null) {
                return errorJson(502, dlErrs.length() > 0 ? dlErrs.toString() : "Не удалось скачать поток");
            }

            // Ремуксим в чистый контейнер (M4A или OGG) для мгновенной перемотки
            File readyFile = srcFile;
            String ext = downloadedCandidate.isOpus ? "webm" : "m4a";
            String mime = downloadedCandidate.isOpus ? "audio/webm" : "audio/mp4";

            boolean canRemux = !downloadedCandidate.isOpus || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
            if (canRemux) {
                if (muxFile.exists()) muxFile.delete();
                try {
                    remuxAudio(srcFile, muxFile, downloadedCandidate.isOpus);
                    if (muxFile.exists() && muxFile.length() > 1024) {
                        readyFile = muxFile;
                        if (downloadedCandidate.isOpus) {
                            ext = "ogg";
                            mime = "audio/ogg";
                        } else {
                            ext = "m4a";
                            mime = "audio/mp4";
                        }
                    }
                } catch (Exception ignored) {
                    // Если контейнер нестандартный — отдаём исходный скачанный файл
                    readyFile = srcFile;
                }
            }

            String fileName = baseName + "." + ext;
            SavedAsset saved = publishAudioFile(readyFile, artistDir, albumDir, fileName, mime);

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("nativePath", saved.nativePath);
            res.put("relPath", saved.relPath);
            res.put("folderPath", saved.folderPath);
            res.put("fileName", saved.fileName);
            res.put("mime", saved.mime);
            res.put("size", saved.size);
            res.put("title", title);
            res.put("artist", artist);
            res.put("album", album);
            res.put("duration", (int) Math.max(0, info.getDuration()));
            return jsonResponse(200, res.toString());
        } catch (Throwable t) {
            return errorJson(502, safeMsg(t));
        } finally {
            if (srcFile.exists()) srcFile.delete();
            if (muxFile.exists()) muxFile.delete();
        }
    }

    // --- РАЗДАЧА ФАЙЛОВ И MEDIASTORE С ПОДДЕРЖКОЙ RANGE ---

    private String getRangeHeader(WebResourceRequest request) {
        Map<String, String> headers = request.getRequestHeaders();
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if ("range".equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private String guessAudioMime(String path) {
        String low = path != null ? path.toLowerCase() : "";
        if (low.endsWith(".mp3")) return "audio/mpeg";
        if (low.endsWith(".m4a") || low.endsWith(".mp4") || low.endsWith(".aac")) return "audio/mp4";
        if (low.endsWith(".webm") || low.endsWith(".opus")) return "audio/webm";
        if (low.endsWith(".ogg")) return "audio/ogg";
        if (low.endsWith(".flac")) return "audio/flac";
        if (low.endsWith(".wav")) return "audio/wav";
        return "audio/mp4";
    }

    private WebResourceResponse buildRangedResponse(
            InputStream stream,
            Closeable extraCloseable,
            long totalLen,
            String mime,
            String rangeHeader
    ) throws IOException {
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes");
        headers.put("Cache-Control", "no-store");

        if (totalLen > 0 && rangeHeader != null) {
            Matcher m = PAT_RANGE.matcher(rangeHeader);
            if (m.find()) {
                String startStr = m.group(1);
                String endStr = m.group(2);
                long start = (startStr != null && !startStr.isEmpty()) ? Long.parseLong(startStr) : 0L;
                long end = (endStr != null && !endStr.isEmpty()) ? Long.parseLong(endStr) : (totalLen - 1L);
                if (start < 0) start = 0;
                if (end >= totalLen) end = totalLen - 1L;
                if (start > end) {
                    try {
                        stream.close();
                    } catch (Exception ignored) {
                    }
                    if (extraCloseable != null) {
                        try {
                            extraCloseable.close();
                        } catch (Exception ignored) {
                        }
                    }
                    return new WebResourceResponse("text/plain", "UTF-8", 416, "Range Not Satisfiable",
                            headers, new ByteArrayInputStream(new byte[0]));
                }
                long skipped = 0;
                while (skipped < start) {
                    long s = stream.skip(start - skipped);
                    if (s <= 0) break;
                    skipped += s;
                }
                long len = end - start + 1L;
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                headers.put("Content-Length", String.valueOf(len));
                return new WebResourceResponse(mime, null, 206, "Partial Content",
                        headers, new BoundedInputStream(stream, len, extraCloseable));
            }
        }

        if (totalLen > 0) {
            headers.put("Content-Length", String.valueOf(totalLen));
        }
        InputStream wrapped = extraCloseable == null ? stream : new FilterInputStream(stream) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    try {
                        extraCloseable.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        };
        return new WebResourceResponse(mime, null, 200, "OK", headers, wrapped);
    }

    private WebResourceResponse handleLocalFileRequest(WebResourceRequest request, Uri uri) {
        String relPath = uri.getQueryParameter("p");
        if (relPath == null || relPath.isEmpty() || relPath.contains("..")) {
            return notFoundResponse();
        }
        try {
            File root = getShardMusicRoot().getCanonicalFile();
            File target = new File(root, relPath).getCanonicalFile();
            if (!target.getPath().startsWith(root.getPath()) || !target.isFile()) {
                return notFoundResponse();
            }
            FileInputStream fis = new FileInputStream(target);
            return buildRangedResponse(fis, null, target.length(), guessAudioMime(target.getName()), getRangeHeader(request));
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse handleMediaStoreRequest(WebResourceRequest request, long mediaId) {
        if (mediaId <= 0) return notFoundResponse();
        Uri audioUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
        try {
            ContentResolver cr = getContentResolver();
            String mime = cr.getType(audioUri);
            if (mime == null || mime.isEmpty()) mime = "audio/mp4";
            AssetFileDescriptor afd = cr.openAssetFileDescriptor(audioUri, "r");
            if (afd == null) return notFoundResponse();
            long len = afd.getLength();
            InputStream is = afd.createInputStream();
            return buildRangedResponse(is, afd, len, mime, getRangeHeader(request));
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private boolean deleteLocalFileInternal(String relPath) {
        if (relPath == null || relPath.isEmpty() || relPath.contains("..")) return false;
        try {
            if (relPath.startsWith("media:")) {
                long id = Long.parseLong(relPath.substring(6));
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                return getContentResolver().delete(uri, null, null) > 0;
            }
            File root = getShardMusicRoot().getCanonicalFile();
            File target = new File(root, relPath).getCanonicalFile();
            if (!target.getPath().startsWith(root.getPath()) || !target.isFile()) return false;
            return target.delete();
        } catch (Exception e) {
            return false;
        }
    }

    // --- ПРАВА И СКАНИРОВАНИЕ MEDIASTORE ---

    private String getAudioPermissionName() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return checkSelfPermission(getAudioPermissionName()) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(" + granted + ")");
        }
    }

    private void scanMediaStoreAsync(int minDurationSec) {
        if (!hasAudioPermission()) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(false)");
            return;
        }
        ioExecutor.execute(() -> {
            JSONArray result = new JSONArray();
            ContentResolver resolver = getContentResolver();
            Uri uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.TRACK,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATE_ADDED,
                    MediaStore.Audio.Media.IS_RINGTONE,
                    MediaStore.Audio.Media.IS_NOTIFICATION,
                    MediaStore.Audio.Media.IS_ALARM
            };
            String sortOrder = MediaStore.Audio.Media.DATE_ADDED + " DESC";
            long minMs = Math.max(0, minDurationSec) * 1000L;

            try (Cursor cursor = resolver.query(uri, projection, null, null, sortOrder)) {
                if (cursor != null) {
                    int colId = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                    int colTitle = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
                    int colArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                    int colAlbum = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM);
                    int colTrack = cursor.getColumnIndex(MediaStore.Audio.Media.TRACK);
                    int colDuration = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);
                    int colName = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                    int colSize = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE);
                    int colAdded = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED);
                    int colRing = cursor.getColumnIndex(MediaStore.Audio.Media.IS_RINGTONE);
                    int colNotif = cursor.getColumnIndex(MediaStore.Audio.Media.IS_NOTIFICATION);
                    int colAlarm = cursor.getColumnIndex(MediaStore.Audio.Media.IS_ALARM);

                    while (cursor.moveToNext()) {
                        int isRing = colRing >= 0 ? cursor.getInt(colRing) : 0;
                        int isNotif = colNotif >= 0 ? cursor.getInt(colNotif) : 0;
                        int isAlarm = colAlarm >= 0 ? cursor.getInt(colAlarm) : 0;
                        if (isRing != 0 || isNotif != 0 || isAlarm != 0) continue;

                        long durationMs = colDuration >= 0 ? cursor.getLong(colDuration) : 0;
                        if (durationMs < minMs || durationMs <= 0) continue;
                        long size = colSize >= 0 ? cursor.getLong(colSize) : 0;
                        if (size <= 0) continue;

                        long id = colId >= 0 ? cursor.getLong(colId) : 0;
                        String title = colTitle >= 0 ? cursor.getString(colTitle) : "";
                        String artist = colArtist >= 0 ? cursor.getString(colArtist) : "";
                        String album = colAlbum >= 0 ? cursor.getString(colAlbum) : "";
                        int rawTrack = colTrack >= 0 ? cursor.getInt(colTrack) : 0;
                        int trackNum = rawTrack > 0 ? (rawTrack % 1000) : 0;
                        String displayName = colName >= 0 ? cursor.getString(colName) : "";
                        long addedSec = colAdded >= 0 ? cursor.getLong(colAdded) : 0;

                        if (artist != null && "<unknown>".equalsIgnoreCase(artist.trim())) artist = "";
                        if (album != null && "<unknown>".equalsIgnoreCase(album.trim())) album = "";

                        JSONObject item = new JSONObject();
                        item.put("mediaId", id);
                        item.put("title", title != null ? title : "");
                        item.put("artist", artist != null ? artist : "");
                        item.put("album", album != null && !album.trim().isEmpty() ? album.trim() : "Локальные");
                        item.put("trackNumber", trackNum);
                        item.put("duration", Math.max(1, (int) (durationMs / 1000L)));
                        item.put("realFilename", displayName != null ? displayName : ("track_" + id));
                        item.put("size", size);
                        item.put("addedAt", addedSec > 0 ? addedSec * 1000L : System.currentTimeMillis());
                        result.put(item);
                    }
                }
            } catch (Exception ignored) {
            }

            String b64 = Base64.encodeToString(result.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            mainHandler.post(() -> evalJs("window.onShardLibraryScanned && window.onShardLibraryScanned('" + b64 + "')"));
        });
    }

    // --- ПРОКСИ НА OKHTTP (НА СЛУЧАЙ КАСТОМНОГО ЗЕРКАЛА) ---

    private WebResourceResponse handleProxyRequest(Uri uri) {
        String targetUrl = uri.getQueryParameter("url");
        if (targetUrl == null || (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://"))) {
            return proxyErrorResponse(400, "Bad proxy URL");
        }
        String customUa = uri.getQueryParameter("ua");
        String ua = (customUa != null && !customUa.trim().isEmpty()) ? customUa.trim() : USER_AGENT;

        try {
            okhttp3.Request req = new okhttp3.Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", ua)
                    .header("Accept", "*/*")
                    .build();
            final okhttp3.Response resp = httpClient.newCall(req).execute();
            int status = resp.code();
            String reason = resp.message();
            if (reason == null || reason.trim().isEmpty()) {
                reason = (status >= 200 && status < 300) ? "OK" : "Error";
            }
            String ct = resp.header("Content-Type");
            String mime = "application/octet-stream";
            String encoding = null;
            if (ct != null && !ct.isEmpty()) {
                String[] parts = ct.split(";");
                if (parts.length > 0 && !parts[0].trim().isEmpty()) mime = parts[0].trim();
                for (int i = 1; i < parts.length; i++) {
                    String part = parts[i].trim();
                    if (part.toLowerCase().startsWith("charset=")) encoding = part.substring(8).trim();
                }
            }
            InputStream stream = resp.body() != null
                    ? new FilterInputStream(resp.body().byteStream()) {
                        @Override
                        public void close() throws IOException {
                            try {
                                super.close();
                            } finally {
                                resp.close();
                            }
                        }
                    }
                    : new ByteArrayInputStream(new byte[0]);
            if (resp.body() == null) resp.close();

            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(mime, encoding, status, reason, headers, stream);
        } catch (Exception e) {
            return proxyErrorResponse(502, safeMsg(e));
        }
    }

    // --- ВСПОМОГАТЕЛЬНЫЕ ---

    private int parseClampedInt(String raw, int fallback, int min, int max) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        try {
            int val = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, val));
        } catch (Exception e) {
            return fallback;
        }
    }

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

    private WebResourceResponse proxyErrorResponse(int code, String message) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "no-store");
        byte[] body = (message != null ? message : "Proxy error").getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse("text/plain", "UTF-8", code, "Error", headers, new ByteArrayInputStream(body));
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
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyRegistered = false;
        }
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
            if (path == null || path.equals("/")) {
                path = "/index.html";
            }

            if (path.equals("/ytsearch")) return handleYtSearchRequest(uri);
            if (path.equals("/ytsearchmore")) return handleYtSearchMoreRequest(uri);
            if (path.equals("/ytalbum")) return handleYtAlbumRequest(uri);
            if (path.equals("/ytartist")) return handleYtArtistRequest(uri);
            if (path.equals("/ytdownload")) return handleYtDownloadRequest(uri);
            if (path.equals("/proxy")) return handleProxyRequest(uri);
            if (path.equals("/file")) return handleLocalFileRequest(request, uri);
            if (path.startsWith("/media/")) {
                try {
                    long id = Long.parseLong(path.substring(7));
                    return handleMediaStoreRequest(request, id);
                } catch (Exception e) {
                    return notFoundResponse();
                }
            }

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
        public boolean isYtLoggedIn() {
            return false;
        }

        @JavascriptInterface
        public boolean isOnline() {
            return isOnlineInternal();
        }

        @JavascriptInterface
        public boolean isWifiConnected() {
            return isWifiConnectedInternal();
        }

        @JavascriptInterface
        public boolean hasPermission() {
            return hasAudioPermission();
        }

        @JavascriptInterface
        public void requestPermission() {
            mainHandler.post(() -> {
                if (hasAudioPermission()) {
                    evalJs("window.onShardPermissionResult && window.onShardPermissionResult(true)");
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(new String[]{getAudioPermissionName()}, REQ_AUDIO_PERM);
                }
            });
        }

        @JavascriptInterface
        public void scanLibrary(int minDurationSec) {
            scanMediaStoreAsync(minDurationSec);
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
        public boolean deleteLocalFile(String relPath) {
            return deleteLocalFileInternal(relPath);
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
