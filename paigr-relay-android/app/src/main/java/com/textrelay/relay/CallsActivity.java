package com.textrelay.relay;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Calls: whether the ones to this phone's number ring on the other devices, what's still missing for that, and a test
 * that plays your own voice back to you, since only an ear can say that a call's sound gets through both ways.
 */
public class CallsActivity extends Activity {
    static final String SHIZUKU_URL = "https://shizuku.rikka.app/download/";
    private static final int ASK_PHONE = 4;

    private Relay relay;
    private CallDesk desk;
    private Ui ui;
    private Ui.Segmented onOff;
    private TextView about;
    private TextView needHead;
    private LinearLayout need;
    private Ui.Row now;
    private TextView testHead;
    private LinearLayout test;
    private TextView testLine;
    private TextView testStart;
    private LinearLayout testAnswers;
    private TextView restart;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1_000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        relay = Relay.get(this);
        desk = CallDesk.get(this);
        ui = new Ui(this);
        setContentView(build());
    }

    @Override
    protected void onResume() {
        super.onResume();
        desk.watch(() -> handler.post(this::refresh));
        desk.refresh();
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        desk.watch(null);
        handler.removeCallbacks(tick);
    }

    @Override
    protected void onDestroy() {
        if (desk.echoWaiting()) desk.echoNextCall(false);   // a forgotten test would answer a real call
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refresh();
    }

    private View build() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(24));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setMinimumHeight(ui.dp(56));
        top.addView(ui.iconButton(R.drawable.ic_back, "Back", ui.text, v -> finish()));
        TextView title = ui.label("Calls", 20f, Ui.BLACK, ui.text);
        title.setPadding(ui.dp(6), 0, 0, 0);
        top.addView(title);
        col.addView(top);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        box.setBackground(ui.rounded(ui.surface, 18));
        box.addView(ui.label("Calls on your other devices", 15.5f, Ui.BOLD, ui.text));
        onOff = ui.segmented(new String[] { "Off", "On" }, new String[] { "off", "on" }, v -> {
            desk.setOn("on".equals(v));
            refresh();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);
        box.addView(onOff.view, lp);
        about = ui.label("", 13f, Ui.BODY, ui.text3);
        about.setPadding(ui.dp(2), ui.dp(10), 0, 0);
        box.addView(about);
        col.addView(box);

        needHead = ui.section("Status");
        col.addView(needHead);
        need = ui.group();
        now = ui.row(R.drawable.ic_phone, ui.warn, "", v -> fix());
        need.addView(now.view);
        col.addView(need);

        testHead = ui.section("Check the sound");
        col.addView(testHead);
        test = new LinearLayout(this);
        test.setOrientation(LinearLayout.VERTICAL);
        test.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        test.setBackground(ui.rounded(ui.surface, 18));
        testLine = ui.label("", 14.5f, Ui.MEDIUM, ui.text);
        test.addView(testLine);
        testStart = ui.primary("Start the test", R.drawable.ic_phone, Ui.BRAND, v -> {
            desk.echoNextCall(!desk.echoWaiting());
            refresh();
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = ui.dp(12);
        test.addView(testStart, tlp);
        testAnswers = new LinearLayout(this);
        testAnswers.setOrientation(LinearLayout.VERTICAL);
        testAnswers.addView(ui.primary("I hear myself", R.drawable.ic_check, Ui.BRAND, v -> {
            desk.endEcho();
            Toast.makeText(this, "Calls work on this phone.", Toast.LENGTH_LONG).show();
        }), tlp);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = ui.dp(8);
        testAnswers.addView(ui.secondary("I don't. Try another way", R.drawable.ic_retry, v -> {
            desk.exec.execute(desk.sound::retry);
            Toast.makeText(this, "Changed. Speak again.", Toast.LENGTH_SHORT).show();
        }), nlp);
        test.addView(testAnswers);
        col.addView(test);

        // Shizuku 13.6 turns wireless debugging on and starts itself after a restart, from Android 13 on, where the network is one Android trusts for it.
        restart = ui.label("If this phone restarts, calls stop until Shizuku is running again. " + (Build.VERSION.SDK_INT >= 33
                ? "It usually starts by itself once the phone is back on this Wi-Fi network. If it doesn't, open it and start it. " : "Open it and start it. ")
                + "Your other devices tell you when that's what's missing.", 13f, Ui.BODY, ui.text3);
        restart.setPadding(ui.dp(8), ui.dp(14), ui.dp(8), 0);
        col.addView(restart);

        col.addView(ui.section("If calls don't work"));
        LinearLayout help = ui.group();
        Ui.Row copy = ui.row(R.drawable.ic_copy, Ui.BRAND.hi, "Copy a report", v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Paigr Relay", desk.report()));
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        });
        copy.sub("How calls are set up here. No numbers, no names.");
        help.addView(copy.view);
        col.addView(help);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(ui.bg);
        scroll.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /** What's missing, in words: a title, a line under it, and the word on its button (none: there's nothing to tap). */
    static String[] words(String state) {
        switch (state) {
            case CallDesk.READY: return new String[] { "Ready", "Calls ring on your other devices, and theirs go out from here", "" };
            case CallDesk.UNLINKED: return new String[] { "Link this phone first", "The main screen shows a code for Paigr", "" };
            case CallDesk.NO_ANDROID: return new String[] { "Needs Android 12", "This phone's Android keeps calls to its own Phone app", "" };
            case CallDesk.NO_PHONE: return new String[] { "No phone here", "This device can't make calls", "" };
            case CallDesk.TOR: return new String[] { "Off while on Tor", "Tor can't carry a call. Turn it off under More to use calls.", "" };
            case CallDesk.PLAN: return new String[] { "Not part of your inbox", "Your inbox server has calls turned off", "" };
            case CallDesk.PERMISSION: return new String[] { "Allow calls", "So it can place the calls you make elsewhere", "Allow" };
            case CallDesk.ACCESS: return new String[] { "Android held something back", "Its helper couldn't turn on following calls. Tap to try again.", "Retry" };
            case CallHelper.MISSING: return new String[] { "Get Shizuku", "A free app. It lets Paigr Relay reach the sound of a call, which Android keeps from every app.", "Get" };
            case CallHelper.STOPPED: return new String[] { "Start Shizuku", "Open it and follow its steps for wireless debugging, then come back. If Android asks about this network, choose \"Always allow\".", "Open" };
            case CallHelper.ASKING: return new String[] { "Allow it in Shizuku", "Choose \"Allow all the time\"", "Allow" };
            case CallHelper.OLD: return new String[] { "Update Shizuku", "This version is too old", "Open" };
            case CallHelper.FAILED: return new String[] { "The helper didn't start", "Tap to try again. If it keeps failing, try another version of Shizuku.", "Retry" };
            case CallHelper.STARTING: return new String[] { "Starting", "One moment", "" };
            default: return new String[] { "Off", "", "" };
        }
    }

    private void fix() {
        String s = desk.state();
        switch (s) {
            case CallHelper.MISSING: MainActivity.open(this, new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_URL)), null); break;
            case CallDesk.PERMISSION: {
                String[] both = { Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE };
                boolean asks = !relay.prefs.raw().getBoolean("asked_" + ASK_PHONE, false);
                for (String p : both) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED && shouldShowRequestPermissionRationale(p)) asks = true;
                relay.prefs.raw().edit().putBoolean("asked_" + ASK_PHONE, true).apply();
                if (asks) requestPermissions(both, ASK_PHONE);
                else MainActivity.open(this, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())), null);
                break;
            }
            case CallDesk.ACCESS:
                desk.helper.stop();
                handler.postDelayed(desk.helper::start, 1_500);
                break;
            default: desk.helper.fix(); break;
        }
        refresh();
    }

    void refresh() {
        boolean on = relay.prefs.calls();
        String s = desk.state();
        ui.select(onOff, on ? "on" : "off");
        about.setText(on ? "Someone calls this phone's number: the devices you have with you ring, and the first to answer has the call. Unanswered, it goes to voicemail as always."
                : "Calls to this phone's number stay on this phone.");
        int shown = on ? View.VISIBLE : View.GONE;
        needHead.setVisibility(shown);
        need.setVisibility(shown);
        String[] w = words(s);
        boolean ready = CallDesk.READY.equals(s);
        now.title.setText(w[0]);
        now.sub(w[1]);
        int color = ready ? ui.ok : ui.warn;
        now.icon.setBackground(ui.rounded(ui.chipBg(color), 9));
        ((ImageView) now.icon.getChildAt(0)).setImageTintList(android.content.res.ColorStateList.valueOf(color));
        ui.endValue(now, w[2], !w[2].isEmpty());
        now.view.setClickable(!w[2].isEmpty());
        now.view.setFocusable(!w[2].isEmpty());
        if (ready) {
            now.end.removeAllViews();
            now.end.addView(ui.icon(R.drawable.ic_check, ui.ok, 20));
        }

        boolean running = desk.echoRunning(), waiting = desk.echoWaiting();
        testHead.setVisibility(ready ? View.VISIBLE : View.GONE);
        test.setVisibility(ready ? View.VISIBLE : View.GONE);
        testLine.setText(running ? "Speak into the phone you're calling from. You should hear yourself a second later."
                : waiting ? "Now call this phone's number from another phone. It answers by itself."
                : "Call this phone from another one: it answers and plays your voice back to you, so you know both ways work.");
        testStart.setVisibility(running ? View.GONE : View.VISIBLE);
        testStart.setText(waiting ? "Stop waiting" : "Start the test");
        testAnswers.setVisibility(running ? View.VISIBLE : View.GONE);
        restart.setVisibility(on && relay.prefs.link() != null ? View.VISIBLE : View.GONE);
    }
}
