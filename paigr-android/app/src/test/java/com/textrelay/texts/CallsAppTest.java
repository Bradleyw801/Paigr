package com.textrelay.texts;

import static com.textrelay.texts.ScreensTest.settle;
import static com.textrelay.texts.ScreensTest.waitFor;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.TelecomManager;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;

/**
 * Calls through the whole app, against the real self-hosted inbox with its socket, where the test is the relay phone.
 * Only WebRTC isn't here (its library is for phones): what the two phones say to each other through the inbox is.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w320dp-h427dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CallsAppTest {
    private RealInbox server;
    private Application app;
    private Link link;
    private String relayToken;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("needs Node and the inbox server", RealInbox.available(RealInbox.SELF_HOSTED));
        app = RuntimeEnvironment.getApplication();
        Inbox.resetForTests();
        MainActivity.androidIdForTests = "5f3a9c2e7b1d4e60";
        start("calls");
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS);
        ScreensTest.noAnimations();
    }

    private void start(String scenario) throws Exception {
        if (server != null) server.close();
        server = new RealInbox(scenario, RealInbox.SELF_HOSTED);
        Prefs p = new Prefs(app);
        p.setServer(server.origin);
        p.setLink(link = server.texts());
        relayToken = server.link.optString("relayToken");
    }

    @After
    public void tearDown() {
        Inbox.resetForTests();
        MainActivity.androidIdForTests = null;
        PhoneApp.hangUpKeyForTests = null;
        android.provider.Settings.Secure.putInt(app.getContentResolver(), "incall_power_button_behavior", 1);
        if (server != null) server.close();
    }

    // ------------------------------------------------------------------ being the relay phone

    private void relaySays(String call, JSONObject words, boolean ring) throws Exception {
        JSONObject r = server.call("POST", "/v2/call/signal", relayToken, new JSONObject().put("call", call).put("e", link.seal(words, Wire.aad(call, false))).put("ring", ring));
        assertEquals(200, r.optInt("_status"));
    }

    /** What the relay phone was told about a call, oldest first. */
    private List<JSONObject> relayHeard(String call) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONArray items = server.call("GET", "/v2/call/signal?call=" + call, relayToken, null).optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) out.add(link.open(items.optJSONObject(i).optString("e"), Wire.aad(call, true)));
        return out;
    }

    private boolean relayHeard(String call, String t) {
        try {
            for (JSONObject o : relayHeard(call)) if (t.equals(o.optString("t"))) return true;
            return false;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void callEnded(String num, String name, String how, long at) throws Exception {
        String id = Wire.newCall();
        JSONObject e = Wire.obj("num", num, "name", name, "out", false, "ts", at, "secs", 0, "how", how, "id", id);
        JSONObject r = server.call("POST", "/v2/relay/calls", relayToken, new JSONObject().put("items", new JSONArray()
                .put(new JSONObject().put("call", id).put("at", at).put("secs", 0).put("missed", "missed".equals(how)).put("e", link.seal(e, Wire.aadLog(id))))));
        assertTrue(r.optJSONArray("results").optJSONObject(0).optBoolean("ok"));
    }

    /** The relay phone's check-in, with how calls are there. */
    private void relayChecksIn(String calls) throws Exception {
        JSONObject r = server.call("POST", "/v2/relay/heartbeat", relayToken, new JSONObject().put("device", "Home phone").put("version", "1.6.0")
                .put("calls", new JSONObject().put("state", calls).put("sims", 1).put("voicemail", true)));
        assertEquals(200, r.optInt("_status"));
        assertTrue(r.optBoolean("callsAllowed"));
    }

    private MainActivity open() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        waitFor("the list", () -> a.list != null && a.inbox.loadedInbox && a.inbox.convs.size() >= 9);
        waitFor("the socket", () -> a.inbox.doorbellUp());
        return a;
    }

    private Notification note(int id) {
        return shadowOf(app.getSystemService(NotificationManager.class)).getNotification(id);
    }

    private static String text(View v) {
        if (v.getVisibility() != View.VISIBLE) return "";
        StringBuilder b = new StringBuilder(v instanceof TextView ? ((TextView) v).getText() + "\n" : "");
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) b.append(text(((ViewGroup) v).getChildAt(i)));
        return b.toString();
    }

    private static View tappable(View v, String words) {
        if (v.getVisibility() != View.VISIBLE) return null;
        CharSequence d = v.getContentDescription();
        if (v.isClickable() && (words.contentEquals(d == null ? "" : d) || v instanceof TextView && words.contentEquals(((TextView) v).getText()))) return v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            View f = tappable(((ViewGroup) v).getChildAt(i), words);
            if (f != null) return f;
        }
        return null;
    }

    private static boolean press(android.app.Activity a, int code) {
        boolean took = a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        ShadowLooper.idleMainLooper();
        return took;
    }

    private Intent nextCallScreen() {
        for (Intent i; (i = shadowOf(app).getNextStartedActivity()) != null; ) if (i.getComponent() != null && CallActivity.class.getName().equals(i.getComponent().getClassName())) return i;
        return null;
    }

    // ------------------------------------------------------------------ ringing

    @Test
    public void aCallRingsShowsAndIsDeclined() throws Exception {
        MainActivity a = open();
        String call = Wire.newCall();
        relaySays(call, Wire.obj("t", "ring", "num", "+18015550142", "name", "Maya Chen", "ts", System.currentTimeMillis()), true);
        Calls calls = Calls.get(app);
        waitFor("the ring", () -> calls.state().phase == Handset.Phase.RINGING);
        waitFor("its notification", () -> note(CallNotes.INCOMING_ID) != null);
        Notification n = note(CallNotes.INCOMING_ID);
        assertEquals(Notification.CATEGORY_CALL, n.category);
        assertNotNull("opens over the lock screen", n.fullScreenIntent);
        assertEquals("Maya Chen", String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE)));
        assertNotNull("with the app open, its screen comes at once", nextCallScreen());

        CallActivity s = Robolectric.buildActivity(CallActivity.class).setup().get();
        settle();
        assertTrue(text(s.getWindow().getDecorView()).contains("Maya Chen"));
        // A way to connect is looked for while it rings. (On this machine there's none to be had.)
        tappable(s.getWindow().getDecorView(), "Decline").performClick();
        waitFor("the relay phone to hear of it", () -> relayHeard(call, "decline"));
        waitFor("the notification to go", () -> note(CallNotes.INCOMING_ID) == null);
        assertFalse(calls.state().busy());
        // and it isn't rung again by a late word about it
        relaySays(call, Wire.obj("t", "ring", "num", "+18015550142", "name", "Maya Chen", "ts", System.currentTimeMillis()), true);
        settle();
        assertFalse(calls.state().busy());
        assertNotNull(a);
    }

    @Test
    public void answeredElsewhereItStops() throws Exception {
        open();
        String call = Wire.newCall();
        relaySays(call, Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
        waitFor("the ring", () -> Calls.get(app).state().phase == Handset.Phase.RINGING);
        relaySays(call, Wire.obj("t", "stop", "why", "answered", "leg", Wire.newLeg()), false);
        waitFor("the end", () -> !Calls.get(app).state().busy());
        waitFor("the notification to go", () -> note(CallNotes.INCOMING_ID) == null);
    }

    @Test
    public void whatWasSaidWhileThisPhoneWasOfflineIsCaughtUpOn() throws Exception {
        String over = Wire.newCall(), on = Wire.newCall();
        relaySays(over, Wire.obj("t", "ring", "num", "8015550188", "name", "Bo", "ts", System.currentTimeMillis()), true);
        relaySays(over, Wire.obj("t", "stop", "why", "missed"), false);
        open();
        settle();
        assertEquals("it rang and stopped: no ring now", "", Calls.get(app).state().call);
        assertNull(note(CallNotes.INCOMING_ID));
        Inbox.resetForTests();
        relaySays(on, Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
        open();
        waitFor("the call that's still ringing", () -> Calls.get(app).state().phase == Handset.Phase.RINGING && on.equals(Calls.get(app).state().call));
    }

    @Test
    public void withRingingOffItStaysQuietAndCanStillCall() throws Exception {
        new Prefs(app).setRingMode(Prefs.RING_OFF);
        MainActivity a = open();
        relaySays(Wire.newCall(), Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
        settle();
        assertEquals(Handset.Phase.IDLE, Calls.get(app).state().phase);
        assertNull(note(CallNotes.INCOMING_ID));
        nextCallScreen();
        a.call("8015550177", "", "");
        Intent i = nextCallScreen();
        assertEquals(CallActivity.DIAL, i.getAction());
    }

    @Test
    public void answeringAsksForTheMicrophoneFirst() throws Exception {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO);
        open();
        relaySays(Wire.newCall(), Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
        waitFor("the ring", () -> Calls.get(app).state().phase == Handset.Phase.RINGING);
        CallActivity s = Robolectric.buildActivity(CallActivity.class).setup().get();
        settle();
        press(s, KeyEvent.KEYCODE_CALL);
        assertEquals(Manifest.permission.RECORD_AUDIO, shadowOf(s).getLastRequestedPermission().requestedPermissions[0]);
        assertEquals("still ringing meanwhile", Handset.Phase.RINGING, Calls.get(app).state().phase);
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO);
        s.onRequestPermissionsResult(1, new String[] { Manifest.permission.RECORD_AUDIO }, new int[] { 0 });
        waitFor("the answer", () -> Calls.get(app).state().phase == Handset.Phase.ANSWERING);
    }

    @Test
    public void aVolumeKeyQuietsItAndBackLeavesItRinging() throws Exception {
        open();
        relaySays(Wire.newCall(), Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
        Calls calls = Calls.get(app);
        waitFor("the ring", () -> calls.state().phase == Handset.Phase.RINGING);
        ShadowLooper.idleMainLooper();
        CallActivity s = Robolectric.buildActivity(CallActivity.class).setup().get();
        calls.ringer.ring(false);
        boolean rang = calls.ringer.ringing();
        if (rang) {
            assertTrue(press(s, KeyEvent.KEYCODE_VOLUME_DOWN));
            assertFalse(calls.ringer.ringing());
        }
        s.onBackPressed();
        assertEquals(Handset.Phase.RINGING, calls.state().phase);
        assertFalse(s.isFinishing());
    }

    /** The phone goes to sleep with the call screen up, a while after it came. */
    private void sleeps(org.robolectric.android.controller.ActivityController<CallActivity> c, boolean sleeps) throws Exception {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
        shadowOf(app.getSystemService(android.os.PowerManager.class)).turnScreenOn(!sleeps);
        c.pause().stop();
        settle();
    }

    @Test
    public void aPhoneWithAHangUpKeyHangsUpWhenItsPutToSleep() throws Exception {
        open();
        Calls calls = Calls.get(app);
        for (String phone : new String[] { "plain", "with the key", "whose power key ends calls" }) {
            PhoneApp.hangUpKeyForTests = phone.equals("with the key");
            android.provider.Settings.Secure.putInt(app.getContentResolver(), "incall_power_button_behavior", phone.startsWith("whose") ? 2 : 1);
            boolean key = !phone.equals("plain");
            String call = Wire.newCall();
            relaySays(call, Wire.obj("t", "ring", "num", "8015550177", "ts", System.currentTimeMillis()), true);
            waitFor("the ring", () -> calls.state().phase == Handset.Phase.RINGING);
            ShadowLooper.idleMainLooper();
            org.robolectric.android.controller.ActivityController<CallActivity> c = Robolectric.buildActivity(CallActivity.class).setup();
            sleeps(c, true);
            assertEquals("asleep it still rings for whoever calls", Handset.Phase.RINGING, calls.state().phase);
            assertEquals("a power key keeps it quiet here, a closed phone doesn't", phone.equals("with the key"), calls.ringer.ringing());

            shadowOf(app.getSystemService(android.os.PowerManager.class)).turnScreenOn(true);
            c = Robolectric.buildActivity(CallActivity.class).setup();
            calls.answer();
            waitFor("answering", () -> calls.state().phase == Handset.Phase.ANSWERING);
            settle();
            int kept = c.get().getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            assertEquals("dark by itself is never that key", key, kept != 0);
            sleeps(c, false);
            assertTrue("leaving the screen leaves the call", calls.state().inCall());
            c = Robolectric.buildActivity(CallActivity.class).setup();
            sleeps(c, true);
            if (key) {
                waitFor("the relay phone to hear of it", () -> relayHeard(call, "decline"));
                assertFalse(calls.state().busy());
            } else {
                assertTrue("the power key only darkens the screen", calls.state().inCall());
                calls.hangUp();
                waitFor("the end", () -> !calls.state().busy());
            }
            shadowOf(app.getSystemService(android.os.PowerManager.class)).turnScreenOn(true);
        }
    }

    @Test
    public void aPhoneWithAHangUpKeyIsToldOfItsPhoneApp() throws Exception {
        PhoneApp.hangUpKeyForTests = true;
        shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY, true);
        relayChecksIn("ready");
        MainActivity a = open();
        a.showCalls();
        settle();
        View root = a.getWindow().getDecorView();
        assertTrue(text(root), text(root).contains("This phone's hang-up key only works with calls in its Phone app."));
        tappable(root, "Use it").performClick();
        assertTrue(a.prefs.phoneApp());
        assertEquals(Manifest.permission.READ_PHONE_STATE, shadowOf(a).getLastRequestedPermission().requestedPermissions[0]);
        a.onRequestPermissionsResult(shadowOf(a).getLastRequestedPermission().requestCode, PhoneApp.PERMISSIONS, new int[] { -1, -1 });
        settle();
        assertFalse("refused: calls stay here", a.prefs.phoneApp());
        assertTrue(text(root).contains("hang-up key"));

        shadowOf(app).grantPermissions(PhoneApp.PERMISSIONS);
        shadowOf(a).clearNextStartedActivities();
        tappable(root, "Use it").performClick();
        settle();
        assertEquals("the switch in Android's settings is the person's", TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS, shadowOf(a).getNextStartedActivity().getAction());
        if (!Calls.get(app).phone.enabled()) assertTrue(text(root), text(root).contains("turn Paigr on in Android's list"));
        ScreensTest.shot(a, "calls-14-phone-app");
        a.usePhoneApp(false);

        a.top().shown();
        settle();
        ScreensTest.shot(a, "calls-13-hang-up-key");
        tappable(root, "Not now").performClick();
        settle();
        assertFalse(text(root).contains("hang-up key"));
        a.top().shown();
        settle();
        assertFalse("asked once", text(root).contains("hang-up key"));
    }

    // ------------------------------------------------------------------ missed calls

    @Test
    public void missedCallsAreToldOfUntilSomebodyLooks() throws Exception {
        Sync sync = SyncService.sync(app);
        sync.link = link;
        sync.checkOnce(new Hedy(link));   // where "now" is
        assertNull("calls from before aren't news", note(CallNotes.MISSED_ID));
        long at = System.currentTimeMillis();
        callEnded("8015550177", "", "missed", at - 2_000);
        sync.checkOnce(new Hedy(link));
        ShadowLooper.idleMainLooper();
        Notification n = note(CallNotes.MISSED_ID);
        assertNotNull(n);
        assertEquals("Missed call", String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE)));
        assertEquals("(801) 555-0177", String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TEXT)));
        assertEquals("Call back", String.valueOf(n.actions[0].title));
        callEnded("8015550188", "Bo", "missed", at - 1_000);
        callEnded("8015550188", "Bo", "answered", at - 500);
        sync.checkOnce(new Hedy(link));
        sync.checkOnce(new Hedy(link));   // the log is read a little further back each time: said once
        n = note(CallNotes.MISSED_ID);
        assertEquals("2 missed calls", String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE)));
        assertEquals("Bo, (801) 555-0177", String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TEXT)));
        // looked at on another device
        server.call("POST", "/v2/calls/seen", link.token, new JSONObject().put("at", at));
        sync.checkOnce(new Hedy(link));
        ShadowLooper.idleMainLooper();
        assertNull(note(CallNotes.MISSED_ID));
    }

    // ------------------------------------------------------------------ the list and the dial pad

    @Test
    public void theListOfCalls() throws Exception {
        MainActivity a = open();
        assertTrue("two lists", text(a.list.root).contains("Texts\n") && text(a.list.root).contains("Calls\n"));
        ScreensTest.shot(a, "calls-0-texts");
        // the arrows go from one list to the other
        a.list.list.requestFocus();
        assertTrue(press(a, KeyEvent.KEYCODE_DPAD_RIGHT));
        waitFor("the calls", () -> a.calls != null && a.calls.groupsForTests().size() == 6);
        ScreensTest.shot(a, "calls-1-list");
        List<CallsScreen.Group> g = a.calls.groupsForTests();
        assertEquals("Maya Chen", g.get(0).newest().name);
        assertEquals("two missed calls in a row are one line", 2, g.get(1).calls.size());
        assertTrue(text(a.calls.root).contains("(801) 555-0177 (2)"));
        assertTrue(text(a.calls.root).contains("Private number"));
        // looked at: no news on any device
        waitFor("the inbox to know", () -> {
            try {
                return server.call("GET", "/v2/calls", link.token, null).optLong("seen") >= g.get(1).newest().ts;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertEquals(0, a.inbox.calls.missed());
        // a new one shows by itself, and is missed on the other list
        a.showList();
        callEnded("8015550123", "Bo", "missed", System.currentTimeMillis());
        waitFor("the new one", () -> a.inbox.calls.missed() == 1);
        ScreensTest.shot(a, "calls-2-badge");
        assertEquals("Calls, 1 missed", String.valueOf(tappable(a.list.root, "Calls, 1 missed").getContentDescription()));
        a.showCalls();
        settle();
        assertEquals("Bo", a.calls.groupsForTests().get(0).newest().name);
        // the green key calls whoever the arrows are on
        a.calls.list.requestFocusFromTouch();
        a.calls.list.setSelection(0);
        press(a, KeyEvent.KEYCODE_DPAD_DOWN);
        int at = a.calls.list.getSelectedItemPosition();
        assertTrue("the highlight is somewhere: " + at, at >= 0);
        shadowOf(app).clearNextStartedActivities();
        press(a, KeyEvent.KEYCODE_CALL);
        assertEquals(a.calls, a.top());
        assertEquals(a.calls.groupsForTests().get(at).newest().num, nextCallScreen().getStringExtra("num"));
        // one goes from every device, then all of them
        a.inbox.calls.remove(new ArrayList<>(a.calls.groupsForTests().get(0).calls));
        a.inbox.calls.removeAll();
        waitFor("the inbox's list to empty", () -> {
            try {
                return server.call("GET", "/v2/calls", link.token, null).optJSONArray("items").length() == 0;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        settle();
        assertTrue(text(a.calls.root).contains("No calls yet"));
        a.onBackPressed();
        assertEquals("back goes to the texts", a.list, a.top());
    }

    @Test
    public void theDialPadKnowsPeople() throws Exception {
        MainActivity a = open();
        a.showCalls();
        waitFor("the calls", () -> a.calls.groupsForTests().size() == 6);
        press(a, KeyEvent.KEYCODE_5);   // a digit in the list starts a number
        assertEquals(a.dial, a.top());
        a.dial.open("6292");            // MAYA
        settle();
        ScreensTest.shot(a, "calls-3-dial");
        assertEquals("Maya Chen", ((DialScreen.Person) a.dial.list.getAdapter().getItem(0)).name);
        assertEquals(1, a.dial.list.getAdapter().getCount());
        a.dial.open("2436");            // CHEN: any of a name's words
        assertEquals("Maya Chen", ((DialScreen.Person) a.dial.list.getAdapter().getItem(0)).name);
        a.dial.open("550177");
        assertEquals("8015550177", ((DialScreen.Person) a.dial.list.getAdapter().getItem(0)).num);
        a.dial.open("(801) 555-0199");
        assertEquals(0, a.dial.list.getAdapter().getCount());
        shadowOf(app).clearNextStartedActivities();
        press(a, KeyEvent.KEYCODE_CALL);
        Intent i = nextCallScreen();
        assertEquals(CallActivity.DIAL, i.getAction());
        assertEquals("8015550199", i.getStringExtra("num"));
        assertEquals("the pad has done its part", a.calls, a.top());
    }

    private void drawDial(String size) throws Exception {
        MainActivity a = open();
        a.showCalls();
        waitFor("the calls", () -> a.calls.groupsForTests().size() == 6);
        ScreensTest.shot(a, "calls-list-" + size);
        a.openDial("801");
        settle();
        ScreensTest.shot(a, "calls-dial-" + size);
        View call = tappable(a.dial.root, "Call"), zero = tappable(a.dial.root, "0");
        android.graphics.Rect r = new android.graphics.Rect();
        for (View v : new View[] { call, zero }) assertTrue(size, v.getGlobalVisibleRect(r) && r.height() == v.getHeight());
        assertTrue(size + ": " + a.dial.list.getHeight(), a.dial.list.getHeight() > 0);
    }

    @Test
    @Config(qualifiers = "w240dp-h320dp-hdpi")
    public void theDialPadOnATinyScreen() throws Exception {
        drawDial("tiny");
    }

    @Test
    @Config(qualifiers = "w360dp-h360dp-xhdpi")
    public void theDialPadOnASquareScreen() throws Exception {
        drawDial("square");
    }

    @Test
    @Config(qualifiers = "w411dp-h731dp-420dpi")
    public void theDialPadOnAPhone() throws Exception {
        drawDial("phone");
    }

    @Test
    public void aNumberTappedInAnotherAppOpensOnTheDialPad() throws Exception {
        MainActivity a = open();
        a.onNewIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("tel:%2B1801-555-0177")));
        settle();
        assertEquals(a.dial, a.top());
        assertEquals("+1801-555-0177", a.dial.field.getText().toString());
        assertEquals("nothing is called by itself", Handset.Phase.IDLE, Calls.get(app).state().phase);
    }

    @Test
    public void peopleAreFoundByKeysNumbersAndNames() {
        DialScreen.Person jose = new DialScreen.Person("José Ruiz-Ortega", "+18015550123", "");
        for (String t : new String[] { "", "5673", "7849", "678", "5550123", "801555", "jo", "ruiz", "josé r" }) assertTrue(t, DialScreen.fits(jose, t));
        for (String t : new String[] { "9999", "ortiz", "555012399", "zz" }) assertFalse(t, DialScreen.fits(jose, t));
        assertEquals("5673 7849 678342", DialScreen.onKeys("José Ruiz-Ortega"));
    }

    @Test
    public void emergencyNumbersGoToThePhonesOwnDialer() throws Exception {
        MainActivity a = open();
        shadowOf(app).clearNextStartedActivities();
        for (String n : new String[] { "911", "112" }) {
            a.call(n, "", "");
            settle();
            android.app.Dialog d = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            assertTrue(d.isShowing());
            tappable(d.getWindow().getDecorView(), "Open the dialer").performClick();
            Intent i = shadowOf(a).getNextStartedActivity();
            assertEquals(Intent.ACTION_DIAL, i.getAction());
            assertEquals("tel:" + n, i.getDataString());
        }
        assertEquals(Handset.Phase.IDLE, Calls.get(app).state().phase);
    }

    @Test
    public void whatKeepsCallsFromWorkingIsSaid() throws Exception {
        MainActivity a = open();
        a.showCalls();
        for (String[] w : new String[][] { { "shizuku_stopped", "Shizuku isn't running on the relay phone" }, { "off", "Calls are off." }, { "android", "needs Android 12" } }) {
            relayChecksIn(w[0]);
            waitFor("word of it", () -> w[0].equals(a.inbox.relay.calls));
            settle();
            assertTrue(w[0], text(a.calls.root).contains(w[1]));
            shadowOf(app).clearNextStartedActivities();
            a.call("8015550177", "", "");
            assertNull("nothing is dialled into the void", nextCallScreen());
        }
        ComponentName numbers = new ComponentName(app, "com.textrelay.texts.PhoneNumbers");
        relayChecksIn("off");
        waitFor("word of it", () -> "off".equals(a.inbox.relay.calls));
        assertEquals("no phone numbers from other apps without calls", android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, app.getPackageManager().getComponentEnabledSetting(numbers));
        relayChecksIn("ready");
        waitFor("word of it", () -> "ready".equals(a.inbox.relay.calls));
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, app.getPackageManager().getComponentEnabledSetting(numbers));
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO);
        a.changed(Inbox.RELAY, false);
        settle();
        ScreensTest.shot(a, "calls-4-microphone");
        tappable(a.calls.root, "Allow").performClick();
        assertEquals(Manifest.permission.RECORD_AUDIO, shadowOf(a).getLastRequestedPermission().requestedPermissions[0]);
    }

    @Test
    public void aConversationCallsAndSettingsSayHowCallsAre() throws Exception {
        MainActivity a = open();
        Model.Conv maya = null, crew = null;
        for (Model.Conv c : a.inbox.convs.values()) {
            if ("Maya Chen".equals(c.name)) maya = c;
            if (c.group) crew = c;
        }
        a.openConversation(maya.conv);
        settle();
        ScreensTest.shot(a, "calls-5-thread");
        shadowOf(app).clearNextStartedActivities();
        tappable(a.thread.root, "Call").performClick();
        Intent i = nextCallScreen();
        assertEquals(maya.conv, i.getStringExtra("conv"));
        a.onBackPressed();
        a.openConversation(crew.conv);
        settle();
        assertNull("nobody to call in a group", tappable(a.thread.root, "Call"));
        a.onBackPressed();
        a.openSettings();
        settle();
        String s = text(a.settings.root);
        assertTrue(s, s.contains("Calls are ready") && s.contains("When someone calls"));
        ScreensTest.shot(a, "calls-6-settings");
    }

    @Test
    public void anInboxWithoutCallsLooksAsItAlwaysDid() throws Exception {
        start("demo");
        MainActivity a = open();
        String s = text(a.list.root);
        assertTrue(s, s.startsWith("Paigr\n"));
        assertFalse(s, s.contains("Calls"));
        for (Model.Conv c : a.inbox.convs.values()) if ("Maya Chen".equals(c.name)) a.openConversation(c.conv);
        settle();
        assertNull(tappable(a.thread.root, "Call"));
        a.onBackPressed();
        a.openSettings();
        settle();
        assertFalse(text(a.settings.root).contains("When someone calls"));
    }

    @Test
    public void duringACallTheAppSaysSoAcrossItsTop() throws Exception {
        MainActivity a = open();
        Handset.State s = new Handset.State();
        s.phase = Handset.Phase.TALKING;
        s.call = Wire.newCall();
        s.name = "Maya Chen";
        s.num = "+18015550142";
        s.since = android.os.SystemClock.elapsedRealtime() - 65_000;
        Calls.get(app).changed(s);
        settle();
        ScreensTest.shot(a, "calls-7-strip");
        assertEquals(View.VISIBLE, a.strip.view.getVisibility());
        assertTrue(String.valueOf(a.strip.view.getText()), String.valueOf(a.strip.view.getText()).startsWith("Maya Chen, 1:"));
        shadowOf(app).clearNextStartedActivities();
        a.strip.view.performClick();
        assertNotNull(nextCallScreen());
        Calls.get(app).changed(new Handset.State());
        settle();
        assertEquals(View.GONE, a.strip.view.getVisibility());
    }

    // ------------------------------------------------------------------ the phone's own Phone app

    private PhoneLine line;

    private Connection incoming(String id) {
        Bundle b = new Bundle();
        b.putString(PhoneApp.EXTRA_ID, id);
        return line.onCreateIncomingConnection(PhoneApp.handle(app), new ConnectionRequest(PhoneApp.handle(app), null, b));
    }

    @Test
    public void thePhoneAppShowsAndEndsACall() throws Exception {
        open();
        shadowOf(app).grantPermissions(PhoneApp.PERMISSIONS);
        shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY, true);
        Calls calls = Calls.get(app);
        assertFalse(calls.phone.on());
        calls.phone.setOn(true);
        PhoneAccount account = null;
        for (PhoneAccount p : shadowOf(app.getSystemService(TelecomManager.class)).getAllPhoneAccounts()) account = p;
        assertNotNull(account);
        assertTrue(account.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER));
        assertFalse("the person's own screen stays Paigr's", account.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED));
        assertEquals(new ComponentName(app, PhoneLine.class), account.getAccountHandle().getComponentName());

        line = Robolectric.setupService(PhoneLine.class);
        assertEquals("nothing rings", DisconnectCause.CANCELED, incoming(Wire.newCall()).getDisconnectCause().getCode());
        String id = Wire.newCall();
        Handset.State s = new Handset.State();
        s.phase = Handset.Phase.RINGING;
        s.call = id;
        s.num = "+18015550142";
        s.name = "Maya Chen";
        calls.changed(s);
        Connection c = incoming(id);
        assertEquals(Connection.STATE_RINGING, c.getState());
        assertEquals("tel:+18015550142", Uri.decode(c.getAddress().toString()));
        assertEquals("Maya Chen", c.getCallerDisplayName());
        assertTrue(c.getAudioModeIsVoip());
        s = new Handset.State();
        s.phase = Handset.Phase.TALKING;
        s.call = id;
        s.all = java.util.Collections.singletonList(new Handset.Line(Wire.obj("id", id, "state", "active")));
        calls.changed(s);
        ShadowLooper.idleMainLooper();
        assertEquals(Connection.STATE_ACTIVE, c.getState());
        s = new Handset.State();
        s.phase = Handset.Phase.ENDED;
        s.call = id;
        s.why = "busy";
        calls.changed(s);
        ShadowLooper.idleMainLooper();
        assertEquals(Connection.STATE_DISCONNECTED, c.getState());
        assertEquals(DisconnectCause.BUSY, c.getDisconnectCause().getCode());
        assertFalse(PhoneLine.has(id));
        // an emergency number that got here anyway goes no further
        Connection no = line.onCreateOutgoingConnection(PhoneApp.handle(app), new ConnectionRequest(PhoneApp.handle(app), Uri.parse("tel:911"), new Bundle()));
        assertEquals(DisconnectCause.ERROR, no.getDisconnectCause().getCode());
        calls.phone.setOn(false);
    }
}
