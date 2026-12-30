package com.deepseek.dsh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.*;
import android.content.pm.*;
import android.content.pm.PackageInstaller.SessionParams;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.*;
import android.system.Os;
import android.system.OsConstants;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** Process-local capabilities. RPC transport authentication remains the caller's responsibility. */
public final class ApkBridge {
    private ApkBridge() {}
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final long LIMIT = 1536L << 20, RESERVE = 64L << 20;
    private static final int IMPORT_TIMEOUT_SECONDS = 30 * 60;
    private static final int MAX = 16;
    private static final ReentrantLock gate = new ReentrantLock();
    private static final AtomicBoolean importing = new AtomicBoolean();
    // Caller under gate owns this map. A successful new selection revokes the old handles.
    private static Map<String, Entry> selected = Collections.emptyMap();
    private static File root;
    private static int nextCode = 1024; // main thread; never recycle an outstanding result code
    private static Pick picker;
    private static volatile Install latest;
    // Process-local, bounded history. An evicted ID or a restarted process is unknown, not failed.
    private static final Map<Integer, Install> sessions = Collections.synchronizedMap(
            new LinkedHashMap<Integer, Install>() {
                @Override protected boolean removeEldestEntry(Map.Entry<Integer, Install> eldest) {
                    return size() > 32;
                }
            });
    private static Object nullable(Object o) { return o == null ? JSONObject.NULL : o; }
    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(2 * bytes.length);
        for (byte b : bytes) out.append(Character.forDigit((b & 255) >>> 4,16))
                .append(Character.forDigit(b & 15,16));
        return out.toString();
    }
    private static JSONObject exception(Exception e) throws Exception {
        return obj("class",e.getClass().getName()).put("message",nullable(e.getMessage()));
    }

    private static IOException fail(String reason) { return new IOException(reason); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static JSONObject obj(String key, Object value) throws Exception {
        return new JSONObject().put(key, value);
    }
    private static void keys(JSONObject p, String... allowed) throws Exception {
        Set<String> names = new HashSet<>(Arrays.asList(allowed));
        for (Iterator<String> i = p.keys(); i.hasNext();) {
            if (!names.contains(i.next())) throw fail("invalid_parameters");
        }
    }
    private static final class Entry {
        final String handle = id();
        final File file;
        final long size;
        final String hash;
        Entry(File f, long n, byte[] digest) {
            file = f; size = n;
            hash = hex(digest);
        }
        JSONObject stat() throws Exception { return obj("handle", handle).put("size",size); }
    }
    private static Entry entry(Object handle) throws Exception {
        Entry e = selected.get(handle);
        if (e == null || !e.file.isFile()) throw fail("invalid_handle");
        return e;
    }
    private static JSONObject list() throws Exception {
        JSONArray files = new JSONArray();
        for (Entry e : selected.values()) files.put(e.stat());
        return obj("files", files);
    }
    public static JSONObject call(Context context, String method, JSONObject params) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) throw fail("worker_required");
        Context c = context.getApplicationContext();
        JSONObject p = params == null ? new JSONObject() : params;
        if ("battery.info".equals(method)) {
            keys(p);
            return BatteryInfo.read(c);
        }
        if ("device.info".equals(method)) {
            keys(p);
            return obj("sdk", Build.VERSION.SDK_INT).put("model", Build.MODEL)
                    .put("packageName", c.getPackageName()).put("uid",android.os.Process.myUid())
                    .put("supportedAbis",new JSONArray(Build.SUPPORTED_ABIS))
                    .put("dataAvailableBytes", new StatFs(Environment.getDataDirectory().getAbsolutePath())
                            .getAvailableBytes());
        }
        if ("pkg.status".equals(method)) {
            keys(p,"sessionId");
            Object value = p.opt("sessionId");
            if (!(value instanceof Integer) || (Integer)value < 0) throw fail("invalid_session_id");
            Install op = sessions.get(value);
            return op != null ? op.status() : obj("sessionId",value).put("state","unknown")
                    .put("status",JSONObject.NULL).put("statusMessage",JSONObject.NULL)
                    .put("legacyStatus",JSONObject.NULL);
        }
        if (!gate.tryLock()) throw fail("busy");
        try {
            switch (method) {
            case "files.pick":
                keys(p);
                return pick(c);
            case "files.list": keys(p); return list();
            case "fs.stat": keys(p,"handle"); return entry(p.opt("handle")).stat();
            case "fs.hash": {
                keys(p,"handle"); Entry e = entry(p.opt("handle"));
                return e.stat().put("sha256",e.hash);
            }
            case "pkg.parse": {
                keys(p,"handle");
                return inspect(c, entry(p.opt("handle")));
            }
            case "pkg.installApk":
                keys(p,"handle");
                return install(c,Collections.singletonList(entry(p.opt("handle"))));
            case "pkg.installSplits": {
                keys(p,"handles");
                JSONArray a = p.getJSONArray("handles");
                if (a.length()<1 || a.length()>MAX) throw fail("invalid_count");
                List<Entry> entries = new ArrayList<>();
                for (int i=0; i<a.length(); i++) {
                    Entry e = entry(a.get(i));
                    if (entries.contains(e)) throw fail("duplicate_handle");
                    entries.add(e);
                }
                return install(c,entries);
            }
            default: throw fail("unknown_method");
            }
        } finally { gate.unlock(); }
    }

    // UI state lives only until result, timeout, or destruction of the initiating Activity.
    private static final class Pick {
        final CompletableFuture<List<Uri>> result = new CompletableFuture<>();
        MainActivity owner;
        int code;
    }
    private static MainActivity foreground() throws Exception {
        MainActivity a = MainActivity.foregroundActivity();
        if (a == null || !a.hasWindowFocus()) throw fail("foreground_required");
        return a;
    }
    private static <T> T await(CompletableFuture<T> f, int seconds) throws Exception {
        try { return f.get(seconds,TimeUnit.SECONDS); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception) throw (Exception)e.getCause();
            throw fail("bridge_failed");
        }
    }
    private static JSONObject pick(Context c) throws Exception {
        if (importing.get()) throw fail("import_busy");
        Pick req = new Pick();
        UI.post(() -> {
            try {
                if (req.result.isDone()) return;
                MainActivity a = foreground();
                if (picker != null || nextCode > 65535) throw fail("picker_busy");
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                // Do not send a bridge request to a third-party picker activity.
                List<ResolveInfo> candidates = a.getPackageManager().queryIntentActivities(intent,
                        PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY);
                // resolveActivity can return a chooser rather than a concrete system handler.
                if (candidates.size() != 1) throw fail("no_unique_system_picker");
                ResolveInfo system = candidates.get(0);
                intent.setClassName(system.activityInfo.packageName,system.activityInfo.name);
                req.owner = a; req.code = nextCode++; picker = req;
                a.startActivityForResult(intent,req.code);
            } catch (Exception e) {
                req.result.completeExceptionally(e);
            }
        });
        List<Uri> uris;
        try { uris = await(req.result,120); }
        finally {
            req.result.cancel(false);
            UI.post(() -> { if (picker == req) picker = null; req.owner = null; });
        }
        ensureRoot(c);
        Map<String,Entry> batch = importBounded(c,uris);
        Map<String,Entry> old = selected; selected = batch;
        discard(old);
        return list();
    }
    static boolean pickerResult(MainActivity a,int code,int result,Intent data) {
        Pick req = picker;
        if (req == null || req.owner != a || req.code != code) return false;
        picker = null;
        try {
            if (result != Activity.RESULT_OK || data == null) throw fail("cancelled");
            LinkedHashSet<Uri> uris = new LinkedHashSet<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                if (clip.getItemCount()>MAX) throw fail("too_many_files");
                for (int i=0; i<clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            }
            if (data.getData()!=null) uris.add(data.getData());
            if (uris.isEmpty() || uris.size()>MAX) throw fail("invalid_selection");
            for (Uri uri : uris) {
                String auth = uri == null ? null : uri.getEncodedAuthority();
                if (auth == null || !"content".equals(uri.getScheme())
                        || !auth.matches("[a-zA-Z0-9_.-]{1,255}")
                        || auth.equalsIgnoreCase(a.getPackageName()+".shared"))
                    throw fail("invalid_provider");
                if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0
                        || a.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                    throw fail("missing_read_grant");
                ProviderInfo pi = a.getPackageManager().resolveContentProvider(auth,0);
                if (pi == null || pi.applicationInfo.uid == android.os.Process.myUid())
                    throw fail("invalid_provider");
            }
            req.result.complete(new ArrayList<>(uris));
        } catch (Exception e) { req.result.completeExceptionally(e); }
        return true;
    }

    private static void ensureRoot(Context c) throws Exception {
        if (root != null) return;
        File dir = new File(c.getCodeCacheDir(),"bridge-selection");
        if (!dir.isDirectory() && !dir.mkdir()) throw fail("storage_unavailable");
        File[] stale = dir.listFiles();
        if (stale == null) throw fail("storage_unavailable");
        for (File f : stale) if (!f.delete()) throw fail("storage_cleanup_failed");
        root = dir;
    }
    private static void discard(Map<String,Entry> files) {
        for (Entry e : files.values()) e.file.delete(); // stale entries swept on next process use
    }
    private static Map<String,Entry> importBounded(Context c,List<Uri> uris) throws Exception {
        // A broken provider can block in Binder. Never accumulate workers or publish partial files.
        if (!importing.compareAndSet(false,true)) throw fail("import_busy");
        CompletableFuture<Map<String,Entry>> done = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            Map<String,Entry> batch = new LinkedHashMap<>();
            try {
                long bytes = 0;
                for (Uri uri : uris) {
                    if (done.isCancelled()) throw fail("cancelled");
                    Entry e = copy(c,uri,LIMIT-bytes,done);
                    batch.put(e.handle,e); bytes += e.size;
                }
                if (!done.complete(batch)) discard(batch);
            } catch (Exception e) {
                discard(batch);
                done.completeExceptionally(e);
            } finally { importing.set(false); }
        },"dsh-saf-import");
        worker.start();
        try { return await(done,IMPORT_TIMEOUT_SECONDS); }
        catch (Exception e) {
            if (!done.cancel(false) && !done.isCompletedExceptionally()) discard(done.join());
            worker.interrupt();
            throw e;
        }
    }
    private static void preflight(long size,long remaining,long available) throws IOException {
        if (size < 0 || size > remaining || size > LIMIT) throw fail("quota_exceeded");
        if (available < size + RESERVE) throw fail("insufficient_space");
    }
    // Both passes stream the exact declared length. Each pass owns a fresh digest and buffer.
    private static byte[] transfer(InputStream in,OutputStream out,long size,
                                   CompletableFuture<?> cancel) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        long copied = 0;
        for (int n; (n=in.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted() || (cancel != null && cancel.isCancelled()))
                throw fail("cancelled");
            if (n == 0 || n > size-copied) throw fail("invalid_stream_size");
            out.write(buffer,0,n); digest.update(buffer,0,n); copied += n;
        }
        if (copied != size) throw fail("incomplete_file");
        return digest.digest();
    }
    private static Entry copy(Context c,Uri uri,long left,CompletableFuture<?> task) throws Exception {
        try (AssetFileDescriptor fd = c.getContentResolver().openAssetFileDescriptor(uri,"r")) {
            if (fd == null || !OsConstants.S_ISREG(Os.fstat(fd.getFileDescriptor()).st_mode))
                throw fail("regular_local_file_required");
            long expected = fd.getLength();
            preflight(expected,left,root.getUsableSpace());
            File f = File.createTempFile("selection-", ".apk", root);
            boolean keep = false;
            try {
                byte[] digest;
                try (InputStream in = fd.createInputStream(); OutputStream out = new FileOutputStream(f)) {
                    digest = transfer(in,out,expected,task);
                }
                Entry e = new Entry(f,expected,digest); keep = true; return e;
            } finally { if (!keep) f.delete(); }
        }
    }

    private static Object array(Object values) throws Exception {
        return values == null ? JSONObject.NULL : new JSONArray(values);
    }
    private static Object fingerprints(Signature[] certificates) throws Exception {
        if (certificates == null) return JSONObject.NULL;
        JSONArray hashes = new JSONArray();
        for (Signature cert : certificates)
            hashes.put(hex(MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())));
        return hashes;
    }
    // Read only the selected APK's binary manifest, never instantiate its code or use
    // resources from an installed package of the same name. Missing/unreadable != base.
    private static JSONObject manifest(Context c,File file) throws Exception {
        ApplicationInfo archive = new ApplicationInfo();
        archive.packageName = c.getPackageName()+".archiveprobe";
        archive.uid = android.os.Process.myUid();
        archive.sourceDir = archive.publicSourceDir = file.getAbsolutePath();
        android.content.res.Resources r = c.getPackageManager().getResourcesForApplication(archive);
        try (android.content.res.XmlResourceParser xml =
                     r.getAssets().openXmlResourceParser("AndroidManifest.xml")) {
            int event;
            do { event=xml.next(); }
            while (event!=org.xmlpull.v1.XmlPullParser.START_TAG &&
                    event!=org.xmlpull.v1.XmlPullParser.END_DOCUMENT);
            if (!"manifest".equals(xml.getName())) throw fail("no_manifest_root");
            String split = xml.getAttributeValue(null,"split");
            return obj("packageName",nullable(xml.getAttributeValue(null,"package")))
                    .put("splitName",nullable(split)).put("isSplit",split!=null && !split.isEmpty());
        }
    }
    private static JSONObject inspect(Context c,Entry e) throws Exception {
        int flags = PackageManager.GET_META_DATA | PackageManager.GET_CONFIGURATIONS
                | PackageManager.GET_PERMISSIONS | (Build.VERSION.SDK_INT >= 28
                ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
        JSONObject result = obj("flags",flags).put("isSplit",JSONObject.NULL);
        PackageInfo p = null;
        try {
            p = c.getPackageManager().getPackageArchiveInfo(e.file.getAbsolutePath(),flags);
            result.put("parseState",p == null ? "null" : "parsed");
        } catch (RuntimeException failure) {
            result.put("parseState","exception").put("exception",exception(failure));
        }
        if (p == null) result.put("packageInfo",JSONObject.NULL);
        else {
            JSONObject info = obj("packageName",nullable(p.packageName))
                    .put("versionName",nullable(p.versionName))
                    .put("versionCode",Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode)
                    .put("requestedPermissions",array(p.requestedPermissions))
                    .put("requestedPermissionsFlags",array(p.requestedPermissionsFlags))
                    .put("splitNames",array(p.splitNames)).put("splitRevisionCodes",array(p.splitRevisionCodes))
                    .put("baseRevisionCode",p.baseRevisionCode).put("sharedUserId",nullable(p.sharedUserId))
                    .put("configurationCount",p.configPreferences == null ? JSONObject.NULL : p.configPreferences.length)
                    .put("requestedFeatureCount",p.reqFeatures == null ? JSONObject.NULL : p.reqFeatures.length);
            ApplicationInfo app = p.applicationInfo;
            info.put("metaDataKeys",app == null || app.metaData == null ? JSONObject.NULL
                    : new JSONArray(new TreeSet<>(app.metaData.keySet())));
            info.put("minSdkVersion",app == null ? JSONObject.NULL : app.minSdkVersion)
                    .put("targetSdkVersion",app == null ? JSONObject.NULL : app.targetSdkVersion)
                    .put("applicationFlags",app == null ? JSONObject.NULL : app.flags);
            SigningInfo signing = Build.VERSION.SDK_INT >= 28 ? p.signingInfo : null;
            Signature[] signers = Build.VERSION.SDK_INT < 28 ? p.signatures
                    : signing == null ? null : signing.getApkContentsSigners();
            info.put("signerSha256",fingerprints(signers)).put("signingHistorySha256",
                    fingerprints(signing == null ? null : signing.getSigningCertificateHistory()));
            result.put("packageInfo",info);
            for (String key : Arrays.asList("packageName","versionName","versionCode"))
                result.put(key,info.get(key)); // retain the original success fields
        }
        // Inventory only; no extraction and no claim that META-INF proves APK signature validity.
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(e.file)) {
            if (zip.getEntry("AndroidManifest.xml") != null) {
                try {
                    JSONObject m = manifest(c,e.file);
                    result.put("manifest",m).put("isSplit",m.get("isSplit"));
                } catch (Exception failure) {
                    result.put("manifest",JSONObject.NULL).put("manifestException",exception(failure));
                }
            } else result.put("manifest",JSONObject.NULL);
            JSONArray names = new JSONArray(); int count = 0, chars = 0;
            Enumeration<? extends java.util.zip.ZipEntry> items = zip.entries();
            while (items.hasMoreElements()) {
                String name = items.nextElement().getName();
                if (!name.startsWith("META-INF/")) continue;
                count++;
                if (names.length() < 128 && name.length() <= 512 && chars + name.length() <= 8192) {
                    names.put(name); chars += name.length();
                }
            }
            result.put("metaInf",obj("entries",names).put("count",count)
                    .put("truncated",count != names.length()));
        } catch (IOException | RuntimeException failure) {
            result.put("metaInf",JSONObject.NULL).put("metaInfException",exception(failure));
        }
        return result;
    }

    private static void stage(InputStream in,OutputStream out,Entry e) throws Exception {
        if (!e.hash.equals(hex(transfer(in,out,e.size,null)))) throw fail("selected_file_hash_mismatch");
    }

    // One immutable staged payload per operation. The system validates split membership/signatures.
    private static JSONObject install(Context c,List<Entry> entries) throws Exception {
        if (Build.VERSION.SDK_INT < 33) throw fail("install_requires_api_33");
        Install previous = latest;
        List<String> handles = new ArrayList<>();
        long bytes = 0;
        for (Entry e : entries) { handles.add(e.handle); bytes += e.size; }
        if (previous != null) {
            if (previous.handles.equals(handles)) return previous.status();
            if (!previous.terminal) throw fail("install_busy");
        }
        CompletableFuture<MainActivity> ready = new CompletableFuture<>();
        UI.post(() -> {
            try { ready.complete(foreground()); }
            catch (Exception e) { ready.completeExceptionally(e); }
        });
        MainActivity origin = await(ready,5);
        if (!c.getPackageManager().canRequestPackageInstalls()) {
            CompletableFuture<String> choice = new CompletableFuture<>();
            UI.post(() -> {
                try {
                    if (foreground() != origin) throw fail("foreground_required");
                    if (!choice.isDone()) origin.showInstallSourceGuide(choice);
                } catch (Exception e) { choice.completeExceptionally(e); }
            });
            try {
                return obj("state","unknown_sources_disabled").put("sessionId",JSONObject.NULL)
                        .put("guide",await(choice,120)).put("requiresNewRequest",true);
            } finally { choice.cancel(false); }
        }
        PackageInfo base = c.getPackageManager().getPackageArchiveInfo(entries.get(0).file.getAbsolutePath(),0);
        // A null PackageInfo is not an installation verdict. Let PackageInstaller validate
        // the staged APK after explicit disclosure, but never target a known self-update.
        String pkg = base == null ? null : base.packageName;
        if (c.getPackageName().equals(pkg)) throw fail("use_app_update_channel");
        if (root.getUsableSpace() < bytes+RESERVE) throw fail("insufficient_space");
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        SessionParams params = new SessionParams(SessionParams.MODE_FULL_INSTALL);
        if (pkg != null) params.setAppPackageName(pkg);
        params.setSize(bytes);
        params.setRequireUserAction(SessionParams.USER_ACTION_REQUIRED);
        int sid = installer.createSession(params);
        Install op = new Install(c,installer,sid,pkg,handles);
        try (PackageInstaller.Session session = installer.openSession(sid)) {
            for (int i=0; i<entries.size(); i++) {
                Entry e = entries.get(i);
                String name = i==0 ? "base.apk" : "split"+i+".apk";
                try (InputStream in = new FileInputStream(e.file);
                     OutputStream out = session.openWrite(name,0,e.size)) {
                    stage(in,out,e);
                    session.fsync(out);
                }
            }
        } catch (Exception e) {
            try { installer.abandonSession(sid); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
        sessions.put(sid,op);
        latest = op;
        UI.post(() -> op.show(origin));
        return op.status();
    }
    private static final class Install {
        final Context c;
        final PackageInstaller installer;
        final int sid;
        final String token = id(), pkg;
        final List<String> handles;
        volatile String state = "awaiting_app_confirmation";
        volatile boolean terminal;
        AlertDialog dialog;
        BroadcastReceiver receiver;
        PendingIntent callback;
        Integer rawStatus, legacyStatus;
        String statusMessage;
        Exception localError, cleanupError;
        final Runnable expire = () -> finish("expired_status_unknown",true);
        Install(Context c,PackageInstaller installer,int sid,String pkg,List<String> handles) {
            this.c=c; this.installer=installer; this.sid=sid; this.pkg=pkg; this.handles=handles;
        }
        synchronized JSONObject status() throws Exception {
            return obj("sessionId",sid).put("operation",token).put("packageName",nullable(pkg)).put("state",state)
                    .put("status",nullable(rawStatus)).put("statusMessage",nullable(statusMessage))
                    .put("legacyStatus",nullable(legacyStatus))
                    .put("exception",localError == null ? JSONObject.NULL : exception(localError))
                    .put("cleanupException",cleanupError == null ? JSONObject.NULL : exception(cleanupError));
        }
        synchronized void received(Intent msg) {
            rawStatus = msg.hasExtra(PackageInstaller.EXTRA_STATUS)
                    ? msg.getIntExtra(PackageInstaller.EXTRA_STATUS,0) : null;
            statusMessage = msg.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            // EXTRA_LEGACY_STATUS is not in the public SDK stubs.
            String legacyKey = "android.content.pm.extra.LEGACY_STATUS";
            legacyStatus = msg.hasExtra(legacyKey) ? msg.getIntExtra(legacyKey,0) : null;
        }
        synchronized void failed(String reason, Exception e) {
            localError=e;
            finish(reason,true);
        }
        void show(MainActivity a) {
            try {
                if (foreground()!=a) throw fail("foreground_required");
                dialog = new AlertDialog.Builder(a).setTitle("安装所选应用？")
                        .setMessage((pkg == null ? "包名未能解析。请在系统安装界面核对应用身份，不确定请取消。" : pkg)
                                +"\n将向系统提交 "+handles.size()+" 个 APK。")
                        .setNegativeButton("取消",(d,w) -> finish("cancelled",true))
                        .setPositiveButton("继续安装",(d,w) -> commit(a))
                        .setOnCancelListener(d -> finish("cancelled",true)).create();
                dialog.setOwnerActivity(a);
                dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                dialog.show();
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
                UI.postDelayed(expire,120_000);
            } catch (Exception e) { failed("confirmation_unavailable",e); }
        }
        void commit(MainActivity a) {
            if (terminal) return;
            dialog = null;
            try {
                if (MainActivity.foregroundActivity()!=a) throw fail("foreground_required");
                String action = c.getPackageName()+".APK_RESULT."+id();
                receiver = new BroadcastReceiver() {
                    @Override public void onReceive(Context ignored,Intent msg) {
                        if (!action.equals(msg.getAction()) || terminal
                                || msg.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)!=sid) return;
                        received(msg);
                        if (rawStatus == null) { finish("unknown",false); return; }
                        int code = rawStatus;
                        if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            if (!"submitted".equals(state)) return;
                            try {
                                MainActivity current = foreground();
                                Intent confirmation = msg.getParcelableExtra(Intent.EXTRA_INTENT,Intent.class);
                                if (confirmation == null) throw fail("no_confirmation");
                                // This is the system installer callback, never RPC-supplied intent data.
                                current.startActivity(confirmation);
                                state = "awaiting_system_confirmation";
                            } catch (Exception e) { failed("confirmation_unavailable",e); }
                        } else if (code == PackageInstaller.STATUS_SUCCESS) finish("installed",false);
                        else if (code == PackageInstaller.STATUS_FAILURE_ABORTED) finish("aborted",false);
                        else if (code >= PackageInstaller.STATUS_FAILURE && code <= 8) finish("install_failed",false);
                        else finish("unknown",false);
                    }
                };
                c.registerReceiver(receiver,new IntentFilter(action),Context.RECEIVER_NOT_EXPORTED);
                // Installer must fill extras. Package-scoped + unique action, not a mutable implicit PI.
                callback = PendingIntent.getBroadcast(c,sid,new Intent(action).setPackage(c.getPackageName()),
                        PendingIntent.FLAG_MUTABLE);
                try (PackageInstaller.Session session = installer.openSession(sid)) {
                    session.commit(callback.getIntentSender());
                }
                state = "submitted";
                UI.removeCallbacks(expire); UI.postDelayed(expire,600_000);
            } catch (Exception e) { failed("commit_failed",e); }
        }
        synchronized void finish(String result,boolean abandon) {
            if (terminal) return;
            UI.removeCallbacks(expire);
            if (dialog!=null) { dialog.dismiss(); dialog=null; }
            if (receiver!=null) {
                try { c.unregisterReceiver(receiver); } catch (IllegalArgumentException e) { cleanupError=e; }
                receiver=null;
            }
            if (callback!=null) { callback.cancel(); callback=null; }
            if (abandon) {
                try { installer.abandonSession(sid); } catch (RuntimeException e) { cleanupError=e; }
            }
            state=result; terminal=true;
        }
    }
    static void paused(MainActivity a) {
        Install op = latest;
        if (op!=null && op.dialog!=null && op.dialog.getOwnerActivity()==a) op.finish("cancelled",true);
    }
    static void destroyed(MainActivity a) {
        Pick req = picker;
        if (req!=null && req.owner==a) {
            picker=null; req.result.completeExceptionally(fail("activity_destroyed"));
        }
        paused(a);
    }
}
