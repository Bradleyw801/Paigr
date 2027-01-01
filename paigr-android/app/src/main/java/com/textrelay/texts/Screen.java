package com.textrelay.texts;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/** One of Texts' screens: built once, shown and hidden by MainActivity, told when the inbox changes. */
abstract class Screen {
    final MainActivity a;
    final Ui ui;
    final Inbox inbox;
    View root;

    Screen(MainActivity a) {
        this.a = a;
        this.ui = a.ui;
        this.inbox = a.inbox;
    }

    /** It's on screen now. */
    void shown() {}

    /** It left the screen. */
    void hidden() {}

    /** Back was pressed while it's on top: true when it handled that itself. */
    boolean back() {
        return false;
    }

    /** The status and navigation bars' sizes (or the keyboard's, when it's up). */
    void insets(int top, int bottom, boolean keyboard) {}

    void changed(int what, boolean end) {}

    /** A key pressed while it's on top: true when it took it. */
    boolean typed(KeyEvent e) {
        return false;
    }

    /** Its top is a conversation's colour (white status bar icons). */
    boolean coloredTop() {
        return false;
    }

    /** The highlight a row gets: a ripple under a finger, a filled bar for a keypad's arrows. */
    Drawable selector() {
        StateListDrawable keys = new StateListDrawable();
        GradientDrawable fill = ui.rounded(ui.dark ? ui.surface : ui.surface2, 16);
        GradientDrawable bar = ui.rounded(ui.text, 2);
        LayerDrawable focused = new LayerDrawable(new Drawable[] { new InsetDrawable(fill, ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(2)),
                new InsetDrawable(bar, ui.dp(8), ui.dp(16), 0, ui.dp(16)) });
        focused.setLayerWidth(1, ui.dp(3));
        focused.setLayerGravity(1, Gravity.START | Gravity.FILL_VERTICAL);
        keys.addState(new int[] { android.R.attr.state_focused }, focused);
        keys.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        LayerDrawable both = new LayerDrawable(new Drawable[] { ui.pressable(0), keys });
        both.setPadding(ui.dp(14), 0, ui.dp(6), 0);   // a list takes its selector's padding: none over the first row
        return both;
    }

    /** A small menu over the screen; its rows are action()s. */
    PopupWindow popup() {
        LinearLayout menu = new LinearLayout(a);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        menu.setBackground(ui.rounded(ui.dark ? ui.surface2 : ui.surface, 16));
        menu.setElevation(ui.dp(8));
        PopupWindow pop = new PopupWindow(menu, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pop.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        pop.setElevation(ui.dp(8));
        return pop;
    }

    View action(int icon, String label, boolean enabled, Runnable onClick) {
        TextView t = ui.label(label, 15f, Ui.BOLD, enabled ? ui.text : ui.text3);
        Drawable d = a.getDrawable(icon).mutate();
        d.setTint(enabled ? ui.text2 : ui.text3);
        d.setBounds(0, 0, ui.dp(19), ui.dp(19));
        t.setCompoundDrawablesRelative(d, null, null, null);
        t.setCompoundDrawablePadding(ui.dp(12));
        t.setPadding(ui.dp(12), ui.dp(11), ui.dp(18), ui.dp(11));
        t.setBackground(ui.pressable(12));
        t.setFocusable(enabled);
        t.setClickable(enabled);
        t.setEnabled(enabled);
        t.setContentDescription(label);
        if (enabled) t.setOnClickListener(v -> onClick.run());
        return t;
    }

    /** A printable character from a hardware keyboard, with nothing held that makes it a shortcut; 0 otherwise. */
    static int printable(KeyEvent e) {
        if (e.isCtrlPressed() || e.isAltPressed() || e.isMetaPressed()) return 0;
        int c = e.getUnicodeChar();
        return c > 0 && !Character.isISOControl(c) && !Character.isWhitespace(c) ? c : 0;
    }
}
