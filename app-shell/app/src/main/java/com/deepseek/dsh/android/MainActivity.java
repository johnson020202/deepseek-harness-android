package com.deepseek.dsh.android;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.MimeTypeMap;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.core.content.FileProvider;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 单 Activity WebView 壳：本地 DSH Web 服务 + 移动端适配注入。
 * 业务 UI 完全复用桌面版 renderer，壳只负责运行时、文件选择、权限与生命周期。
 */
public final class MainActivity extends Activity {
    private static final String TAG = "DSHAndroid";
    // Main-thread only. Neither the socket nor the bridge may bring an Activity forward.
    private static java.lang.ref.WeakReference<MainActivity> foreground =
            new java.lang.ref.WeakReference<>(null);
    static MainActivity foregroundActivity() {
        MainActivity activity = foreground.get();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed()
                ? activity : null;
    }
    private static final int REQ_FILE = 41;
    private static final int REQ_NOTIFICATIONS = 42;
    private static final int REQ_MEDIA = 43;

    private WebView webView;
    private FrameLayout rootView;
    private BootScreen splash;
    private boolean previewAfterSettings;
    private AppUpdates updates;
    private int frameTop;
    private int frameBottom;
    private int frameLeft;
    private int frameRight;
    private ValueCallback<Uri[]> fileCallback;
    private final SessionMedia sessionMedia = new SessionMedia(this);
    private PermissionRequest pendingPermissionRequest;
    private final StoragePromptPolicy prompts = new StoragePromptPolicy();
    private StorageAccess storageAccess;
    private boolean resumed;
    private BroadcastReceiver stateReceiver;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pageLoaded;
    private boolean loading;
    private boolean backPending;
    private OnBackInvokedCallback backCallback;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            applyState();
            if (!pageLoaded && !splash.failed()) handler.postDelayed(this, 300);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();

        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(themeBackground());
        webView = new WebView(this);
        configureWebView();
        webView.setVisibility(View.INVISIBLE);
        rootView.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        updates = new AppUpdates(this);
        splash = new BootScreen(this, () -> {
            handler.removeCallbacks(poll);
            pageLoaded = loading = false;
            webView.stopLoading();
            webView.setVisibility(View.INVISIBLE);
            EngineService.restart(this);
            handler.post(poll);
        });
        rootView.addView(splash, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootView);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }

        // The window paints edge-to-edge. Keep even web portals, fixed headers
        // and plugin iframes inside the top/side cutouts; CSS owns the bottom.
        applyBarAppearance(true);
        ViewCompat.setOnApplyWindowInsetsListener(rootView, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            // Gesture navigation reports navigationBars.bottom = 0; the handle
            // area lives in mandatorySystemGestures, so take the larger one.
            Insets gestures = windowInsets.getInsets(
                    WindowInsetsCompat.Type.mandatorySystemGestures());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            frameTop = bars.top;
            frameLeft = bars.left;
            frameRight = bars.right;
            // adjustResize already excludes the keyboard; keeping the gesture
            // inset then would leave an extra gap above the keyboard.
            frameBottom = ime.bottom > 0 ? 0 : Math.max(bars.bottom, gestures.bottom);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) webView.getLayoutParams();
            if (lp.topMargin != frameTop || lp.leftMargin != frameLeft || lp.rightMargin != frameRight) {
                lp.setMargins(frameLeft, frameTop, frameRight, 0);
                webView.setLayoutParams(lp);
            }
            splash.setPadding(frameLeft, frameTop, frameRight, frameBottom);
            dispatchFrameInsets();
            return windowInsets;
        });

        storageAccess = new StorageAccess(this, prompts, this::schedulePermissions, savedInstanceState);
        stateReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                applyState();
            }
        };
        IntentFilter filter = new IntentFilter(EngineService.ACTION_STATE);
        ContextCompat.registerReceiver(this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);

        ContextCompat.startForegroundService(this, new Intent(this, EngineService.class));
        handler.post(poll);
    }

    private boolean isNightMode() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private int themeBackground() {
        return isNightMode() ? Color.parseColor("#151517") : Color.WHITE;
    }

    private void configureWindow() {
        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 28) {
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
            WindowManager.LayoutParams attributes = window.getAttributes();
            attributes.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attributes);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        applyBarAppearance(isNightMode());
    }

    /** Status/navigation icon polarity follows the app palette, not the system. */
    private void applyBarAppearance(boolean dark) {
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(!dark);
        controller.setAppearanceLightNavigationBars(!dark);
    }

    private void dispatchFrameInsets() {
        if (webView == null) return;
        // Android reports physical pixels. At initial-scale=1 WebView lays out in CSS pixels.
        String js = "(function(){var s=document.documentElement.style,d=window.devicePixelRatio||1;"
                + "s.setProperty('--dsh-frame-top-clearance','0px');"
                + "s.setProperty('--dsh-frame-bottom-clearance',(" + frameBottom + "/d)+'px');"
                + "s.setProperty('--dsh-frame-left-clearance','0px');"
                + "s.setProperty('--dsh-frame-right-clearance','0px');})();";
        webView.evaluateJavascript(js, null);
    }

    private void applyState() {
        if (pageLoaded || loading) return;
        String url = EngineService.getUrl();
        if (url != null) {
            loading = true;
            pageLoaded = true;
            splash.advance(3);
            webView.loadUrl(url);
            webView.setVisibility(View.VISIBLE);
            return;
        }
        String error = EngineService.getError();
        if (error != null) {
            splash.fail(error);
            return;
        }
        if (EngineService.isPrepared()) splash.advance(2);
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setLoadWithOverviewMode(false);
        settings.setUseWideViewPort(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        if (Build.VERSION.SDK_INT >= 33) {
            settings.setAlgorithmicDarkeningAllowed(false);
        }
        webView.setBackgroundColor(Color.TRANSPARENT);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        webView.addJavascriptInterface(new NativeBridge(), "DSHNative");
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) ->
                openExternal(url));
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (sessionMedia.navigate(view, request, EngineService.getUrl())) return true;
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if (scheme == null) return false;
                if (scheme.equals("http") || scheme.equals("https")) {
                    String host = uri.getHost();
                    if ("127.0.0.1".equals(host) || "localhost".equals(host)) return false;
                    openExternal(uri);
                    return true;
                }
                if (scheme.equals("mailto") || scheme.equals("tel")) {
                    openExternal(uri);
                    return true;
                }
                return !scheme.equals("about") && !scheme.equals("data") && !scheme.equals("blob");
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (splash.failed() || !pageLoaded) return;
                splash.advance(4);
                splash.setVisibility(View.GONE);
                applyBarAppearance(isNightMode());
                injectAssets();
                dispatchFrameInsets();
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    Log.w(TAG, "main frame error: " + error.getErrorCode());
                    if (splash.getVisibility() == View.VISIBLE && pageLoaded)
                        splash.fail("工作区连接失败 · " + error.getErrorCode());
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                       FileChooserParams params) {
                if (fileCallback != null) {
                    callback.onReceiveValue(null);
                    return true;
                }
                fileCallback = callback;
                Intent intent = AttachmentPicker.chooser(params.getAcceptTypes(),
                        params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_FILE);
                    return true;
                } catch (Exception exception) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }

            @Override public void onPermissionRequest(PermissionRequest request) {
                List<String> needed = new ArrayList<>();
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                        needed.add(Manifest.permission.RECORD_AUDIO);
                    } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) {
                        needed.add(Manifest.permission.CAMERA);
                    }
                }
                boolean allGranted = true;
                for (String permission : needed) {
                    if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                        allGranted = false;
                        break;
                    }
                }
                if (allGranted || needed.isEmpty()) {
                    request.grant(request.getResources());
                } else if (!resumed || !hasWindowFocus() || sourceGuide != null || !prompts.beginMedia()) {
                    request.deny();
                } else {
                    pendingPermissionRequest = request;
                    requestPermissions(needed.toArray(new String[0]), REQ_MEDIA);
                }
            }

            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                // The Android permission sheet still owns its slot until its own result.
                if (pendingPermissionRequest == request) pendingPermissionRequest = null;
            }

            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                Log.d(TAG, message.message() + " @" + message.sourceId() + ":" + message.lineNumber());
                return true;
            }
        });
    }

    private void injectAssets() {
        injectCss("mobile.css");
        injectCss("mobile-glass.css");
        injectCss("mobile-extra.css");
        injectJs("mobile.js");
        injectJs("mobile-extra.js");
        injectCss("mobile-media.css");
        injectJs("mobile-media.js");
        String viewport = "(function(){"
                + "var m=document.querySelector('meta[name=\"viewport\"]');"
                + "if(m)m.setAttribute('content','width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover');"
                + "document.documentElement.classList.add('dsh-android');"
                + "var n=0;var t=setInterval(function(){"
                + "var bs=document.querySelectorAll('button');"
                + "for(var i=0;i<bs.length;i++){var x=(bs[i].textContent||'').trim();"
                + "if(x==='Continue'||x==='继续'||x==='继续使用'||x==='Got it'||x==='我知道了'){bs[i].click();clearInterval(t);return;}}"
                + "if(++n>40)clearInterval(t);},500);"
                + "})();";
        webView.evaluateJavascript(viewport, null);
    }

    private void injectCss(String name) {
        String content = readAsset(name);
        if (content == null) return;
        String script = "(function(){var s=document.createElement('style');"
                + "s.setAttribute('data-dsh-mobile','1');s.textContent="
                + JSONObject.quote(content) + ";document.head.appendChild(s);})();";
        webView.evaluateJavascript(script, null);
    }

    private void injectJs(String name) {
        String content = readAsset(name);
        if (content != null) webView.evaluateJavascript(content, null);
    }

    private String readAsset(String name) {
        try (InputStream input = getAssets().open(name)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception exception) {
            Log.w(TAG, "asset missing: " + name);
            return null;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        schedulePermissions();
        foreground = new java.lang.ref.WeakReference<>(this);
        refreshLiveToggle();
        if (updates != null) {
            updates.resumeInstall();
            updates.checkOnStartup();
        }
        if (previewAfterSettings) {
            previewAfterSettings = false;
            LiveUpdates.preview(getApplicationContext());
        } else {
            LiveUpdates.refreshRunning(getApplicationContext());
        }
    }

    private android.app.AlertDialog sourceGuide;

    // The socket cannot launch Settings directly. A tap opens only this app's source settings.
    void showInstallSourceGuide(java.util.concurrent.CompletableFuture<String> result) {
        if (!hasWindowFocus() || sourceGuide != null || prompts.owner != 0) throw new IllegalStateException("permission_guide_busy");
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("允许安装所选 APK")
                .setMessage("系统尚未允许此应用安装未知来源的应用。可以前往设置授权，返回后重新发起安装；本次不会自动继续。")
                .setNegativeButton("取消", (d, w) -> result.complete("cancelled"))
                .setPositiveButton("打开设置", (d, w) -> {
                    if (result.isDone() || foregroundActivity() != this) return;
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.fromParts("package", getPackageName(), null)));
                        result.complete("settings_opened");
                    } catch (RuntimeException e) { result.completeExceptionally(e); }
                }).create();
        sourceGuide = dialog;
        dialog.setOnDismissListener(d -> {
            if (sourceGuide == dialog) sourceGuide = null;
            result.complete("cancelled");
        });
        result.whenComplete((v, e) -> runOnUiThread(() -> {
            if (sourceGuide == dialog) dialog.dismiss();
        }));
        if (!result.isDone()) {
            dialog.show();
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        if (sourceGuide != null) sourceGuide.dismiss();
        if (foreground.get() == this) foreground.clear();
        ApkBridge.paused(this);
        super.onPause();
    }

    private void refreshLiveToggle() {
        if (pageLoaded && webView != null && !isDestroyed()) {
            webView.evaluateJavascript("window.__dshRefreshLive && window.__dshRefreshLive()", null);
        }
    }

    private void changeLiveUpdates(boolean enabled) {
        LiveUpdates.setEnabled(this, enabled);
        refreshLiveToggle();
        if (!enabled || !hasWindowFocus() || prompts.owner != 0) return;

        String state = LiveUpdates.state(this);
        if ("live".equals(state) || ("standard".equals(state) && Build.VERSION.SDK_INT < 36)) {
            LiveUpdates.preview(getApplicationContext());
            return;
        }
        previewAfterSettings = true;
        // Only a deliberate enable action may open Settings. Never set a system permission.
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        if ("channelBlocked".equals(state)) {
            settings.setAction(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, LiveUpdates.CHANNEL_ID);
        } else if ("standard".equals(state)) {
            // Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, API 36.
            settings.setAction("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS");
        }
        try {
            startActivity(settings);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            } catch (android.content.ActivityNotFoundException | SecurityException ignored) {
                previewAfterSettings = false;
                LiveUpdates.preview(getApplicationContext());
                Toast.makeText(this, "请在系统设置中查看应用通知权限", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        storageAccess.accept(intent);
        schedulePermissions();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        storageAccess.save(out);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && storageAccess != null) schedulePermissions();
    }

    private void schedulePermissions() {
        handler.post(() -> {
            if (!resumed || !hasWindowFocus() || isFinishing() || isDestroyed()
                    || sourceGuide != null || prompts.owner != 0) return;
            boolean missing = Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
            if (storageAccess.next(missing) == StoragePromptPolicy.NOTIFY)
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        });
    }

    private void openExternal(String url) {
        try {
            openExternal(Uri.parse(url));
        } catch (Exception exception) {
            Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show();
        }
    }

    private void openExternal(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception exception) {
            Toast.makeText(this, "没有可处理此链接的应用", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == StorageAccess.REQUEST) { storageAccess.result(); return; }
        if (ApkBridge.pickerResult(this, requestCode, resultCode, data)) return;
        if (sessionMedia.result(webView, requestCode, resultCode, data, EngineService.getUrl())) return;
        if (requestCode != REQ_FILE || fileCallback == null) return;
        ValueCallback<Uri[]> callback = fileCallback;
        if (resultCode != RESULT_OK || data == null) {
            fileCallback = null;
            callback.onReceiveValue(null);
            return;
        }
        Toast.makeText(this, "正在读取附件…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                Uri[] files = AttachmentPicker.prepare(getApplicationContext(), data);
                runOnUiThread(() -> finishSelection(callback, files, null));
            } catch (Exception error) {
                String message = error instanceof AttachmentPicker.TooLarge
                        ? "所选文件合计超过 256 MB，请分批选择"
                        : "无法读取附件，请重新选择本地文件或换用 JPG、PNG 图片";
                runOnUiThread(() -> finishSelection(callback, null, message));
            }
        }, "dsh-attachments").start();
    }

    private void finishSelection(ValueCallback<Uri[]> callback, Uri[] files, String message) {
        if (fileCallback != callback) return;
        fileCallback = null;
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        callback.onReceiveValue(files);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == StorageAccess.REQUEST) { storageAccess.result(); return; }
        if (requestCode == REQ_NOTIFICATIONS) {
            prompts.finish(StoragePromptPolicy.NOTIFY);
            refreshLiveToggle();
            schedulePermissions();
            return;
        }
        if (requestCode != REQ_MEDIA || !prompts.finish(StoragePromptPolicy.MEDIA)) return;
        schedulePermissions();
        if (pendingPermissionRequest == null) return;
        boolean granted = grantResults.length > 0;
        for (int result : grantResults) if (result != PackageManager.PERMISSION_GRANTED) granted = false;
        if (granted) pendingPermissionRequest.grant(pendingPermissionRequest.getResources());
        else pendingPermissionRequest.deny();
        pendingPermissionRequest = null;
    }

    /**
     * Share a workspace deliverable through Android's viewer/share sheet.
     * Only files below files/workspace are exposed; anything else (home,
     * credentials, caches outside the share dir) is rejected.
     */
    private void openWorkspacePath(String path) {
        if (path == null || path.trim().isEmpty()) {
            Toast.makeText(this, "没有可打开的文件路径", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            File root = new File(getFilesDir(), "workspace").getCanonicalFile();
            File target = new File(path).getCanonicalFile();
            String rootPath = root.getPath();
            if (!target.getPath().equals(rootPath)
                    && !target.getPath().startsWith(rootPath + File.separator)) {
                Toast.makeText(this, "仅支持分享工作区内的文件", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!target.exists()) {
                Toast.makeText(this, "文件不存在", Toast.LENGTH_SHORT).show();
                return;
            }
            File share = target.isDirectory() ? zipWorkspaceDirectory(target) : target;
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".shared", share);
            String mime = mimeTypeOf(share);
            Intent view = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
            if (view.resolveActivity(getPackageManager()) != null) {
                startActivity(view);
            } else {
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, "打开或分享"));
            }
        } catch (Exception error) {
            Log.w(TAG, "open workspace path failed: " + path, error);
            Toast.makeText(this, "打开失败：" + error.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private File zipWorkspaceDirectory(File directory) throws Exception {
        File shareDir = new File(getCacheDir(), "share");
        if (!shareDir.isDirectory() && !shareDir.mkdirs()) {
            throw new IllegalStateException("无法创建分享目录");
        }
        String base = directory.getName();
        if (base == null || base.isEmpty()) base = "workspace";
        File zip = new File(shareDir, base + "-" + System.currentTimeMillis() + ".zip");
        File root = new File(getFilesDir(), "workspace").getCanonicalFile();
        String rootPath = root.getPath();
        try (ZipOutputStream output = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(zip)))) {
            zipTree(directory, base, rootPath, output, new int[]{0});
        }
        return zip;
    }

    private void zipTree(File file, String entryName, String rootPath,
                         ZipOutputStream output, int[] count) throws Exception {
        if (++count[0] > 20000) throw new IllegalStateException("目录文件过多");
        String canonical = file.getCanonicalPath();
        if (!canonical.equals(rootPath) && !canonical.startsWith(rootPath + File.separator)) {
            throw new IllegalStateException("目录包含工作区之外的链接");
        }
        if (file.isDirectory()) {
            String dirEntry = entryName.endsWith("/") ? entryName : entryName + "/";
            output.putNextEntry(new ZipEntry(dirEntry));
            output.closeEntry();
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    zipTree(child, dirEntry + child.getName(), rootPath, output, count);
                }
            }
            return;
        }
        output.putNextEntry(new ZipEntry(entryName));
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
        }
        output.closeEntry();
    }

    private static String mimeTypeOf(File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        String extension = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.US) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (mime != null) return mime;
        return file.isDirectory() ? "application/zip" : "application/octet-stream";
    }

    @Override public void onBackPressed() {
        handleBack();
    }

    /**
     * Let the page consume Back first: menus/dialogs, then the sidebar drawer,
     * then settings/plugin panels. Only an unconsumed Back backgrounds the app,
     * so closing the mobile drawer returns to the current conversation.
     */
    private void handleBack() {
        if (backPending) return;
        if (webView == null || !pageLoaded) {
            moveTaskToBack(true);
            return;
        }
        backPending = true;
        handler.postDelayed(() -> backPending = false, 700);
        webView.evaluateJavascript(
                "(function(){try{return window.__dshAndroidBack?window.__dshAndroidBack():'0';}"
                        + "catch(e){return '0';}})()",
                value -> {
                    boolean handled = value != null
                            && value.replace("\"", "").trim().equals("1");
                    backPending = false;
                    if (handled) return;
                    if (webView != null && webView.canGoBack()) webView.goBack();
                    else moveTaskToBack(true);
                });
    }

    @Override protected void onDestroy() {
        if (storageAccess != null) storageAccess.close();
        ApkBridge.destroyed(this);
        if (updates != null) updates.close();
        handler.removeCallbacksAndMessages(null);
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        if (stateReceiver != null) {
            try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
        }
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        sessionMedia.close();
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
        }
        super.onDestroy();
    }

    private final class NativeBridge {
        @JavascriptInterface public String version() { return BuildConfig.VERSION_NAME; }
        @JavascriptInterface public boolean isAndroid() { return true; }

        @JavascriptInterface public void checkForUpdates() {
            runOnUiThread(() -> {
                if (!hasWindowFocus() || isDestroyed() || webView == null) return;
                String engine = EngineService.getUrl(), page = webView.getUrl();
                if (engine == null || page == null) return;
                Uri origin = Uri.parse(engine), current = Uri.parse(page);
                if ("http".equals(current.getScheme()) && origin.getAuthority() != null
                        && origin.getAuthority().equals(current.getAuthority())) updates.check();
            });
        }

        /** 主题桥：状态栏/导航栏图标跟随页面实际调色板。 */
        @JavascriptInterface public void setDarkMode(boolean dark) {
            runOnUiThread(() -> {
                rootView.setBackgroundColor(dark ? 0xff151517 : Color.WHITE);
                applyBarAppearance(dark);
            });
        }

        /** 实时动态开关状态（SharedPreferences，跨重启保留）。 */
        @JavascriptInterface public String liveUpdatesState() {
            return LiveUpdates.state(MainActivity.this);
        }

        @JavascriptInterface public void setLiveUpdates(boolean enabled) {
            runOnUiThread(() -> changeLiveUpdates(enabled));
        }

        /** live-bridge 上报的任务事件；只接受纯 JSON，解析失败即忽略。 */
        @JavascriptInterface public void liveActivity(String json) {
            // Serialize task updates with switch-off and delayed cancellation.
            runOnUiThread(() -> LiveUpdates.onBrowser(getApplicationContext(), json));
        }

        @JavascriptInterface public void share(String text) {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType("text/plain");
                intent.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(intent, "分享"));
            });
        }

        @JavascriptInterface public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (manager != null) manager.setPrimaryClip(ClipData.newPlainText("DeepSeek Harness", text));
                Toast.makeText(MainActivity.this, "已复制", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface public void openExternal(String url) {
            runOnUiThread(() -> MainActivity.this.openExternal(url));
        }

        /**
         * Android has no desktop host, so the Web UI's native-open path is
         * unavailable. Hand the workspace file to a system viewer or the share
         * sheet instead; directories are zipped on the fly.
         */
        @JavascriptInterface public void openPath(String path) {
            runOnUiThread(() -> MainActivity.this.openWorkspacePath(path));
        }

        @JavascriptInterface public void toast(String text) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, text, Toast.LENGTH_SHORT).show());
        }
    }
}
