package com.deepseek.dsh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/** The quiet build is independent from main/Latest. No URL is accepted from the web UI. */
final class UpdateFeed {
    static final String REPO = "johnson020202/deepseek-harness-android";
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases";
    private static final Pattern APK = Pattern.compile("dsh-android-quiet-([1-9][0-9]{0,8})-([0-9a-f]{7,40})[.]apk");
    private static final long MAX = 300L << 20;
    final int code;
    final long id, size;
    final String sha;

    private UpdateFeed(int code, long id, long size, String sha) {
        this.code = code;
        this.id = id;
        this.size = size;
        this.sha = sha;
    }

    static UpdateFeed select(String json, int current) throws Exception {
        JSONArray releases = new JSONArray(json);
        UpdateFeed best = null;
        boolean seen = false;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.getJSONObject(i);
            if (release.optBoolean("draft") || !release.optBoolean("prerelease")) continue;
            JSONArray assets = release.getJSONArray("assets");
            for (int j = 0; j < assets.length(); j++) {
                JSONObject a = assets.getJSONObject(j);
                Matcher m = APK.matcher(a.optString("name"));
                if (!m.matches() || !release.optString("tag_name").equals("quiet-workspace-" + m.group(2))) continue;
                int code = Integer.parseInt(m.group(1));
                seen = true;
                if (code <= current || (best != null && code <= best.code)) continue;
                String digest = a.optString("digest");
                long size = a.getLong("size"), id = a.getLong("id");
                if (!"uploaded".equals(a.optString("state")) || !digest.matches("sha256:[0-9a-f]{64}")
                        || size <= 0 || size > MAX || id <= 0) throw new IOException("更新包信息不完整，请稍后重试");
                best = new UpdateFeed(code, id, size, digest.substring(7));
            }
        }
        if (!seen) throw new IOException("尚未找到设计分支的更新包");
        return best;
    }

    static final class AuthRequired extends IOException {}

    private static HttpsURLConnection open(String suffix, String token, boolean binary) throws IOException {
        URL url = new URL(API + suffix);
        for (int hop = 0; hop < 4; hop++) {
            String host = url.getHost();
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getPort() != -1
                    || !(hop == 0 ? "api.github.com".equals(host) :
                    binary && ("release-assets.githubusercontent.com".equals(host)
                            || "objects.githubusercontent.com".equals(host))))
                throw new IOException("更新源地址异常");
            HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "DSH-Android-Updates");
            c.setRequestProperty("Accept", binary ? "application/octet-stream" : "application/vnd.github+json");
            // A public check/download must omit Authorization entirely, including on redirects.
            if (hop == 0 && token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            int status = c.getResponseCode();
            if (status == 200) return c;
            String next = c.getHeaderField("Location");
            c.disconnect();
            if (hop == 0 && (status == 401 || status == 403 || status == 404)) throw new AuthRequired();
            if (status < 300 || status >= 400 || next == null) throw new IOException("GitHub HTTP " + status);
            url = new URL(url, next);
        }
        throw new IOException("更新重定向次数超限");
    }

    static UpdateFeed latest(String token, int current) throws Exception {
        HttpsURLConnection c = open("?per_page=50", token, false);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > 4194304) throw new IOException("数据过大");
                out.write(buffer, 0, n);
            }
            return select(new String(out.toByteArray(), StandardCharsets.UTF_8), current);
        } finally { c.disconnect(); }
    }

    interface Progress { void show(int percent); }

    void download(String token, File file, Progress progress) throws Exception {
        HttpsURLConnection c = open("/assets/" + id, token, true);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[65536];
            long total = 0;
            int n, previous = -1;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (Thread.currentThread().isInterrupted() || total > size) throw new IOException();
                out.write(buffer, 0, n);
                int percent = (int) (100 * total / size);
                if (previous != percent) { progress.show(percent); previous = percent; }
            }
            if (total != size) throw new IOException("下载不完整");
        } finally { c.disconnect(); }
    }

    boolean matches(File file) throws Exception {
        if (file.length() != size) return false;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) digest.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(Integer.toHexString((b & 255) | 256).substring(1));
        return sha.equals(hex.toString());
    }
}
