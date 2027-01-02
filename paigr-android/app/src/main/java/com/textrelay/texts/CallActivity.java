package com.textrelay.texts;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.textrelay.calls.Wire;

import java.util.ArrayList;
import java.util.List;

/**
 * A call, on the whole screen and over the lock screen, in the colour its conversation wears: who it is, how long it
 * has lasted, and what there is to do. Made for a finger and for a keypad alike: the green key answers, the digits go
 * down the line, a volume key quiets the ringing, and everything else is reached with the arrows.
 */
public class CallActivity extends Activity implements Calls.Listener {
    static final String ANSWER = "com.textrelay.texts.ANSWER", DIAL = "com.textrelay.texts.DIAL";
    private static final String NUM = "num", NAME = "name", CONV = "conv", SIM = "sim";
    private static final int REQ_MIC = 1;
    private static final int RED = 0xFFD8392F, GREEN = 0xFF1E8A5C;
    /** How long a call that went wrong stays on screen to be read. */
    private static final long READ_MS = 9_000;
    /** How long keys pressed with the keypad closed show in place of the number. */
    private static final long TYPED_MS = 4_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Calls calls;
    private Ui ui;
    private boolean small, tiny, low;
    /** The keypad leaves no room for more than one line about the call. */
    private boolean cramped;
    private FrameLayout stage;
    private Ui.Keycap key;
    private TextView status, name, number, hint;
    private LinearLayout second, secondButtons, held, controls, more, answering;
    private TextView secondText, heldText;
    private View pad;
    private TextView typed;
    private Control mute, keypad, speaker, hold, add, fix;
    private TextView text;
    private Big answer, decline, hangUp, close, again;
    private Ui.Snack snack;
    private Handset.State state = new Handset.State();
    /** What went wrong with the call that's over, kept on screen for a moment. */
    private Handset.State last;
    private boolean padOpen;
    private String keys = "";
    private long typedAt;
    /** What waits for the microphone: an answer, or a call to make. */
    private Intent waiting;
    private PowerManager.WakeLock near;
    /** Since when this screen has been up and lit; whether the phone has a hang-up key, and whether putting it to sleep ends a call (asleep). */
    private long lit;
    private boolean hangUpKey, sleepEnds;
    private int noteSeen;

    // ------------------------------------------------------------------ ways in

    private static Intent intent(Context c, String action) {
        Intent i = new Intent(c, CallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
        if (action != null) i.setAction(action);
        return i;
    }

    /** Shows the call there is; with ANSWER, answers it. */
    static void open(Context c, String action) {
        try {
            c.startActivity(intent(c, action));
        } catch (RuntimeException e) {
            android.util.Log.w("PaigrCalls", "no call screen from here: " + e);   // in the background: the notification is there
        }
    }

    static PendingIntent pending(Context c, String action) {
        return PendingIntent.getActivity(c, action == null ? 40 : 41, intent(c, action), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static Intent dialIntent(Context c, String num, String name, String conv, int sim) {
        return intent(c, DIAL).putExtra(NUM, num == null ? "" : num).putExtra(NAME, name == null ? "" : name).putExtra(CONV, conv == null ? "" : conv).putExtra(SIM, sim);
    }

    static PendingIntent pendingDial(Context c, String num, String name, String conv) {
        return PendingIntent.getActivity(c, 42, dialIntent(c, num, name, conv, 0), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Calls a number, or the person a conversation is with: a call of its own, or one more in the call that's on. */
    static void dial(Context c, String num, String name, String conv, int sim) {
        Calls calls = Calls.get(c);
        if (!calls.state().inCall() && calls.mayHear() && calls.phone.dial(num == null ? "" : num, sim)) return;   // the phone's own app shows it
        open(c, null, dialIntent(c, num, name, conv, sim));
    }

    private static void open(Context c, String action, Intent i) {
        try {
            c.startActivity(i);
        } catch (RuntimeException e) {
            android.util.Log.w("PaigrCalls", "no call screen from here: " + e);
        }
    }

    // ------------------------------------------------------------------ the screen

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        calls = Calls.get(this);
        Configuration night = new Configuration(getResources().getConfiguration());
        night.uiMode = night.uiMode & ~Configuration.UI_MODE_NIGHT_MASK | Configuration.UI_MODE_NIGHT_YES;   // light on a colour, whatever the phone's own is
        ui = new Ui(createConfigurationContext(night));
        small = night.screenHeightDp < 520;
        low = night.screenHeightDp < 410;
        tiny = night.screenHeightDp < 360;
        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        stage = new FrameLayout(this);
        setContentView(stage);
        build();
        stage.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets b = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            stage.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });
        WindowInsetsController c = w.getInsetsController();
        if (c != null) c.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            near = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "paigr:near");
            near.setReferenceCounted(false);
        }
        calls.listen(this);
        act(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        act(i);
    }

    private void act(Intent i) {
        String a = i == null ? null : i.getAction();
        if (!ANSWER.equals(a) && !DIAL.equals(a)) {
            if (!calls.state().busy() && last == null) finish();   // the call it was opened for is over
            return;
        }
        if (!calls.mayHear()) {
            waiting = i;
            KeyguardManager k = getSystemService(KeyguardManager.class);
            if (k != null && k.isKeyguardLocked()) k.requestDismissKeyguard(this, null);
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_MIC);
            return;
        }
        waiting = null;
        if (ANSWER.equals(a)) {
            calls.answer();
            return;
        }
        last = null;
        String num = i.getStringExtra(NUM), called = i.getStringExtra(NAME), conv = i.getStringExtra(CONV);
        i.setAction(null);   // made once: turning the phone doesn't call again
        if (calls.emergency(num)) {
            Handset.State s = new Handset.State();
            s.phase = Handset.Phase.ENDED;
            s.num = num;
            s.why = "emergency";
            over(s);
            return;
        }
        calls.dial(Wire.newCall(), num, called, conv, i.getIntExtra(SIM, 0));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != REQ_MIC || waiting == null) return;
        Intent i = waiting;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            act(i);
            return;
        }
        waiting = null;
        if (calls.state().busy()) {
            snack.show("Paigr needs the microphone to answer. Allow it in this phone's settings for Paigr.", 6_000);
            return;
        }
        Handset.State s = new Handset.State();
        s.phase = Handset.Phase.ENDED;
        s.num = i.getStringExtra(NUM);
        s.name = i.getStringExtra(NAME);
        s.conv = i.getStringExtra(CONV);
        s.why = "mic";
        over(s);
    }

    /** A round button with its word under it. */
    private final class Control {
        final LinearLayout view;
        final FrameLayout disc;
        final ImageView icon;
        final TextView label;
        private boolean lit;

        Control(int res, String word, Runnable onClick) {
            int side = ui.dp(tiny ? 40 : small ? 46 : 58);
            view = new LinearLayout(CallActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setGravity(Gravity.CENTER_HORIZONTAL);
            view.setFocusable(true);
            view.setClickable(true);
            view.setPadding(ui.dp(tiny ? 0 : 2), ui.dp(small ? 4 : 8), ui.dp(tiny ? 0 : 2), ui.dp(small ? 4 : 8));
            view.setBackground(ui.pressable(18));
            view.setOnClickListener(v -> onClick.run());
            disc = new FrameLayout(CallActivity.this);
            icon = ui.icon(res, Color.WHITE, 24);
            disc.addView(icon, new FrameLayout.LayoutParams(ui.dp(small ? 21 : 25), ui.dp(small ? 21 : 25), Gravity.CENTER));
            view.addView(disc, new LinearLayout.LayoutParams(side, side));
            label = ui.line(word, tiny ? 9.5f : small ? 11.5f : 13f, Ui.BOLD, 0xE6FFFFFF);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, ui.dp(small ? 3 : 6), 0, 0);
            view.addView(label);
            set(word, res, false);
        }

        void set(String word, int res, boolean on) {
            lit = on;
            if (!word.contentEquals(label.getText())) label.setText(word);
            view.setContentDescription(on ? word + ", on" : word);
            icon.setImageResource(res);
            icon.setImageTintList(android.content.res.ColorStateList.valueOf(on ? Ui.hueFor(hueOf(state)).base : Color.WHITE));
            disc.setBackground(ui.rounded(on ? Color.WHITE : 0x2EFFFFFF, 99));
        }

        void show(boolean there) {
            view.setVisibility(there ? View.VISIBLE : View.GONE);
        }

        /** Gone, but its place kept: the others stay in their columns. */
        void blank(boolean there) {
            view.setVisibility(there ? View.VISIBLE : small ? View.GONE : View.INVISIBLE);
        }
    }

    /** A wide button, its icon beside its word in the middle. */
    private final class Big {
        final LinearLayout view;
        private final TextView label;

        Big(String word, int icon, int color, Runnable onClick) {
            view = row();
            view.setBackground(ui.pressable(ui.rounded(color, 30), 30));
            view.setFocusable(true);
            view.setClickable(true);
            view.setOnClickListener(v -> onClick.run());
            if (!tiny) view.addView(ui.icon(icon, Color.WHITE, small ? 20 : 23));
            label = ui.line(word, small ? 15.5f : 17.5f, Ui.HEAVY, Color.WHITE);
            label.setPadding(ui.dp(tiny ? 0 : small ? 7 : 10), 0, 0, 0);
            view.addView(label);
            view.setContentDescription(word);
        }

        void say(String word) {
            label.setText(word);
            view.setContentDescription(word);
        }

        void show(boolean there) {
            view.setVisibility(there ? View.VISIBLE : View.GONE);
        }

        boolean there() {
            return view.getVisibility() == View.VISIBLE;
        }
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER);
        r.setBaselineAligned(false);
        return r;
    }

    private void build() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(ui.dp(14), ui.dp(small ? 4 : 18), ui.dp(14), ui.dp(small ? 8 : 22));

        // Who: beside the badge on a small screen, under it on a tall one.
        LinearLayout who = new LinearLayout(this);
        who.setOrientation(small ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        who.setGravity(Gravity.CENTER);
        key = new Ui.Keycap(ui);
        key.setGlass(true);
        int side = ui.dp(tiny ? 44 : small ? 54 : 96);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(side, side);
        if (small) klp.setMarginEnd(ui.dp(12));
        else klp.bottomMargin = ui.dp(16);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setGravity(small ? Gravity.START : Gravity.CENTER_HORIZONTAL);
        status = ui.label("", small ? 13.5f : 15.5f, Ui.HEAVY, 0xE6FFFFFF);
        name = ui.line("", small ? 21f : 31f, Ui.BLACK, Color.WHITE);
        name.setLetterSpacing(-0.02f);
        name.setAutoSizeTextTypeUniformWithConfiguration(small ? 15 : 20, small ? 21 : 31, 1, TypedValue.COMPLEX_UNIT_SP);
        number = ui.line("", small ? 13.5f : 16f, Ui.BOLD, 0xCCFFFFFF);
        hint = ui.label("", small ? 12.5f : 14f, Ui.BOLD, 0xE6FFFFFF);
        if (!small) for (TextView t : new TextView[] { status, name, number, hint }) t.setGravity(Gravity.CENTER);
        name.setPadding(0, ui.dp(small ? 1 : 4), 0, ui.dp(small ? 1 : 4));
        hint.setPadding(0, ui.dp(4), 0, 0);
        words.addView(status);
        words.addView(name, new LinearLayout.LayoutParams(small ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(small ? 27 : 42)));
        words.addView(number);
        words.addView(hint);
        who.addView(key, klp);
        who.addView(words, new LinearLayout.LayoutParams(small ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, small ? 1f : 0f));
        col.addView(who, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Somebody else, calling or on hold.
        second = panel();
        secondText = ui.label("", 14.5f, Ui.HEAVY, Color.WHITE);
        second.addView(secondText);
        secondButtons = row();
        secondButtons.setGravity(Gravity.END);
        secondButtons.addView(small("Decline", () -> calls.declineSecond()));
        secondButtons.addView(small(tiny ? "Answer" : "Answer and hold", () -> calls.answerSecond()));
        second.addView(secondButtons);
        col.addView(second, wide(ui.dp(8)));
        held = panel();
        held.setOrientation(LinearLayout.HORIZONTAL);
        held.setGravity(Gravity.CENTER_VERTICAL);
        heldText = ui.line("", 14.5f, Ui.HEAVY, Color.WHITE);
        held.addView(heldText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        held.addView(small("Swap", () -> calls.swap()));
        held.addView(small("Merge", () -> calls.merge()));
        col.addView(held, wide(ui.dp(8)));

        pad = pad();
        col.addView(pad, wide(ui.dp(4)));

        controls = row();
        mute = new Control(R.drawable.ic_mic_off, "Mute", () -> calls.mute(!state.muted));
        keypad = new Control(R.drawable.ic_dialpad, "Keypad", () -> openPad(!padOpen));
        speaker = new Control(R.drawable.ic_speaker, "Speaker", this::route);
        hold = new Control(R.drawable.ic_pause, "Hold", () -> calls.hold(!state.onHold));
        add = new Control(R.drawable.ic_plus, "Add call", this::addCall);
        fix = new Control(R.drawable.ic_retry, tiny ? "Silent?" : "No sound?", () -> {
            calls.fixSound();
            snack.show("Trying another way to the call's sound on the relay phone.", 3_000);
        });
        for (Control c : new Control[] { mute, keypad, speaker }) controls.addView(c.view, even());
        more = small ? controls : row();
        for (Control c : new Control[] { hold, add, fix }) more.addView(c.view, even());
        col.addView(controls, wide(0));
        if (!small) col.addView(more, wide(0));

        // The end of the screen: the one or two things that matter now.
        text = ui.textButton("Text instead", 0xE6FFFFFF, v -> textInstead());
        col.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        answering = row();
        decline = new Big("Decline", R.drawable.ic_call_end, RED, () -> calls.decline());
        answer = new Big("Answer", R.drawable.ic_call, GREEN, () -> act(intent(this, ANSWER)));
        again = new Big("Call again", R.drawable.ic_call, GREEN, this::callAgain);
        close = new Big("Close", R.drawable.ic_close, 0x38FFFFFF, this::finish);
        hangUp = new Big("Hang up", R.drawable.ic_call_end, RED, () -> calls.hangUp());
        for (Big b : new Big[] { decline, answer, close, again, hangUp }) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(tiny ? 42 : small ? 48 : 60), 1f);
            lp.setMargins(ui.dp(6), 0, ui.dp(6), 0);
            answering.addView(b.view, lp);
        }
        LinearLayout.LayoutParams alp = wide(0);
        alp.topMargin = ui.dp(small ? 6 : 14);
        alp.width = Math.min(getResources().getDisplayMetrics().widthPixels - ui.dp(28), ui.dp(420));
        col.addView(answering, alp);
        stage.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        snack = new Ui.Snack(ui, stage);
    }

    private LinearLayout panel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setBackground(ui.rounded(0x29FFFFFF, 18));
        p.setPadding(ui.dp(14), ui.dp(8), ui.dp(6), ui.dp(8));
        p.setVisibility(View.GONE);
        return p;
    }

    private TextView small(String word, Runnable onClick) {
        TextView t = ui.textButton(word, Color.WHITE, v -> onClick.run());
        t.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        return t;
    }

    private static LinearLayout.LayoutParams even() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private static LinearLayout.LayoutParams wide(int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottom;
        return lp;
    }

    /** The keys of a phone, for a phone that has none. */
    private View pad() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        typed = ui.line("", small ? 18f : 24f, Ui.HEAVY, Color.WHITE);
        typed.setEllipsize(android.text.TextUtils.TruncateAt.START);
        typed.setGravity(Gravity.CENTER);
        typed.setPadding(0, 0, 0, ui.dp(4));
        p.addView(typed, wide(0));
        for (String line : new String[] { "123", "456", "789", "*0#" }) {
            LinearLayout r = row();
            for (char k : line.toCharArray()) {
                TextView t = ui.button(String.valueOf(k), small ? 19f : 25f, Ui.HEAVY, Color.WHITE);
                t.setGravity(Gravity.CENTER);
                t.setBackground(ui.pressable(ui.rounded(0x1FFFFFFF, 16), 16));
                t.setFocusable(true);
                t.setOnClickListener(v -> press(k));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(tiny ? 30 : small ? 38 : 54), 1f);
                lp.setMargins(ui.dp(4), ui.dp(3), ui.dp(4), ui.dp(3));
                r.addView(t, lp);
            }
            p.addView(r, wide(0));
        }
        p.setVisibility(View.GONE);
        return p;
    }

    private void press(char k) {
        calls.key(k);
        keys += k;
        typed.setText(keys);
        typedAt = SystemClock.elapsedRealtime();
        if (padOpen) return;
        render();   // pressed on the phone's own keys: for a moment they're where the number is
        main.postDelayed(this::render, TYPED_MS + 50);
    }

    private void openPad(boolean open) {
        padOpen = open;
        typedAt = 0;
        render();
    }

    // ------------------------------------------------------------------ what it shows

    @Override
    public void call(Handset.State s) {
        Handset.State was = state;
        if (s.phase == Handset.Phase.IDLE) {
            if (was.phase == Handset.Phase.IDLE && last == null) return;
            state = s;
            if (last == null) finish();
            return;
        }
        if (!s.call.equals(was.call)) {
            keys = "";
            typed.setText("");
            padOpen = false;
            last = null;
            main.removeCallbacks(finishSoon);
        }
        state = s;
        if (s.phase == Handset.Phase.ENDED) {
            if (fine(s.why)) render();
            else over(s);
            return;
        }
        if (s.note != noteSeen) {
            noteSeen = s.note;
            if (!s.cant.isEmpty()) snack.show(CallWords.cant(s.cant), 4_000);
        }
        render();
        if (was.phase != s.phase) focus();
    }

    /** An end that explains itself: the screen just goes. */
    private static boolean fine(String why) {
        switch (why) {
            case "over":
            case "declined":
            case "missed":
            case "home":
            case "elsewhere":
            case "moved": return true;
            default: return false;
        }
    }

    private final Runnable finishSoon = this::finish;

    /** It didn't work out: why stays on screen long enough to read, with the next thing to do. */
    private void over(Handset.State s) {
        state = last = s;
        render();
        focus();
        main.removeCallbacks(finishSoon);
        main.postDelayed(finishSoon, READ_MS);
    }

    private static String hueOf(Handset.State s) {
        return !s.conv.isEmpty() ? s.conv : !s.num.isEmpty() ? Numbers.key(s.num) : "";
    }

    private String hueShown = "-";

    private void render() {
        Handset.State s = state;
        boolean rings = s.phase == Handset.Phase.RINGING, talks = s.phase == Handset.Phase.TALKING, ended = s.phase == Handset.Phase.ENDED;
        boolean bad = ended && !fine(s.why);
        String h = hueOf(s);
        if (!h.equals(hueShown)) {
            hueShown = h;
            Ui.Hue hue = h.isEmpty() ? Ui.BRAND : Ui.hueFor(h);
            stage.setBackground(ui.gradient(Ui.blend(hue.base, 0xFF14172E, 0.18f), Ui.blend(hue.partner, 0xFF14172E, 0.42f), GradientDrawable.Orientation.TOP_BOTTOM, 0));
        }
        boolean many = !s.people.isEmpty();
        String who = many ? names(s.people) : CallWords.who(s.name, s.num);
        key.set(h.isEmpty() ? Ui.BRAND : Ui.hueFor(h), who, many);
        if ("Private number".equals(who) || "Voicemail".equals(who)) key.setGlyph("Voicemail".equals(who) ? R.drawable.ic_voicemail : R.drawable.ic_person);
        name.setText(who);
        String under = many ? "Conference call" : CallWords.number(s.name, s.num);
        if (!padOpen && typedAt > 0 && SystemClock.elapsedRealtime() - typedAt < TYPED_MS) under = keys;
        cramped = low && padOpen && s.inCall();
        key.setVisibility(cramped ? View.GONE : View.VISIBLE);
        name.setVisibility(cramped ? View.GONE : View.VISIBLE);
        number.setText(under);
        number.setVisibility(under.isEmpty() || cramped ? View.GONE : View.VISIBLE);
        tick();

        boolean silent = talks && "none".equals(s.sound);
        hint.setText(silent ? "No sound from the relay phone. Tap \"" + fix.label.getText() + "\" to try another way."
                : bad && "mic".equals(s.why) ? "Allow it in this phone's settings for Paigr." : rings && s.sim > 0 ? "On SIM " + s.sim : "");
        hint.setVisibility(hint.getText().length() > 0 && !cramped ? View.VISIBLE : View.GONE);

        second.setVisibility(s.waiting != null ? View.VISIBLE : View.GONE);
        if (s.waiting != null) secondText.setText(CallWords.who(s.waiting.name, s.waiting.num) + " is calling");
        held.setVisibility(s.held != null && s.waiting == null ? View.VISIBLE : View.GONE);
        if (s.held != null) heldText.setText(CallWords.who(s.held.name, s.held.num) + " on hold");

        boolean in = s.inCall() && !ended;
        pad.setVisibility(in && padOpen ? View.VISIBLE : View.GONE);
        controls.setVisibility(in ? View.VISIBLE : View.GONE);
        more.setVisibility(in && (!small || controls == more) && !(padOpen && !small) ? View.VISIBLE : View.GONE);
        if (small) controls.setVisibility(in ? View.VISIBLE : View.GONE);
        mute.set(s.muted ? "Muted" : "Mute", R.drawable.ic_mic_off, s.muted);
        keypad.set("Keypad", R.drawable.ic_dialpad, padOpen);
        keypad.show(!tiny || talks);
        List<CallAudio.Route> routes = calls.audio.routes();
        CallAudio.Route r = calls.audio.route();
        boolean choice = routes.contains(CallAudio.Route.BLUETOOTH);
        speaker.set(choice ? r == CallAudio.Route.BLUETOOTH ? "Headset" : r == CallAudio.Route.SPEAKER ? "Speaker" : "Phone" : "Speaker",
                r == CallAudio.Route.BLUETOOTH ? R.drawable.ic_bluetooth : r == CallAudio.Route.HEADSET ? R.drawable.ic_headset : R.drawable.ic_speaker,
                r == CallAudio.Route.SPEAKER && routes.size() > 1);
        speaker.show(routes.size() > 1);
        hold.set(s.onHold ? "Resume" : "Hold", s.onHold ? R.drawable.ic_play : R.drawable.ic_pause, s.onHold);
        hold.blank(talks && s.held == null && !(small && padOpen));
        add.blank(talks && s.held == null && s.waiting == null && !(small && (padOpen || !s.heard)));
        // Only while nothing has come down the line, or somebody says so: most calls never need it.
        fix.blank(talks && !s.onHold && (!s.heard || !small) && !(small && padOpen));
        text.setVisibility(rings && (!s.conv.isEmpty() || !s.num.isEmpty()) && !tiny ? View.VISIBLE : View.GONE);
        decline.show(rings);
        answer.show(rings);
        hangUp.show(in);
        close.show(bad);
        boolean dialer = bad && "emergency".equals(s.why);
        again.show(bad && (dialer || "mic".equals(s.why) || !s.num.isEmpty() || !s.conv.isEmpty()));
        again.say(dialer ? "Open the dialer" : "mic".equals(s.why) ? "Settings" : "Call again");
        answering.setVisibility(ended && !bad ? View.INVISIBLE : View.VISIBLE);
        setVolumeControlStream(rings ? AudioManager.STREAM_RING : AudioManager.STREAM_VOICE_CALL);
        // Over a lock screen Android turns the screen off again after a few seconds: not while it rings. Nor during a call
        // on a phone with a hang-up key, where a screen that goes dark is that key (asleep).
        if (rings || s.inCall() && sleepEnds && !calls.shownElsewhere()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        nearEar(s.inCall() && r == CallAudio.Route.EARPIECE && !calls.shownElsewhere());
    }

    private static String names(List<Handset.Line> people) {
        List<String> out = new ArrayList<>();
        for (Handset.Line l : people) out.add(CallWords.who(l.name, l.num));
        return String.join(", ", out);
    }

    /** The line that says how it's going: once a second while someone is talking. */
    private final Runnable tick = this::tick;

    private void tick() {
        main.removeCallbacks(tick);
        Handset.State s = state;
        String t;
        switch (s.phase) {
            case RINGING: t = "Incoming call"; break;
            case ANSWERING: t = "Answering"; break;
            case STARTING: t = "Reaching your relay phone"; break;
            case CALLING: t = "Calling"; break;
            case TALKING:
                t = s.onHold ? "On hold" : "shaky".equals(s.link) ? "Reconnecting" : "opening".equals(s.sound) ? "Connecting the sound"
                        : CallWords.time(SystemClock.elapsedRealtime() - s.since);
                main.postDelayed(tick, 1_000 - (SystemClock.elapsedRealtime() - s.since) % 1_000);
                break;
            case ENDED: t = CallWords.over(s); break;
            default: t = ""; break;
        }
        if (cramped) t += ", " + name.getText();
        if (!t.contentEquals(status.getText())) status.setText(t);
    }

    /** Where the arrows start: on what the person most likely wants, and never on hanging up. */
    private void focus() {
        View v = answer.there() ? answer.view : close.there() ? close.view
                : speaker.view.getVisibility() == View.VISIBLE ? speaker.view : mute.view;
        v.requestFocus();
    }

    /** The screen goes dark against an ear. */
    private void nearEar(boolean on) {
        if (near == null) return;
        if (on && !near.isHeld()) near.acquire(6 * 3600_000L);
        else if (!on && near.isHeld()) near.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
    }

    // ------------------------------------------------------------------ what the buttons do

    private void route() {
        List<CallAudio.Route> there = calls.audio.routes();
        if (!there.contains(CallAudio.Route.BLUETOOTH)) {
            calls.audio.speaker(calls.audio.route() != CallAudio.Route.SPEAKER);
            return;
        }
        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        menu.setBackground(ui.rounded(ui.surface2, 16));
        PopupWindow pop = new PopupWindow(menu, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pop.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pop.setElevation(ui.dp(8));
        for (CallAudio.Route r : there) {
            String word = r == CallAudio.Route.BLUETOOTH ? calls.audio.headset() : r == CallAudio.Route.HEADSET ? "Wired headset" : r == CallAudio.Route.SPEAKER ? "Speaker" : "This phone";
            int icon = r == CallAudio.Route.BLUETOOTH ? R.drawable.ic_bluetooth : r == CallAudio.Route.HEADSET ? R.drawable.ic_headset
                    : r == CallAudio.Route.SPEAKER ? R.drawable.ic_speaker : R.drawable.ic_phone;
            TextView t = ui.label(word, 15f, Ui.BOLD, ui.text);
            Drawable d = getDrawable(icon).mutate();
            d.setTint(r == calls.audio.route() ? ui.link : ui.text2);
            d.setBounds(0, 0, ui.dp(19), ui.dp(19));
            t.setCompoundDrawablesRelative(d, null, null, null);
            t.setCompoundDrawablePadding(ui.dp(12));
            t.setPadding(ui.dp(12), ui.dp(11), ui.dp(18), ui.dp(11));
            t.setBackground(ui.pressable(12));
            t.setFocusable(true);
            t.setClickable(true);
            t.setOnClickListener(v -> {
                pop.dismiss();
                calls.audio.choose(r);
            });
            menu.addView(t);
        }
        menu.measure(0, 0);
        pop.showAsDropDown(speaker.view, 0, -speaker.view.getHeight() - menu.getMeasuredHeight());
        menu.getChildAt(0).requestFocus();
    }

    private void addCall() {
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_DIAL, ""));
    }

    /** Declines, and opens the conversation with whoever called. */
    private void textInstead() {
        Handset.State s = state;
        calls.decline();
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!s.conv.isEmpty()) i.putExtra(MainActivity.EXTRA_CONV, s.conv);
        else i.putExtra(MainActivity.EXTRA_TEXT_TO, s.num);
        KeyguardManager k = getSystemService(KeyguardManager.class);
        if (k != null && k.isKeyguardLocked()) k.requestDismissKeyguard(this, null);
        startActivity(i);
        finish();
    }

    private void callAgain() {
        Handset.State s = state;
        if ("emergency".equals(s.why)) {
            startActivity(new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", s.num, null)));
            finish();
            return;
        }
        if ("mic".equals(s.why)) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
            finish();
            return;
        }
        main.removeCallbacks(finishSoon);
        act(dialIntent(this, s.num, s.name, s.conv, s.sim));
    }

    // ------------------------------------------------------------------ keys

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        Handset.State s = state;
        boolean rings = s.phase == Handset.Phase.RINGING;
        if (e.getRepeatCount() > 0) return super.onKeyDown(code, e);
        switch (code) {
            case KeyEvent.KEYCODE_CALL:
                if (rings) act(intent(this, ANSWER));
                else if (s.waiting != null) calls.answerSecond();
                else if (s.held != null) calls.swap();
                return true;
            case KeyEvent.KEYCODE_ENDCALL:
                if (s.busy()) calls.hangUp();
                else finish();
                return true;
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (rings) act(intent(this, ANSWER));
                else calls.hangUp();
                return true;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
                if (rings && calls.ringer.ringing()) {
                    calls.silence();
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_MUTE:
                if (s.inCall()) calls.mute(!s.muted);
                return true;
            default: {
                char k = e.getNumber();
                if (e.getUnicodeChar() > 0 && "0123456789*#".indexOf(e.getUnicodeChar()) >= 0) k = (char) e.getUnicodeChar();
                if (s.inCall() && "0123456789*#".indexOf(k) >= 0) {
                    press(k);
                    return true;
                }
                break;
            }
        }
        return super.onKeyDown(code, e);
    }

    /** Back leaves the screen and not the call; the first one while it rings only quiets it. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (padOpen) {
            openPad(false);
            return;
        }
        if (state.phase == Handset.Phase.RINGING && calls.ringer.ringing()) {
            calls.silence();
            return;
        }
        if (state.busy()) moveTaskToBack(true);
        else finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        hangUpKey = PhoneApp.hangUpKey(this);   // each time: a keypad can be put on a phone
        sleepEnds = hangUpKey || PhoneApp.powerEnds(this);
        if (state.busy() || last != null) render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        lit = SystemClock.elapsedRealtime();
    }

    @Override
    protected void onStop() {
        nearEar(false);
        super.onStop();
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && !pm.isInteractive() && lit > 0 && SystemClock.elapsedRealtime() - lit > 1_000) asleep();
        lit = 0;
    }

    /**
     * Somebody put the phone to sleep with this screen up. During a call, on a phone with a hang-up key, it was that key
     * (Android shows it to no app) or the phone was closed, and both hang up: a call left open there would go on
     * listening to the room. So does the power key where Android is set to have it end calls. With a headset on, the
     * call stays in it. While it rings, the power key means quiet; a phone with a hang-up key may just be closed, and
     * goes on ringing.
     */
    private void asleep() {
        if (calls.shownElsewhere()) return;
        CallAudio.Route r = calls.audio.route();
        if (state.phase == Handset.Phase.RINGING) {
            if (!hangUpKey) calls.silence();
        } else if (state.inCall() && sleepEnds && r != CallAudio.Route.HEADSET && r != CallAudio.Route.BLUETOOTH) calls.hangUpAsleep();
    }

    @Override
    protected void onDestroy() {
        calls.unlisten(this);
        main.removeCallbacksAndMessages(null);
        nearEar(false);
        super.onDestroy();
    }
}
