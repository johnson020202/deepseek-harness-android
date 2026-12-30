package com.deepseek.dsh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native-only updater. Startup never requests credentials, downloads or installs. */
final class AppUpdates {
    private final Activity activity;
    private final UpdateAccess access;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AlertDialog dialog;
    private UpdateFeed pending;
    private volatile int generation;

    AppUpdates(Activity activity) {
        this.activity = activity;
        access = new UpdateAccess(activity);
    }

    private AlertDialog.Builder box(String title, String message) {
        if (dialog != null) dialog.dismiss();
        return new AlertDialog.Builder(activity).setTitle(title).setMessage(message);
    }

    private void ui(int job, Runnable action) {
        activity.runOnUiThread(() -> {
            if (job == generation && !activity.isDestroyed() && !activity.isFinishing()) action.run();
        });
    }

    static boolean due(long last, long now) {
        return last == 0 || (now >= last && now - last >= 86_400_000L);
    }

    private static synchronized boolean claimCheck(SharedPreferences prefs) {
        long now = System.currentTimeMillis();
        return due(prefs.getLong("checked", 0), now)
                && prefs.edit().putLong("checked", now).commit();
    }

    /** Call on the main thread when the startup Activity is visible. */
    void checkOnStartup() {
        if (generation != 0 || activity.isFinishing() || activity.isDestroyed()) return;
        int job = ++generation;
        SharedPreferences prefs = activity.getSharedPreferences("anonymous-updates", Activity.MODE_PRIVATE);
        worker.execute(() -> {
            try {
                if (!claimCheck(prefs)) return;
                UpdateFeed next = UpdateFeed.latest(null, BuildConfig.VERSION_CODE);
                if (next != null) ui(job, () -> {
                    long now = System.currentTimeMillis();
                    if (!activity.hasWindowFocus() || !due(prefs.getLong("offered", 0), now)) return;
                    offer(next, null);
                    prefs.edit().putLong("offered", now).apply();
                });
            } catch (Exception ignored) {
                // A startup probe must not interrupt work; the manual check remains available.
            }
        });
    }

    void check() {
        if (dialog != null && dialog.isShowing()) return;
        query(null, false);
    }

    private void query(String supplied, boolean legacy) {
        int job = ++generation;
        dialog = box("检查更新", "正在检查设计分支…").setOnCancelListener(d -> generation++).show();
        worker.execute(() -> {
            String token = legacy && supplied == null ? access.read() : supplied;
            if (legacy && token == null) { ui(job, () -> authorize(false)); return; }
            try {
                UpdateFeed next = UpdateFeed.latest(token, BuildConfig.VERSION_CODE);
                if (supplied != null) access.save(token);
                ui(job, () -> offer(next, token));
            } catch (UpdateFeed.AuthRequired e) {
                if (legacy) ui(job, () -> authorize(true));
                else ui(job, () -> failure("公开更新源暂不可用。"));
            } catch (Exception e) {
                ui(job, () -> failure("检查失败，请检查网络和 GitHub 访问权限。"));
            }
        });
    }

    private void authorize(boolean denied) {
        EditText field = new EditText(activity);
        field.setHint("github_pat_…");
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setSaveEnabled(false);
        dialog = box("连接私有更新源", (denied ? "访问被拒绝，请检查授权或稍后再试。\n" : "")
                + "仅选择 deepseek-harness-android 仓库，授予 Contents 只读权限。"
                + "验证后用本机密钥加密保存。请勿输入账户密码或写入令牌。")
                .setView(field).setPositiveButton("检查更新", null)
                .setNegativeButton("取消", null)
                .setNeutralButton("创建令牌", (d, which) -> open(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/settings/personal-access-tokens/new?name=DSH-Updates&contents=read"))))
                .create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String token = field.getText().toString().trim();
            if (!token.matches("github_pat_[A-Za-z0-9_]{20,240}")) {
                field.setError("请使用细粒度只读令牌");
                return;
            }
            field.setText("");
            query(token, true);
        });
    }

    private void offer(UpdateFeed next, String token) {
        AlertDialog.Builder b = box(next == null ? "已是最新版本" : "发现新版本",
                "当前：" + BuildConfig.VERSION_NAME + (next == null ? "" :
                "\n新版本号：" + next.code + " · 完整包 " + (next.size >> 20) + " MiB\n"
                        + "安装将中断正在运行的任务，请先保存工作。"));
        if (token != null) b.setNeutralButton("移除授权", (d, which) -> access.forget());
        else if (next == null) b.setNeutralButton("旧 Quiet 通道", (d, which) -> query(null, true));
        if (next == null) b.setPositiveButton("完成", null);
        else b.setNegativeButton("稍后", null)
                .setPositiveButton("下载并更新", (d, which) -> fetch(next, token, false));
        dialog = b.show();
    }

    private void fetch(UpdateFeed next, String token, boolean cachedOnly) {
        int job = ++generation;
        dialog = box("下载更新", "正在验证更新包…").setCancelable(false)
                .setNegativeButton("取消", (d, which) -> generation++).show();
        worker.execute(() -> {
            File file = new File(activity.getCacheDir(), "quiet-update.apk");
            try {
                if (!next.matches(file)) {
                    if (cachedOnly) { ui(job, () -> failure("缓存的更新包未通过校验，请重新检查更新。")); return; }
                    next.download(token, file, percent -> {
                        if (job != generation) throw new java.util.concurrent.CancellationException();
                        ui(job, () -> dialog.setMessage(percent < 100 ? "正在下载  " + percent + "%" : "校验签名…"));
                    });
                }
                if (!next.matches(file) || !compatible(file, next.code)) {
                    file.delete();
                    ui(job, () -> failure("文件校验、应用签名或版本号不匹配，已停止安装。"));
                    return;
                }
                ui(job, () -> install(next, file));
            } catch (Exception e) {
                ui(job, () -> failure("更新包下载或验证失败，请重新检查更新。"));
            }
        });
    }

    @SuppressWarnings("deprecation")
    private boolean compatible(File file, int expected) throws Exception {
        PackageManager pm = activity.getPackageManager();
        PackageInfo current = pm.getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES);
        PackageInfo apk = pm.getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_SIGNATURES);
        return apk != null && current.packageName.equals(apk.packageName)
                && apk.versionCode == expected && apk.versionCode > current.versionCode
                && current.signatures != null && current.signatures.length > 0
                && Arrays.equals(current.signatures, apk.signatures);
    }

    private void install(UpdateFeed next, File file) {
        dialog.dismiss();
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            dialog = box("允许安装更新", "请在系统设置中允许此应用安装更新，返回后会再次校验安装包。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开设置", (d, which) -> {
                        pending = next;
                        open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName())));
                    }).show();
            return;
        }
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".shared", file);
        open(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    void resumeInstall() {
        UpdateFeed next = pending;
        pending = null;
        if (next != null && activity.getPackageManager().canRequestPackageInstalls()) fetch(next, null, true);
    }

    private void open(Intent intent) {
        try { activity.startActivity(intent); }
        catch (RuntimeException e) {
            pending = null;
            Toast.makeText(activity, "系统未能打开该页面", Toast.LENGTH_LONG).show();
        }
    }

    private void failure(String message) {
        dialog = box("更新未完成", message).setNegativeButton("关闭", null)
                .setNeutralButton("旧 Quiet 通道", (d, which) -> query(null, true))
                .setPositiveButton("重试", (d, which) -> query(null, false)).show();
    }

    void close() {
        generation++;
        if (dialog != null) dialog.dismiss();
        worker.shutdownNow();
    }
}
