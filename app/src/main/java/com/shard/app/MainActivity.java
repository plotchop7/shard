package com.shard.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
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
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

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
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final String VIRTUAL_HOST = "shard.local";
    private static final int REQ_AUDIO_PERM = 1001;
    private static final int CHUNK_SIZE = 512 * 1024;
    private static final String NP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";
    private static final String LOGIN_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36";

    private static final Pattern PAT_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/shorts/)([A-Za-z0-9_-]{11})");
    private static final Pattern PAT_PLAYLIST_ID = Pattern.compile("[?&]list=([A-Za-z0-9_-]+)");
    private static final Pattern PAT_CHANNEL_ID = Pattern.compile("/channel/([A-Za-z0-9_-]+)");
    private static final Pattern PAT_RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");
    private static final Pattern PAT_CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    private static volatile boolean newPipeInitialized = false;

    private WebView webView;
    private Dialog loginDialog;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final AtomicInteger downloadGen = new AtomicInteger(0);
    private boolean noisyRegistered = false;
    private volatile String cachedVisitorData = null;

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
            try {
                CookieManager.getInstance().setAcceptCookie(true);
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

    // --- АВТОРИЗАЦИЯ В YOUTUBE ---

    private String getYouTubeCookies() {
        try {
            CookieManager cm = CookieManager.getInstance();
            String c1 = cm.getCookie("https://www.youtube.com");
            String c2 = cm.getCookie("https://m.youtube.com");
            if (c1 != null && !c1.isEmpty()) return c1;
            if (c2 != null && !c2.isEmpty()) return c2;
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String extractCookieValue(String cookieHeader, String key) {
        if (cookieHeader == null || cookieHeader.isEmpty()) return "";
        String[] parts = cookieHeader.split(";");
        for (String p : parts) {
            String trimmed = p.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).trim().equals(key)) {
                return trimmed.substring(eq + 1).trim();
            }
        }
        return "";
    }

    private boolean isYtLoggedInInternal() {
        String cookies = getYouTubeCookies();
        if (cookies.isEmpty()) return false;
        return !extractCookieValue(cookies, "SAPISID").isEmpty()
                || !extractCookieValue(cookies, "__Secure-3PAPISID").isEmpty();
    }

    private String buildSapisidHash(String cookieHeader, String origin) {
        String sapisid = extractCookieValue(cookieHeader, "SAPISID");
        if (sapisid.isEmpty()) {
            sapisid = extractCookieValue(cookieHeader, "__Secure-3PAPISID");
        }
        if (sapisid.isEmpty()) return null;
        try {
            long ts = System.currentTimeMillis() / 1000L;
            String input = ts + " " + sapisid + " " + origin;
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return "SAPISIDHASH " + ts + "_" + hex;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void openYtLoginDialog() {
        if (loginDialog != null && loginDialog.isShowing()) return;
        Dialog dlg = new Dialog(this, android.R.style.Theme_Black_NoTitleBar);
        loginDialog = dlg;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.BLACK);
        bar.setPadding(28, 24, 20, 24);

        TextView title = new TextView(this);
        title.setText("ВХОД YOUTUBE");
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button doneBtn = new Button(this);
        doneBtn.setText("ГОТОВО");
        doneBtn.setTextColor(Color.BLACK);
        doneBtn.setBackgroundColor(Color.WHITE);
        doneBtn.setTextSize(12);
        doneBtn.setPadding(28, 10, 28, 10);
        doneBtn.setOnClickListener(v -> dlg.dismiss());
        bar.addView(doneBtn);

        View divider = new View(this);
        divider.setBackgroundColor(Color.rgb(34, 34, 34));

        WebView loginWv = new WebView(this);
        loginWv.setBackgroundColor(Color.BLACK);
        WebSettings s = loginWv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(LOGIN_USER_AGENT);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(loginWv, true);

        loginWv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                try {
                    CookieManager.getInstance().flush();
                } catch (Throwable ignored) {
                }
                if (url != null && url.contains("youtube.com") && !url.contains("accounts.google.com")) {
                    if (isYtLoggedInInternal()) {
                        dlg.dismiss();
                    }
                }
            }
        });

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 2));
        root.addView(loginWv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dlg.setContentView(root);
        dlg.setOnDismissListener(d -> {
            try {
                CookieManager.getInstance().flush();
            } catch (Throwable ignored) {
            }
            try {
                loginWv.destroy();
            } catch (Throwable ignored) {
            }
            loginDialog = null;
            boolean logged = isYtLoggedInInternal();
            evalJs("window.onShardYtAuthChanged && window.onShardYtAuthChanged(" + logged + ")");
        });
        dlg.show();
        loginWv.loadUrl("https://m.youtube.com/");
    }

    private void logoutYtInternal() {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(val -> {
                try {
                    cm.flush();
                } catch (Throwable ignored) {
                }
                evalJs("window.onShardYtAuthChanged && window.onShardYtAuthChanged(false)");
            });
        } catch (Throwable ignored) {
            evalJs("window.onShardYtAuthChanged && window.onShardYtAuthChanged(false)");
        }
    }

    // --- NEWPIPE EXTRACTOR ---

    private synchronized void ensureNewPipeInit() {
        if (newPipeInitialized) return;
        NewPipe.init(new ShardNewPipeDownloader());
        newPipeInitialized = true;
    }

    private class ShardNewPipeDownloader extends Downloader {
        @Override
        public Response execute(Request request) throws IOException, ReCaptchaException {
            String method = request.httpMethod();
            String currentUrl = request.url();
            Map<String, List<String>> reqHeaders = request.headers();
            byte[] body = request.dataToSend();
            HttpURLConnection conn = null;
            try {
                int status = -1;
                String latestUrl = currentUrl;
                for (int i = 0; i < 6; i++) {
                    URL urlObj = new URL(currentUrl);
                    conn = (HttpURLConnection) urlObj.openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(18000);
                    conn.setRequestMethod(method);

                    boolean hasUa = false;
                    String ytClientName = "";
                    String existingCookie = "";
                    if (reqHeaders != null) {
                        for (Map.Entry<String, List<String>> entry : reqHeaders.entrySet()) {
                            String k = entry.getKey();
                            if (k == null || k.equalsIgnoreCase("Accept-Encoding")) continue;
                            List<String> vals = entry.getValue();
                            if (vals == null || vals.isEmpty()) continue;
                            if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
                            if (k.equalsIgnoreCase("X-YouTube-Client-Name")) ytClientName = vals.get(0);
                            if (k.equalsIgnoreCase("Cookie")) {
                                StringBuilder cb = new StringBuilder();
                                for (String v : vals) {
                                    if (cb.length() > 0) cb.append("; ");
                                    cb.append(v);
                                }
                                existingCookie = cb.toString();
                                continue;
                            }
                            for (String v : vals) {
                                conn.addRequestProperty(k, v);
                            }
                        }
                    }
                    if (!hasUa) {
                        conn.setRequestProperty("User-Agent", NP_USER_AGENT);
                    }

                    String host = urlObj.getHost() != null ? urlObj.getHost().toLowerCase() : "";
                    boolean isYtDomain = host.equals("youtube.com") || host.endsWith(".youtube.com");
                    boolean isWebClient = ytClientName.isEmpty()
                            || "1".equals(ytClientName)
                            || "2".equals(ytClientName)
                            || "67".equals(ytClientName);

                    if (isYtDomain && isWebClient && isYtLoggedInInternal()) {
                        String ytCookies = getYouTubeCookies();
                        String mergedCookie = existingCookie.isEmpty()
                                ? ytCookies
                                : (ytCookies + "; " + existingCookie);
                        conn.setRequestProperty("Cookie", mergedCookie);
                        String origin = host.contains("music.youtube.com")
                                ? "https://music.youtube.com"
                                : "https://www.youtube.com";
                        String auth = buildSapisidHash(ytCookies, origin);
                        if (auth != null) {
                            conn.setRequestProperty("Authorization", auth);
                            conn.setRequestProperty("Origin", origin);
                            conn.setRequestProperty("X-Origin", origin);
                            conn.setRequestProperty("X-Goog-AuthUser", "0");
                        }
                    } else if (!existingCookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", existingCookie);
                    }

                    if (body != null && body.length > 0
                            && ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
                        conn.setDoOutput(true);
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(body);
                        }
                    }

                    status = conn.getResponseCode();
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        conn = null;
                        if (loc == null || loc.isEmpty()) break;
                        currentUrl = new URL(urlObj, loc).toString();
                        latestUrl = currentUrl;
                        if (status == 303) {
                            method = "GET";
                            body = null;
                        }
                        continue;
                    }
                    break;
                }
                if (conn == null) {
                    throw new IOException("Redirect failed");
                }
                if (status == 429) {
                    throw new ReCaptchaException("reCaptcha Challenge requested", latestUrl);
                }
                String reason = conn.getResponseMessage();
                if (reason == null) reason = "";
                InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String respBody = readAllUtf8(is);
                Map<String, List<String>> cleanHeaders = new HashMap<>();
                Map<String, List<String>> rawHeaders = conn.getHeaderFields();
                if (rawHeaders != null) {
                    for (Map.Entry<String, List<String>> e : rawHeaders.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            cleanHeaders.put(e.getKey(), new ArrayList<>(e.getValue()));
                        }
                    }
                }
                return new Response(status, reason, cleanHeaders, respBody, latestUrl);
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private JSONArray mapSearchInfoItems(List<InfoItem> rawItems, String kind) throws Exception {
        JSONArray out = new JSONArray();
        if (rawItems == null) return out;
        Set<String> seen = new HashSet<>();

        for (InfoItem item : rawItems) {
            if (item == null) continue;
            if ("tracks".equals(kind) && item instanceof StreamInfoItem) {
                StreamInfoItem s = (StreamInfoItem) item;
                String vid = extractVideoId(s.getUrl());
                if (vid == null || !seen.add(vid)) continue;
                JSONObject o = new JSONObject();
                o.put("kind", "track");
                o.put("remoteId", vid);
                o.put("title", s.getName() != null ? s.getName().trim() : "Без названия");
                o.put("artist", cleanArtistName(s.getUploaderName()));
                o.put("album", "Синглы");
                o.put("duration", s.getDuration() > 0 ? s.getDuration() : 0);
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
                    lastErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }
            }

            if (mapped.length() == 0 && lastErr != null) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "Поиск YouTube: " + lastErr);
                return jsonResponse(502, err.toString());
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
                                String vid = extractVideoId(s.getUrl());
                                if (vid == null || !seenTracks.add(vid)) continue;
                                JSONObject tr = new JSONObject();
                                tr.put("remoteId", vid);
                                tr.put("title", s.getName() != null ? s.getName().trim() : "Без названия");
                                tr.put("artist", artistName);
                                tr.put("album", "Синглы");
                                tr.put("trackNumber", 0);
                                tr.put("duration", s.getDuration() > 0 ? s.getDuration() : 0);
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

    private JSONObject extractViaNewPipe(String videoId) throws Exception {
        ensureNewPipeInit();
        String watchUrl = "https://www.youtube.com/watch?v=" + videoId;
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl);

        JSONObject bestM4a = null;
        int bestM4aBr = -1;
        JSONObject bestOther = null;
        int bestOtherBr = -1;

        List<AudioStream> audios = info.getAudioStreams();
        if (audios != null) {
            for (AudioStream a : audios) {
                if (a == null || !a.isUrl()) continue;
                String u = a.getContent();
                if (u == null || u.isEmpty()) continue;
                MediaFormat fmt = a.getFormat();
                String mime = (fmt != null && fmt.getMimeType() != null) ? fmt.getMimeType() : "audio/mp4";
                int br = a.getAverageBitrate();
                JSONObject entry = new JSONObject();
                entry.put("url", u);
                entry.put("mime", mime);
                entry.put("ua", NP_USER_AGENT);
                entry.put("bitrate", br);
                if (fmt == MediaFormat.M4A || mime.contains("mp4")) {
                    if (br > bestM4aBr) {
                        bestM4aBr = br;
                        bestM4a = entry;
                    }
                } else if (br > bestOtherBr) {
                    bestOtherBr = br;
                    bestOther = entry;
                }
            }
        }

        JSONObject fallbackProg = null;
        if (bestM4a == null && bestOther == null) {
            List<VideoStream> vids = info.getVideoStreams();
            if (vids != null) {
                for (VideoStream v : vids) {
                    if (v == null || !v.isUrl()) continue;
                    String u = v.getContent();
                    if (u == null || u.isEmpty()) continue;
                    if (v.getFormat() == MediaFormat.MPEG_4) {
                        fallbackProg = new JSONObject();
                        fallbackProg.put("url", u);
                        fallbackProg.put("mime", "audio/mp4");
                        fallbackProg.put("ua", NP_USER_AGENT);
                        fallbackProg.put("bitrate", 128000);
                        break;
                    }
                }
            }
        }

        JSONArray picked = new JSONArray();
        if (bestM4a != null) picked.put(bestM4a);
        if (bestOther != null) picked.put(bestOther);
        if (fallbackProg != null) picked.put(fallbackProg);
        if (picked.length() == 0) {
            throw new IOException("NewPipe: нет аудиопотоков");
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("client", "NewPipe");
        res.put("title", info.getName() != null ? info.getName() : "");
        res.put("uploader", info.getUploaderName() != null ? info.getUploaderName() : "");
        res.put("duration", (int) Math.max(0, info.getDuration()));
        res.put("streams", picked);
        return res;
    }

    private String fetchVisitorDataSafe() {
        if (cachedVisitorData != null && !cachedVisitorData.isEmpty()) {
            return cachedVisitorData;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", NP_USER_AGENT);
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            String payload = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20260708.00.00\",\"hl\":\"en\",\"gl\":\"US\"}}}";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                String raw = readAllUtf8(conn.getInputStream());
                JSONObject obj = new JSONObject(raw);
                JSONObject rc = obj.optJSONObject("responseContext");
                if (rc != null) {
                    String vd = rc.optString("visitorData", "");
                    if (!vd.isEmpty()) {
                        cachedVisitorData = vd;
                        return vd;
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
        return "";
    }

    private JSONObject extractViaAndroidVr(String videoId) throws Exception {
        String visitorData = fetchVisitorDataSafe();
        String ua = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
        JSONObject client = new JSONObject();
        client.put("clientName", "ANDROID_VR");
        client.put("clientVersion", "1.65.10");
        client.put("hl", "en");
        client.put("gl", "US");
        client.put("deviceMake", "Oculus");
        client.put("deviceModel", "Quest 3");
        client.put("osName", "Android");
        client.put("osVersion", "12L");
        client.put("androidSdkVersion", 32);
        client.put("userAgent", ua);
        if (!visitorData.isEmpty()) client.put("visitorData", visitorData);

        JSONObject body = new JSONObject();
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);
        body.put("context", new JSONObject().put("client", client));

        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("X-YouTube-Client-Name", "28");
            conn.setRequestProperty("X-YouTube-Client-Version", "1.65.10");
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            if (!visitorData.isEmpty()) conn.setRequestProperty("X-Goog-Visitor-Id", visitorData);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String raw = readAllUtf8(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);

            JSONObject json = new JSONObject(raw);
            JSONObject playability = json.optJSONObject("playabilityStatus");
            String status = playability != null ? playability.optString("status", "") : "";
            if (!"OK".equalsIgnoreCase(status)) {
                String reason = playability != null ? playability.optString("reason", "") : "";
                throw new IOException(status + (reason.isEmpty() ? "" : ": " + reason));
            }
            JSONObject sd = json.optJSONObject("streamingData");
            if (sd == null) throw new IOException("Нет streamingData");

            JSONObject bestM4a = null;
            int bestM4aBr = -1;
            JSONObject bestOther = null;
            int bestOtherBr = -1;
            JSONArray adaptive = sd.optJSONArray("adaptiveFormats");
            if (adaptive != null) {
                for (int i = 0; i < adaptive.length(); i++) {
                    JSONObject f = adaptive.optJSONObject(i);
                    if (f == null) continue;
                    String streamUrl = f.optString("url", "");
                    String mime = f.optString("mimeType", "");
                    if (streamUrl.isEmpty() || !mime.startsWith("audio/")) continue;
                    int br = f.optInt("bitrate", 0);
                    String cleanMime = mime.split(";")[0].trim();
                    JSONObject entry = new JSONObject();
                    entry.put("url", streamUrl);
                    entry.put("mime", cleanMime);
                    entry.put("ua", ua);
                    entry.put("bitrate", br);
                    if (cleanMime.contains("mp4")) {
                        if (br > bestM4aBr) {
                            bestM4aBr = br;
                            bestM4a = entry;
                        }
                    } else if (br > bestOtherBr) {
                        bestOtherBr = br;
                        bestOther = entry;
                    }
                }
            }
            JSONArray picked = new JSONArray();
            if (bestM4a != null) picked.put(bestM4a);
            if (bestOther != null) picked.put(bestOther);
            if (picked.length() == 0) throw new IOException("Потоки зашифрованы");

            JSONObject vd = json.optJSONObject("videoDetails");
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("client", "ANDROID_VR");
            res.put("title", vd != null ? vd.optString("title", "") : "");
            res.put("uploader", vd != null ? vd.optString("author", "") : "");
            res.put("duration", vd != null ? vd.optInt("lengthSeconds", 0) : 0);
            res.put("streams", picked);
            return res;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private JSONObject extractAudioInfo(String videoId) throws Exception {
        StringBuilder errs = new StringBuilder();
        try {
            return extractViaNewPipe(videoId);
        } catch (Throwable e) {
            errs.append("NewPipe: ").append(safeMsg(e));
        }
        try {
            return extractViaAndroidVr(videoId);
        } catch (Throwable e) {
            errs.append("; VR: ").append(safeMsg(e));
        }
        throw new IOException(errs.toString());
    }

    // --- НАТИВНОЕ СКАЧИВАНИЕ ЧАНКАМИ НА ДИСК ---

    private long downloadStreamChunked(String streamUrl, String userAgent, File targetPart, int myGen) throws IOException {
        String ua = (userAgent != null && !userAgent.isEmpty()) ? userAgent : NP_USER_AGENT;
        long offset = 0;
        long totalLen = -1;

        try (FileOutputStream fos = new FileOutputStream(targetPart, false)) {
            byte[] buf = new byte[16384];
            while (totalLen < 0 || offset < totalLen) {
                if (downloadGen.get() != myGen) {
                    throw new IOException("CANCELLED");
                }
                long rangeEnd = offset + CHUNK_SIZE - 1;
                if (totalLen > 0 && rangeEnd >= totalLen) {
                    rangeEnd = totalLen - 1;
                }

                IOException lastChunkErr = null;
                boolean chunkOk = false;

                for (int attempt = 0; attempt < 2 && !chunkOk; attempt++) {
                    HttpURLConnection conn = null;
                    try {
                        String currentUrl = streamUrl;
                        int status = -1;
                        for (int r = 0; r < 6; r++) {
                            URL u = new URL(currentUrl);
                            conn = (HttpURLConnection) u.openConnection();
                            conn.setInstanceFollowRedirects(false);
                            conn.setConnectTimeout(10000);
                            conn.setReadTimeout(20000);
                            conn.setRequestMethod("GET");
                            conn.setRequestProperty("User-Agent", ua);
                            conn.setRequestProperty("Accept", "*/*");
                            conn.setRequestProperty("Accept-Encoding", "identity");
                            conn.setRequestProperty("Origin", "https://www.youtube.com");
                            conn.setRequestProperty("Referer", "https://www.youtube.com/");
                            conn.setRequestProperty("Range", "bytes=" + offset + "-" + rangeEnd);

                            status = conn.getResponseCode();
                            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                                String loc = conn.getHeaderField("Location");
                                conn.disconnect();
                                conn = null;
                                if (loc == null || loc.isEmpty()) throw new IOException("Пустой редирект");
                                currentUrl = new URL(u, loc).toString();
                                continue;
                            }
                            break;
                        }
                        if (conn == null) throw new IOException("Слишком много редиректов");

                        if (status == 416 && offset > 0) {
                            totalLen = offset;
                            chunkOk = true;
                            break;
                        }
                        if (status != 200 && status != 206) {
                            throw new IOException("HTTP " + status);
                        }
                        String ct = conn.getContentType();
                        if (ct != null && (ct.toLowerCase().contains("text/html") || ct.toLowerCase().contains("application/json"))) {
                            throw new IOException("Сервер отдал не аудио");
                        }

                        if (status == 206) {
                            String cr = conn.getHeaderField("Content-Range");
                            if (cr != null) {
                                Matcher m = PAT_CONTENT_RANGE.matcher(cr);
                                if (m.find()) {
                                    totalLen = Long.parseLong(m.group(3));
                                }
                            }
                        }

                        long bytesThisChunk = 0;
                        try (InputStream is = conn.getInputStream()) {
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                if (downloadGen.get() != myGen) {
                                    throw new IOException("CANCELLED");
                                }
                                fos.write(buf, 0, n);
                                bytesThisChunk += n;
                            }
                        }

                        offset += bytesThisChunk;
                        if (status == 200) {
                            totalLen = offset;
                        } else if (bytesThisChunk == 0) {
                            totalLen = offset;
                        }
                        chunkOk = true;
                    } catch (IOException e) {
                        if ("CANCELLED".equals(e.getMessage())) throw e;
                        lastChunkErr = e;
                    } finally {
                        if (conn != null) {
                            try {
                                conn.disconnect();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
                if (!chunkOk) {
                    throw lastChunkErr != null ? lastChunkErr : new IOException("Сбой загрузки фрагмента");
                }
            }
            fos.flush();
        }

        if (offset < 1024) {
            throw new IOException("Пустой аудиофайл");
        }
        return offset;
    }

    private WebResourceResponse handleYtDownloadRequest(Uri uri) {
        String videoId = uri.getQueryParameter("id");
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            return errorJson(400, "Неверный videoId");
        }
        int myGen = downloadGen.get();
        try {
            JSONObject info = extractAudioInfo(videoId);
            if (downloadGen.get() != myGen) {
                return errorJson(499, "Загрузка отменена");
            }

            String reqTitle = uri.getQueryParameter("title");
            String reqArtist = uri.getQueryParameter("artist");
            String reqAlbum = uri.getQueryParameter("album");
            int trackNum = parseClampedInt(uri.getQueryParameter("num"), 0, 0, 9999);

            String title = (reqTitle != null && !reqTitle.trim().isEmpty())
                    ? reqTitle.trim()
                    : info.optString("title", "Без названия");
            String artist = cleanArtistName(
                    (reqArtist != null && !reqArtist.trim().isEmpty())
                            ? reqArtist
                            : info.optString("uploader", "")
            );
            String album = (reqAlbum != null && !reqAlbum.trim().isEmpty())
                    ? reqAlbum.trim()
                    : "Синглы";

            String artistDirName = sanitizePathPart(artist, "Unknown");
            String albumDirName = sanitizePathPart(album, "Синглы");
            String numPrefix = trackNum > 0 ? String.format("%02d - ", trackNum) : "";
            String baseName = numPrefix + sanitizePathPart(title, videoId);

            JSONArray streams = info.optJSONArray("streams");
            if (streams == null || streams.length() == 0) {
                return errorJson(502, "Нет доступных аудиопотоков");
            }

            File root = getShardMusicRoot();
            File targetDir = new File(new File(root, artistDirName), albumDirName);
            if (!targetDir.exists()) targetDir.mkdirs();

            StringBuilder dlErrs = new StringBuilder();
            for (int i = 0; i < streams.length(); i++) {
                JSONObject st = streams.optJSONObject(i);
                if (st == null) continue;
                String sUrl = st.optString("url", "");
                String mime = st.optString("mime", "audio/mp4");
                String ua = st.optString("ua", NP_USER_AGENT);
                if (sUrl.isEmpty()) continue;

                String ext = mime.contains("webm") ? "webm" : "m4a";
                String fileName = baseName + "." + ext;
                File finalFile = new File(targetDir, fileName);
                File partFile = new File(targetDir, fileName + ".part");

                try {
                    long size = downloadStreamChunked(sUrl, ua, partFile, myGen);
                    if (finalFile.exists()) finalFile.delete();
                    if (!partFile.renameTo(finalFile)) {
                        throw new IOException("Не удалось сохранить файл");
                    }
                    String relPath = artistDirName + "/" + albumDirName + "/" + fileName;
                    String nativeUrl = "https://" + VIRTUAL_HOST + "/file?p=" + URLEncoder.encode(relPath, "UTF-8");

                    JSONObject res = new JSONObject();
                    res.put("ok", true);
                    res.put("nativePath", nativeUrl);
                    res.put("relPath", relPath);
                    res.put("folderPath", artistDirName + "/" + albumDirName);
                    res.put("fileName", fileName);
                    res.put("mime", mime);
                    res.put("size", size);
                    res.put("title", title);
                    res.put("artist", artist);
                    res.put("album", album);
                    res.put("duration", info.optInt("duration", 0));
                    return jsonResponse(200, res.toString());
                } catch (IOException e) {
                    if (partFile.exists()) partFile.delete();
                    if ("CANCELLED".equals(e.getMessage())) {
                        return errorJson(499, "Загрузка отменена");
                    }
                    if (dlErrs.length() > 0) dlErrs.append("; ");
                    dlErrs.append(safeMsg(e));
                }
            }
            return errorJson(502, dlErrs.length() > 0 ? dlErrs.toString() : "Не удалось скачать поток");
        } catch (Throwable t) {
            return errorJson(502, safeMsg(t));
        }
    }

    private WebResourceResponse handleYtInfoRequest(Uri uri) {
        String videoId = uri.getQueryParameter("id");
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            return errorJson(400, "Bad videoId");
        }
        try {
            JSONObject info = extractAudioInfo(videoId);
            return jsonResponse(200, info.toString());
        } catch (Throwable t) {
            return errorJson(502, safeMsg(t));
        }
    }

    // --- РАЗДАЧА ЛОКАЛЬНЫХ ФАЙЛОВ И MEDIASTORE С ПОДДЕРЖКОЙ RANGE ---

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
        if (!hasAudioPermission() || mediaId <= 0) {
            return notFoundResponse();
        }
        Uri audioUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
        try {
            ContentResolver cr = getContentResolver();
            String mime = cr.getType(audioUri);
            if (mime == null || mime.isEmpty()) mime = "audio/mpeg";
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

    // --- ПРОКСИ (НА СЛУЧАЙ КАСТОМНОГО ЗЕРКАЛА) ---

    private WebResourceResponse handleProxyRequest(Uri uri) {
        String targetUrl = uri.getQueryParameter("url");
        if (targetUrl == null || (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://"))) {
            return proxyErrorResponse(400, "Bad proxy URL");
        }
        int connectTimeout = parseClampedInt(uri.getQueryParameter("ct"), 6000, 1500, 20000);
        int readTimeout = parseClampedInt(uri.getQueryParameter("rt"), 25000, 3000, 120000);
        String customUa = uri.getQueryParameter("ua");
        String userAgent = (customUa != null && !customUa.trim().isEmpty())
                ? customUa.trim()
                : NP_USER_AGENT;

        HttpURLConnection conn = null;
        try {
            String currentUrl = targetUrl;
            int status = -1;
            for (int i = 0; i < 6; i++) {
                URL url = new URL(currentUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeout);
                conn.setReadTimeout(readTimeout);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", "*/*");
                status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (location == null || location.isEmpty()) return proxyErrorResponse(502, "Empty redirect");
                    currentUrl = new URL(url, location).toString();
                    if (!currentUrl.startsWith("https://") && !currentUrl.startsWith("http://")) {
                        return proxyErrorResponse(400, "Bad redirect URL");
                    }
                    continue;
                }
                break;
            }
            if (conn == null) return proxyErrorResponse(502, "Too many redirects");

            String reason = conn.getResponseMessage();
            if (reason == null || reason.trim().isEmpty()) {
                reason = (status >= 200 && status < 300) ? "OK" : "Error";
            }
            String ct = conn.getContentType();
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

            final HttpURLConnection activeConn = conn;
            InputStream rawStream = status >= 400 ? activeConn.getErrorStream() : activeConn.getInputStream();
            if (rawStream == null) {
                activeConn.disconnect();
                rawStream = new ByteArrayInputStream(new byte[0]);
            } else {
                rawStream = new FilterInputStream(rawStream) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            try {
                                activeConn.disconnect();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                };
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(mime, encoding, status, reason, headers, rawStream);
        } catch (SocketTimeoutException e) {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
            return proxyErrorResponse(504, "Proxy timeout");
        } catch (Exception e) {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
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

    private String readAllUtf8(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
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
        if (loginDialog != null && loginDialog.isShowing()) {
            loginDialog.dismiss();
            return;
        }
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
        if (loginDialog != null && loginDialog.isShowing()) {
            try {
                loginDialog.dismiss();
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
            if (path.equals("/ytinfo")) return handleYtInfoRequest(uri);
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
            return isYtLoggedInInternal();
        }

        @JavascriptInterface
        public void openYtLogin() {
            mainHandler.post(MainActivity.this::openYtLoginDialog);
        }

        @JavascriptInterface
        public void logoutYt() {
            mainHandler.post(MainActivity.this::logoutYtInternal);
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
