package com.deepseek.dsh.android;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Host regression cases for the published Quiet contract and integrity gates. */
public final class UpdateFeedTest {
    static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    static String quiet(int code) {
        return "{\"tag_name\":\"quiet-workspace-abcdef0\",\"prerelease\":true,\"assets\":[{"
                + "\"id\":73,\"state\":\"uploaded\",\"size\":3,\"digest\":\"sha256:" + HASH
                + "\",\"name\":\"dsh-android-quiet-" + code + "-abcdef0.apk\"}]}";
    }

    public static void main(String[] args) throws Exception {
        String newer = quiet(14);
        UpdateFeed next = UpdateFeed.select("[" + newer + "," + quiet(12) + "]", 13);
        check(next != null && next.code == 14 && next.id == 73 && next.size == 3);
        check(UpdateFeed.select("[" + newer + "]", 14) == null);
        rejects(newer.replace("quiet-workspace-abcdef0", "quiet-workspace-abcdef1"));
        rejects(newer.replace("true", "false"));
        rejects(newer.replace("\"assets\":", "\"draft\":true,\"assets\":"));
        rejects(newer.replace("uploaded", "new"));
        rejects(newer.replace(HASH, "bad"));
        rejects(newer.replace("\"size\":3", "\"size\":314572801"));
        rejects(newer.replace("\"id\":73", "\"id\":0"));
        File file = File.createTempFile("update-test", ".apk");
        try {
            Files.writeString(file.toPath(), "abc"); check(next.matches(file));
            Files.writeString(file.toPath(), "abd"); check(!next.matches(file));
            Files.writeString(file.toPath(), "ab"); check(!next.matches(file));
        } finally { Files.delete(file.toPath()); }
    }

    static void rejects(String release) throws Exception {
        try { UpdateFeed.select("[" + release + "]", 13); }
        catch (IOException expected) { return; }
        throw new AssertionError("accepted invalid release");
    }

    static void check(boolean value) { if (!value) throw new AssertionError(); }
}
