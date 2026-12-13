package com.deepseek.dsh.android;

import android.content.Context;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/** The engine atomically replaces a tiny snapshot. No timer or WebView required. */
final class TaskObserver extends FileObserver {
    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File file;

    TaskObserver(Context app) {
        super(app.getFilesDir().getAbsolutePath(), MOVED_TO);
        this.app = app;
        file = new File(app.getFilesDir(), "task-state.json");
    }

    void reset() {
        main.post(() -> LiveUpdates.resetEngine(app));
    }

    @Override public void onEvent(int event, String name) {
        if (!file.getName().equals(name)) return;
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[512];
            int n = input.read(bytes);
            if (n <= 0 || n == bytes.length) return;
            JSONObject snapshot = new JSONObject(new String(bytes, 0, n, StandardCharsets.UTF_8));
            main.post(() -> LiveUpdates.onEngine(app, snapshot));
        } catch (Exception ignored) {
            // Browser events remain available if the first snapshot cannot be read.
        }
    }
}
