package com.deepseek.dsh.android;

// Standalone JVM regression test; no device, installation or Android dependencies.
public final class StoragePromptPolicyTest {
    private static void eq(Object want, Object got) {
        if (!want.equals(got)) throw new AssertionError("expected " + want + ", got " + got);
    }

    public static void main(String[] args) {
        for (int sdk : new int[]{26, 28, 29}) eq(false, StoragePromptPolicy.usesSettings(sdk));
        for (int sdk : new int[]{30, 32, 33, 35, 36}) eq(true, StoragePromptPolicy.usesSettings(sdk));
        StoragePromptPolicy p = new StoragePromptPolicy();
        eq(StoragePromptPolicy.EXPLAIN, p.next(true, false, true));
        eq(false, p.beginMedia());
        eq(0, p.next(true, true, true));
        p.waitForStorageResult();
        eq(false, p.finish(StoragePromptPolicy.NOTIFY));
        eq(0, p.next(true, true, true));
        eq(true, p.finish(StoragePromptPolicy.STORAGE));
        eq(StoragePromptPolicy.NOTIFY, p.next(false, false, true)); // denied; don't nag
        eq(false, p.beginMedia());
        eq(0, p.next(false, true, true)); // retry while notification sheet owns the window
        p.finish(StoragePromptPolicy.NOTIFY);
        eq(StoragePromptPolicy.EXPLAIN, p.next(false, true, true));
        p.finish(StoragePromptPolicy.EXPLAIN); // user chose picker
        eq(0, p.next(false, false, true)); // no repeated notification request
        eq(true, p.beginMedia());
        eq(false, p.beginMedia());
        eq(0, p.next(false, true, false));
        p.finish(StoragePromptPolicy.MEDIA);
        eq(StoragePromptPolicy.EXPLAIN, p.next(false, true, false));
        StoragePromptPolicy restored = new StoragePromptPolicy();
        restored.restore(StoragePromptPolicy.STORAGE, true);
        eq(0, restored.next(false, false, true));
        restored.finish(StoragePromptPolicy.STORAGE);
        eq(0, restored.next(false, false, true));
        System.out.println("StoragePromptPolicyTest passed");
    }
}
