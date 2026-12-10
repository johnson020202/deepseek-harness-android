package com.deepseek.dsh.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地引擎前台服务：Node/DSH 只启动一次，Activity 退出后继续常驻。
 * 这样第二次打开应用不再冷启动运行时，长任务也不会因切后台被系统回收。
 */
public final class EngineService extends Service {
    static final String ACTION_STATE = "com.deepseek.dsh.android.ENGINE_STATE";
    static final String ACTION_RESTART = "com.deepseek.dsh.android.ENGINE_RESTART";
    private static final String CHANNEL_ID = "dsh_engine";
    private static final int NOTIFICATION_ID = 1001;
    private static final AtomicInteger GENERATION = new AtomicInteger();

    private static volatile String url;
    private static volatile String error;
    private static volatile boolean starting;

    private PowerManager.WakeLock wakeLock;
    private boolean started;

    static String getUrl() { return url; }
    static String getError() { return error; }
    static boolean isStarting() { return starting; }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        ServiceCompat.startForeground(this, NOTIFICATION_ID,
                buildNotification("正在启动本地引擎…"),
                Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DSH::Engine");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(60 * 60 * 1000L);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            DshRuntime.stopServer();
            url = null;
            error = null;
            started = false;
        }
        if (!started) {
            started = true;
            startEngine();
        }
        return START_STICKY;
    }

    private void startEngine() {
        final int generation = GENERATION.incrementAndGet();
        starting = true;
        error = null;
        sendState();
        Thread thread = new Thread(() -> {
            try {
                String readyUrl = DshRuntime.prepareAndStartServer(getApplicationContext());
                if (generation != GENERATION.get()) return;
                url = readyUrl;
                starting = false;
                updateNotification("本地引擎已就绪");
            } catch (Throwable throwable) {
                if (generation != GENERATION.get()) return;
                url = null;
                error = throwable.getMessage() == null
                        ? throwable.getClass().getSimpleName() : throwable.getMessage();
                starting = false;
                updateNotification("本地引擎启动失败");
            }
            sendState();
        }, "dsh-engine");
        thread.setDaemon(true);
        thread.start();
    }

    static void restart(Context context) {
        DshRuntime.stopServer();
        url = null;
        error = null;
        starting = true;
        Intent intent = new Intent(context, EngineService.class).setAction(ACTION_RESTART);
        ContextCompat.startForegroundService(context, intent);
        sendState();
    }

    private static void sendState() {
        Context context = DshApp.get();
        if (context != null) {
            context.sendBroadcast(new Intent(ACTION_STATE).setPackage(context.getPackageName()));
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "本地引擎", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持 DeepSeek Harness 本地运行时常驻");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("DeepSeek Harness")
                .setContentText(text)
                .setContentIntent(pending)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text));
        } catch (SecurityException ignored) {
            // Android 13 未授予通知权限时仅更新失败，服务本身继续运行。
        }
    }

    @Override public void onDestroy() {
        DshRuntime.stopServer();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
