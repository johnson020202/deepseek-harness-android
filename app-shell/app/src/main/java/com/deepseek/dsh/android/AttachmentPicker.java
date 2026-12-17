package com.deepseek.dsh.android;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.UUID;

final class AttachmentPicker {
    private static final int MAX_PIXELS = 2048 * 2048;
    private static final int MAX_SIDE = 8192;
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    static final class TooLarge extends IOException {}

    static Intent chooser(String[] accepts, boolean multiple) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE);
        LinkedHashSet<String> types = new LinkedHashSet<>();
        if (accepts != null) {
            for (String group : accepts) {
                if (group == null) continue;
                for (String token : group.split(",")) {
                    String type = token.trim().toLowerCase(Locale.ROOT);
                    if (type.startsWith(".")) {
                        type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.substring(1));
                        if (type == null) type = "*/*";
                    }
                    if (type.indexOf('/') > 0) types.add(type);
                }
            }
        }
        intent.setType(types.size() == 1 ? types.iterator().next() : "*/*");
        if (types.size() > 1 && !types.contains("*/*")) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
        }
        return intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
    }

    static Uri[] prepare(Context context, Intent data) throws IOException {
        LinkedHashSet<Uri> selected = new LinkedHashSet<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) selected.add(uri);
            }
        }
        if (selected.isEmpty() && data.getData() != null) selected.add(data.getData());
        if (selected.isEmpty()) throw new IOException("No readable selection");
        File root = new File(context.getCacheDir(), "picked");
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot open cache");
        File[] previous = root.listFiles();
        if (previous != null) {
            long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
            for (File dir : previous) if (dir.lastModified() < cutoff) discard(dir);
        }
        ArrayList<Uri> result = new ArrayList<>();
        ArrayList<File> pending = new ArrayList<>();
        String authority = context.getPackageName() + ".shared";
        long remaining = 256L << 20;
        try {
            for (Uri uri : selected) {
                if (!"content".equals(uri.getScheme()) || authority.equals(uri.getHost()))
                    throw new IOException("Invalid attachment URI");
                File dir = new File(root, UUID.randomUUID().toString());
                if (!dir.mkdir()) throw new IOException("Cannot create cache");
                pending.add(dir);
                File source = stage(context.getContentResolver(), uri, dir, remaining);
                remaining -= source.length();
                File file = normalize(source);
                result.add(FileProvider.getUriForFile(context, authority, file));
            }
            pending.clear();
            return result.toArray(new Uri[0]);
        } finally {
            for (File dir : pending) discard(dir);
        }
    }

    private static void discard(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) file.delete();
        dir.delete();
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                String name = c.getString(0).replaceAll("[/\\\\\\p{Cntrl}]", "_").trim();
                if (!name.isEmpty() && !name.equals(".") && !name.equals("..")) return name;
            }
        } catch (RuntimeException ignored) { }
        return "attachment";
    }

    // Cloud providers may return a pipe with no size or only a temporary read grant.
    private static File stage(ContentResolver resolver, Uri uri, File dir, long remaining) throws IOException {
        String name = displayName(resolver, uri);
        File source = new File(dir, name);
        try (InputStream in = resolver.openInputStream(uri);
             FileOutputStream out = new FileOutputStream(source)) {
            if (in == null) throw new IOException("No stream");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                remaining -= n;
                if (remaining < 0) throw new TooLarge();
                out.write(buf, 0, n);
            }
        }
        return source;
    }

    static File normalize(File source) throws IOException {
        String name = source.getName();
        File dir = source.getParentFile();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getPath(), bounds);
        String mime = bounds.outMimeType;
        if (mime == null || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.matches(".*\\.(heic|heif|avif|png|jpe?g|webp|gif)$"))
                throw new IOException("Image unavailable");
            return source;
        }
        String extension;
        switch (mime) {
            case "image/jpeg": extension = ".jpg"; break;
            case "image/png": extension = ".png"; break;
            case "image/webp": extension = ".webp"; break;
            case "image/gif": extension = ".gif"; break;
            default: extension = null;
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        if ("image/jpeg".equals(mime)) {
            try (InputStream stream = java.nio.file.Files.newInputStream(source.toPath())) {
                orientation = new ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            }
        }
        if (extension != null && source.length() <= MAX_BYTES && orientation <= 1
                && scale(bounds.outWidth, bounds.outHeight) == 1) {
            String suffix = name.substring(dot + 1);
            if (dot > 0 && mime.equals(MimeTypeMap.getSingleton().getMimeTypeFromExtension(suffix))) return source;
            File corrected = new File(dir, stem + extension);
            if (!source.renameTo(corrected)) throw new IOException("Cannot correct image extension");
            return corrected;
        }
        Bitmap bitmap = Build.VERSION.SDK_INT >= 28 ? decode(source) : legacyDecode(source, bounds, orientation);
        File encoded = new File(dir, stem + "-scaled" + (bitmap.hasAlpha() ? ".webp" : ".jpg"));
        try {
            for (int quality : new int[]{88, 76, 62}) {
                try (FileOutputStream out = new FileOutputStream(encoded)) {
                    if (!bitmap.compress(bitmap.hasAlpha() ? Bitmap.CompressFormat.WEBP :
                            Bitmap.CompressFormat.JPEG, quality, out)) throw new IOException("Cannot encode image");
                }
                if (encoded.length() <= MAX_BYTES) {
                    source.delete();
                    return encoded;
                }
            }
            throw new IOException("Image too large");
        } finally {
            bitmap.recycle();
        }
    }

    static double scale(int width, int height) {
        return Math.min(1, Math.min((double) MAX_SIDE / Math.max(width, height),
                Math.sqrt(MAX_PIXELS / ((double) width * height))));
    }

    private static Bitmap decode(File file) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
            int width = info.getSize().getWidth(), height = info.getSize().getHeight();
            double factor = scale(width, height);
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetSize(Math.max(1, (int) (width * factor)), Math.max(1, (int) (height * factor)));
        });
    }

    private static Bitmap legacyDecode(File file, BitmapFactory.Options bounds, int orientation) throws IOException {
        double factor = scale(bounds.outWidth, bounds.outHeight);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (options.inSampleSize * factor < 1) options.inSampleSize *= 2;
        Bitmap input = BitmapFactory.decodeFile(file.getPath(), options);
        if (input == null) throw new IOException("Cannot decode image");
        Matrix matrix = new Matrix();
        switch (orientation) {
            case 2: matrix.setScale(-1, 1); break;
            case 3: matrix.setRotate(180); break;
            case 4: matrix.setScale(1, -1); break;
            case 5: matrix.setRotate(90); matrix.postScale(-1, 1); break;
            case 6: matrix.setRotate(90); break;
            case 7: matrix.setRotate(-90); matrix.postScale(-1, 1); break;
            case 8: matrix.setRotate(-90); break;
            default: return input;
        }
        Bitmap result = Bitmap.createBitmap(input, 0, 0, input.getWidth(), input.getHeight(), matrix, true);
        if (result != input) input.recycle();
        return result;
    }
}
