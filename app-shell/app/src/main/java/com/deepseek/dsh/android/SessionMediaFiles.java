package com.deepseek.dsh.android;

import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.util.Locale;
import java.util.UUID;

/** File descriptors pin each directory and the final inode; a later symlink swap cannot redirect the player. */
final class SessionMediaFiles {
    static final long LIMIT = 256L << 20;

    private static ParcelFileDescriptor descriptor(File file, int flags) throws IOException {
        try {
            java.io.FileDescriptor fd = Os.open(file.getPath(), flags | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
            try { return ParcelFileDescriptor.dup(fd); } finally { Os.close(fd); }
        } catch (ErrnoException e) { throw new IOException(e); }
    }
    private static File child(ParcelFileDescriptor dir, String name) {
        return new File("/proc/self/fd/" + dir.getFd(), name);
    }
    static boolean video(String path) {
        return path.toLowerCase(Locale.ROOT).matches(".*\\.(mp4|m4v|webm|mov|mkv|3gp|avi)$");
    }
    private static String extension(String mime) throws IOException {
        switch (mime == null ? "" : mime.toLowerCase(Locale.ROOT)) {
            case "video/mp4": case "video/x-m4v": return "mp4";
            case "video/webm": return "webm";
            case "video/quicktime": return "mov";
            case "video/3gpp": return "3gp";
            case "video/x-matroska": return "mkv";
            case "video/avi": case "video/x-msvideo": return "avi";
            case "image/jpeg": return "jpg";
            case "image/png": return "png";
            case "image/webp": return "webp";
            case "image/gif": return "gif";
            case "image/avif": return "avif";
            case "image/heic": case "image/heif": return "heic";
            default: throw new IOException("Unsupported media type");
        }
    }
    static ParcelFileDescriptor open(File workspace, String path) throws IOException {
        if (path == null || path.length() > 4096) throw new IOException("Invalid path");
        String prefix = workspace.getAbsolutePath() + "/";
        String relative = path.startsWith(prefix) ? path.substring(prefix.length()) : path;
        if (!video(relative) && !relative.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|webp|gif|avif|heic|heif)$"))
            throw new IOException("Not previewable");
        ParcelFileDescriptor dir = directory(workspace);
        try {
            String[] parts = relative.split("/", -1);
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf(0) >= 0)
                    throw new IOException("Invalid component");
                if (i + 1 == parts.length) {
                    ParcelFileDescriptor fd = descriptor(child(dir, part), OsConstants.O_RDONLY | OsConstants.O_NONBLOCK);
                    try {
                        android.system.StructStat st = Os.fstat(fd.getFileDescriptor());
                        if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1 || st.st_size <= 0)
                            throw new IOException("Not an ordinary file");
                        return fd;
                    } catch (Exception e) { fd.close(); throw new IOException(e); }
                }
                ParcelFileDescriptor next = directory(child(dir, part));
                dir.close(); dir = next;
            }
            throw new IOException("Empty path");
        } finally { dir.close(); }
    }
    private static ParcelFileDescriptor directory(File file) throws IOException {
        ParcelFileDescriptor fd = descriptor(file, OsConstants.O_RDONLY | OsConstants.O_NONBLOCK);
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(fd.getFileDescriptor()).st_mode)) throw new IOException("Not a directory");
            return fd;
        } catch (Exception e) { fd.close(); throw new IOException(e); }
    }
    static String importFile(File workspace, InputStream in, String mime, long limit) throws IOException {
        String ext = extension(mime);
        String stem = "media-" + UUID.randomUUID();
        try (ParcelFileDescriptor dir = directory(workspace)) {
            File tmp = child(dir, "." + stem + ".part");
            try (ParcelFileDescriptor fd = descriptor(tmp, OsConstants.O_RDWR | OsConstants.O_CREAT | OsConstants.O_EXCL)) {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd.getFileDescriptor()))) {
                    byte[] bytes = new byte[65536];
                    for (int n; (n = in.read(bytes)) != -1;) {
                        if ((limit -= n) < 0) throw new IOException("Size limit");
                        out.write(bytes, 0, n);
                    }
                }
                try { Os.lseek(fd.getFileDescriptor(), 0, OsConstants.SEEK_SET); }
                catch (ErrnoException e) { throw new IOException(e); }
                if (video("." + ext)) {
                    MediaMetadataRetriever meta = new MediaMetadataRetriever();
                    try {
                        meta.setDataSource(fd.getFileDescriptor());
                        if (!"yes".equals(meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)))
                            throw new IOException("No video track");
                    } catch (RuntimeException e) { throw new IOException("Unreadable video", e); }
                    finally { meta.release(); }
                } else {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFileDescriptor(fd.getFileDescriptor(), null, opts);
                    if (opts.outWidth <= 0 || opts.outHeight <= 0) throw new IOException("Unreadable image");
                    ext = extension(opts.outMimeType);
                }
                String name = stem + "." + ext;
                if (!tmp.renameTo(child(dir, name))) throw new IOException("Import failed");
                return new File(workspace, name).getAbsolutePath();
            } finally { tmp.delete(); }
        }
    }
}
