package vin.lemon.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 首页入口契约：connect 与 reconnect 曾同时可见且都调用无参 launchRuntime()，
 * 属于重复入口。这里锁定布局只保留一个本机工作区入口，防止后续又加回第二个。
 */
public final class HomeEntryContractTest {
    @Test public void homeLayoutHasSingleLocalWorkspaceEntry() throws Exception {
        File layout = new File("src/main/res/layout/activity_main.xml");
        if (!layout.isFile()) {
            layout = new File("apps/android/app/src/main/res/layout/activity_main.xml");
        }
        assertTrue("layout not found: " + layout.getAbsolutePath(), layout.isFile());
        String xml = new String(Files.readAllBytes(layout.toPath()), StandardCharsets.UTF_8);
        assertEquals(1, count(xml, "android:id=\"@+id/connect\""));
        assertEquals(0, count(xml, "android:id=\"@+id/reconnect\""));
        assertEquals(0, count(xml, "@string/reconnect"));
    }

    @Test public void runtimeHardeningKeepsOneOwnerAndStaleResultsOut() throws Exception {
        String java = mainActivitySource();
        assertTrue(java.contains("AndroidRuntime.prepareAndStartServer(this)"));
        assertTrue(java.contains("resetGeneration += 1"));
        assertTrue(java.contains("starter != null || syncing || resetting"));
        assertTrue(java.contains("generation != resetGeneration"));
        assertTrue(java.contains("activePort != port"));
        assertTrue(java.contains("pendingInstallApk"));
        assertTrue(java.contains("resumePendingInstall()"));
        assertTrue(java.contains("UrlPolicy.localNavigation(activeOrigin, mirrorSessionHost, url)"));
        assertTrue(java.contains("isFileChooserSourceTrusted(source.getUrl())"));
        assertFalse(java.contains("pickerInFlight || source != webView || activeOrigin == null"));
    }

    @Test public void resetFailureReleasesStateAndNeverStartsAPartialRuntime() throws Exception {
        String reset = slice(mainActivitySource(), "private void confirmReset()", "private void showPrompt(");
        assertTrue(reset.contains("catch (RuntimeException exception)"));
        assertTrue(reset.contains("resetting = false;"));
        assertTrue(reset.contains("if (resetFailure != null)"));
        assertTrue(reset.contains("R.string.runtime_reset_failed"));
        int failureBranch = reset.indexOf("if (resetFailure != null)");
        String failureBody = reset.substring(failureBranch, reset.indexOf("return;", failureBranch));
        assertTrue(failureBody.contains("connectButton.setEnabled(false);"));
        assertTrue(reset.indexOf("return;", failureBranch)
                < reset.indexOf("startRuntime();", failureBranch));
        assertTrue(reset.contains("pendingOAuthCallback = null;"));
        assertTrue(reset.contains("deliveredOAuthCallback = null;"));
        assertTrue(reset.contains("deliveredOAuthGeneration = -1;"));
        assertTrue(reset.contains("pageGeneration += 1;"));
        assertTrue(reset.contains("afterRuntimeReady = null;"));
    }

    @Test public void resumeRecoveryCapturesIdentityOnMainThreadAndRejectsStalePages() throws Exception {
        String resume = slice(mainActivitySource(), "private void ensureLocalRuntimeOnResume(",
                "private void wakeLocalPage(");
        int workerStart = resume.indexOf("new Thread(");
        assertTrue(workerStart > resume.indexOf("final UrlPolicy.LocalOrigin previous = activeOrigin;"));
        assertTrue(workerStart > resume.indexOf("final int previousPort = activePort;"));
        assertTrue(workerStart > resume.indexOf("final int generation = resetGeneration;"));
        assertTrue(workerStart > resume.indexOf("final int expectedPageGeneration = pageGeneration;"));
        assertTrue(resume.contains("generation != resetGeneration"));
        assertTrue(resume.contains("expectedPageGeneration != pageGeneration"));
        assertTrue(resume.contains("webView != expectedView"));
        assertTrue(resume.contains("activeOrigin != previous"));
        assertTrue(resume.contains("UrlPolicy.rebaseLocalPage("));
    }

    @Test public void backHistoryRebuildsWebViewAcrossSessionBoundaries() throws Exception {
        String back = slice(mainActivitySource(), "private void navigateBack()", "@Override public void onBackPressed()");
        assertTrue(back.contains("navigationMatchesSession(activeOrigin, previousUrl)"));
        assertTrue(back.contains("webView.goBack();"));
        assertTrue(back.contains("launchRuntime(previousUrl);"));
    }

    @Test public void notificationPermissionRequestIsIndependentAndOneShot() throws Exception {
        String java = mainActivitySource();
        assertTrue(java.contains("PERMISSION_PREFERENCES = \"permissions\""));
        assertTrue(java.contains("permissionPreferences.getBoolean(NOTIFICATION_PERMISSION_REQUESTED, false)"));
        assertTrue(java.contains("permissionPreferences.edit().putBoolean(NOTIFICATION_PERMISSION_REQUESTED, true).apply()"));
    }

    @Test public void installResumeRequiresThePermissionSettingsCallback() throws Exception {
        String java = mainActivitySource();
        assertTrue(java.contains("() -> installPermissionRequested = true"));
        assertTrue(java.contains("if (pendingInstallApk == null || !installPermissionRequested) return;"));
        assertTrue(java.contains("!getPackageManager().canRequestPackageInstalls()"));
    }

    private static String mainActivitySource() throws Exception {
        File source = new File("src/main/java/vin/lemon/android/MainActivity.java");
        if (!source.isFile()) {
            source = new File("apps/android/app/src/main/java/vin/lemon/android/MainActivity.java");
        }
        assertTrue("MainActivity not found: " + source.getAbsolutePath(), source.isFile());
        return new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
    }

    private static String slice(String text, String start, String end) {
        int from = text.indexOf(start);
        int to = text.indexOf(end, from);
        assertTrue("missing source slice: " + start, from >= 0 && to > from);
        return text.substring(from, to);
    }

    private static int count(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
