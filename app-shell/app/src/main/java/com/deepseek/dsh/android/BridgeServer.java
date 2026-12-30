package com.deepseek.dsh.android;

import android.content.Context;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import android.util.JsonReader;
import android.util.JsonToken;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** One request/response per abstract Unix socket. No HTTP, filesystem endpoint or automatic retries.
 * UTF-8 NDJSON: {id,method,params} -> {id,ok,result|error}.
 */
final class BridgeServer implements Closeable {
    private static final int MAX_REQUEST = 16 * 1024, MAX_RESPONSE = 256 * 1024;
    private static final int IO_MS = 5000;
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._:-]{0,127}");
    final String name = "dsh-" + UUID.randomUUID().toString().replace("-", "");
    private final Context app;
    private final LocalServerSocket listener;
    private final Set<LocalSocket> clients = new HashSet<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> daemon(r, "dsh-bridge-call"));
    private volatile boolean closed;

    BridgeServer(Context context) throws IOException {
        app = context.getApplicationContext();
        listener = new LocalServerSocket(name);
        daemon(this::accept, "dsh-bridge-listen").start();
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private void accept() {
        try {
            while (!closed) {
                LocalSocket peer = listener.accept();
                try {
                    // Never read a frame, allocate a worker, or dispatch before checking kernel identity.
                    Credentials cred = peer.getPeerCredentials();
                    if (cred == null || cred.getUid() != Process.myUid()) continue;
                    synchronized (this) {
                        if (closed) return;
                        final LocalSocket client = peer;
                        clients.add(client);
                        try {
                            workers.execute(() -> {
                                try { serve(client); }
                                catch (IOException ignored) { /* client left or IO deadline */ }
                                finally { synchronized (this) { clients.remove(client); } closePeer(client); }
                            });
                        } catch (java.util.concurrent.RejectedExecutionException full) {
                            clients.remove(peer);
                            continue;
                        }
                    }
                    peer = null; // ownership transferred
                } catch (IOException ignored) {
                    // Fail closed on credential lookup failure.
                } finally { if (peer != null) closePeer(peer); }
            }
        } catch (IOException ignored) {
            // No retry loop on a broken listener.
        } finally { close(); }
    }

    private void serve(LocalSocket socket) throws IOException {
        String line = readLine(socket);
        Object id = JSONObject.NULL;
        JSONObject p = null;
        String method = null;
        String reply;
        try (JsonReader reader = new JsonReader(new StringReader(line))) {
            Set<String> keys = new HashSet<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!keys.add(key)) throw invalid();
                switch (key) {
                    case "id":
                        if (reader.peek() == JsonToken.NUMBER) id = reader.nextLong();
                        else if (reader.peek() == JsonToken.STRING) {
                            String s = reader.nextString();
                            if (s.isEmpty() || s.length() > 128) throw invalid();
                            id = s;
                        } else throw invalid();
                        break;
                    case "method":
                        if (reader.peek() != JsonToken.STRING) throw invalid();
                        method = reader.nextString(); break;
                    case "params": p = readParams(reader); break;
                    default: throw invalid();
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || id == JSONObject.NULL || !allowed(method,p))
                throw invalid();
            try {
                JSONObject result = ApkBridge.call(app, method, p);
                reply = envelope(id, result, result == null ? "empty_result" : null);
            } catch (Exception e) { reply = envelope(id, null, e.toString()); }
        } catch (Exception malformed) { reply = envelope(id, null, "invalid_request"); }
        byte[] output = reply.getBytes(StandardCharsets.UTF_8);
        if (output.length > MAX_RESPONSE)
            output = envelope(id, null, "response_too_large").getBytes(StandardCharsets.UTF_8);
        socket.setSoTimeout(IO_MS);
        socket.getOutputStream().write(output);
        socket.getOutputStream().write(10);
    }

    private static IOException invalid() { return new IOException("invalid_request"); }

    private static String envelope(Object id, JSONObject result, String error) throws IOException {
        try {
            return new JSONObject().put("id",id).put("ok",error == null)
                    .put(error == null ? "result" : "error", error == null ? result : error).toString();
        } catch (org.json.JSONException e) { throw new IOException(e); }
    }

    private static String handle(JsonReader r) throws IOException {
        if (r.peek() != JsonToken.STRING) throw invalid();
        String value = r.nextString();
        if (!HANDLE.matcher(value).matches()) throw invalid();
        return value;
    }

    // Parse only this fixed-depth grammar. Untrusted nested objects never reach a recursive parser.
    private static JSONObject readParams(JsonReader r) throws Exception {
        JSONObject p = new JSONObject();
        r.beginObject();
        while (r.hasNext()) {
            String key = r.nextName();
            if (p.has(key)) throw invalid();
            switch (key) {
                case "handle": p.put(key,handle(r)); break;
                case "sessionId":
                    if (r.peek() != JsonToken.NUMBER) throw invalid();
                    int session = r.nextInt();
                    if (session < 0) throw invalid();
                    p.put(key,session); break;
                case "handles":
                    JSONArray a = new JSONArray();
                    Set<String> seen = new HashSet<>();
                    r.beginArray();
                    while (r.hasNext()) {
                        if (a.length() == 16) throw invalid();
                        String h = handle(r);
                        if (!seen.add(h)) throw invalid();
                        a.put(h);
                    }
                    r.endArray();
                    if (a.length() == 0) throw invalid();
                    p.put(key,a); break;
                default: throw invalid();
            }
        }
        r.endObject();
        return p;
    }

    private static boolean allowed(String method, JSONObject p) {
        if (method == null || p == null) return false;
        switch (method) {
            case "files.pick": case "files.list": case "device.info": case "battery.info": return p.length() == 0;
            case "fs.stat": case "fs.hash": case "pkg.parse": case "pkg.installApk":
                return p.length() == 1 && p.has("handle");
            case "pkg.installSplits": return p.length() == 1 && p.has("handles");
            case "pkg.status": return p.length() == 1 && p.has("sessionId");
            default: return false;
        }
    }

    private static String readLine(LocalSocket peer) throws IOException {
        InputStream in = peer.getInputStream();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        long end = SystemClock.elapsedRealtime() + IO_MS;
        while (true) {
            long remaining = end - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw invalid();
            peer.setSoTimeout((int) remaining);
            int n = in.read(chunk);
            if (n <= 0) throw invalid();
            int k = 0;
            while (k < n && chunk[k] != 10) k++;
            if (buffer.size() + k > MAX_REQUEST || k < n - 1) throw invalid();
            buffer.write(chunk,0,k);
            if (k != n) return StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(buffer.toByteArray())).toString();
        }
    }

    private static void closePeer(LocalSocket peer) {
        try { peer.close(); } catch (IOException ignored) {}
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try { Os.shutdown(listener.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (Exception ignored) {}
        try { listener.close(); } catch (IOException ignored) {}
        for (LocalSocket peer : clients) closePeer(peer);
        clients.clear();
        workers.shutdownNow();
    }
}
