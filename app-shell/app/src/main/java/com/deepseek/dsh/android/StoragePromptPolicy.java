package com.deepseek.dsh.android;

/** Main-thread ownership of permission UI. Only the matching callback can release it. */
final class StoragePromptPolicy {
    static final int EXPLAIN = 1, STORAGE = 2, NOTIFY = 3, MEDIA = 4;
    int owner;
    boolean notificationChecked;

    static boolean usesSettings(int sdk) { return sdk >= 30; }

    int next(boolean first, boolean retry, boolean missingNotification) {
        if (owner != 0) return 0;
        if (first || retry) return owner = EXPLAIN;
        if (!notificationChecked) {
            notificationChecked = true;
            if (missingNotification) return owner = NOTIFY;
        }
        return 0;
    }

    boolean beginMedia() {
        if (owner != 0) return false;
        owner = MEDIA;
        return true;
    }

    void waitForStorageResult() {
        if (owner != EXPLAIN) throw new IllegalStateException("No storage explanation");
        owner = STORAGE;
    }

    boolean finish(int expected) {
        if (owner != expected) return false;
        owner = 0;
        return true;
    }

    void restore(int savedOwner, boolean checked) {
        // System-owned sheets deliver their result to the recreated Activity.
        // Our own explanation must be rendered again.
        owner = savedOwner == EXPLAIN ? 0 : savedOwner;
        notificationChecked = checked;
    }
}
