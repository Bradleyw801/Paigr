package com.textrelay.relay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.ParcelFileDescriptor;
import android.view.View;

import com.textrelay.relay.shell.ICallShell;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/** The relay phone's Calls screen: what's missing, one thing at a time, and what a tap on it does. Drawn into build/screens. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h400dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CallsScreenTest {
    private FakeHedy server;
    private Application app;
    private Relay relay;
    private int hungUp;

    @Before
    public void setUp() throws Exception {
        server = new FakeHedy();
        Relay.reset();
        app = RuntimeEnvironment.getApplication();
        relay = Relay.get(app);
        relay.prefs.setServer(server.baseUrl(), "");
        relay.prefs.setLink(new Link(server.baseUrl(), FakeHedy.TID, RelayTest.TOKEN, RelayTest.INBOX_KEY));
        server.link = relay.prefs.link();
        ReflectionHelpers.callStaticMethod(android.animation.ValueAnimator.class, "setDurationScale", ReflectionHelpers.ClassParameter.from(float.class, 0f));
        shadowOf(app.getPackageManager()).setSystemFeature(PackageManager.FEATURE_TELEPHONY, true);
    }

    @After
    public void tearDown() throws Exception {
        relay.prefs.setCalls(false);
        Relay.reset();
        server.close();
        RelayTest.settle();
    }

    /** The helper, as far as the screen can tell: it answers. */
    private ICallShell helper() {
        return new ICallShell.Stub() {
            @Override
            public String prepare() {
                return "";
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
                hungUp++;
            }

            @Override
            public String about() {
                return "";
            }

            @Override
            public void destroy() {
            }
        };
    }

    private static boolean shows(CallsActivity a, String words) {
        View v = RelayTest.findText(a.findViewById(android.R.id.content), words);
        return v != null && RelayTest.shown(v);
    }

    private void tapRow(CallsActivity a, String title) {
        View v = RelayTest.findText(a.findViewById(android.R.id.content), title);
        assertNotNull(title, v);
        while (v != null && !v.isClickable()) v = v.getParent() instanceof View ? (View) v.getParent() : null;
        assertNotNull(title + " does something", v);
        v.performClick();
        ShadowLooper.idleMainLooper();
    }

    private void look(CallsActivity a, String name) throws Exception {
        a.refresh();
        ShadowLooper.idleMainLooper();
        ScreensTest.full(a, name);
    }

    @Test
    public void whatsMissingOneThingAtATime() throws Exception {
        CallsActivity a = Robolectric.buildActivity(CallsActivity.class).setup().get();
        CallDesk desk = CallDesk.get(app);
        assertEquals("off until turned on", CallDesk.OFF, desk.state());
        assertTrue(shows(a, "Calls to this phone's number stay on this phone."));
        assertFalse(shows(a, "Status"));
        look(a, "calls-1-off");

        tapRow(a, "On");
        assertEquals(CallHelper.MISSING, desk.state());
        assertTrue(shows(a, "Get Shizuku"));
        look(a, "calls-2-missing");
        tapRow(a, "Get Shizuku");
        assertEquals(CallsActivity.SHIZUKU_URL, shadowOf(a).getNextStartedActivity().getDataString());

        // it's installed, and not running
        PackageInfo p = new PackageInfo();
        p.packageName = CallHelper.SHIZUKU;
        shadowOf(app.getPackageManager()).installPackage(p);
        ComponentName home = new ComponentName(CallHelper.SHIZUKU, "moe.shizuku.Main");
        shadowOf(app.getPackageManager()).addActivityIfNotPresent(home);
        IntentFilter launcher = new IntentFilter(Intent.ACTION_MAIN);
        launcher.addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(app.getPackageManager()).addIntentFilterForActivity(home, launcher);
        a.refresh();
        assertEquals(CallHelper.STOPPED, desk.state());
        look(a, "calls-3-stopped");
        tapRow(a, "Start Shizuku");
        Intent opened = shadowOf(app).getNextStartedActivity();
        assertEquals(CallHelper.SHIZUKU, opened.getComponent().getPackageName());

        // the helper runs, and Android hasn't been asked for calls yet
        ReflectionHelpers.setField(desk.helper, "shell", helper());
        a.refresh();
        assertEquals(CallDesk.PERMISSION, desk.state());
        look(a, "calls-4-permission");
        tapRow(a, "Allow calls");
        assertEquals(Manifest.permission.CALL_PHONE, shadowOf(a).getLastRequestedPermission().requestedPermissions[0]);
        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE);
        shadowOf(app.getSystemService(AppOpsManager.class)).setMode("android:manage_ongoing_calls", android.os.Process.myUid(), app.getPackageName(), AppOpsManager.MODE_ERRORED);
        a.refresh();
        assertEquals("the helper turns this on; here it couldn't", CallDesk.ACCESS, desk.state());
        assertTrue(shows(a, "Android held something back"));
        shadowOf(app.getSystemService(AppOpsManager.class)).setMode("android:manage_ongoing_calls", android.os.Process.myUid(), app.getPackageName(), AppOpsManager.MODE_ALLOWED);

        look(a, "calls-5-ready");
        assertEquals(CallDesk.READY, desk.state());
        assertTrue(shows(a, "Ready") && shows(a, "Start the test"));
        assertFalse("nothing left to tap there", ((View) RelayTest.findText(a.findViewById(android.R.id.content), "Ready").getParent().getParent()).isClickable());
        tapRow(a, "Start the test");
        assertTrue(desk.echoWaiting());
        look(a, "calls-6-test");
        a.onDestroy();
        assertFalse("a forgotten test answers nobody", desk.echoWaiting());

        // with Tor on there are none, and the inbox's plan can say no too
        relay.prefs.raw().edit().putBoolean("tor", true).apply();
        assertEquals(CallDesk.TOR, desk.state());
        relay.prefs.raw().edit().putBoolean("tor", false).apply();
        desk.heartbeatSaid(new JSONObject("{\"callsAllowed\":false}"));
        assertEquals(CallDesk.PLAN, desk.state());
        desk.heartbeatSaid(new JSONObject("{\"callsAllowed\":true}"));
        assertEquals(CallDesk.READY, desk.state());

        desk.setOn(false);
        assertEquals(CallDesk.OFF, desk.state());
    }

    /** This app starts again, `ago` after another device was last seen in a call, with Android in a call or not. */
    private void startsAgain(long ago, boolean inCall) throws Exception {
        relay.prefs.setCarriedAt(ago < 0 ? 0 : System.currentTimeMillis() - ago);
        ReflectionHelpers.setStaticField(CallDesk.class, "instance", null);
        shadowOf(app.getSystemService(android.telecom.TelecomManager.class)).setIsInCall(inCall);
        relay.prefs.setCalls(true);
        CallDesk desk = CallDesk.get(app);
        ReflectionHelpers.setField(desk.helper, "shell", helper());
        for (int i = 0; i < 2; i++) {
            desk.setOn(true);
            desk.exec.submit(() -> { }).get();
        }
    }

    @Test
    public void aCallThisAppLeftBehindIsEndedWhenItsBack() throws Exception {
        shadowOf(app).grantPermissions(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE);
        startsAgain(20_000, true);
        assertEquals("once", 1, hungUp);
        assertEquals(0, relay.prefs.carriedAt());
        startsAgain(-1, true);
        assertEquals("somebody at the phone itself is talking", 1, hungUp);
        startsAgain(20_000, false);
        assertEquals("it ended by itself", 1, hungUp);
        startsAgain(3600_000, true);
        assertEquals("another one by now", 1, hungUp);
        assertEquals(0, relay.prefs.carriedAt());
    }

    @Test
    public void everyStateHasItsWords() {
        for (String s : new String[] { CallDesk.READY, CallDesk.UNLINKED, CallDesk.NO_ANDROID, CallDesk.NO_PHONE, CallDesk.TOR, CallDesk.PLAN, CallDesk.PERMISSION, CallDesk.ACCESS,
                CallHelper.MISSING, CallHelper.STOPPED, CallHelper.ASKING, CallHelper.OLD, CallHelper.FAILED, CallHelper.STARTING }) {
            String[] w = CallsActivity.words(s);
            assertFalse(s, w[0].isEmpty() || w[0].equals("Off"));
            assertFalse(s, w[1].isEmpty());
        }
    }

    @Test
    public void theReportNamesNobody() throws Exception {
        CallDesk desk = CallDesk.get(app);
        desk.exec.submit(() -> desk.board.line("a".repeat(32), "ringing", false, "+18015550142", "Maya Chen", 1)).get();
        desk.exec.submit(() -> desk.board.over("a".repeat(32), "missed")).get();
        CallsActivity a = Robolectric.buildActivity(CallsActivity.class).setup().get();
        tapRow(a, "Copy a report");
        String report = String.valueOf(app.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText());
        assertTrue(report, report.contains("calls: ") && report.contains("helper: "));
        assertFalse(report, report.contains("555") || report.contains("Maya"));
        assertNull(desk.board.ownerLeg());
    }
}
