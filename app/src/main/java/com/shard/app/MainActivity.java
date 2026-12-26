package com.shard.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String VIRTUAL_HOST = "shard.local";
    private static final int REQ_PERMS = 1001;

    private WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private int lastSeenDownloadSeq = 0;

    private final ShardPlaybackService.Callback playbackCallback = new ShardPlaybackService.Callback() {
        @Override
        public void onStateChanged(boolean playing, double posSec, double durSec, boolean loading) {
            evalJs("window.onShardNativeState && window.onShardNativeState("
                    + playing + "," + posSec + "," + durSec + "," + loading + ")");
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
            String b64 = Base64.encodeToString((message != null ? message : "Ошибка").getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardNativeErrorB64 && window.onShardNativeErrorB64('" + b64 + "')");
        }
    };

    private final ShardDownloadService.Listener downloadListener = new ShardDownloadService.Listener() {
        @Override
        public void onDownloadStateChanged(String snapshotJson) {
            String b64 = Base64.encodeToString(snapshotJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardDownloadUpdateB64 && window.onShardDownloadUpdateB64('" + b64 + "')");
        }

        @Override
        public void onTrackDownloaded(String trackJson) {
            lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
            String b64 = Base64.encodeToString(trackJson.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            evalJs("window.onShardTrackDownloadedB64 && window.onShardTrackDownloadedB64('" + b64 + "')");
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
            ShardDownloadService.setListener(downloadListener);
            lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
            ShardYtEngine.getInstance().ensureShardFolder();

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

    @Override
    protected void onResume() {
        super.onResume();
        ShardPlaybackService.setCallback(playbackCallback);
        ShardDownloadService.setListener(downloadListener);
        boolean hadBgDownloads = ShardDownloadService.getCompletedSeq() != lastSeenDownloadSeq;
        lastSeenDownloadSeq = ShardDownloadService.getCompletedSeq();
        evalJs("window.onShardAppResume && window.onShardAppResume(" + hadBgDownloads + ")");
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
            if (webView != null) webView.evaluateJavascript(script, null);
        });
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
        ShardYtEngine.getInstance().ensureShardFolder();
        if (!hasAudioPermission()) {
            evalJs("window.onShardPermissionResult && window.onShardPermissionResult(false)");
            return;
        }
        ioExecutor.execute(() -> {
            JSONArray tracksArr = new JSONArray();
            Set<String> playlistsSet = new HashSet<>();

            try {
                File root = ShardYtEngine.getInstance().getRootMusicShardDir();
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
                        if (colRel >= 0) playlist = extractShardPlaylistFromRelPath(cursor.getString(colRel));
                        if (playlist == null && colData >= 0) playlist = extractShardPlaylistFromFullPath(cursor.getString(colData));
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

    // --- ОТВЕТЫ WEBVIEW ---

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
            if (!"true".equals(value)) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() {
        ShardPlaybackService.setCallback(null);
        ShardDownloadService.setListener(null);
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

            try {
                if (path.equals("/ytsearch")) {
                    String q = uri.getQueryParameter("q");
                    String kind = uri.getQueryParameter("kind");
                    String source = uri.getQueryParameter("source");
                    if (q == null || q.trim().isEmpty()) {
                        return jsonResponse(200, "{\"ok\":true,\"items\":[],\"nextToken\":null}");
                    }
                    return jsonResponse(200, ShardYtEngine.getInstance().search(q, kind != null ? kind : "tracks", source).toString());
                }
                if (path.equals("/ytsearchmore")) {
                    return jsonResponse(200, ShardYtEngine.getInstance().searchMore(uri.getQueryParameter("token")).toString());
                }
                if (path.equals("/ytalbum")) {
                    String id = uri.getQueryParameter("id");
                    if (id == null || id.trim().isEmpty()) return errorJson(400, "Пустой ID альбома");
                    return jsonResponse(200, ShardYtEngine.getInstance().fetchAlbum(id).toString());
                }
                if (path.equals("/ytartist")) {
                    String id = uri.getQueryParameter("id");
                    if (id == null || id.trim().isEmpty()) return errorJson(400, "Пустой ID автора");
                    return jsonResponse(200, ShardYtEngine.getInstance().fetchArtist(id, uri.getQueryParameter("name")).toString());
                }
            } catch (Throwable t) {
                return errorJson(502, ShardYtEngine.safeMsg(t));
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
        public void enqueueDownloads(String itemsJson) {
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_ENQUEUE)
                    .putExtra("items", itemsJson != null ? itemsJson : "[]");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        }

        @JavascriptInterface
        public void toggleDownloadPause() {
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_TOGGLE_PAUSE);
            startService(i);
        }

        @JavascriptInterface
        public void cancelDownloads() {
            Intent i = new Intent(MainActivity.this, ShardDownloadService.class)
                    .setAction(ShardDownloadService.ACTION_CANCEL);
            startService(i);
        }

        @JavascriptInterface
        public String getDownloadState() {
            return ShardDownloadService.getSnapshotJson();
        }

        @JavascriptInterface
        public void playTrack(
                long mediaId, String filePath, String remoteId, String title, String artist,
                int startMs, boolean autoplay, boolean shuffle
        ) {
            Intent i = new Intent(MainActivity.this, ShardPlaybackService.class)
                    .setAction(ShardPlaybackService.ACTION_PLAY_TRACK)
                    .putExtra("mediaId", mediaId)
                    .putExtra("filePath", filePath != null ? filePath : "")
                    .putExtra("remoteId", remoteId != null ? remoteId : "")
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
