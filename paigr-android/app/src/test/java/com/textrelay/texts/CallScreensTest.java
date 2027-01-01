package com.textrelay.texts;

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
import android.content.Intent;
import android.graphics.Rect;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.textrelay.calls.Wire;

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
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The call screen, the list of calls and the dial pad, drawn at the sizes of a small keypad phone, a smaller one yet, a
 * square screen and an ordinary phone, into app/build/screens; and what their buttons and a phone's own keys do.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w320dp-h427dp-hdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CallScreensTest {
    private RealInbox server;
    private Application app;
    private CallActivity screen;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("needs Node and the inbox server", RealInbox.available());
        app = RuntimeEnvironment.getApplication();
        Inbox.resetForTests();
        MainActivity.androidIdForTests = "5f3a9c2e7b1d4e60";
        server = new RealInbox("calls");
        Prefs p = new Prefs(app);
        p.setServer(server.origin);
        p.setLink(server.texts());
        routes(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS);
    }

    @After
    public void tearDown() {
        Inbox.resetForTests();
        MainActivity.androidIdForTests = null;
        if (server != null) server.close();
    }

    private void routes(int... types) {
        List<AudioDeviceInfo> all = new ArrayList<>();
        for (int t : types) all.add(AudioDeviceInfoBuilder.newBuilder().setType(t).build());
        shadowOf(app.getSystemService(AudioManager.class)).setAvailableCommunicationDevices(all);
    }

    private static Handset.Line line(String id, String state, String num, String name) {
        return new Handset.Line(Wire.obj("id", id, "state", state, "num", num, "name", name));
    }

    private static Handset.State state(Handset.Phase phase, String num, String name) {
        Handset.State s = new Handset.State();
        s.phase = phase;
        s.call = "a".repeat(32);
        s.num = num;
        s.name = name;
        s.conv = name.isEmpty() ? "" : "0123456789abcdef0123456789abcdef";
        s.link = "ok";
        if (phase == Handset.Phase.TALKING) {
            s.since = SystemClock.elapsedRealtime() - 83_000;
            s.sound = "ok";
            s.heard = true;
        }
        return s;
    }

    private void show(Handset.State s) throws Exception {
        Calls.get(app).changed(s);
        ShadowLooper.idleMainLooper();
        if (screen == null) screen = Robolectric.buildActivity(CallActivity.class).setup().get();
        ScreensTest.settle();
    }

    /** Everything there is to tap is on the screen, whole, and big enough to hit. */
    private static void fits(View v, String where) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v.isClickable() && v.getWidth() > 0) {
            Rect seen = new Rect();
            assertTrue(where + ": " + name(v) + " is off the screen", v.getGlobalVisibleRect(seen));
            assertEquals(where + ": " + name(v) + " is cut off below", v.getHeight(), seen.height());
            assertEquals(where + ": " + name(v) + " is cut off beside", v.getWidth(), seen.width());
        }
        if (v instanceof ViewGroup && !(v instanceof android.widget.AbsListView)) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) fits(((ViewGroup) v).getChildAt(i), where);
    }

    private static String name(View v) {
        return v.getContentDescription() != null ? String.valueOf(v.getContentDescription()) : v instanceof TextView ? String.valueOf(((TextView) v).getText()) : v.toString();
    }

    private static View button(View v, String words) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v.isClickable() && words.equals(name(v))) return v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            View f = button(((ViewGroup) v).getChildAt(i), words);
            if (f != null) return f;
        }
        return null;
    }

    private static String text(View v) {
        if (v.getVisibility() != View.VISIBLE) return "";
        StringBuilder b = new StringBuilder(v instanceof TextView ? ((TextView) v).getText() + "\n" : "");
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) b.append(text(((ViewGroup) v).getChildAt(i)));
        return b.toString();
    }

    private View root() {
        return screen.getWindow().getDecorView();
    }

    private void walk(String size) throws Exception {
        ScreensTest.noAnimations();
        show(state(Handset.Phase.RINGING, "+18015550142", "Maya Chen"));
        ScreensTest.shot(screen, "call-" + size + "-1-ringing");
        fits(root(), size + " ringing");
        assertNotNull(button(root(), "Answer"));
        assertNotNull(button(root(), "Decline"));
        show(state(Handset.Phase.CALLING, "8015550177", ""));
        ScreensTest.shot(screen, "call-" + size + "-2-calling");
        fits(root(), size + " calling");
        Handset.State s = state(Handset.Phase.TALKING, "+18015550142", "Maya Chen");
        show(s);
        ScreensTest.shot(screen, "call-" + size + "-3-talking");
        fits(root(), size + " talking");
        View pad = button(root(), "Keypad");
        if (pad != null) {
            pad.performClick();
            ScreensTest.shot(screen, "call-" + size + "-4-keypad");
            fits(root(), size + " keypad");
            button(root(), "Keypad, on").performClick();
        }
        s = state(Handset.Phase.TALKING, "+18015550142", "Maya Chen");
        s.waiting = line("b".repeat(32), "ringing", "8015550177", "");
        show(s);
        ScreensTest.shot(screen, "call-" + size + "-5-second");
        fits(root(), size + " second");
        assertTrue(text(root()).contains("(801) 555-0177 is calling"));
        s = state(Handset.Phase.TALKING, "+18015550142", "Maya Chen");
        s.held = line("b".repeat(32), "held", "8015550177", "");
        s.muted = true;
        show(s);
        ScreensTest.shot(screen, "call-" + size + "-6-held");
        fits(root(), size + " held");
        s = state(Handset.Phase.TALKING, "", "Conference call");
        s.people = Arrays.asList(line("b".repeat(32), "joined", "8015550177", ""), line("c".repeat(32), "joined", "8015550142", "Maya Chen"));
        s.sound = "none";
        s.heard = false;
        show(s);
        ScreensTest.shot(screen, "call-" + size + "-7-conference");
        fits(root(), size + " conference");
        s = state(Handset.Phase.ENDED, "8015550177", "");
        s.why = "unreachable";
        show(s);
        ScreensTest.shot(screen, "call-" + size + "-8-unreachable");
        fits(root(), size + " ended");
        assertNotNull(button(root(), "Call again"));
        assertTrue(text(root()).contains("Couldn't reach your relay phone"));
    }

    @Test
    public void aKeypadPhone() throws Exception {
        walk("keypad");
    }

    @Test
    @Config(qualifiers = "w240dp-h320dp-hdpi")
    public void aVerySmallOne() throws Exception {
        walk("tiny");
    }

    @Test
    @Config(qualifiers = "w360dp-h360dp-xhdpi")
    public void aSquareOne() throws Exception {
        walk("square");
    }

    @Test
    @Config(qualifiers = "w411dp-h731dp-420dpi")
    public void anOrdinaryOne() throws Exception {
        walk("phone");
    }

    @Test
    @Config(qualifiers = "w731dp-h411dp-land-420dpi")
    public void oneOnItsSide() throws Exception {
        walk("side");
    }
}
