package com.deepseek.dsh.android;

import android.graphics.BitmapFactory;
import android.media.MediaPlayer;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.file.*;

public final class SessionMediaSmoke extends android.app.Instrumentation {
    interface Attempt { void run() throws Exception; }
    static void denied(Attempt fn) throws Exception {
        try { fn.run(); } catch (IOException expected) { return; }
        throw new AssertionError("unexpected success");
    }
    @Override public void onCreate(android.os.Bundle args) {
        super.onCreate(args);
        start();
    }
    @Override public void onStart() {
        android.os.Bundle result = new android.os.Bundle();
        try {
            verify();
        } catch (Throwable e) {
            result.putString("failure", android.util.Log.getStackTraceString(e));
            finish(android.app.Activity.RESULT_CANCELED, result);
            return;
        }
        result.putString("result", "PASS byte-identical imports, frame decode, playback, PNG, size/type rollback, path isolation");
        finish(android.app.Activity.RESULT_OK, result);
    }
    void verify() throws Exception {
        File dir = getTargetContext().getFilesDir();
        File root = new File(dir, "workspace");
        if (!root.mkdir()) throw new IOException("fixture exists");
        for (String name : new String[]{"sample.mp4", "sample.png"}) {
            File src = new File(dir, name);
            try (InputStream asset = getContext().getAssets().open(name)) {
                Files.copy(asset, src.toPath());
            }
            String path;
            try (InputStream in = new FileInputStream(src)) {
                path = SessionMediaFiles.importFile(root, in, name.endsWith("mp4") ? "video/mp4" : "image/png", src.length());
            }
            if (!java.util.Arrays.equals(Files.readAllBytes(src.toPath()), Files.readAllBytes(Paths.get(path))))
                throw new AssertionError("not byte identical");
            try (ParcelFileDescriptor fd = SessionMediaFiles.open(root, path)) {
                if (name.endsWith("mp4")) {
                    android.media.MediaMetadataRetriever probe = new android.media.MediaMetadataRetriever();
                    try {
                        probe.setDataSource(fd.getFileDescriptor());
                        android.graphics.Bitmap frame = probe.getFrameAtTime();
                        if (frame == null || frame.getWidth() != 96) throw new AssertionError("frame decode");
                        frame.recycle();
                    } finally { probe.release(); }
                    // The fixture has no audio: give the video decoder a real output surface.
                    try (android.media.ImageReader sink = android.media.ImageReader.newInstance(
                            96, 64, android.graphics.ImageFormat.PRIVATE, 3)) {
                        java.util.concurrent.CountDownLatch frames = new java.util.concurrent.CountDownLatch(4);
                        sink.setOnImageAvailableListener(reader -> {
                            try (android.media.Image img = reader.acquireLatestImage()) {
                                if (img != null) frames.countDown();
                            }
                        }, new android.os.Handler(android.os.Looper.getMainLooper()));
                        MediaPlayer player = new MediaPlayer();
                        try {
                            player.setSurface(sink.getSurface());
                            player.setDataSource("/proc/self/fd/" + fd.getFd());
                            player.prepare(); player.start();
                            if (!frames.await(5, java.util.concurrent.TimeUnit.SECONDS)
                                    || !player.isPlaying() || player.getCurrentPosition() <= 0)
                                throw new AssertionError("playback: frames remaining=" + frames.getCount()
                                        + ", position=" + player.getCurrentPosition());
                            player.seekTo(1000);
                        } finally { player.release(); }
                    }
                } else if (BitmapFactory.decodeFileDescriptor(fd.getFileDescriptor()) == null)
                    throw new AssertionError("decode");
            }
            try (InputStream in = new FileInputStream(src)) {
                denied(() -> SessionMediaFiles.importFile(root, in, "video/mp4", 2));
            }
        }
        denied(() -> SessionMediaFiles.importFile(root, new ByteArrayInputStream(new byte[]{1}), "video/mp4", 1));
        try (InputStream audio = getContext().getAssets().open("audio.mp4")) {
            denied(() -> SessionMediaFiles.importFile(root, audio, "video/mp4", SessionMediaFiles.LIMIT));
        }
        if (root.list().length != 2) throw new AssertionError("partial import");
        Files.createSymbolicLink(new File(root, "link.mp4").toPath(), new File(dir, "sample.mp4").toPath());
        Files.createSymbolicLink(new File(root, "outside").toPath(), dir.toPath());
        try {
            Files.createLink(new File(root, "hard.mp4").toPath(), new File(dir, "sample.mp4").toPath());
        } catch (AccessDeniedException enforcedBySystem) {
            if (Files.exists(new File(root, "hard.mp4").toPath())) throw enforcedBySystem;
        }
        for (String bad : new String[]{"link.mp4", "hard.mp4", "outside/sample.mp4", "../sample.mp4", "/etc/sample.mp4", "x.txt", "."})
            denied(() -> SessionMediaFiles.open(root, bad));
    }
}
