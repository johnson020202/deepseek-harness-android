package com.deepseek.dsh.android;

import android.content.Context;
import android.os.BatteryManager;

import org.json.JSONException;
import org.json.JSONObject;

/** On-demand battery readings. Every key is present; JSON null means unavailable, not zero. */
public final class BatteryInfo {
    private static final long UNKNOWN = Long.MIN_VALUE;
    // Below this level a one-point change in reported percentage shifts the estimate by >5%.
    private static final int MIN_ESTIMATE_PERCENT = 20;

    private BatteryInfo() {}

    public static JSONObject read(Context context) {
        BatteryManager manager = null;
        if (context != null) {
            try {
                manager = context.getSystemService(BatteryManager.class);
            } catch (RuntimeException unavailable) {
                // A restricted context or unavailable service must not break the caller.
            }
        }
        return snapshot(property(manager, BatteryManager.BATTERY_PROPERTY_CAPACITY),
                property(manager, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER));
    }

    private static long property(BatteryManager manager, int id) {
        if (manager == null) return UNKNOWN;
        try {
            // Unlike getIntProperty on older targets, getLongProperty has an unambiguous sentinel.
            return manager.getLongProperty(id);
        } catch (RuntimeException unavailable) {
            return UNKNOWN;
        }
    }

    static JSONObject snapshot(long percent, long chargeUah) {
        boolean hasLevel = percent >= 0 && percent <= 100;
        boolean hasCharge = chargeUah > 0 || (chargeUah == 0 && percent == 0);
        double remainingMah = chargeUah / 1000.0;
        try {
            return new JSONObject()
                    .put("levelPercent", hasLevel ? percent : JSONObject.NULL)
                    .put("remainingMah", hasCharge ? remainingMah : JSONObject.NULL)
                    .put("estimatedFullChargeMah", hasCharge && hasLevel && percent >= MIN_ESTIMATE_PERCENT
                            ? Math.round(remainingMah * 100 / percent) : JSONObject.NULL)
                    // No public design-capacity property; never substitute the extrapolated value.
                    .put("designCapacityMah", JSONObject.NULL);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible); // Constant keys and only finite numbers or JSON null.
        }
    }
}
