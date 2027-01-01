package com.textrelay.texts;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Across the top of the app while a call is on: who with and for how long, and the way back to it. */
final class CallStrip implements Calls.Listener {
    final TextView view;
    private final MainActivity a;
    private final Calls calls;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Handset.State state = new Handset.State();
    private boolean there;

    CallStrip(MainActivity a) {
        this.a = a;
        calls = Calls.get(a);
        view = a.ui.button("", 14f, Ui.HEAVY, 0xFFFFFFFF);
        view.setSingleLine(true);
        view.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        view.setBackground(a.ui.pressable(a.ui.rounded(0xFF1E8A5C, 0), 0));
        view.setFocusable(true);
        view.setVisibility(View.GONE);
        view.setOnClickListener(v -> CallActivity.open(a, null));
        a.stage.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        calls.listen(this);
    }

    /** What it takes of the screen under a status bar this high, which it runs up behind. */
    int height(int statusBar) {
        int own = there ? a.ui.dp(34) : 0;
        view.setPadding(a.ui.dp(16), statusBar, a.ui.dp(16), a.ui.dp(8));
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp.height != statusBar + own) {
            lp.height = statusBar + own;
            view.setLayoutParams(lp);
        }
        return own;
    }

    @Override
    public void call(Handset.State s) {
        state = s;
        boolean on = s.inCall() && !calls.shownElsewhere();
        if (on != there) {
            there = on;
            view.setVisibility(on ? View.VISIBLE : View.GONE);
            a.fit();
        }
        tick();
    }

    private final Runnable tick = this::tick;

    private void tick() {
        main.removeCallbacks(tick);
        if (!there) return;
        boolean talking = state.phase == Handset.Phase.TALKING;
        String who = CallWords.who(state.name, state.num);
        view.setText(who + ", " + (state.onHold ? "on hold" : talking ? CallWords.time(SystemClock.elapsedRealtime() - state.since) : "calling") + ". Tap to return");
        if (talking) main.postDelayed(tick, 1_000 - (SystemClock.elapsedRealtime() - state.since) % 1_000);
    }

    void gone() {
        calls.unlisten(this);
        main.removeCallbacks(tick);
    }
}
