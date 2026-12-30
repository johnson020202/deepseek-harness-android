package com.deepseek.dsh.android;

/** Host-side boundary checks; no APK or device required. */
public final class UpdateStartupTest {
    public static void main(String[] args) {
        long day = 86_400_000L;
        long now = 1_800_000_000_000L;
        expect(AppUpdates.due(0, now));                // first launch
        expect(!AppUpdates.due(now, now));             // same instant / process restart
        expect(!AppUpdates.due(now, now + day - 1));   // even across local midnight
        expect(AppUpdates.due(now, now + day));        // exact boundary
        expect(!AppUpdates.due(now, now - day));       // clock rollback
    }

    private static void expect(boolean value) {
        if (!value) throw new AssertionError();
    }
}
