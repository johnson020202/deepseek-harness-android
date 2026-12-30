package com.deepseek.dsh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.util.Locale;

/** No JavascriptInterface for filesystem access. Only main-frame taps on the engine origin are handled. */
final class SessionMedia {
    private static final int PICK = 8141;
    private final Activity activity;
    private String ticket;
    private AlertDialog dialog;
    private boolean closed;

    SessionMedia(Activity activity) { this.activity = activity; }
    private String label(String zh, String en) {
        return "zh".equals(Locale.getDefault().getLanguage()) ? zh : en;
    }
    private File root() { return new File(activity.getFilesDir(), "workspace"); }
    private boolean local(WebView view, String engineUrl) {
        if (view.getUrl() == null || engineUrl == null) return false;
        Uri page = Uri.parse(view.getUrl()), engine = Uri.parse(engineUrl);
        return "http".equals(page.getScheme()) && ("127.0.0.1".equals(page.getHost()) || "localhost".equals(page.getHost()))
            && page.getEncodedAuthority().equals(engine.getEncodedAuthority());
    }
    boolean navigate(WebView view, WebResourceRequest request, String engineUrl) {
        Uri uri = request.getUrl();
        if (!"dsh-media".equals(uri.getScheme())) return false;
        if (closed || !request.isForMainFrame() || !request.hasGesture() || !local(view, engineUrl)) return true;
        if ("import".equals(uri.getHost())) {
            String id = uri.getQueryParameter("id");
            if (ticket != null || id == null || !id.matches("[a-z0-9-]{1,64}")) return true;
            ticket = id;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*","video/*"});
            try { activity.startActivityForResult(pick, PICK); }
            catch (RuntimeException e) { finish(view, id, null, true, engineUrl); }
        } else if ("preview".equals(uri.getHost()) && dialog == null) preview(uri.getQueryParameter("path"));
        return true;
    }
    boolean result(WebView view, int code, int result, Intent data, String engineUrl) {
        if (code != PICK) return false;
        String id = ticket;
        if (id == null) return true;
        if (result != Activity.RESULT_OK) { finish(view, id, null, false, engineUrl); return true; }
        Uri uri = data == null ? null : data.getData();
        new Thread(() -> {
            String path = null;
            try {
                if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null
                     || uri.getAuthority().contains("@") || (activity.getPackageName()+".shared").equals(uri.getAuthority()))
                    throw new IOException("Not an external document");
                ContentResolver resolver = activity.getContentResolver();
                String mime = resolver.getType(uri);
                try (InputStream in = resolver.openInputStream(uri)) {
                    if (in == null) throw new IOException("Missing stream");
                    path = SessionMediaFiles.importFile(root(), in, mime, SessionMediaFiles.LIMIT);
                }
            } catch (IOException | RuntimeException ignored) { }
            String imported = path;
            activity.runOnUiThread(() -> finish(view, id, imported, imported == null, engineUrl));
        }, "session-media-import").start();
        return true;
    }
    private void finish(WebView view, String id, String path, boolean error, String engineUrl) {
        ticket = null;
        if (closed || !local(view, engineUrl)) return;
        view.evaluateJavascript("!!(window.__dshMediaResult && window.__dshMediaResult(" + JSONObject.quote(id) + ","
                + (path == null ? "null" : JSONObject.quote(path)) + "," + error + "))", accepted -> {
            if (!closed && path != null && !"true".equals(accepted)) {
                // Never insert into a different draft. Let the user recover the imported reference explicitly.
                new AlertDialog.Builder(activity).setMessage(label("媒体已导入工作区：","Imported into the workspace: ") + path)
                        .setPositiveButton(label("复制路径","Copy path"), (d,w) -> {
                            android.content.ClipboardManager clipboard = activity.getSystemService(android.content.ClipboardManager.class);
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Media", path));
                        }).setNegativeButton(android.R.string.cancel, null).show();
            }
        });
    }
    private void preview(String path) {
        final FrameLayout frame = new FrameLayout(activity);
        final int height = Math.min(activity.getResources().getDisplayMetrics().heightPixels / 2,
            (int)(420 * activity.getResources().getDisplayMetrics().density));
        FrameLayout.LayoutParams center = new FrameLayout.LayoutParams(-1, height, Gravity.CENTER);
        ProgressBar wait = new ProgressBar(activity);
        frame.setMinimumHeight(height);
        frame.addView(wait, new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        AlertDialog current = new AlertDialog.Builder(activity).setTitle(label("媒体预览","Media preview"))
            .setView(frame).setPositiveButton(label("关闭","Close"), null).create();
        dialog = current;
        final ParcelFileDescriptor[] held = {null};
        final VideoView[] player = {null};
        current.setOnDismissListener(d -> {
            if (player[0] != null) player[0].stopPlayback();
            closeFd(held[0]);
            if (dialog == current) dialog = null;
        });
        current.show();
        new Thread(() -> {
            ParcelFileDescriptor descriptor = null;
            Bitmap bitmap = null;
            try {
                descriptor = SessionMediaFiles.open(root(), path);
                if (!SessionMediaFiles.video(path)) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor(), null, opts);
                    if (opts.outWidth <= 0 || opts.outHeight <= 0) throw new IOException("Cannot decode");
                    opts.inSampleSize = 1;
                    while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize > 2048) opts.inSampleSize *= 2;
                    opts.inJustDecodeBounds = false;
                    bitmap = BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor(), null, opts);
                    if (bitmap == null) throw new IOException("Cannot decode");
                }
            } catch (IOException | RuntimeException e) { closeFd(descriptor); descriptor = null; }
            final ParcelFileDescriptor fd = descriptor;
            final Bitmap image = bitmap;
            activity.runOnUiThread(() -> {
                if (closed || !current.isShowing()) { closeFd(fd); return; }
                frame.removeAllViews();
                if (fd == null) { unavailable(frame); return; }
                if (image != null) {
                    closeFd(fd);
                    ImageView photo = new ImageView(activity);
                    photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    photo.setImageBitmap(image);
                    frame.addView(photo, center);
                } else {
                    held[0] = fd;
                    VideoView video = new VideoView(activity);
                    player[0] = video;
                    frame.addView(video, center);
                    frame.addView(wait, new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
                    MediaController controls = new MediaController(activity);
                    video.setMediaController(controls);
                    video.setOnPreparedListener(mp -> { frame.removeView(wait); video.start(); });
                    video.setOnErrorListener((mp,w,e) -> { if (current.isShowing()) unavailable(frame); return true; });
                    video.setVideoPath("/proc/self/fd/" + fd.getFd());
                }
            });
        }, "session-media-preview").start();
    }
    private void unavailable(FrameLayout frame) {
        frame.removeAllViews();
        TextView text = new TextView(activity);
        text.setGravity(Gravity.CENTER);
        text.setText(label("无法预览。文件不可读或设备不支持此格式。","Preview unavailable. The file is unreadable or the format is unsupported."));
        frame.addView(text, new FrameLayout.LayoutParams(-1,-1));
    }
    private static void closeFd(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (IOException ignored) { }
    }
    void close() { closed = true; if (dialog != null) dialog.dismiss(); }
}
