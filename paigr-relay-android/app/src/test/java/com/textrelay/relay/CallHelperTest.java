package com.textrelay.relay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;

import com.textrelay.relay.shell.ICallShell;
import com.textrelay.relay.shell.ShellMain;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;
import rikka.shizuku.Shizuku;

/**
 * How the helper is started: as a command that hands itself over at the door, and Shizuku's own way when that fails.
 * Shizuku's own way alone isn't enough: on phones by several makers it crashes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CallHelperTest {
    private Application app;
    private FakeShizuku shizuku;
    private CallHelper helper;
    private final List<String> states = new ArrayList<>();

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        PackageInfo p = new PackageInfo();
        p.packageName = CallHelper.SHIZUKU;
        shadowOf(app.getPackageManager()).installPackage(p);
        CallHelper.COMMAND_MS = 400;
        CallHelper.SERVICE_MS = 400;
        helper = new CallHelper(app, () -> states.add(helper().state()));
        shizuku = new FakeShizuku();
    }

    private CallHelper helper() {
        return helper;
    }

    @After
    public void tearDown() {
        Shizuku.onBinderReceived(null, app.getPackageName());
        // Shizuku's library keeps its listeners for the life of the process, which here is every test's.
        for (String f : new String[] { "RECEIVED_LISTENERS", "DEAD_LISTENERS", "PERMISSION_LISTENERS" }) {
            ((List<?>) org.robolectric.util.ReflectionHelpers.getStaticField(Shizuku.class, f)).clear();
        }
        CallHelper.COMMAND_MS = 30_000;
        CallHelper.SERVICE_MS = 30_000;
        CallHelper.AGAIN_MS = 300_000;
        ShadowBinder.reset();
    }

    private interface Check {
        boolean yes();
    }

    private void until(Check c) throws InterruptedException {
        long end = System.currentTimeMillis() + 10_000;
        while (!c.yes() && System.currentTimeMillis() < end) {
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10));
            Thread.sleep(5);
        }
        assertTrue("not in 10 s; states " + states + ", commands " + shizuku.commands.size() + ", services " + shizuku.services + ", " + helper.story(), c.yes());
    }

    private void start() {
        helper.start();
        Shizuku.onBinderReceived(shizuku, app.getPackageName());
        shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    @Test
    public void itsStartedAsACommandAndComesToTheDoor() throws Exception {
        start();
        until(() -> shizuku.commands.size() == 1);
        assertEquals(CallHelper.STARTING, helper.state());
        String run = shizuku.commands.get(0);
        Matcher m = Pattern.compile("^exec /system/bin/app_process -Djava\\.class\\.path='[^']+' /system/bin --nice-name=com\\.textrelay\\.relay:calls "
                + "com\\.textrelay\\.relay\\.shell\\.ShellMain com\\.textrelay\\.relay\\.helper 0 ([0-9a-f]{32}) 2>&1$").matcher(run);
        assertTrue(run, m.matches());

        Shell shell = new Shell();
        assertNull("a wrong word gets nothing", helper.came("0123", shell));
        IBinder app = helper.came(m.group(1), shell);
        assertNotNull("something to watch", app);
        assertNull("and the word is good for once", helper.came(m.group(1), new Shell()));
        until(() -> CallHelper.READY.equals(helper.state()));
        assertEquals("prepared\n", helper.prepared());
        assertEquals("Shizuku's own way wasn't needed", 0, shizuku.services);
        assertEquals("command", helper.story());

        helper.stop();
        until(() -> shell.destroyed);
        assertFalse(CallHelper.READY.equals(helper.state()));
    }

    @Test
    public void aCommandThatFailsSaysWhyAndShizukusOwnWayIsTried() throws Exception {
        shizuku.says = "java.lang.NullPointerException: no such thing\n";
        start();
        until(() -> shizuku.services == 1);
        until(() -> CallHelper.FAILED.equals(helper.state()));
        String story = helper.story();
        assertTrue(story, story.startsWith("service\nit said: java.lang.NullPointerException: no such thing"));
        assertTrue(story, story.contains("it ended (1)"));
        assertTrue(story, story.contains("nothing from a service"));

        shizuku.says = null;
        helper.fix();   // "Retry" on the screen
        until(() -> shizuku.commands.size() == 2);
        assertEquals(CallHelper.STARTING, helper.state());
    }

    @Test
    public void aCommandThatNeverComesIsGivenUp() throws Exception {
        start();
        until(() -> shizuku.commands.size() == 1);
        until(() -> shizuku.services == 1);
        assertTrue("and ended", shizuku.killed);
        assertNull("too late", helper.came(word(0), new Shell()));
    }

    @Test
    public void whenNothingWorkedItsAllTriedAgainLater() throws Exception {
        CallHelper.AGAIN_MS = 1_000;
        shizuku.says = "";
        start();
        until(() -> CallHelper.FAILED.equals(helper.state()));
        assertEquals(1, shizuku.commands.size());
        shizuku.says = null;   // whatever it was is over
        until(() -> shizuku.commands.size() == 2);
        assertEquals("still what it is, to whoever looks", CallHelper.FAILED, helper.state());
        assertNotNull(helper.came(word(1), new Shell()));
        until(() -> CallHelper.READY.equals(helper.state()));
    }

    @Test
    public void aHelperThatEndsIsReplacedAndOneThatKeepsEndingWaitsLonger() throws Exception {
        start();
        long[] waits = new long[3];
        for (int i = 0; i < 3; i++) {
            int n = i + 1;
            until(() -> shizuku.commands.size() == n);
            Shell shell = new Shell();
            assertNotNull(helper.came(word(i), shell));
            until(() -> CallHelper.READY.equals(helper.state()));
            long ended = android.os.SystemClock.uptimeMillis();
            shell.end();
            until(() -> CallHelper.STARTING.equals(helper.state()));
            until(() -> shizuku.commands.size() == n + 1);
            waits[i] = android.os.SystemClock.uptimeMillis() - ended;
        }
        assertTrue(java.util.Arrays.toString(waits), waits[0] >= 2_000 && waits[0] < 3_000 && waits[1] >= 4_000 && waits[1] < 5_000 && waits[2] >= 8_000);
        assertEquals("never Shizuku's own way: the command works", 0, shizuku.services);
    }

    /** The word given to a command. */
    private String word(int command) {
        return shizuku.commands.get(command).replaceAll(".* ([0-9a-f]{32}) 2>&1$", "$1");
    }

    @Test
    public void theDoorIsForAndroidsShellOnly() {
        HelperDoor door = org.robolectric.Robolectric.buildContentProvider(HelperDoor.class).create(app.getPackageName() + ".helper").get();
        Bundle given = new Bundle();
        given.putBinder(ShellMain.HELPER, new Shell());
        ShadowBinder.setCallingUid(10123);
        try {
            door.call(ShellMain.HELPER, "a word", given);
            org.junit.Assert.fail("an app got in");
        } catch (SecurityException expected) {
            // what it's for
        }
        ShadowBinder.setCallingUid(Process.SHELL_UID);
        assertNull("nobody is waiting for that word", door.call(ShellMain.HELPER, "a word", given));
        assertNull(door.query(null, null, null, null, null));
    }

    /** The helper itself, as far as this app can tell. */
    private static final class Shell extends ICallShell.Stub {
        volatile boolean destroyed;
        private final List<IBinder.DeathRecipient> watchers = new ArrayList<>();

        @Override
        public void linkToDeath(IBinder.DeathRecipient recipient, int flags) {
            watchers.add(recipient);
        }

        /** It ends, for whatever reason. */
        void end() {
            for (IBinder.DeathRecipient r : watchers) r.binderDied();
        }

        @Override
        public void destroy() {
            destroyed = true;
        }

        @Override
        public String prepare() {
            return "prepared\n";
        }

        @Override
        public ParcelFileDescriptor open(int way) {
            return null;
        }

        @Override
        public void close() {
        }

        @Override
        public void hangUp() {
        }

        @Override
        public String about() {
            return "";
        }
    }

    /** Shizuku's server: allowed already, and it runs nothing. */
    private final class FakeShizuku extends IShizukuService.Stub {
        final List<String> commands = new ArrayList<>();
        volatile int services;
        volatile boolean killed;
        /** What a command prints before it ends; null for one that stays. */
        volatile String says;

        @Override
        public IRemoteProcess newProcess(String[] cmd, String[] env, String dir) {
            assertEquals("sh", cmd[0]);
            assertEquals("-c", cmd[1]);
            assertNull("Android's own environment", env);
            commands.add(cmd[2]);
            return new FakeProcess(says);
        }

        @Override
        public int addUserService(IShizukuServiceConnection conn, Bundle options) {
            services++;
            return 0;
        }

        @Override
        public void attachApplication(IShizukuApplication application, Bundle args) throws android.os.RemoteException {
            Bundle b = new Bundle();
            b.putInt("shizuku:attach-reply-uid", Process.SHELL_UID);
            b.putInt("shizuku:attach-reply-version", 13);
            b.putString("shizuku:attach-reply-secontext", "u:r:shell:s0");
            b.putBoolean("shizuku:attach-reply-permission-granted", true);
            application.bindApplication(b);
        }

        @Override public int getVersion() { return 13; }
        @Override public int getUid() { return Process.SHELL_UID; }
        @Override public int checkPermission(String permission) { return 0; }
        @Override public String getSELinuxContext() { return "u:r:shell:s0"; }
        @Override public String getSystemProperty(String name, String def) { return def; }
        @Override public void setSystemProperty(String name, String value) { }
        @Override public int removeUserService(IShizukuServiceConnection conn, Bundle options) { return 0; }
        @Override public void requestPermission(int code) { }
        @Override public boolean checkSelfPermission() { return true; }
        @Override public boolean shouldShowRequestPermissionRationale() { return false; }
        @Override public void exit() { }
        @Override public void attachUserService(IBinder binder, Bundle options) { }
        @Override public void dispatchPackageChanged(Intent intent) { }
        @Override public boolean isHidden(int uid) { return false; }
        @Override public void dispatchPermissionConfirmationResult(int uid, int pid, int code, Bundle data) { }
        @Override public int getFlagsForUid(int uid, int mask) { return 0; }
        @Override public void updateFlagsForUid(int uid, int mask, int value) { }
    }

    private final class FakeProcess extends IRemoteProcess.Stub {
        private final ParcelFileDescriptor[] out;
        private final boolean ends;

        FakeProcess(String says) {
            try {
                out = ParcelFileDescriptor.createPipe();
                ends = says != null;
                if (ends) {
                    try (OutputStream o = new ParcelFileDescriptor.AutoCloseOutputStream(out[1])) {
                        o.write(says.getBytes());
                    }
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override public ParcelFileDescriptor getOutputStream() { return null; }
        @Override public ParcelFileDescriptor getInputStream() { return out[0]; }
        @Override public ParcelFileDescriptor getErrorStream() { return null; }
        /** Until it's over, as the real one does: one that stays is only over when it's ended. */
        @Override
        public int waitFor() {
            while (!ends && !shizuku.killed) Thread.onSpinWait();
            return exitValue();
        }

        @Override public int exitValue() { return ends ? 1 : 137; }
        @Override public boolean alive() { return !ends && !shizuku.killed; }
        @Override public boolean waitForTimeout(long timeout, String unit) { return true; }

        @Override
        public void destroy() {
            shizuku.killed = true;
            try {
                out[1].close();
            } catch (java.io.IOException ignored) {
                // closed
            }
        }
    }
}
