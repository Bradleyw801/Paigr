package com.textrelay.texts;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The heading of the two lists, texts and calls: the one on show in full, the other a step back, with a count of what
 * waits there. While calls have nothing to do with this inbox it's the app's name, as it always was.
 */
final class Tabs {
    final LinearLayout view;
    private final MainActivity a;
    private final boolean onCalls;
    private final TextView name, texts, calls, badge;

    Tabs(MainActivity a, boolean onCalls) {
        this.a = a;
        this.onCalls = onCalls;
        Ui ui = a.ui;
        view = new LinearLayout(a);
        view.setGravity(Gravity.CENTER_VERTICAL);
        name = heading("Paigr", ui.text);
        // On a narrow screen the buttons beside it leave the name little room: it shrinks before it wraps.
        name.setAutoSizeTextTypeUniformWithConfiguration(18, 27, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        view.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        boolean narrow = a.getResources().getConfiguration().screenWidthDp < 340;
        texts = heading("Texts", onCalls ? ui.text3 : ui.text);
        calls = heading("Calls", onCalls ? ui.text : ui.text3);
        for (TextView t : new TextView[] { texts, calls }) {
            t.setTextSize(narrow ? 21f : 25f);
            t.setPadding(0, a.ui.dp(6), 0, a.ui.dp(6));
        }
        TextView other = onCalls ? texts : calls;
        other.setBackground(ui.pressable(10));
        other.setFocusable(true);
        other.setClickable(true);
        other.setOnClickListener(v -> {
            if (onCalls) a.showList();
            else a.showCalls();
        });
        badge = ui.label("", 11.5f, Ui.HEAVY, 0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(ui.dp(19));
        badge.setPadding(ui.dp(5), 0, ui.dp(5), 0);
        badge.setBackground(ui.rounded(onCalls ? Ui.BRAND.base : ui.bad, 10));
        view.addView(texts);
        if (onCalls) badge();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(ui.dp(narrow ? 11 : 16));
        view.addView(calls, lp);
        if (!onCalls) badge();
        refresh();
    }

    private void badge() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, a.ui.dp(19));
        lp.setMarginStart(a.ui.dp(4));
        view.addView(badge, lp);
    }

    private TextView heading(String s, int color) {
        TextView t = a.ui.label(s, 27f, Ui.BLACK, color);
        t.setLetterSpacing(-0.025f);
        t.setSingleLine(true);
        return t;
    }

    /** Whether there are two lists to go between. */
    boolean on() {
        return onCalls || CallWords.used(a.inbox.relay) || !a.inbox.calls.items.isEmpty();
    }

    /** Brought in line with the inbox; says whether both lists are there. */
    boolean refresh() {
        boolean both = on();
        name.setVisibility(both ? View.GONE : View.VISIBLE);
        texts.setVisibility(both ? View.VISIBLE : View.GONE);
        calls.setVisibility(both ? View.VISIBLE : View.GONE);
        int n = onCalls ? a.inbox.unreadElsewhere() : a.inbox.calls.missed();
        badge.setVisibility(both && n > 0 ? View.VISIBLE : View.GONE);
        badge.setText(n > 99 ? "99+" : String.valueOf(n));
        String waiting = n == 0 ? "" : onCalls ? ", " + n + " unread" : ", " + n + " missed";
        (onCalls ? texts : calls).setContentDescription((onCalls ? "Texts" : "Calls") + waiting);
        return both;
    }
}
