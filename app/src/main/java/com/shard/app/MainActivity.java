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
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;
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
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String VIRTUAL_HOST = "shard.local";
    private static final int REQ_AUDIO_PERM = 1001;
    private static final int REQ_EXPORT_JSON = 1002;
    private static final int REQ_IMPORT_JSON = 1003;

    private static final String NP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";
    private static final String LOGIN_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36";

    private static volatile boolean newPipeInitialized = false;

    private WebView webView;
    private Dialog loginDialog;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus = false;
    private boolean noisyRegistered = false;

    private MediaPlayer mainPlayer;
    private long mainMediaId = -1;
    private boolean mainPrepared = false;
    private boolean mainPendingPlay = false;
    private int mainPendingSeekMs = 0;
    private int mainLoadToken = 0;

    private MediaPlayer previewPlayer;
    private long previewMediaId = -1;
    private boolean previewPrepared = false;
    private int previewStartMs = 0;
    private int previewLoadToken = 0;

    private String pendingExportJson = null;
    private volatile String cachedVisitorData = null;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> mainHandler.post(() -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            if (mainPlayer != null && mainPrepared && mainPlayer.isPlaying()) {
                mainPlayer.pause();
                notifyPlayState(false);
            }
            if (previewPlayer != null && previewPrepared && previewPlayer.isPlaying()) {
                previewPlayer.pause();
                notifyPreviewState(false);
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (mainPlayer != null && mainPrepared) mainPlayer.setVolume(0.25f, 0.25f);
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            if (mainPlayer != null && mainPrepared) mainPlayer.setVolume(1.0f, 1.0f);
        }
    });

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                mainHandler.post(() -> {
                    if (mainPlayer != null && mainPrepared && mainPlayer.isPlaying()) {
                        mainPlayer.pause();
                        notifyPlayState(false);
                    }
                    if (previewPlayer != null && previewPrepared && previewPlayer.isPlaying()) {
                        previewPlayer.pause();
                        notifyPreviewState(false);
                    }
                });
            }
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            boolean active = false;
            try {
                if (mainPlayer != null && mainPrepared && mainPlayer.isPlaying()) {
                    double pos = mainPlayer.getCurrentPosition() / 1000.0;
                    double dur = mainPlayer.getDuration() / 1000.0;
                    evalJs("window.onShardProgress && window.onShardProgress('main'," + pos + "," + dur + ")");
                    active = true;
                }
                if (previewPlayer != null && previewPrepared && previewPlayer.isPlaying()) {
                    double pos = previewPlayer.getCurrentPosition() / 1000.0;
                    double dur = previewPlayer.getDuration() / 1000.0;
                    evalJs("window.onShardProgress && window.onShardProgress('preview'," + pos + "," + dur + ")");
                    active = true;
                }
            } catch (IllegalStateException ignored) {
            }
            if (active) {
                mainHandler.postDelayed(this, 250);
            }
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
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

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

    // --- АВТОРИЗАЦИЯ В YOUTUBE (КУКИ + SAPISIDHASH) ---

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
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, titleLp);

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
                } catch (Throwable ignored) {}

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
            } catch (Throwable ignored) {}
            try {
                loginWv.destroy();
            } catch (Throwable ignored) {}
            loginDialog = null;
            boolean logged = isYtLoggedInInternal();
            evalJs("window.onShardYtAuthChanged && window.onShardYtAuthChanged(" + logged + ")");
        });

        dlg.show();
        loginWv.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F");
    }

    private void logoutYtInternal() {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(val -> {
                try { cm.flush(); } catch (Throwable ignored) {}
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
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(12000);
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

                    // Подкидываем куки аккаунта только на YouTube веб/ТВ-клиенты (мобильные их не принимают)
                    String host = urlObj.getHost() != null ? urlObj.getHost().toLowerCase() : "";
                    boolean isYtDomain = host.endsWith("youtube.com");
                    boolean isMobileClient = "3".equals(ytClientName)
                            || "5".equals(ytClientName)
                            || "28".equals(ytClientName)
                            || "29".equals(ytClientName);

                    if (isYtDomain && !isMobileClient && isYtLoggedInInternal()) {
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
                        }
                    } else if (!existingCookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", existingCookie);
                    }

                    if (body != null && body.length > 0 && ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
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
                    try { conn.disconnect(); } catch (Exception ignored) {}
                }
            }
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
                    MediaFormat fmt = v.getFormat();
                    if (fmt == MediaFormat.MPEG_4) {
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

    // --- ПРАВА И ФАЙЛЫ ---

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

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQ_EXPORT_JSON && pendingExportJson != null) {
            final String payload = pendingExportJson;
            pendingExportJson = null;
            ioExecutor.execute(() -> {
                boolean ok = false;
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os != null) {
                        os.write(payload.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        ok = true;
                    }
                } catch (Exception ignored) {
                }
                final boolean saved = ok;
                mainHandler.post(() -> evalJs(
                        "window.onShardToast && window.onShardToast('" + (saved ? "Бэкап JSON сохранён" : "Ошибка сохранения файла") + "')"
                ));
            });
        } else if (requestCode == REQ_IMPORT_JSON) {
            ioExecutor.execute(() -> {
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) return;
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                    }
                    String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                    mainHandler.post(() -> evalJs("window.onShardBackupImported && window.onShardBackupImported('" + b64 + "')"));
                } catch (Exception ignored) {
                    mainHandler.post(() -> evalJs("window.onShardToast && window.onShardToast('Не удалось прочитать файл')"));
                }
            });
        }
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
        mainHandler.removeCallbacks(progressTicker);
        if (loginDialog != null && loginDialog.isShowing()) {
            try { loginDialog.dismiss(); } catch (Exception ignored) {}
        }
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyRegistered = false;
        }
        releaseMainPlayer();
        releasePreviewPlayer();
        abandonAudioFocus();
        ioExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private boolean requestAudioFocus() {
        if (hasAudioFocus) return true;
        if (audioManager == null) return false;
        int res;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
            res = audioManager.requestAudioFocus(focusRequest);
        } else {
            res = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        if (!hasAudioFocus || audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
        hasAudioFocus = false;
    }

    private AudioAttributes buildMediaAttrs() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private void ensureTickerRunning() {
        mainHandler.removeCallbacks(progressTicker);
        mainHandler.post(progressTicker);
    }

    private void notifyPlayState(boolean playing) {
        evalJs("window.onShardPlayStateChanged && window.onShardPlayStateChanged(" + playing + ")");
    }

    private void notifyPreviewState(boolean playing) {
        evalJs("window.onShardPreviewStateChanged && window.onShardPreviewStateChanged(" + playing + ")");
    }

    private void evalJs(String script) {
        if (webView == null) return;
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private void releaseMainPlayer() {
        mainPrepared = false;
        mainMediaId = -1;
        if (mainPlayer != null) {
            try { mainPlayer.stop(); } catch (Exception ignored) {}
            try { mainPlayer.release(); } catch (Exception ignored) {}
            mainPlayer = null;
        }
    }

    private void releasePreviewPlayer() {
        previewPrepared = false;
        previewMediaId = -1;
        if (previewPlayer != null) {
            try { previewPlayer.stop(); } catch (Exception ignored) {}
            try { previewPlayer.release(); } catch (Exception ignored) {}
            previewPlayer = null;
        }
    }

    private void loadMainTrackInternal(long mediaId, int positionMs, boolean autoPlay) {
        if (mediaId <= 0) return;

        if (mainPlayer != null && mainPrepared && mainMediaId == mediaId) {
            if (positionMs >= 0) {
                try {
                    int dur = mainPlayer.getDuration();
                    int target = dur > 500 ? Math.min(positionMs, dur - 300) : positionMs;
                    mainPlayer.seekTo(Math.max(0, target));
                } catch (Exception ignored) {}
            }
            setMainPlayingInternal(autoPlay);
            return;
        }

        releaseMainPlayer();
        mainMediaId = mediaId;
        mainPendingPlay = autoPlay;
        mainPendingSeekMs = Math.max(0, positionMs);
        final int token = ++mainLoadToken;

        Uri contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
        MediaPlayer mp = new MediaPlayer();
        mainPlayer = mp;

        try {
            mp.setAudioAttributes(buildMediaAttrs());
            mp.setDataSource(getApplicationContext(), contentUri);
            mp.setOnPreparedListener(player -> {
                if (token != mainLoadToken || player != mainPlayer) return;
                mainPrepared = true;
                int dur = player.getDuration();
                if (mainPendingSeekMs > 0 && dur > 500) {
                    player.seekTo(Math.min(mainPendingSeekMs, dur - 300));
                }
                if (mainPendingPlay) {
                    if (requestAudioFocus()) {
                        player.start();
                        notifyPlayState(true);
                        ensureTickerRunning();
                    } else {
                        notifyPlayState(false);
                    }
                } else {
                    notifyPlayState(false);
                }
            });
            mp.setOnCompletionListener(player -> {
                if (token != mainLoadToken || player != mainPlayer) return;
                evalJs("window.onShardTrackEnded && window.onShardTrackEnded()");
            });
            mp.setOnErrorListener((player, what, extra) -> {
                if (token != mainLoadToken) return true;
                releaseMainPlayer();
                notifyPlayState(false);
                evalJs("window.onShardToast && window.onShardToast('Файл недоступен или повреждён')");
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            releaseMainPlayer();
            notifyPlayState(false);
        }
    }

    private void setMainPlayingInternal(boolean play) {
        mainPendingPlay = play;
        if (mainPlayer == null || !mainPrepared) {
            if (!play) notifyPlayState(false);
            return;
        }
        try {
            if (play) {
                releasePreviewPlayer();
                notifyPreviewState(false);
                if (requestAudioFocus()) {
                    mainPlayer.setVolume(1.0f, 1.0f);
                    if (!mainPlayer.isPlaying()) mainPlayer.start();
                    notifyPlayState(true);
                    ensureTickerRunning();
                } else {
                    notifyPlayState(false);
                }
            } else {
                if (mainPlayer.isPlaying()) mainPlayer.pause();
                notifyPlayState(false);
            }
        } catch (Exception ignored) {}
    }

    private void startPreviewInternal(long mediaId, int positionMs) {
        if (mediaId <= 0) return;
        setMainPlayingInternal(false);

        if (previewPlayer != null && previewPrepared && previewMediaId == mediaId) {
            try {
                if (requestAudioFocus()) {
                    previewPlayer.seekTo(Math.max(0, positionMs));
                    if (!previewPlayer.isPlaying()) previewPlayer.start();
                    notifyPreviewState(true);
                    ensureTickerRunning();
                }
            } catch (Exception ignored) {}
            return;
        }

        releasePreviewPlayer();
        previewMediaId = mediaId;
        previewStartMs = Math.max(0, positionMs);
        final int token = ++previewLoadToken;

        Uri contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
        MediaPlayer mp = new MediaPlayer();
        previewPlayer = mp;

        try {
            mp.setAudioAttributes(buildMediaAttrs());
            mp.setDataSource(getApplicationContext(), contentUri);
            mp.setOnPreparedListener(player -> {
                if (token != previewLoadToken || player != previewPlayer) return;
                previewPrepared = true;
                int dur = player.getDuration();
                int target = dur > 1000 ? Math.min(previewStartMs, dur - 500) : 0;
                if (target > 0) player.seekTo(target);
                if (requestAudioFocus()) {
                    player.start();
                    notifyPreviewState(true);
                    ensureTickerRunning();
                } else {
                    notifyPreviewState(false);
                }
            });
            mp.setOnCompletionListener(player -> {
                if (token != previewLoadToken || player != previewPlayer) return;
                try {
                    int dur = player.getDuration();
                    int target = dur > 1000 ? Math.min(previewStartMs, dur - 500) : 0;
                    player.seekTo(target);
                    player.start();
                } catch (Exception ignored) {}
            });
            mp.setOnErrorListener((player, what, extra) -> {
                if (token != previewLoadToken) return true;
                releasePreviewPlayer();
                notifyPreviewState(false);
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            releasePreviewPlayer();
            notifyPreviewState(false);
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
                        String displayName = colName >= 0 ? cursor.getString(colName) : "";
                        long addedSec = colAdded >= 0 ? cursor.getLong(colAdded) : 0;

                        if (artist != null && "<unknown>".equalsIgnoreCase(artist.trim())) {
                            artist = "";
                        }

                        JSONObject item = new JSONObject();
                        item.put("mediaId", id);
                        item.put("title", title != null ? title : "");
                        item.put("artist", artist != null ? artist : "");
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

    private WebResourceResponse loadAlbumArtResponse(long mediaId) {
        if (!hasAudioPermission() || mediaId <= 0) {
            return notFoundResponse();
        }
        Uri audioUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
        byte[] bytes = null;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Bitmap bmp = getContentResolver().loadThumbnail(audioUri, new Size(420, 420), null);
                if (bmp != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 86, out);
                    bmp.recycle();
                    bytes = out.toByteArray();
                }
            } catch (Exception ignored) {
            }
        }

        if (bytes == null) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(getApplicationContext(), audioUri);
                bytes = retriever.getEmbeddedPicture();
            } catch (Exception ignored) {
            } finally {
                try { retriever.release(); } catch (Exception ignored) {}
            }
        }

        if (bytes == null || bytes.length == 0) {
            return notFoundResponse();
        }

        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "public, max-age=86400");
        return new WebResourceResponse("image/jpeg", null, 200, "OK", headers, new ByteArrayInputStream(bytes));
    }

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
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(4500);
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
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return "";
    }

    private JSONObject requestInnerTubePlayer(
            String videoId,
            String clientName,
            String clientVersion,
            String clientIdHeader,
            String ua,
            String deviceMake,
            String deviceModel,
            String osName,
            String osVersion,
            int androidSdk,
            String visitorData
    ) throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", clientName);
        client.put("clientVersion", clientVersion);
        client.put("hl", "en");
        client.put("gl", "US");
        if (deviceMake != null) client.put("deviceMake", deviceMake);
        if (deviceModel != null) client.put("deviceModel", deviceModel);
        if (osName != null) client.put("osName", osName);
        if (osVersion != null) client.put("osVersion", osVersion);
        if (androidSdk > 0) client.put("androidSdkVersion", androidSdk);
        if (ua != null) client.put("userAgent", ua);
        if (visitorData != null && !visitorData.isEmpty()) client.put("visitorData", visitorData);

        JSONObject context = new JSONObject();
        context.put("client", client);

        JSONObject body = new JSONObject();
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);
        body.put("context", context);

        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", ua);
            conn.setRequestProperty("X-YouTube-Client-Name", clientIdHeader);
            conn.setRequestProperty("X-YouTube-Client-Version", clientVersion);
            conn.setRequestProperty("Origin", "https://www.youtube.com");
            if (visitorData != null && !visitorData.isEmpty()) {
                conn.setRequestProperty("X-Goog-Visitor-Id", visitorData);
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String raw = readAllUtf8(is);
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }

            JSONObject json = new JSONObject(raw);
            JSONObject playability = json.optJSONObject("playabilityStatus");
            String status = playability != null ? playability.optString("status", "") : "";
            if (!"OK".equalsIgnoreCase(status)) {
                String reason = playability != null ? playability.optString("reason", "") : "";
                throw new IOException(status + (reason.isEmpty() ? "" : ": " + reason));
            }

            JSONObject sd = json.optJSONObject("streamingData");
            if (sd == null) {
                throw new IOException("Нет streamingData");
            }

            JSONObject bestM4a = null;
            int bestM4aBr = -1;
            JSONObject bestOtherAudio = null;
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
                        bestOtherAudio = entry;
                    }
                }
            }

            JSONArray picked = new JSONArray();
            if (bestM4a != null) picked.put(bestM4a);
            if (bestOtherAudio != null) picked.put(bestOtherAudio);

            if (picked.length() == 0) {
                throw new IOException("Потоки зашифрованы");
            }

            JSONObject vd = json.optJSONObject("videoDetails");
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("client", clientName);
            res.put("title", vd != null ? vd.optString("title", "") : "");
            res.put("uploader", vd != null ? vd.optString("author", "") : "");
            res.put("duration", vd != null ? vd.optInt("lengthSeconds", 0) : 0);
            res.put("streams", picked);
            return res;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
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

    private WebResourceResponse handleYtInfoRequest(Uri uri) {
        String videoId = uri.getQueryParameter("id");
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) {
            return jsonResponse(400, "{\"ok\":false,\"error\":\"Bad videoId\"}");
        }

        StringBuilder errLog = new StringBuilder();

        // 1. Основной движок: NewPipeExtractor (расшифровывает подписи + использует куки входа YT)
        try {
            JSONObject npRes = extractViaNewPipe(videoId);
            return jsonResponse(200, npRes.toString());
        } catch (Throwable e) {
            String m = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            errLog.append("NewPipe: ").append(m);
        }

        // 2. Резервный прямой InnerTube (на случай сбоя парсера)
        String visitorData = fetchVisitorDataSafe();
        Object[][] clients = new Object[][]{
                {
                        "ANDROID_VR", "1.65.10", "28",
                        "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                        "Oculus", "Quest 3", "Android", "12L", 32
                },
                {
                        "IOS", "20.10.4", "5",
                        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                        "Apple", "iPhone16,2", "iPhone", "18.3.2.22D82", 0
                }
        };

        for (Object[] c : clients) {
            String cName = (String) c[0];
            try {
                JSONObject res = requestInnerTubePlayer(
                        videoId,
                        cName,
                        (String) c[1],
                        (String) c[2],
                        (String) c[3],
                        (String) c[4],
                        (String) c[5],
                        (String) c[6],
                        (String) c[7],
                        (Integer) c[8],
                        visitorData
                );
                return jsonResponse(200, res.toString());
            } catch (Exception e) {
                if (errLog.length() > 0) errLog.append("; ");
                String m = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                errLog.append(cName).append(": ").append(m);
            }
        }

        try {
            JSONObject err = new JSONObject();
            err.put("ok", false);
            err.put("error", errLog.toString());
            return jsonResponse(502, err.toString());
        } catch (Exception e) {
            return jsonResponse(502, "{\"ok\":false,\"error\":\"Extraction failed\"}");
        }
    }

    private WebResourceResponse handleProxyRequest(Uri uri) {
        String targetUrl = uri.getQueryParameter("url");
        if (targetUrl == null || (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://"))) {
            return proxyErrorResponse(400, "Bad proxy URL");
        }

        int connectTimeout = parseClampedInt(uri.getQueryParameter("ct"), 4500, 1500, 15000);
        int readTimeout = parseClampedInt(uri.getQueryParameter("rt"), 8000, 2000, 30000);
        String customUa = uri.getQueryParameter("ua");
        String userAgent = (customUa != null && !customUa.trim().isEmpty())
                ? customUa.trim()
                : "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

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
                    if (location == null || location.isEmpty()) {
                        return proxyErrorResponse(502, "Empty redirect");
                    }
                    currentUrl = new URL(url, location).toString();
                    if (!currentUrl.startsWith("https://") && !currentUrl.startsWith("http://")) {
                        return proxyErrorResponse(400, "Bad redirect URL");
                    }
                    continue;
                }
                break;
            }

            if (conn == null) {
                return proxyErrorResponse(502, "Too many redirects");
            }

            String reason = conn.getResponseMessage();
            if (reason == null || reason.trim().isEmpty()) {
                reason = (status >= 200 && status < 300) ? "OK" : "Error";
            }

            String ct = conn.getContentType();
            String mime = "application/octet-stream";
            String encoding = null;
            if (ct != null && !ct.isEmpty()) {
                String[] parts = ct.split(";");
                if (parts.length > 0 && !parts[0].trim().isEmpty()) {
                    mime = parts[0].trim();
                }
                for (int i = 1; i < parts.length; i++) {
                    String part = parts[i].trim();
                    if (part.toLowerCase().startsWith("charset=")) {
                        encoding = part.substring(8).trim();
                    }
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
                            try { activeConn.disconnect(); } catch (Exception ignored) {}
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
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
            return proxyErrorResponse(504, "Proxy timeout");
        } catch (Exception e) {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return proxyErrorResponse(502, msg);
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

            if (path.equals("/ytinfo")) {
                return handleYtInfoRequest(uri);
            }

            if (path.equals("/proxy")) {
                return handleProxyRequest(uri);
            }

            if (path.startsWith("/art/")) {
                try {
                    long id = Long.parseLong(path.substring(5));
                    return loadAlbumArtResponse(id);
                } catch (Exception e) {
                    return notFoundResponse();
                }
            }

            String assetPath = path.startsWith("/") ? path.substring(1) : path;
            if (assetPath.contains("..")) {
                return notFoundResponse();
            }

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
        public void loadTrack(long mediaId, int positionMs, boolean autoPlay) {
            mainHandler.post(() -> loadMainTrackInternal(mediaId, positionMs, autoPlay));
        }

        @JavascriptInterface
        public void setPlaying(boolean play) {
            mainHandler.post(() -> setMainPlayingInternal(play));
        }

        @JavascriptInterface
        public void seekTo(int positionMs) {
            mainHandler.post(() -> {
                mainPendingSeekMs = Math.max(0, positionMs);
                if (mainPlayer != null && mainPrepared) {
                    try {
                        int dur = mainPlayer.getDuration();
                        int target = dur > 500 ? Math.min(mainPendingSeekMs, dur - 250) : mainPendingSeekMs;
                        mainPlayer.seekTo(Math.max(0, target));
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void startPreview(long mediaId, int positionMs) {
            mainHandler.post(() -> startPreviewInternal(mediaId, positionMs));
        }

        @JavascriptInterface
        public void setPreviewPlaying(boolean play) {
            mainHandler.post(() -> {
                if (previewPlayer == null || !previewPrepared) {
                    if (!play) notifyPreviewState(false);
                    return;
                }
                try {
                    if (play) {
                        setMainPlayingInternal(false);
                        if (requestAudioFocus()) {
                            if (!previewPlayer.isPlaying()) previewPlayer.start();
                            notifyPreviewState(true);
                            ensureTickerRunning();
                        }
                    } else {
                        if (previewPlayer.isPlaying()) previewPlayer.pause();
                        notifyPreviewState(false);
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void seekPreview(int positionMs) {
            mainHandler.post(() -> {
                if (previewPlayer != null && previewPrepared) {
                    try {
                        int dur = previewPlayer.getDuration();
                        int target = dur > 500 ? Math.min(Math.max(0, positionMs), dur - 250) : 0;
                        previewPlayer.seekTo(target);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void stopPreview() {
            mainHandler.post(() -> {
                releasePreviewPlayer();
                notifyPreviewState(false);
            });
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

        @JavascriptInterface
        public void exportBackup(String jsonString, String filename) {
            mainHandler.post(() -> {
                pendingExportJson = jsonString;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/json");
                intent.putExtra(Intent.EXTRA_TITLE, filename);
                try {
                    startActivityForResult(intent, REQ_EXPORT_JSON);
                } catch (Exception e) {
                    pendingExportJson = null;
                    evalJs("window.onShardToast && window.onShardToast('Не удалось открыть проводник')");
                }
            });
        }

        @JavascriptInterface
        public void importBackup() {
            mainHandler.post(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain"});
                try {
                    startActivityForResult(intent, REQ_IMPORT_JSON);
                } catch (Exception e) {
                    evalJs("window.onShardToast && window.onShardToast('Не удалось открыть проводник')");
                }
            });
        }
    }
}
