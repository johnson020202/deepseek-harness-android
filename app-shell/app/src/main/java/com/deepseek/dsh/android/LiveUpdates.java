package com.deepseek.dsh.android;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

/**
 * 「实时动态」常驻通知：对话进行中显示计时与状态，结束后自动收起。
 *
 * <p>Android 16+ 走 AOSP promoted ongoing（字面量 extra + 反射方法双保险）；
 * 低版本退化为带计时器的常驻进度通知，行为一致。开关状态存 SharedPreferences，
 * 由页面经 DSHNative 桥读写。
 *
 * <p>功耗：只有任务进行中才持有短时 PARTIAL_WAKE_LOCK（10 分钟，随更新续期），
 * 空闲时不持有任何唤醒锁，设备可以正常休眠。
 */
final class LiveUpdates {
    static final String CHANNEL_ID = "dsh_live";
    private static final int NOTIFICATION_ID = 1002;
    private static final String EXTRA_PROMOTED_ONGOING = "android.requestPromotedOngoing";
    private static final String PREFS = "dsh_prefs";
    private static final String KEY_ENABLED = "live_updates_enabled";
    private static final long WAKE_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final long MIN_UPDATE_GAP_MS = 1200L;
    private static final long DONE_LINGER_MS = 8000L;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static PowerManager.WakeLock taskLock;
    private static long startedAt = 0L;
    private static long lastPostAt = 0L;
    private static String lastText = "";
    private static boolean running = false;
    private static Runnable clearRunnable;

    // Engine snapshots outlive the browser and aggregate parallel sessions.
    private static JSONObject engine;
    private LiveUpdates() {}

    static void resetEngine(Context app) {
        engine = null;
        cancel(app);
    }

    static void onEngine(Context app, JSONObject next) {
        engine = next;
        if (!isEnabled(app)) return;
        if (next.optInt("count") > 0) {
            refreshRunning(app);
        } else if (running) {
            onActivity(app, "error".equals(next.optString("state"))
                    ? "{\"state\":\"done\",\"reason\":\"error\"}" : "{\"state\":\"done\"}");
        }
    }

    static void onBrowser(Context app, String json) {
        if (engine == null) onActivity(app, json);
    }

    static boolean refreshRunning(Context app) {
        if (!isEnabled(app)) return false;
        if (engine != null && engine.optInt("count") > 0) {
            running = true;
            long now = System.currentTimeMillis();
            startedAt = Math.min(now, engine.optLong("startedAt", now));
            int count = engine.optInt("count");
            String text = count > 1 ? count + " 个任务运行中" : "正在处理…";
            if ("retry".equals(engine.optString("state"))) text = "上游重试中…";
            if ("step".equals(engine.optString("state")) && engine.optInt("step") > 0)
                text = "正在执行步骤 " + engine.optInt("step");
            post(app, text, true);
        } else if (running) {
            post(app, lastText, true);
        }
        return running;
    }

    /** A short, explicitly labelled preview, never a fabricated running task. */
    static void preview(Context app) {
        if (refreshRunning(app)) return;
        String mode = state(app);
        if (!"standard".equals(mode) && !"live".equals(mode)) return;
        ensureChannel(app);
        Notification.Builder builder = base(app, "实时动态预览 · 15 秒后收起", true)
                .setCategory(Notification.CATEGORY_PROGRESS).setProgress(0, 0, true)
                .setUsesChronometer(true).setWhen(System.currentTimeMillis()).setTimeoutAfter(15000);
        promote(app, builder, "预览中");
        notify(app, builder);
        MAIN.postDelayed(() -> {
            if (!isEnabled(app) || running) return;
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            if (nm == null) return;
            String result = "未检测到任务通知，请检查通知权限";
            try {
                for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) {
                    if (n.getId() != NOTIFICATION_ID) continue;
                    // Notification.FLAG_PROMOTED_ONGOING (API 36)
                    result = (n.getNotification().flags & 0x40000) != 0
                            ? "系统已提升通知，超级岛显示由系统决定" : "已发出普通通知，系统未标记为实时动态";
                }
                android.widget.Toast.makeText(app, result, android.widget.Toast.LENGTH_LONG).show();
            } catch (RuntimeException ignored) { }
        }, 1200);
    }

    private static void promote(Context context, Notification.Builder builder, String chip) {
        requestPromotion(builder);
        if (Build.VERSION.SDK_INT >= 36) setShortCriticalText(builder, chip);
        // HyperOS and AOSP each enforce their own user settings.
        XiaomiFocus.attach(context, builder, chip);
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    // A channel called “实时动态” is not the Android system promotion switch.
    static String state(Context context) {
        if (!isEnabled(context)) return "off";
        if (!canNotify(context)) return "blocked";
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return "blocked";
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
        if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
            return "channelBlocked";
        }
        return canPromote(manager) ? "live" : "standard";
    }

    // Public API from Android 16; compileSdk 35 cannot reference it directly.
    private static boolean canPromote(NotificationManager manager) {
        if (Build.VERSION.SDK_INT < 36 || manager == null) return false;
        try {
            return Boolean.TRUE.equals(NotificationManager.class
                    .getMethod("canPostPromotedNotifications").invoke(manager));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (enabled) {
            ensureChannel(context);
        } else {
            cancel(context);
        }
    }

    /** 页面上报的状态入口；json 由 live-bridge 生成。 */
    static void onActivity(Context context, String json) {
        if (!isEnabled(context)) return;
        JSONObject object;
        try {
            object = new JSONObject(json);
        } catch (Exception ignored) {
            return;
        }
        String state = object.optString("state", "");
        long now = System.currentTimeMillis();
        switch (state) {
            case "running": {
                long start = object.optLong("startedAt", now);
                if (start <= 0 || start > now) start = now;
                synchronized (LOCK) {
                    if (!running) {
                        running = true;
                        startedAt = start;
                        lastText = "";
                        lastPostAt = 0L;
                    }
                }
                int turn = object.optInt("turn", 0);
                String text = turn > 0 ? "正在处理第 " + turn + " 轮…" : "正在处理…";
                post(context, text, true);
                break;
            }
            case "update": {
                // The user may opt in halfway through a turn, after its start event.
                if (!running) {
                    running = true;
                    startedAt = now;
                }
                String text = object.optString("text", "");
                if (text.isEmpty()) text = "正在处理…";
                post(context, text, true);
                break;
            }
            case "done": {
                if (!running) return;
                String reason = object.optString("reason", "");
                long elapsed;
                synchronized (LOCK) {
                    elapsed = startedAt > 0 ? Math.max(0, now - startedAt) : 0;
                    running = false;
                }
                String text = "已完成";
                if ("error".equals(reason)) text = "已结束（上游错误）";
                if (elapsed > 0) text += " · 用时 " + format(elapsed);
                finish(context, text);
                startedAt = 0L;
                break;
            }
            case "idle": {
                boolean wasRunning;
                synchronized (LOCK) {
                    wasRunning = running;
                    running = false;
                }
                if (wasRunning) finish(context, "已完成");
                break;
            }
            default:
                break;
        }
    }

    private static void post(Context context, String text, boolean asRunning) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (text.equals(lastText) && now - lastPostAt < MIN_UPDATE_GAP_MS) return;
            lastText = text;
            lastPostAt = now;
        }
        String mode = state(context);
        if ("off".equals(mode) || "blocked".equals(mode) || "channelBlocked".equals(mode)) {
            releaseTaskLock();
            return;
        }
        ensureChannel(context);
        acquireTaskLock(context);
        long when = startedAt > 0 ? startedAt : System.currentTimeMillis();
        Notification.Builder builder = base(context, text, true)
                .setWhen(when)
                .setUsesChronometer(asRunning)
                .setProgress(0, 0, asRunning)
                .setCategory(Notification.CATEGORY_PROGRESS);
        promote(context, builder, text.contains("重试") ? "重试中" : "运行中");
        notify(context, builder);
        if (clearRunnable != null) {
            MAIN.removeCallbacks(clearRunnable);
            clearRunnable = null;
        }
    }

    private static void finish(Context context, String text) {
        releaseTaskLock();
        if (!canNotify(context)) return;
        ensureChannel(context);
        Notification.Builder builder = base(context, text, false)
                .setWhen(System.currentTimeMillis())
                .setUsesChronometer(false)
                .setProgress(0, 0, false)
                .setOngoing(false)
                .setTimeoutAfter(DONE_LINGER_MS)
                .setCategory(Notification.CATEGORY_STATUS);
        notify(context, builder);
        lastText = text;
        scheduleClear(context);
    }

    private static void cancel(Context context) {
        releaseTaskLock();
        synchronized (LOCK) {
            running = false;
            startedAt = 0L;
            lastText = "";
            lastPostAt = 0;
        }
        if (clearRunnable != null) {
            MAIN.removeCallbacks(clearRunnable);
            clearRunnable = null;
        }
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID);
        } catch (SecurityException ignored) {
            // 通知权限被撤销时无需清理。
        }
    }

    private static void scheduleClear(Context context) {
        final Context app = context.getApplicationContext();
        if (clearRunnable != null) MAIN.removeCallbacks(clearRunnable);
        clearRunnable = () -> {
            clearRunnable = null;
            try {
                NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID);
            } catch (SecurityException ignored) {
                // 同上。
            }
        };
        MAIN.postDelayed(clearRunnable, DONE_LINGER_MS);
    }

    private static Notification.Builder base(Context context, String text, boolean ongoing) {
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(context, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(0xff087555)
                .setContentTitle("DeepSeek Harness")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(content)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "任务进度", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("任务进行中的常驻进度与计时");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private static boolean canNotify(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled();
    }

    private static void notify(Context context, Notification.Builder builder) {
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build());
        } catch (SecurityException ignored) {
            // 权限撤销后静默放弃，不影响任务本身。
        }
    }

    private static void requestPromotion(Notification.Builder builder) {
        Bundle extras = new Bundle();
        extras.putBoolean(EXTRA_PROMOTED_ONGOING, true);
        builder.addExtras(extras);
        if (Build.VERSION.SDK_INT < 36) return;
        try {
            builder.getClass().getMethod("setRequestPromotedOngoing", boolean.class)
                    .invoke(builder, true);
        } catch (Throwable ignored) {
            // compileSdk 35 没有该符号；系统不支持时自动退化为普通常驻通知。
        }
    }

    private static void setShortCriticalText(Notification.Builder builder, String chip) {
        try {
            builder.getClass().getMethod("setShortCriticalText", String.class)
                    .invoke(builder, chip);
        } catch (Throwable ignored) {
            // API 36 才有；低版本由系统忽略。
        }
    }

    private static void acquireTaskLock(Context context) {
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null) return;
        synchronized (LOCK) {
            if (taskLock == null) {
                taskLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DSH::Task");
                taskLock.setReferenceCounted(false);
            }
            taskLock.acquire(WAKE_TIMEOUT_MS);
        }
    }

    private static void releaseTaskLock() {
        synchronized (LOCK) {
            if (taskLock != null && taskLock.isHeld()) taskLock.release();
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String format(long millis) {
        long seconds = Math.max(0, millis / 1000);
        if (seconds < 60) return seconds + "s";
        return (seconds / 60) + "m" + (seconds % 60) + "s";
    }
}
