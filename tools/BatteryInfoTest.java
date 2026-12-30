package com.deepseek.dsh.android;

import org.json.JSONObject;

/** Host regression tests; run with android.jar and a functional org.json on the JVM. */
public final class BatteryInfoTest {
    public static void main(String[] args) throws Exception {
        check(BatteryInfo.read(null), null, null, null);
        check(BatteryInfo.snapshot(50, 2000500), 50, 2000.5, 4001);
        check(BatteryInfo.snapshot(100, 4100000), 100, 4100, 4100);
        check(BatteryInfo.snapshot(19, 760000), 19, 760, null);
        check(BatteryInfo.snapshot(20, 800000), 20, 800, 4000);
        check(BatteryInfo.snapshot(0, 0), 0, 0, null);
        check(BatteryInfo.snapshot(50, 0), 50, null, null);
        check(BatteryInfo.snapshot(50, -1), 50, null, null);
        check(BatteryInfo.snapshot(50, Long.MIN_VALUE), 50, null, null);
        check(BatteryInfo.snapshot(Long.MIN_VALUE, 1000), null, 1, null);
        check(BatteryInfo.snapshot(101, 1000), null, 1, null);
        check(BatteryInfo.snapshot(20, Integer.MAX_VALUE), 20, 2147483.647, 10737418);
        System.out.println("BatteryInfoTest: 12 cases passed");
    }

    private static void check(JSONObject result, Number percent, Number remaining, Number full)
            throws Exception {
        field(result, "levelPercent", percent);
        field(result, "remainingMah", remaining);
        field(result, "estimatedFullChargeMah", full);
        field(result, "designCapacityMah", null);
    }

    private static void field(JSONObject result, String key, Number expected) throws Exception {
        Object actual = result.get(key); // Missing is not the same as explicitly unknown.
        if (expected == null ? actual != JSONObject.NULL
                : !(actual instanceof Number) || ((Number) actual).doubleValue() != expected.doubleValue()) {
            throw new AssertionError(key + ": expected " + expected + ", got " + actual);
        }
    }
}
