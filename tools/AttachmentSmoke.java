package com.deepseek.dsh.android;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;

public final class AttachmentSmoke {
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }
    static File image(File root, String name, int w, int h, Bitmap.CompressFormat format) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xff3355dd);
        File f = new File(root, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            check(bitmap.compress(format, 90, out), name);
        } finally {
            bitmap.recycle();
        }
        return f;
    }
    static void verify(File file, int w, int h) {
        Bitmap b = BitmapFactory.decodeFile(file.getPath());
        check(b != null && b.getWidth() == w && b.getHeight() == h, file.getName());
        check((b.getPixel(0,0) & 255) > 180, "color");
        b.recycle();
        check(file.length() <= 4194304, "bytes");
        System.out.println(file.getName() + " " + w + "x" + h + " " + file.length());
    }
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        Intent mixed = AttachmentPicker.chooser(new String[]{"image/png, .pdf", "image/jpeg"}, true);
        check("*/*".equals(mixed.getType()) && mixed.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE,false), "mixed");
        check(Arrays.equals(mixed.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
                new String[]{"image/png","application/pdf","image/jpeg"}), "MIME");
        check(!AttachmentPicker.chooser(null,false).getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE,true),"single");
        File doc = new File(root, "测试 文档.txt");
        byte[] original = "附件测试 738".getBytes("UTF-8");
        Files.write(doc.toPath(), original);
        check(Arrays.equals(Files.readAllBytes(AttachmentPicker.normalize(doc).toPath()), original), "text");
        File small = image(root, "sample.bin", 64, 64, Bitmap.CompressFormat.PNG);
        File fixed = AttachmentPicker.normalize(small);
        check(fixed.getName().equals("sample.png"), "MIME correction");
        verify(fixed, 64, 64);
        File photo = image(root, "photo.jpg", 4032, 3024, Bitmap.CompressFormat.JPEG);
        double factor = Math.sqrt(4194304.0/(4032*3024));
        verify(AttachmentPicker.normalize(photo), (int)(4032*factor), (int)(3024*factor));
        verify(AttachmentPicker.normalize(image(root,"long.png",400,12000,Bitmap.CompressFormat.PNG)),273,8192);
        File rotated = image(root, "rotated.jpg", 120, 90, Bitmap.CompressFormat.JPEG);
        byte[] jpeg = Files.readAllBytes(rotated.toPath());
        // APP1, little-endian TIFF with a single orientation=6 entry.
        try (FileOutputStream out = new FileOutputStream(rotated)) {
            out.write(jpeg, 0, 2);
            out.write(new byte[]{-1,-31,0,34,69,120,105,102,0,0,73,73,42,0,8,0,0,0,
                    1,0,18,1,3,0,1,0,0,0,6,0,0,0,0,0,0,0});
            out.write(jpeg, 2, jpeg.length - 2);
        }
        verify(AttachmentPicker.normalize(rotated), 90, 120);
        File corrupt = new File(root, "invalid.jpg");
        Files.write(corrupt.toPath(), original);
        try {
            AttachmentPicker.normalize(corrupt);
            throw new AssertionError("corrupt accepted");
        } catch (IOException expected) {}
        System.out.println("PASS MIME single/multiple text PNG JPEG long EXIF invalid");
    }
}
