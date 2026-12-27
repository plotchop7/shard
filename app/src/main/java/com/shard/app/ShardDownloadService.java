package com.shard.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import okhttp3.Call;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class ShardDownloadService extends Service {
    public static final String CHANNEL_ID = "shard_download_channel";
    public static final int NOTIF_ID = 702;

    public static final String ACTION_ENQUEUE = "com.shard.app.DL_ENQUEUE";
    public static final String ACTION_TOGGLE_PAUSE = "com.shard.app.DL_TOGGLE_PAUSE";
    public static final String ACTION_CANCEL = "com.shard.app.DL_CANCEL";

    private static final int MAX_ATTEMPTS = 3;

    public interface Listener {
        void onDownloadStateChanged(String snapshotJson);
        void onTrackDownloaded(String trackJson);
    }

    private static final class QueueItem {
        final String remoteId;
        final String title;
        final String artist;
        final int duration;
        int attempts = 0;

        QueueItem(String remoteId, String title, String artist, int duration) {
            this.remoteId = remoteId;
            this.title = title;
            this.artist = artist;
            this.duration = duration;
        }
    }

    private static volatile Listener listener;
    private static final Object LOCK = new Object();
    private static final Deque<QueueItem> queue = new ArrayDeque<>();
    private static final Set<String> queuedIds = new HashSet<>();
    private static volatile QueueItem activeItem = null;
    private static volatile int total = 0;
    private static volatile int done = 0;
    private static volatile int failed = 0;
    private static volatile boolean running = false;
    private static volatile boolean paused = false;
    private static volatile String note = "";
    private static volatile String lastError = "";
    private static final AtomicInteger gen = new AtomicInteger(0);
    private static final AtomicReference<Call> activeCall = new AtomicReference<>(null);
    private static volatile int completedSeq = 0;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static void setListener(Listener l) {
        listener = l;
    }

    public static int getCompletedSeq() {
        return completedSeq;
    }

    public static String getSnapshotJson() {
        try {
            synchronized (LOCK) {
                JSONObject o = new JSONObject();
                int pending = queue.size() + (activeItem != null ? 1 : 0);
                o.put("isVisible", pending > 0 || running || !note.isEmpty());
                o.put("running", running);
                o.put("paused", paused);
                o.put("activeTitle", activeItem != null
                        ? (activeItem.attempts > 0 ? ("Повтор: " + activeItem.title) : activeItem.title)
                        : "");
                o.put("activeId", activeItem != null ? activeItem.remoteId : "");
                o.put("done", done);
                o.put("total", total);
                o.put("pending", pending);
                o.put("failed", failed);
                o.put("note", note);
                JSONArray qIds = new JSONArray();
                for (String id : queuedIds) qIds.put(id);
                o.put("queuedIds", qIds);
                return o.toString();
            }
        } catch (Exception e) {
            return "{\"isVisible\":false,\"queuedIds\":[]}";
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shard:download");
                wakeLock.setReferenceCounted(false);
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "shard:wifi");
                wifiLock.setReferenceCounted(false);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_ENQUEUE.equals(action)) {
            startForegroundSafe();
            enqueueFromJson(intent.getStringExtra("items"));
            ensureWorkerRunning();
        } else if (ACTION_TOGGLE_PAUSE.equals(action)) {
            boolean resume = false;
            synchronized (LOCK) {
                if (paused) {
                    paused = false;
                    note = "";
                    resume = !queue.isEmpty();
                } else {
                    paused = true;
                    note = "На паузе";
                }
            }
            if (resume) {
                startForegroundSafe();
                ensureWorkerRunning();
            } else {
                releaseLocks();
                updateNotification(false);
            }
            notifyState();
        } else if (ACTION_CANCEL.equals(action)) {
            gen.incrementAndGet();
            Call c = activeCall.getAndSet(null);
            if (c != null) {
                try {
                    c.cancel();
                } catch (Exception ignored) {
                }
            }
            synchronized (LOCK) {
                queue.clear();
                queuedIds.clear();
                paused = false;
                note = "";
                lastError = "";
                if (!running) {
                    activeItem = null;
                    total = 0;
                    done = 0;
                    failed = 0;
                }
            }
            releaseLocks();
            stopForegroundAndClear();
            notifyState();
            if (!running) stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void enqueueFromJson(String raw) {
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            synchronized (LOCK) {
                if (!running && queue.isEmpty() && activeItem == null) {
                    total = 0;
                    done = 0;
                    failed = 0;
                    lastError = "";
                }
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    String rid = it.optString("remoteId", "");
                    if (rid.isEmpty() || queuedIds.contains(rid)) continue;
                    queuedIds.add(rid);
                    queue.addLast(new QueueItem(
                            rid,
                            it.optString("title", "Без названия"),
                            it.optString("artist", ""),
                            it.optInt("duration", 0)
                    ));
                    total++;
                }
                paused = false;
                note = "";
            }
            notifyState();
        } catch (Exception ignored) {
        }
    }

    private void ensureWorkerRunning() {
        synchronized (LOCK) {
            if (running || queue.isEmpty() || paused) return;
            running = true;
        }
        acquireLocks();
        worker.execute(this::runLoop);
    }

    private boolean sleepCancellable(long totalMs, int myGen) {
        long end = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < end) {
            if (gen.get() != myGen || paused) return false;
            long left = end - System.currentTimeMillis();
            try {
                Thread.sleep(Math.min(150L, Math.max(1L, left)));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return gen.get() == myGen && !paused;
    }

    private void runLoop() {
        try {
            while (true) {
                QueueItem item;
                int myGen = gen.get();
                synchronized (LOCK) {
                    if (paused || queue.isEmpty()) {
                        activeItem = null;
                        running = false;
                        break;
                    }
                    item = queue.pollFirst();
                    activeItem = item;
                    note = "";
                }
                if (item == null) continue;

                renewWakeLock();
                updateNotification(true);
                notifyState();

                long nextDelayMs = 1200L;
                try {
                    JSONObject trackJson = ShardYtEngine.getInstance().downloadAndPublish(
                            getApplicationContext(),
                            item.remoteId,
                            item.title,
                            item.artist,
                            item.duration,
                            item.attempts > 0,
                            () -> gen.get() != myGen,
                            activeCall
                    );
                    synchronized (LOCK) {
                        queuedIds.remove(item.remoteId);
                        done++;
                        completedSeq++;
                    }
                    Listener l = listener;
                    if (l != null) l.onTrackDownloaded(trackJson.toString());
                } catch (Exception e) {
                    String msg = ShardYtEngine.safeMsg(e);
                    ShardYtEngine.getInstance().resetConnections();
                    ShardYtEngine.getInstance().evictStreamCache(item.remoteId);

                    synchronized (LOCK) {
                        if ("CANCELLED".equals(msg) || gen.get() != myGen) {
                            queuedIds.remove(item.remoteId);
                            nextDelayMs = 0L;
                        } else if (item.attempts + 1 < MAX_ATTEMPTS) {
                            item.attempts++;
                            queue.addLast(item);
                            nextDelayMs = item.attempts == 1 ? 2500L : 4500L;
                        } else {
                            queuedIds.remove(item.remoteId);
                            failed++;
                            lastError = msg;
                            nextDelayMs = 1500L;
                        }
                    }
                } finally {
                    synchronized (LOCK) {
                        activeItem = null;
                    }
                    notifyState();
                }

                if (nextDelayMs > 0) {
                    boolean hasMore;
                    synchronized (LOCK) {
                        hasMore = !queue.isEmpty();
                    }
                    if (hasMore && !sleepCancellable(nextDelayMs, myGen)) {
                        if (paused) continue;
                        break;
                    }
                }
            }
        } finally {
            boolean stayPaused;
            synchronized (LOCK) {
                running = false;
                activeItem = null;
                stayPaused = paused && !queue.isEmpty();
                if (!stayPaused && queue.isEmpty()) {
                    int okCnt = done;
                    int failCnt = failed;
                    String err = lastError;
                    total = 0;
                    done = 0;
                    failed = 0;
                    paused = false;
                    queuedIds.clear();
                    note = failCnt > 0
                            ? ("Ошибок: " + failCnt + (okCnt > 0 ? (", ок: " + okCnt) : "") + " (" + err + ")")
                            : "";
                }
            }
            releaseLocks();
            if (stayPaused) {
                updateNotification(false);
            } else {
                stopForegroundAndClear();
                stopSelf();
            }
            notifyState();
        }
    }

    private void notifyState() {
        Listener l = listener;
        if (l != null) l.onDownloadStateChanged(getSnapshotJson());
    }

    private void acquireLocks() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(30 * 60 * 1000L);
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private void renewWakeLock() {
        try {
            if (wakeLock != null) wakeLock.acquire(30 * 60 * 1000L);
        } catch (Throwable ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
    }

    private void startForegroundSafe() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateNotification(boolean ongoing) {
        Notification n = buildNotification();
        if (ongoing) {
            startForegroundSafe();
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, n);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                } else {
                    stopForeground(false);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopForegroundAndClear() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID);
    }

    private PendingIntent actionPi(String action, int req) {
        Intent i = new Intent(this, ShardDownloadService.class).setAction(action);
        return PendingIntent.getService(this, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        int curDone;
        int curTotal;
        boolean isPaused;
        String titleText;
        String sub;
        synchronized (LOCK) {
            curDone = done;
            curTotal = Math.max(total, 1);
            isPaused = paused;
            int step = Math.min(curDone + (activeItem != null ? 1 : 0), curTotal);
            titleText = isPaused
                    ? ("Загрузка на паузе (" + curDone + "/" + curTotal + ")")
                    : ("Загрузка " + step + "/" + curTotal);
            sub = activeItem != null
                    ? (activeItem.attempts > 0 ? ("Повтор: " + activeItem.title) : activeItem.title)
                    : "music/shard";
        }

        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 10, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Action toggleAct = new Notification.Action.Builder(
                Icon.createWithResource(this, isPaused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause),
                isPaused ? "Продолжить" : "Пауза",
                actionPi(ACTION_TOGGLE_PAUSE, 11)
        ).build();
        Notification.Action cancelAct = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Отмена",
                actionPi(ACTION_CANCEL, 12)
        ).build();

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(titleText)
                .setContentText(sub)
                .setContentIntent(contentPi)
                .setProgress(curTotal, curDone, !isPaused && curDone == 0)
                .setOnlyAlertOnce(true)
                .setOngoing(!isPaused)
                .addAction(toggleAct)
                .addAction(cancelAct)
                .build();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Загрузки shard", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onDestroy() {
        releaseLocks();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
