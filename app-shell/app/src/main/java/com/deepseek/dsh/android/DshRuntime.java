package com.deepseek.dsh.android;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DeepSeek Harness 本地运行时。
 *
 * <p>Android 10+ 只允许从 nativeLibraryDir 执行随包二进制，因此运行时拆成两部分：
 * jniLibs 中的 ELF/共享库由安装器解压，assets 中的 tar 只包含 JS 运行时与配置。
 * 首次启动解包，之后按 payload 摘要复用，并重建指向当前安装目录的符号链接。
 */
final class DshRuntime {
    private static final String MANIFEST = "runtime/runtime-manifest.json";
    // Gzip-compressed tar with a neutral extension: AGP gunzips .gz assets at merge time.
    private static final String PAYLOAD = "runtime/runtime-payload.bin";
    private static final String MARKER = ".runtime-digest";
    private static final long START_TIMEOUT_MILLIS = 180_000;
    private static final int PREFERRED_PORT = 31337;
    private static final Pattern URL_PATTERN =
            Pattern.compile("(http://127\\.0\\.0\\.1:\\d{2,5}/\\?token=[A-Za-z0-9_-]+)");
    private static final Pattern LINK_PATH_PATTERN =
            Pattern.compile("usr/(?:bin|lib)/[A-Za-z0-9._+-]+(?:/[A-Za-z0-9._+-]+)*");
    private static final Pattern SONAME_PATTERN =
            Pattern.compile("lib[A-Za-z0-9_]+\\.so");
    private static final Pattern SHA256_PATTERN =
            Pattern.compile("[a-f0-9]{64}");

    private static Process activeProcess;
    private static String activeUrl;
    private static BridgeServer activeBridge;

    static final class RuntimeStartException extends Exception {
        RuntimeStartException(String message) {
            super(message);
        }

        RuntimeStartException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private DshRuntime() {}

    /** 解包并准备运行时；已准备且摘要一致时只重建符号链接。 */
    static synchronized File prepare(Context context) throws IOException {
        File root = new File(context.getFilesDir(), "runtime");
        String manifest = readAssetText(context.getAssets(), MANIFEST);
        String digest = requireField(manifest, "payloadSha256");
        File marker = new File(root, MARKER);
        boolean reusable = root.isDirectory() && marker.isFile() && digest.equals(readText(marker));
        if (reusable) {
            linkNativeLibraries(context, root, manifest);
            return root;
        }
        deleteRecursively(root);
        if (!root.mkdirs()) throw new IOException("Cannot create runtime directory");
        extractPayload(context.getAssets(), root);
        linkNativeLibraries(context, root, manifest);
        try (FileOutputStream output = new FileOutputStream(marker)) {
            output.write(digest.getBytes(StandardCharsets.UTF_8));
        }
        return root;
    }

    static synchronized String prepareAndStartServer(Context context)
            throws IOException, RuntimeStartException {
        File root = prepare(context);
        return startServer(context, root);
    }

    private static void extractPayload(AssetManager assets, File root) throws IOException {
        try (InputStream input = new java.util.zip.GZIPInputStream(assets.open(PAYLOAD))) {
            TarExtractor.extract(input, root);
        }
    }

    /**
     * 建立 usr/bin、usr/lib 指向 nativeLibraryDir 的符号链接。
     * ELF 的 DT_NEEDED 使用 SONAME，因此必须按原文件名可见。
     */
    private static void linkNativeLibraries(Context context, File root, String manifest)
            throws IOException {
        File nativeDir = new File(context.getApplicationInfo().nativeLibraryDir);
        for (String[] link : parseLinks(manifest)) {
            File target = new File(root, link[0]);
            File source = new File(nativeDir, link[1]);
            if (!source.isFile()) throw new IOException("Missing packaged runtime file for " + link[0]);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create runtime directory for " + link[0]);
            }
            if (linkExists(target) && !target.delete()) {
                throw new IOException("Cannot replace runtime link " + link[0]);
            }
            if (!symlink(source.getAbsolutePath(), target.getAbsolutePath())) {
                copyFile(source, target);
            }
            if (link[0].startsWith("usr/bin/") && !target.canExecute()) {
                throw new IOException("Packaged runtime binary is not executable: " + link[0]);
            }
        }
        // Refreshed independently of the payload digest, including on APK upgrades.
        File target = new File(root, "usr/bin/android-bridge");
        File temp = File.createTempFile(".android-bridge-", ".tmp", target.getParentFile());
        try {
            try (InputStream in = context.getAssets().open("android-bridge")) {
                Files.copy(in, temp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (!temp.setExecutable(true, true)) throw new IOException("Cannot chmod android-bridge");
            Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp.toPath()); }
    }

    private static boolean linkExists(File file) {
        try {
            android.system.Os.lstat(file.getAbsolutePath());
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    private static boolean symlink(String target, String link) {
        try {
            android.system.Os.symlink(target, link);
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        try (InputStream input = new java.io.FileInputStream(source);
             FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
    }

    private static final String ANDROID_PLUGIN_MARKER = "# android-full-plugins";

    /**
     * Existing homes keep their old compatibility patch across APK upgrades.
     * Append the service plugins that used to be hard-disabled so PTC/workflow,
     * session export and the skill badge load; append-only and idempotent, so
     * user edits above the marker survive.
     */
    private static void ensurePluginCompatibility(File home) throws IOException {
        File patch = new File(home, "cordis.patch.yml");
        String existing = patch.isFile()
                ? new String(Files.readAllBytes(patch.toPath()), StandardCharsets.UTF_8) : "";
        if (existing.contains(ANDROID_PLUGIN_MARKER)) return;
        String addition = "\n" + ANDROID_PLUGIN_MARKER + "\n"
                + "- id: sandbox\n  disabled: false\n"
                + "- id: ptc-runtime\n  disabled: false\n"
                + "- id: session-log-download\n  disabled: false\n"
                + "- id: skill-badge\n  disabled: false\n";
        try (FileOutputStream output = new FileOutputStream(patch, true)) {
            if (!existing.isEmpty() && !existing.endsWith("\n")) output.write('\n');
            output.write(addition.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 首次运行复制 home 模板；之后只补缺失文件，保留用户会话与设置。 */
    private static void ensureHome(File template, File home)
            throws IOException, RuntimeStartException {
        if (!home.isDirectory() && !home.mkdirs()) {
            throw new RuntimeStartException("Cannot create runtime home");
        }
        if (template.isDirectory()) copyMissing(template, home);
    }

    private static void copyMissing(File source, File target)
            throws IOException, RuntimeStartException {
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File destination = new File(target, child.getName());
            if (child.isDirectory()) {
                if (!destination.isDirectory() && !destination.mkdirs()) {
                    throw new RuntimeStartException("Cannot create runtime home directory");
                }
                copyMissing(child, destination);
            } else if (!destination.exists()) {
                copyFile(child, destination);
            }
        }
    }

    /**
     * home 在 runtime 根之外，profile 的 Node 解析会一路向上找 node_modules；
     * 把运行时的 node_modules 链到 home 下，保证 profile bundle / 客户端插件可解析。
     */
    private static void linkHomeModules(File root, File home) throws IOException {
        File modules = new File(root, "dsh/node_modules");
        if (!modules.isDirectory()) return;
        File link = new File(home, "node_modules");
        if (Files.isSymbolicLink(link.toPath())) return;
        if (linkExists(link)) deleteRecursively(link);
        if (!symlink(modules.getAbsolutePath(), link.getAbsolutePath())) {
            throw new IOException("Cannot link runtime node_modules into home");
        }
    }

    /**
     * 首次启动写入默认工作区，避免 Web UI 停在 “Choose a workspace”。
     * 已存在 workspace.json 时保持原样，尊重用户后续删除/切换。
     */
    private static void ensureDefaultWorkspace(File home, File workspace)
            throws IOException, RuntimeStartException {
        File storages = new File(home, "storages");
        File file = new File(storages, "workspace.json");
        if (file.isFile()) return;
        if (!storages.isDirectory() && !storages.mkdirs()) {
            throw new RuntimeStartException("Cannot create workspace storage");
        }
        String id = UUID.randomUUID().toString();
        String path = escapeJson(workspace.getCanonicalPath());
        String title = escapeJson(workspace.getName().isEmpty() ? "Workspace" : workspace.getName());
        String now = Instant.now().toString();
        String json = "{\n"
                + "  \"unit\": {\"name\": \"workspace\", \"version\": 2},\n"
                + "  \"global\": {\"initialized\": true, \"defaultWorkspaceId\": \"" + id + "\", "
                + "\"workspaceIds\": [\"" + id + "\"], "
                + "\"archivedSessionIds\": [], \"pinnedSessionIds\": []},\n"
                + "  \"tables\": {\"workspaces\": {\"" + id + "\": {"
                + "\"path\": \"" + path + "\", \"title\": \"" + title + "\", "
                + "\"sessionIds\": [], \"createdAt\": \"" + now + "\", \"updatedAt\": \"" + now + "\"}}}\n"
                + "}\n";
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 启动本机 DSH Web 服务，返回带一次性 token 的 URL。 */
    static synchronized String startServer(Context context, File root)
            throws IOException, RuntimeStartException {
        if (activeProcess != null && activeProcess.isAlive() && activeUrl != null) {
            return activeUrl;
        }
        stopServer();
        BridgeServer bridge = new BridgeServer(context);
        try {
            String ready = startNode(context, root, bridge);
            activeBridge = bridge;
            return ready;
        } finally {
            if (activeBridge != bridge) bridge.close();
        }
    }

    private static String startNode(Context context, File root, BridgeServer bridge)
            throws IOException, RuntimeStartException {
        File node = new File(root, "usr/bin/node");
        File bin = new File(root, "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js");
        if (!node.isFile() || !bin.isFile()) {
            throw new RuntimeStartException("Runtime bundle is incomplete");
        }
        // payload 里的 home 只是模板；可变 home 放在 files/dsh-home，升级/重解包不会清空会话。
        File templateHome = new File(root, "dsh/home");
        File home = new File(context.getFilesDir(), "dsh-home");
        File workspace = new File(context.getFilesDir(), "workspace");
        File tmpDir = new File(context.getFilesDir(), "tmp");
        File log = new File(context.getFilesDir(), "runtime.log");
        ensureHome(templateHome, home);
        try {
            File skill = new File(home.getCanonicalFile(), "skills/android-battery/SKILL.md");
            if (skill.getCanonicalFile().equals(skill.getAbsoluteFile()) &&
                    !Files.exists(skill.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(skill.toPath().getParent());
                try (InputStream in = context.getAssets().open("dsh-android-battery.md")) {
                    Files.copy(in, skill.toPath());
                }
            }
        } catch (IOException e) {
            android.util.Log.w("DshRuntime", "Battery skill not installed", e);
        }
        ensurePluginCompatibility(home);
        linkHomeModules(root, home);
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            throw new RuntimeStartException("Cannot create workspace");
        }
        ensureDefaultWorkspace(home, workspace);
        if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) {
            throw new RuntimeStartException("Cannot create runtime temp directory");
        }

        ProcessBuilder builder = new ProcessBuilder(
                node.getAbsolutePath(), bin.getAbsolutePath(),
                "web", "--no-open", "--port", String.valueOf(PREFERRED_PORT));
        // dsh-client-modules 以 cwd/node_modules 扫描客户端插件图；
        // 运行时根下的 node_modules 位于 dsh/ 内，因此 cwd 必须是 root/dsh。
        builder.directory(new File(root, "dsh"));
        builder.redirectErrorStream(true);
        builder.redirectOutput(log);
        Map<String, String> env = builder.environment();
        env.put("HOME", home.getAbsolutePath());
        env.put("DSH_HOME", home.getAbsolutePath());
        env.put("DSH_WORKSPACE", workspace.getAbsolutePath());
        env.put("DSH_RUNTIME_ROOT", root.getAbsolutePath());
        env.put("ANDROID_BRIDGE_SOCKET", bridge.name);
        // bash -c reads BASH_ENV; its function runs the installed Node ELF, not execve(app_data).
        env.put("BASH_ENV", new File(root, "usr/bin/android-bridge").getAbsolutePath());
        env.put("DSH_TASK_STATE", new File(context.getFilesDir(), "task-state.json").getAbsolutePath());
        env.put("DSH_RG_PATH", new File(root, "usr/bin/rg").getAbsolutePath());
        env.put("DSH_PERMISSION_MODE", "danger-full-access");
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("PATH", new File(root, "usr/bin").getAbsolutePath() + ":/system/bin:/system/xbin");
        env.put("LD_LIBRARY_PATH", new File(root, "usr/lib").getAbsolutePath()
                + ":" + context.getApplicationInfo().nativeLibraryDir);
        env.put("NODE_COMPILE_CACHE", new File(home, ".compile-cache").getAbsolutePath());
        env.put("NODE_OPTIONS", "--max-old-space-size=2048 --no-warnings");
        File certs = new File(root, "usr/etc/tls/cert.pem");
        if (certs.isFile()) env.put("NODE_EXTRA_CA_CERTS", certs.getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("TERM", "xterm-256color");
        env.put("NO_COLOR", "1");

        //noinspection ResultOfMethodCallIgnored
        log.delete();
        Process process = startOnce(builder);
        try {
            String url = waitForUrl(process, log, START_TIMEOUT_MILLIS);
            activeProcess = process;
            activeUrl = url;
            return url;
        } catch (RuntimeStartException first) {
            if (first.getMessage() != null && first.getMessage().contains("EADDRINUSE")) {
                // 固定端口被其它实例占用时，让内核分配空闲端口，绝不盲连外部端口。
                killQuietly(process);
                //noinspection ResultOfMethodCallIgnored
                log.delete();
                builder.command().set(builder.command().size() - 1, "0");
                process = startOnce(builder);
                try {
                    String url = waitForUrl(process, log, START_TIMEOUT_MILLIS);
                    activeProcess = process;
                    activeUrl = url;
                    return url;
                } catch (RuntimeStartException second) {
                    killQuietly(process);
                    throw second;
                }
            }
            killQuietly(process);
            throw first;
        }
    }

    static synchronized boolean isCurrentServerAlive() {
        return activeProcess != null && activeProcess.isAlive() && activeUrl != null;
    }

    static synchronized String currentUrl() {
        return activeUrl;
    }

    static synchronized void stopServer() {
        if (activeBridge != null) {
            activeBridge.close();
            activeBridge = null;
        }
        Process owned = activeProcess;
        activeProcess = null;
        activeUrl = null;
        killQuietly(owned);
    }

    private static Process startOnce(ProcessBuilder builder) throws RuntimeStartException {
        try {
            return builder.start();
        } catch (IOException exception) {
            throw new RuntimeStartException("Cannot start local runtime", exception);
        }
    }

    private static void killQuietly(Process process) {
        if (process == null) return;
        try {
            process.destroy();
            if (!process.waitFor(800, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            try {
                process.destroyForcibly();
            } catch (RuntimeException ignored) {}
        } catch (RuntimeException ignored) {}
    }

    /**
     * 从服务端启动日志中读取带 token 的本地 URL。
     * 进程提前退出时立即失败，不空等到超时。
     */
    static String waitForUrl(Process process, File log, long timeoutMillis)
            throws RuntimeStartException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        StringBuilder buffer = new StringBuilder(512);
        long readOffset = 0L;
        while (System.currentTimeMillis() < deadline) {
            readOffset = appendNewLogChunk(log, readOffset, buffer);
            Matcher matcher = URL_PATTERN.matcher(buffer);
            if (matcher.find()) return matcher.group(1);
            if (process != null && !process.isAlive()) {
                appendNewLogChunk(log, readOffset, buffer);
                Matcher finalMatch = URL_PATTERN.matcher(buffer);
                if (finalMatch.find()) return finalMatch.group(1);
                throw new RuntimeStartException("Local runtime exited early (code "
                        + process.exitValue() + ").\n" + tail(log));
            }
            sleepBriefly();
        }
        throw new RuntimeStartException("Local runtime did not report its web URL.\n" + tail(log));
    }

    private static long appendNewLogChunk(File log, long offset, StringBuilder buffer) {
        if (log == null || !log.isFile()) return offset;
        try (RandomAccessFile raf = new RandomAccessFile(log, "r")) {
            long length = raf.length();
            if (length < offset) {
                offset = 0L;
                buffer.setLength(0);
            }
            if (length == offset) return offset;
            long toRead = Math.min(length - offset, 64 * 1024L);
            raf.seek(offset);
            byte[] chunk = new byte[(int) toRead];
            int read = raf.read(chunk);
            if (read > 0) {
                buffer.append(new String(chunk, 0, read, StandardCharsets.UTF_8));
                if (buffer.length() > 16384) {
                    buffer.delete(0, buffer.length() - 8192);
                }
                return offset + read;
            }
        } catch (IOException ignored) {
            // 日志仍在并发写入；下一拍继续读取。
        }
        return offset;
    }

    private static void sleepBriefly() throws RuntimeStartException {
        try {
            Thread.sleep(150);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RuntimeStartException("Interrupted while starting runtime");
        }
    }

    static String tail(File log) {
        if (log == null || !log.isFile()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(log, "r")) {
            long length = raf.length();
            int size = (int) Math.min(length, 4096L);
            byte[] bytes = new byte[size];
            raf.seek(length - size);
            raf.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            return text.length() <= 3000 ? text : text.substring(text.length() - 3000);
        } catch (IOException exception) {
            return "";
        }
    }

    /** 只解析 manifest 的 links 数组；路径与安装名都按白名单校验。 */
    static List<String[]> parseLinks(String json) throws IOException {
        List<String[]> links = new ArrayList<>();
        int array = json.indexOf("\"links\"");
        int start = array < 0 ? -1 : json.indexOf('[', array);
        int end = start < 0 ? -1 : json.indexOf(']', start);
        if (start < 0 || end < 0) throw new IOException("Runtime manifest is missing links");
        for (String object : json.substring(start + 1, end).split("\\{")) {
            String path = optionalField(object, "path");
            String soname = optionalField(object, "soname");
            if (path == null || soname == null) continue;
            if (!LINK_PATH_PATTERN.matcher(path).matches() || !SONAME_PATTERN.matcher(soname).matches()) {
                throw new IOException("Unsafe runtime entry");
            }
            links.add(new String[]{path, soname});
        }
        return links;
    }

    private static String requireField(String json, String name) throws IOException {
        String value = optionalField(json, name);
        if (value == null || !SHA256_PATTERN.matcher(value).matches()) {
            throw new IOException("Invalid runtime manifest field: " + name);
        }
        return value;
    }

    private static String optionalField(String object, String name) {
        String key = "\"" + name + "\"";
        int at = object.indexOf(key);
        if (at < 0) return null;
        int colon = object.indexOf(':', at + key.length());
        int first = object.indexOf('"', colon + 1);
        int last = first < 0 ? -1 : object.indexOf('"', first + 1);
        return colon < 0 || first < 0 || last < 0 ? null : object.substring(first + 1, last);
    }

    private static String readAssetText(AssetManager assets, String name) throws IOException {
        try (InputStream input = assets.open(name)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    static void deleteRecursively(File file) {
        if (Files.isSymbolicLink(file.toPath())) {
            deleteRequired(file);
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        deleteRequired(file);
    }

    private static void deleteRequired(File file) {
        try {
            if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.delete()) {
                throw new IllegalStateException("Cannot delete local runtime path");
            }
        } catch (SecurityException exception) {
            throw new IllegalStateException("Cannot delete local runtime path", exception);
        }
    }
}
