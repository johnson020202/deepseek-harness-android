package com.deepseek.dsh.android;

import android.content.Context;
import android.content.ContextWrapper;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;

public final class AndroidBridgeSmoke {
    private static JSONObject request(String address, String id, String method, JSONObject params) throws Exception {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(address, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(8000);
            String json = new JSONObject().put("id",id).put("method",method).put("params",params).toString();
            socket.getOutputStream().write((json+"\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String line = new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8)).readLine();
            JSONObject result = new JSONObject(line);
            if (!id.equals(result.getString("id"))) throw new AssertionError("response id mismatch");
            System.out.println(method+" "+result);
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
        File temp = new File(args[0]);
        Context context = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public String getPackageName() { return "com.deepseek.dsh.android.debug"; }
            @Override public File getFilesDir() { return temp; }
            @Override public File getCacheDir() { return temp; }
        };
        System.out.println("probeUid="+Process.myUid()+" sdk="+android.os.Build.VERSION.SDK_INT+" model="+android.os.Build.MODEL);
        try (BridgeServer server = new BridgeServer(context)) {
            if (!request(server.name,"r1","device.info",new JSONObject()).getBoolean("ok")) throw new AssertionError("info");
            if (!request(server.name,"r2","files.list",new JSONObject()).getBoolean("ok")) throw new AssertionError("list");
            if (request(server.name,"r3","pkg.parse",new JSONObject().put("handle","not-selected")).getBoolean("ok")) throw new AssertionError("unselected handle");
            if (request(server.name,"r4","fs.hash",new JSONObject().put("path","/storage/emulated/0/Download/random.apk")).getBoolean("ok")) throw new AssertionError("raw path");
        }
    }
}
