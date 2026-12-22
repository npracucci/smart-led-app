package io.github.npracucci.smartled;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Android Foreground Service keeping the BLE connection, CPU wake lock (only while streaming),
 * optional native AudioRecord FFT microphone capture, and background loop ticker alive.
 */
public class LedBleService extends Service {
    private static final String TAG = "LedBleService";
    private static final String CHANNEL_ID = "striscia_led_ble";
    private static final int NOTIF_ID = 1001;

    public static final String ACTION_START = "io.github.npracucci.smartled.START";
    public static final String ACTION_UPDATE = "io.github.npracucci.smartled.UPDATE";
    public static final String ACTION_STOP_ANIM = "io.github.npracucci.smartled.STOP_ANIM";
    public static final String ACTION_DISCONNECT = "io.github.npracucci.smartled.DISCONNECT";
    public static final String ACTION_START_MIC = "io.github.npracucci.smartled.START_MIC";
    public static final String ACTION_STOP_MIC = "io.github.npracucci.smartled.STOP_MIC";

    public static final String EXTRA_TEXT = "text";
    public static final String EXTRA_STREAMING = "streaming";
    public static final String EXTRA_TICK_MS = "tickMs";

    public interface ServiceEventListener {
        void onAction(String action);
        void onTick(long ts);
        void onMicSpectrum(double[] spectrum);
        void onMicError(String message);
    }

    private static volatile ServiceEventListener eventListener;
    private static volatile boolean running = false;
    private static volatile boolean streamingActive = false;
    private static volatile boolean micActive = false;
    private static volatile String statusText = "Connessa";
    private static volatile int tickMs = 0;

    public static void setEventListener(ServiceEventListener l) {
        eventListener = l;
    }

    public static boolean isRunning() {
        return running;
    }

    public static boolean isStreamingActive() {
        return streamingActive || micActive;
    }

    public static boolean isMicActive() {
        return micActive;
    }

    private PowerManager.WakeLock wakeLock;
    private ScheduledExecutorService tickerExec;
    private ScheduledFuture<?> tickerTask;
    private MicAnalyzer micAnalyzer;

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        createChannel();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StrisciaLED::BleStream");
            wakeLock.setReferenceCounted(false);
        }
        tickerExec = Executors.newSingleThreadScheduledExecutor();
        micAnalyzer = new MicAnalyzer(new MicAnalyzer.Listener() {
            @Override
            public void onSpectrum(double[] spectrum) {
                ServiceEventListener l = eventListener;
                if (l != null) l.onMicSpectrum(spectrum);
            }

            @Override
            public void onError(String message) {
                micActive = false;
                promoteForeground();
                ServiceEventListener l = eventListener;
                if (l != null) l.onMicError(message);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (action == null) action = ACTION_START;

        switch (action) {
            case ACTION_START:
                if (intent != null && intent.hasExtra(EXTRA_TEXT)) {
                    statusText = intent.getStringExtra(EXTRA_TEXT);
                }
                promoteForeground();
                break;

            case ACTION_UPDATE:
                if (intent != null) {
                    if (intent.hasExtra(EXTRA_TEXT)) {
                        String t = intent.getStringExtra(EXTRA_TEXT);
                        if (t != null) statusText = t;
                    }
                    if (intent.hasExtra(EXTRA_STREAMING)) {
                        streamingActive = intent.getBooleanExtra(EXTRA_STREAMING, false);
                    }
                    if (intent.hasExtra(EXTRA_TICK_MS)) {
                        tickMs = intent.getIntExtra(EXTRA_TICK_MS, 0);
                    }
                }
                syncWakeLock();
                syncTicker();
                promoteForeground();
                break;

            case ACTION_START_MIC:
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    micActive = true;
                    streamingActive = true;
                    if (intent != null && intent.hasExtra(EXTRA_TEXT)) {
                        statusText = intent.getStringExtra(EXTRA_TEXT);
                    } else {
                        statusText = "Microfono attivo in background";
                    }
                    promoteForeground();
                    syncWakeLock();
                    if (!micAnalyzer.start()) {
                        micActive = false;
                        promoteForeground();
                    }
                } else {
                    ServiceEventListener l = eventListener;
                    if (l != null) l.onMicError("Permesso microfono non concesso");
                }
                break;

            case ACTION_STOP_MIC:
                stopMicInternal();
                promoteForeground();
                syncWakeLock();
                break;

            case ACTION_STOP_ANIM:
                streamingActive = false;
                tickMs = 0;
                stopMicInternal();
                syncWakeLock();
                syncTicker();
                statusText = "Connessa";
                promoteForeground();
                if (eventListener != null) eventListener.onAction("stop");
                break;

            case ACTION_DISCONNECT:
                streamingActive = false;
                tickMs = 0;
                stopMicInternal();
                syncWakeLock();
                syncTicker();
                LedBleManager.getInstance(this).disconnectUser();
                if (eventListener != null) eventListener.onAction("disconnect");
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private void stopMicInternal() {
        micActive = false;
        if (micAnalyzer != null) micAnalyzer.stop();
    }

    private void syncWakeLock() {
        if (wakeLock == null) return;
        boolean need = streamingActive || micActive;
        try {
            if (need && !wakeLock.isHeld()) {
                wakeLock.acquire(6L * 60L * 60L * 1000L); // safety cap: 6h
                Log.i(TAG, "PARTIAL_WAKE_LOCK acquired");
            } else if (!need && wakeLock.isHeld()) {
                wakeLock.release();
                Log.i(TAG, "PARTIAL_WAKE_LOCK released");
            }
        } catch (Exception e) {
            Log.w(TAG, "WakeLock error", e);
        }
    }

    private void syncTicker() {
        if (tickerTask != null) {
            tickerTask.cancel(false);
            tickerTask = null;
        }
        if ((streamingActive || micActive) && tickMs >= 16 && tickerExec != null && !tickerExec.isShutdown()) {
            long period = Math.min(tickMs, 250);
            tickerTask = tickerExec.scheduleAtFixedRate(() -> {
                ServiceEventListener l = eventListener;
                if (l != null) l.onTick(System.currentTimeMillis());
            }, period, period, TimeUnit.MILLISECONDS);
        }
    }

    private boolean hasPermission(String p) {
        return ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED;
    }

    private void promoteForeground() {
        Notification notif = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                        type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                    }
                    if (micActive && hasPermission(Manifest.permission.RECORD_AUDIO)) {
                        type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                    }
                    if (type == 0) {
                        type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                    }
                } else {
                    type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                    if (micActive) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIF_ID, notif, type);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notif);
        }
    }

    private Notification buildNotification() {
        String devName = LedBleManager.getInstance(this).getCurrentName();
        String title = devName != null && !devName.isEmpty()
            ? "Striscia LED · " + devName
            : "Striscia LED";

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, LedBleService.class);
        stopIntent.setAction(ACTION_STOP_ANIM);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent discIntent = new Intent(this, LedBleService.class);
        discIntent.setAction(ACTION_DISCONNECT);
        PendingIntent discPi = PendingIntent.getService(
            this, 2, discIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_led)
            .setContentTitle(title)
            .setContentText(statusText != null && !statusText.isEmpty() ? statusText : "Connessa")
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE);

        if (streamingActive || micActive) {
            b.addAction(0, "Ferma", stopPi);
        }
        b.addAction(0, "Disconnetti", discPi);
        return b.build();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "Connessione striscia LED",
            NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Mantiene attiva la comunicazione Bluetooth con i LED in background.");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onDestroy() {
        running = false;
        streamingActive = false;
        stopMicInternal();
        syncWakeLock();
        if (tickerTask != null) tickerTask.cancel(false);
        if (tickerExec != null) tickerExec.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static void startOrUpdate(Context ctx, String action, String text, Boolean streaming, Integer tick) {
        Intent i = new Intent(ctx, LedBleService.class);
        i.setAction(action);
        if (text != null) i.putExtra(EXTRA_TEXT, text);
        if (streaming != null) i.putExtra(EXTRA_STREAMING, streaming);
        if (tick != null) i.putExtra(EXTRA_TICK_MS, tick);
        try {
            ContextCompat.startForegroundService(ctx, i);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start foreground service: " + action, e);
        }
    }

    public static void stopServiceSafe(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, LedBleService.class));
        } catch (Exception ignored) {}
    }
}
