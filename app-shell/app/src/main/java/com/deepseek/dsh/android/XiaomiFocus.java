package com.deepseek.dsh.android;

import android.app.Notification;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

/** Optional HyperOS focus template for a running task, never a second notification. */
final class XiaomiFocus {
    private static final String ICON = "miui.focus.pic_icon";

    private XiaomiFocus() {}

    static void attach(Context context, Notification.Builder builder, String chip) {
        if (!"Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)) return;
        try {
            if (Settings.System.getInt(context.getContentResolver(),
                    "notification_focus_protocol", 0) < 3) return;

            // Fixed labels only. Do not put conversation text or file names on the island/AOD.
            JSONObject pic = new JSONObject().put("type", 1).put("pic", ICON);
            JSONObject label = new JSONObject().put("title", chip);
            JSONObject big = new JSONObject().put("templateNo", 2)
                    .put("imageTextInfoLeft", new JSONObject()
                            .put("type", 1).put("picInfo", pic).put("textInfo", label))
                    .put("textInfo", new JSONObject().put("title", chip).put("content", "")
                            .put("showHighlightColor", true).put("narrowFont", false));
            JSONObject island = new JSONObject().put("islandProperty", 1)
                    .put("bigIslandArea", big)
                    .put("smallIslandArea", new JSONObject().put("picInfo", pic));
            JSONObject params = new JSONObject().put("protocol", 1)
                    .put("business", "dsh_task").put("updatable", true)
                    .put("filterWhenNoPermission", false).put("enableFloat", false)
                    .put("ticker", "DeepSeek Harness · " + chip).put("aodTitle", chip)
                    .put("param_island", island)
                    .put("baseInfo", new JSONObject().put("type", 2)
                            .put("title", "DeepSeek Harness").put("content", chip));

            Bundle pics = new Bundle();
            pics.putParcelable(ICON, Icon.createWithResource(context, R.mipmap.ic_launcher));
            Bundle extras = new Bundle();
            extras.putBundle("miui.focus.pics", pics);
            extras.putString("miui.focus.param", new JSONObject().put("param_v2", params).toString());
            builder.addExtras(extras);
        } catch (JSONException | RuntimeException ignored) {
            // The standard Android notification remains usable without the OEM template.
        }
    }
}
