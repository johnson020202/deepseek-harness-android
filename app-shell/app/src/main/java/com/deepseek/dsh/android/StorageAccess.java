package com.deepseek.dsh.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;

/** Optional direct access to shared files; AttachmentPicker does not depend on this grant. */
final class StorageAccess {
    static final int REQUEST = 44;
    private static final String SHORTCUT = "shared-storage";
    private final Activity activity;
    private final SharedPreferences prefs;
    private final StoragePromptPolicy prompts;
    private final Runnable schedule;
    private AlertDialog explanation;
    private boolean retry;

    StorageAccess(Activity activity, StoragePromptPolicy prompts, Runnable schedule, Bundle state) {
        this.activity = activity;
        this.prompts = prompts;
        this.schedule = schedule;
        prefs = activity.getSharedPreferences("storage_access", Activity.MODE_PRIVATE);
        if (state != null) {
            prompts.restore(state.getInt("prompt.owner"), state.getBoolean("prompt.notifications"));
            retry = state.getBoolean("storage.retry");
        } else accept(activity.getIntent());
        registerRetryShortcut();
    }

    void accept(Intent intent) {
        if (intent != null && Intent.ACTION_APPLICATION_PREFERENCES.equals(intent.getAction())) retry = true;
    }

    void save(Bundle out) {
        out.putInt("prompt.owner", prompts.owner);
        out.putBoolean("prompt.notifications", prompts.notificationChecked);
        out.putBoolean("storage.retry", retry || prompts.owner == StoragePromptPolicy.EXPLAIN);
    }

    private void registerRetryShortcut() {
        ShortcutManager manager = activity.getSystemService(ShortcutManager.class);
        try {
            if (manager == null) return;
            for (ShortcutInfo entry : manager.getDynamicShortcuts())
                if (SHORTCUT.equals(entry.getId())) return;
            ShortcutInfo shortcut = new ShortcutInfo.Builder(activity, SHORTCUT)
                    .setShortLabel("存储权限")
                    .setIcon(Icon.createWithResource(activity, R.mipmap.ic_launcher))
                    .setIntent(new Intent(activity, MainActivity.class)
                            .setAction(Intent.ACTION_APPLICATION_PREFERENCES))
                    .build();
            manager.addDynamicShortcuts(Collections.singletonList(shortcut));
        } catch (RuntimeException unavailable) {
            android.util.Log.w("StorageAccess", "Launcher shortcut unavailable", unavailable);
        }
    }

    private String[] missingLegacy() {
        ArrayList<String> missing = new ArrayList<>(2);
        for (String perm : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}) {
            if (activity.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm);
        }
        return missing.toArray(new String[0]);
    }

    private boolean granted() {
        return StoragePromptPolicy.usesSettings(Build.VERSION.SDK_INT)
                ? Environment.isExternalStorageManager() : missingLegacy().length == 0;
    }

    // Called only while resumed, focused and no other sheet owns the window.
    int next(boolean missingNotification) {
        boolean first = !prefs.getBoolean("explained", false);
        if ((retry || first) && granted()) {
            if (retry) message("共享存储权限已开启");
            retry = first = false;
            prefs.edit().putBoolean("explained", true).apply();
        }
        int next = prompts.next(first, retry, missingNotification);
        if (next == StoragePromptPolicy.EXPLAIN) {
            retry = false;
            explanation = new AlertDialog.Builder(activity)
                    .setTitle("允许访问共享文件？")
                    .setMessage("授权后，应用可以直接读取和修改共享存储中的文件。若只想添加附件，可以不授权，改用系统文件选择器。以后可长按桌面应用图标，点「存储权限」重试。")
                    .setPositiveButton("前往授权", (d, w) -> request())
                    .setNegativeButton("仅用选择器", (d, w) -> skip())
                    .setOnCancelListener(d -> skip())
                    .show();
        }
        return next;
    }

    private void skip() {
        prefs.edit().putBoolean("explained", true).apply();
        explanation = null;
        prompts.finish(StoragePromptPolicy.EXPLAIN);
        schedule.run();
    }

    private void request() {
        explanation = null;
        prefs.edit().putBoolean("explained", true).apply();
        prompts.waitForStorageResult();
        Uri app = Uri.fromParts("package", activity.getPackageName(), null);
        try {
            if (StoragePromptPolicy.usesSettings(Build.VERSION.SDK_INT)) {
                try {
                    activity.startActivityForResult(new Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app), REQUEST);
                } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                    activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQUEST);
                }
            } else {
                String[] missing = missingLegacy();
                if (missing.length == 0) { result(); return; }
                for (String perm : missing) {
                    if (prefs.getBoolean(perm, false) && !activity.shouldShowRequestPermissionRationale(perm)) {
                        activity.startActivityForResult(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app), REQUEST);
                        return;
                    }
                }
                activity.requestPermissions(missing, REQUEST);
                SharedPreferences.Editor edit = prefs.edit();
                for (String perm : missing) edit.putBoolean(perm, true);
                edit.apply();
            }
        } catch (RuntimeException unavailable) {
            prompts.finish(StoragePromptPolicy.STORAGE);
            message("无法打开授权界面，仍可用系统选择器添加附件");
            schedule.run();
        }
    }

    void result() {
        if (!prompts.finish(StoragePromptPolicy.STORAGE)) return;
        message(granted() ? "共享存储权限已开启" : "未开启共享存储权限，仍可用系统选择器添加附件");
        schedule.run();
    }

    void close() {
        if (explanation != null) explanation.dismiss();
    }

    private void message(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }
}
