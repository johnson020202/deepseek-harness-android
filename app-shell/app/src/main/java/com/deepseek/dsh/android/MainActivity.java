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
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 单 Activity WebView 壳：本地 DSH Web 服务 + 移动端适配注入。
 * 业务 UI 完全复用桌面版 renderer，壳只负责运行时、边缘安全区、文件选择、权限与生命周期。
 */
public final class MainActivity extends Activity {
    private static final String TAG = "DSHAndroid";
    private static final int REQ_FILE = 41;
    private static final int REQ_NOTIFICATIONS = 42;
    private static final int REQ_MEDIA = 43;

    private static final int LIGHT_STAGE_BG = Color.parseColor("#FAFBFD");
    private static final int DARK_STAGE_BG = Color.parseColor("#111216");
    private static final int BRAND_ACCENT = Color.parseColor("#4D6BFE");

    private WebView webView;
    private FrameLayout rootView;
    private LinearLayout splash;
    private LinearLayout errorCard;
    private int frameTopCss;
    private int frameBottomCss;
    private int frameLeftCss;
    private int frameRightCss;
    private ProgressBar progress;
    private TextView status;
    private TextView errorView;
    private Button retry;
    private Button copyError;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermissionRequest;
    private BroadcastReceiver stateReceiver;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pageLoaded;
    private boolean loading;
    private boolean backPending;
    private OnBackInvokedCallback backCallback;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            applyState();
            if (!pageLoaded) handler.postDelayed(this, 300);
        }
    };

    /** Convert physical Android WindowInsets pixels to WebView CSS pixels. */
    static int pxToCssPx(int px, float density) {
        if (px <= 0) return 0;
        if (density <= 0f) return px;
        return Math.max(0, (int) Math.ceil(px / density));
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();

        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(themeBackground(isNightMode()));
        webView = new WebView(this);
        configureWebView();
        webView.setVisibility(View.INVISIBLE);
        rootView.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        splash = buildSplash();
        rootView.addView(splash, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootView);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }

        // Edge-to-edge: bars stay transparent and the page consumes CSS-pixel
        // clearances via padding so glass chrome extends seamlessly behind the
        // status bar and gesture area without clipping interactive controls.
        ViewCompat.setOnApplyWindowInsetsListener(rootView, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets gestures = windowInsets.getInsets(
                    WindowInsetsCompat.Type.mandatorySystemGestures());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            float density = getResources().getDisplayMetrics().density;
            int bottomPx = ime.bottom > 0 ? 0 : Math.max(bars.bottom, gestures.bottom);

            frameTopCss = pxToCssPx(bars.top, density);
            frameBottomCss = pxToCssPx(bottomPx, density);
            frameLeftCss = pxToCssPx(bars.left, density);
            frameRightCss = pxToCssPx(bars.right, density);

            if (splash != null) {
                splash.setPadding(
                        dp(28) + bars.left,
                        dp(40) + bars.top,
                        dp(28) + bars.right,
                        dp(32) + bottomPx);
            }
            dispatchFrameInsets();
            return windowInsets;
        });

        requestNotificationPermission();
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

    private int themeBackground(boolean dark) {
        return dark ? DARK_STAGE_BG : LIGHT_STAGE_BG;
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

    /** Status/navigation icon polarity & container surface follow the active app palette. */
    private void applyBarAppearance(boolean dark) {
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(!dark);
        controller.setAppearanceLightNavigationBars(!dark);
        if (rootView != null) {
            rootView.setBackgroundColor(themeBackground(dark));
        }
    }

    private void dispatchFrameInsets() {
        if (webView == null) return;
        String js = "(function(){var r=document.documentElement;"
                + "r.style.setProperty('--dsh-frame-top-clearance','" + frameTopCss + "px');"
                + "r.style.setProperty('--dsh-frame-bottom-clearance','" + frameBottomCss + "px');"
                + "r.style.setProperty('--dsh-frame-left-clearance','" + frameLeftCss + "px');"
                + "r.style.setProperty('--dsh-frame-right-clearance','" + frameRightCss + "px');})();";
        webView.evaluateJavascript(js, null);
    }

    private LinearLayout buildSplash() {
        boolean night = isNightMode();
        int fgPrimary = night ? Color.parseColor("#F5F7FA") : Color.parseColor("#0F1115");
        int fgSecondary = night ? Color.parseColor("#9BA1AE") : Color.parseColor("#61666B");
        int cardFill = night ? Color.parseColor("#181A20") : Color.parseColor("#F3F5F9");
        int cardStroke = night ? Color.parseColor("#21FFFFFF") : Color.parseColor("#180F172A");
        int badgeFill = night ? Color.parseColor("#295E7BFF") : Color.parseColor("#1C4D6BFE");
        int badgeText = night ? Color.parseColor("#97B0FF") : BRAND_ACCENT;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(28), dp(64), dp(28), dp(40));
        box.setBackgroundColor(themeBackground(night));

        // Squircle App Mark
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        icon.setClipToOutline(true);
        icon.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(18));
            }
        });
        icon.setElevation(dp(4));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(64), dp(64));
        box.addView(icon, iconParams);

        TextView title = new TextView(this);
        title.setText("DeepSeek Harness");
        title.setTextSize(22);
        title.setLetterSpacing(-0.02f);
        title.setTextColor(fgPrimary);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleParams.topMargin = dp(18);
        box.addView(title, titleParams);

        TextView badge = new TextView(this);
        badge.setText("本地引擎 · Android");
        badge.setTextSize(12);
        badge.setTextColor(badgeText);
        badge.setPadding(dp(12), dp(4), dp(12), dp(4));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(badgeFill);
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeParams.topMargin = dp(8);
        box.addView(badge, badgeParams);

        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(ColorStateList.valueOf(BRAND_ACCENT));
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(dp(34), dp(34));
        progressParams.topMargin = dp(28);
        box.addView(progress, progressParams);

        status = new TextView(this);
        status.setText("正在准备本地运行时…");
        status.setTextSize(13.5f);
        status.setTextColor(fgSecondary);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.topMargin = dp(14);
        box.addView(status, statusParams);

        // Grounded diagnostic card (shown only on engine failure)
        errorCard = new LinearLayout(this);
        errorCard.setOrientation(LinearLayout.VERTICAL);
        errorCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(cardFill);
        cardBg.setStroke(Math.max(1, dp(1) / 2), cardStroke);
        cardBg.setCornerRadius(dp(16));
        errorCard.setBackground(cardBg);
        errorCard.setVisibility(View.GONE);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.topMargin = dp(18);

        TextView errorLabel = new TextView(this);
        errorLabel.setText("诊断日志");
        errorLabel.setTextSize(12);
        errorLabel.setTypeface(errorLabel.getTypeface(), android.graphics.Typeface.BOLD);
        errorLabel.setTextColor(night ? Color.parseColor("#F87171") : Color.parseColor("#DC2626"));
        errorCard.addView(errorLabel);

        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(168));
        scrollParams.topMargin = dp(6);
        errorView = new TextView(this);
        errorView.setTextSize(11.5f);
        errorView.setTextColor(fgSecondary);
        errorView.setTypeface(android.graphics.Typeface.MONOSPACE);
        scroll.addView(errorView);
        errorCard.addView(scroll, scrollParams);
        box.addView(errorCard, cardParams);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams actionRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionRowParams.topMargin = dp(18);

        retry = new Button(this);
        retry.setText("重新启动");
        retry.setAllCaps(false);
        retry.setTextSize(14.5f);
        retry.setTextColor(Color.WHITE);
        retry.setMinHeight(dp(48));
        retry.setPadding(dp(22), 0, dp(22), 0);
        GradientDrawable retryShape = new GradientDrawable();
        retryShape.setColor(BRAND_ACCENT);
        retryShape.setCornerRadius(dp(14));
        retry.setBackground(new RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), retryShape, null));
        retry.setStateListAnimator(null);
        retry.setVisibility(View.GONE);
        retry.setOnClickListener(view -> {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            resetSplash();
            EngineService.restart(this);
            handler.post(poll);
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        actionRow.addView(retry, retryParams);

        copyError = new Button(this);
        copyError.setText("复制日志");
        copyError.setAllCaps(false);
        copyError.setTextSize(14.5f);
        copyError.setTextColor(fgPrimary);
        copyError.setMinHeight(dp(48));
        copyError.setPadding(dp(18), 0, dp(18), 0);
        GradientDrawable copyShape = new GradientDrawable();
        copyShape.setColor(cardFill);
        copyShape.setStroke(Math.max(1, dp(1) / 2), cardStroke);
        copyShape.setCornerRadius(dp(14));
        copyError.setBackground(new RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#22888888")), copyShape, null));
        copyError.setStateListAnimator(null);
        copyError.setVisibility(View.GONE);
        copyError.setOnClickListener(view -> {
            ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("DSH Error", errorView.getText()));
                Toast.makeText(this, "诊断日志已复制", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        copyParams.leftMargin = dp(10);
        actionRow.addView(copyError, copyParams);

        box.addView(actionRow, actionRowParams);
        return box;
    }

    private void resetSplash() {
        pageLoaded = false;
        loading = false;
        splash.animate().cancel();
        splash.setAlpha(1f);
        splash.setVisibility(View.VISIBLE);
        progress.setVisibility(View.VISIBLE);
        status.setText("正在启动本地引擎…");
        status.setVisibility(View.VISIBLE);
        errorCard.setVisibility(View.GONE);
        errorView.setText("");
        retry.setVisibility(View.GONE);
        copyError.setVisibility(View.GONE);
        webView.setVisibility(View.INVISIBLE);
    }

    private void hideSplashSmoothly() {
        if (splash == null || splash.getVisibility() != View.VISIBLE) return;
        splash.animate()
                .alpha(0f)
                .setDuration(220)
                .withEndAction(() -> {
                    splash.setVisibility(View.GONE);
                    splash.setAlpha(1f);
                })
                .start();
    }

    private void applyState() {
        if (pageLoaded || loading) return;
        String url = EngineService.getUrl();
        if (url != null) {
            loading = true;
            pageLoaded = true;
            webView.loadUrl(url);
            webView.setVisibility(View.VISIBLE);
            return;
        }
        String error = EngineService.getError();
        if (error != null) {
            progress.setVisibility(View.GONE);
            status.setText("本地引擎启动失败，请重试或查看日志");
            errorView.setText(error);
            errorCard.setVisibility(View.VISIBLE);
            retry.setVisibility(View.VISIBLE);
            copyError.setVisibility(View.VISIBLE);
            return;
        }
        status.setText(EngineService.isStarting() ? "正在启动本地引擎…" : "正在准备本地运行时…");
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
                injectAssets();
                dispatchFrameInsets();
                handler.postDelayed(MainActivity.this::hideSplashSmoothly, 80);
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    Log.w(TAG, "main frame error: " + error.getDescription() + " " + request.getUrl());
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                                       FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                String type = "*/*";
                String[] accepts = params.getAcceptTypes();
                ArrayList<String> mimeTypes = new ArrayList<>();
                if (accepts != null) {
                    for (String accept : accepts) {
                        if (accept != null && accept.indexOf('/') > 0) mimeTypes.add(accept);
                    }
                }
                if (!mimeTypes.isEmpty()) {
                    type = mimeTypes.get(0);
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toArray(new String[0]));
                }
                intent.setType(type);
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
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
                } else {
                    pendingPermissionRequest = request;
                    requestPermissions(needed.toArray(new String[0]), REQ_MEDIA);
                }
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
        String script = "(function(){var id='dsh-css-'+" + JSONObject.quote(name) + ";"
                + "if(document.getElementById(id))return;"
                + "var s=document.createElement('style');"
                + "s.id=id;s.setAttribute('data-dsh-mobile','1');s.textContent="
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

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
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

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                results = new Uri[clip.getItemCount()];
                for (int i = 0; i < clip.getItemCount(); i++) {
                    results[i] = clip.getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(results);
        fileCallback = null;
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_MEDIA || pendingPermissionRequest == null) return;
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
     * Let the page consume Back first: menus/dialogs, left drawer, right sidebar,
     * full-page plugin/workspace views, then settings panels. Only an unconsumed
     * Back backgrounds the app.
     */
    private void handleBack() {
        if (backPending) return;
        if (webView == null || !pageLoaded) {
            moveTaskToBack(true);
            return;
        }
        backPending = true;
        Runnable releaseGuard = () -> backPending = false;
        handler.postDelayed(releaseGuard, 700);
        webView.evaluateJavascript(
                "(function(){try{return window.__dshAndroidBack?window.__dshAndroidBack():'0';}"
                        + "catch(e){return '0';}})()",
                value -> {
                    handler.removeCallbacks(releaseGuard);
                    backPending = false;
                    boolean handled = value != null
                            && value.replace("\"", "").trim().equals("1");
                    if (handled) return;
                    if (webView != null && webView.canGoBack()) webView.goBack();
                    else moveTaskToBack(true);
                });
    }

    @Override protected void onDestroy() {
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
        if (webView != null) {
            webView.stopLoading();
            webView.destroy();
        }
        super.onDestroy();
    }

    private final class NativeBridge {
        @JavascriptInterface public String version() { return BuildConfig.VERSION_NAME; }
        @JavascriptInterface public boolean isAndroid() { return true; }

        /** 主题桥：状态栏/导航栏图标与原生底板跟随页面实际调色板。 */
        @JavascriptInterface public void setDarkMode(boolean dark) {
            runOnUiThread(() -> applyBarAppearance(dark));
        }

        /** 轻触觉反馈桥：供抽屉切换、实时动态开关与交付按钮使用。 */
        @JavascriptInterface public void haptic(String kind) {
            runOnUiThread(() -> {
                if (rootView == null) return;
                int code = HapticFeedbackConstants.CLOCK_TICK;
                if ("confirm".equals(kind) && Build.VERSION.SDK_INT >= 30) {
                    code = HapticFeedbackConstants.CONFIRM;
                } else if ("click".equals(kind)) {
                    code = HapticFeedbackConstants.CONTEXT_CLICK;
                }
                rootView.performHapticFeedback(code);
            });
        }

        /** 实时动态开关状态（SharedPreferences，跨重启保留）。 */
        @JavascriptInterface public boolean liveUpdatesEnabled() {
            return LiveUpdates.isEnabled(MainActivity.this);
        }

        @JavascriptInterface public void setLiveUpdates(boolean enabled) {
            runOnUiThread(() -> LiveUpdates.setEnabled(MainActivity.this, enabled));
        }

        /** live-bridge 上报的任务事件；只接受纯 JSON，解析失败即忽略。 */
        @JavascriptInterface public void liveActivity(String json) {
            LiveUpdates.onActivity(MainActivity.this, json);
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
