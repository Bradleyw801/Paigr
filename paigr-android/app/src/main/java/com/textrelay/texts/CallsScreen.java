package com.textrelay.texts;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** The relay phone's calls, newest first, with a way back to everyone in them, and what keeps calls from working. */
final class CallsScreen extends Screen {
    private final LinearLayout header;
    private final Tabs tabs;
    private final LinearLayout banner;
    private final TextView bannerText, bannerLater, bannerAction;
    final ListView list;
    final FrameLayout dial;
    private final LinearLayout empty;
    private final TextView emptyTitle, emptySub;
    private final Adapter adapter = new Adapter();

    CallsScreen(MainActivity a) {
        super(a);
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(ui.bg);
        header = new LinearLayout(a);
        header.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(16), 0, ui.dp(6), 0);
        row.setMinimumHeight(ui.dp(58));
        tabs = new Tabs(a, true);
        row.addView(tabs.view, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(ui.iconButton(R.drawable.ic_more, "More", ui.text, this::moreMenu));
        row.addView(ui.iconButton(R.drawable.ic_gear, "Settings", ui.text, v -> a.openSettings()));
        header.addView(row);

        banner = new LinearLayout(a);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(ui.dp(12), ui.dp(6), ui.dp(4), ui.dp(6));
        banner.setBackground(ui.rounded(Ui.blend(ui.surface, ui.warn, ui.dark ? 0.16f : 0.1f), 14));
        bannerText = ui.label("", 13.5f, Ui.BOLD, ui.text);
        banner.addView(bannerText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bannerLater = ui.textButton("Not now", ui.text2, v -> {
            a.prefs.declinePhoneApp();
            banner();
        });
        bannerLater.setPadding(ui.dp(8), ui.dp(8), ui.dp(4), ui.dp(8));
        banner.addView(bannerLater);
        bannerAction = ui.textButton("Allow", ui.link, v -> { });
        bannerAction.setPadding(ui.dp(8), ui.dp(8), ui.dp(10), ui.dp(8));
        banner.addView(bannerAction);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(6));
        header.addView(banner, blp);
        col.addView(header);

        list = new ListView(a);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(selector());
        list.setDrawSelectorOnTop(false);
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.setItemsCanFocus(false);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> rowMenu(v, adapter.items.get(pos)));
        list.setOnItemLongClickListener((p, v, pos, id) -> {
            rowMenu(v, adapter.items.get(pos));
            return true;
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView v, int state) {
            }

            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - 5) inbox.calls.loadOlder();
            }
        });
        FrameLayout body = new FrameLayout(a);
        body.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        empty = new LinearLayout(a);
        empty.setOrientation(LinearLayout.VERTICAL);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(ui.dp(32), 0, ui.dp(32), ui.dp(48));
        Ui.Keycap k = new Ui.Keycap(ui);
        k.set(Ui.BRAND, "", false);
        k.setGlyph(R.drawable.ic_call);
        empty.addView(k, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)));
        emptyTitle = ui.label("No calls yet", 18f, Ui.BLACK, ui.text);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0, ui.dp(16), 0, ui.dp(4));
        empty.addView(emptyTitle);
        emptySub = ui.label("", 14f, Ui.BODY, ui.text2);
        emptySub.setGravity(Gravity.CENTER);
        empty.addView(emptySub);
        empty.setVisibility(View.GONE);
        body.addView(empty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dial = new FrameLayout(a);
        dial.setBackground(ui.pressable(ui.gradient(Ui.BRAND.base, Ui.BRAND.partner, GradientDrawable.Orientation.TL_BR, 27), 27));
        dial.setElevation(ui.dp(6));
        dial.setFocusable(true);
        dial.setClickable(true);
        dial.setContentDescription("Call a number");
        dial.setOnClickListener(v -> a.openDial(""));
        dial.addView(ui.icon(R.drawable.ic_dialpad, Color.WHITE, 24), new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(ui.dp(54), ui.dp(54), Gravity.BOTTOM | Gravity.END);
        flp.setMargins(0, 0, ui.dp(16), ui.dp(16));
        body.addView(dial, flp);
        col.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root = col;
        render();
    }

    // ------------------------------------------------------------------ menus

    private void moreMenu(View anchor) {
        PopupWindow pop = popup();
        LinearLayout menu = (LinearLayout) pop.getContentView();
        menu.addView(action(R.drawable.ic_dialpad, "Call a number", true, () -> {
            pop.dismiss();
            a.openDial("");
        }));
        if (inbox.relay != null && inbox.relay.voicemail) menu.addView(action(R.drawable.ic_voicemail, "Call voicemail", CallWords.ready(inbox.relay), () -> {
            pop.dismiss();
            a.call("voicemail", "", "");
        }));
        menu.addView(action(R.drawable.ic_trash, "Clear the list", !inbox.calls.items.isEmpty(), () -> {
            pop.dismiss();
            Ui.confirm(a, ui, "Clear the list of calls?", "It goes from all your devices. The relay phone keeps its own.", "Clear", true, () -> inbox.calls.removeAll());
        }));
        pop.showAsDropDown(anchor, -ui.dp(140), -ui.dp(6));
        menu.getChildAt(0).requestFocus();
    }

    /** What there is to do with someone in the list; calling comes first. */
    private void rowMenu(View anchor, Group g) {
        CallList.Entry e = g.newest();
        PopupWindow pop = popup();
        LinearLayout menu = (LinearLayout) pop.getContentView();
        boolean known = !e.num.isEmpty() || !e.conv.isEmpty();
        menu.addView(action(R.drawable.ic_call, "Call", known, () -> {
            pop.dismiss();
            call(g);
        }));
        menu.addView(action(R.drawable.ic_sms, "Text", known && !"voicemail".equals(e.num), () -> {
            pop.dismiss();
            text(e);
        }));
        if (!e.num.isEmpty() && !"voicemail".equals(e.num)) {
            menu.addView(action(R.drawable.ic_copy, "Copy the number", true, () -> {
                pop.dismiss();
                ClipboardManager cm = a.getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Number", e.num));
                a.say("Copied.", 1_500);
            }));
            if (e.name.isEmpty()) menu.addView(action(R.drawable.ic_person, "Add to this phone's contacts", true, () -> {
                pop.dismiss();
                try {
                    a.startActivity(new Intent(Intent.ACTION_INSERT_OR_EDIT).setType(ContactsContract.Contacts.CONTENT_ITEM_TYPE).putExtra(ContactsContract.Intents.Insert.PHONE, e.num));
                } catch (ActivityNotFoundException x) {
                    a.say("This phone has no contacts app.", 2_500);
                }
            }));
        }
        menu.addView(action(R.drawable.ic_trash, g.calls.size() > 1 ? "Remove these from the list" : "Remove from the list", true, () -> {
            pop.dismiss();
            inbox.calls.remove(g.calls);
        }));
        pop.showAsDropDown(anchor, ui.dp(60), -anchor.getHeight() / 2);
        menu.getChildAt(0).requestFocus();
    }

    private void call(Group g) {
        CallList.Entry e = g.newest();
        a.call(e.num, e.name, e.conv);
    }

    private void text(CallList.Entry e) {
        if (!e.conv.isEmpty() && inbox.convs.containsKey(e.conv)) {
            a.openConversation(e.conv);
            return;
        }
        String conv = inbox.startConversation(e.num, e.name);
        if (conv != null) a.openConversation(conv);
        else a.say("That number can't be texted.", 2_500);
    }

    // ------------------------------------------------------------------ the screen

    @Override
    void insets(int top, int bottom, boolean keyboard) {
        header.setPadding(0, top, 0, 0);
        list.setPadding(0, ui.dp(2), 0, bottom + ui.dp(80));
        FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) dial.getLayoutParams();
        flp.setMargins(0, 0, ui.dp(16), bottom + ui.dp(16));
        dial.setLayoutParams(flp);
    }

    @Override
    void shown() {
        inbox.view = "calls";
        inbox.calls.load();
        render();
        inbox.calls.look();
        if (!list.hasFocus()) list.requestFocus();
    }

    @Override
    void changed(int what, boolean end) {
        if ((what & (Inbox.CALLS | Inbox.RELAY)) != 0) {
            render();
            if (a.top() == this && inbox.isVisible()) inbox.calls.look();
        }
        if ((what & Inbox.LIST) != 0) {
            tabs.refresh();
            adapter.notifyDataSetChanged();   // a name may have changed
        }
    }

    @Override
    boolean back() {
        a.showList();
        return true;
    }

    /** The green key calls whoever is highlighted; a digit starts a number; left goes back to the texts. */
    @Override
    boolean typed(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_CALL) {
            int at = list.hasFocus() ? list.getSelectedItemPosition() : -1;
            if (at >= 0 && at < adapter.items.size()) call(adapter.items.get(at));
            else a.openDial("");
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT && list.hasFocus()) {
            a.showList();
            return true;
        }
        int c = printable(e);
        if (c == 0) return false;
        a.openDial(new String(Character.toChars(c)));
        return true;
    }

    private void render() {
        tabs.refresh();
        adapter.set(inbox.calls.items);
        boolean none = adapter.items.isEmpty() && inbox.calls.loaded;
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        emptySub.setText(CallWords.ready(inbox.relay) ? "Calls to your relay phone ring here, and calls from here go out on its number." : "");
        emptySub.setVisibility(emptySub.getText().length() > 0 ? View.VISIBLE : View.GONE);
        banner();
    }

    /** The first thing that keeps calls from ringing or going out, and what to do about it. */
    private void banner() {
        Calls calls = Calls.get(a);
        String say = "", act = "";
        Runnable then = null;
        boolean later = false;
        NotificationsNeeded need = NotificationsNeeded.of(a, calls);
        if (a.prefs.tor()) say = "This phone connects through Tor, which can't carry calls.";
        else if (inbox.relay != null && !CallWords.problem(inbox.relay).isEmpty()) say = CallWords.problem(inbox.relay);
        else if (!calls.mayHear()) {
            say = "Allow the microphone, so you can answer.";
            act = "Allow";
            then = () -> a.askMicrophone();
        } else if (a.prefs.phoneApp() && calls.phone.permitted() && !calls.phone.enabled()) {
            say = "One more step for calls in the Phone app: turn Paigr on in Android's list.";
            act = "Open";
            then = () -> a.tryStart(PhoneApp.settings());
        } else if (!a.prefs.phoneApp() && calls.phone.possible() && PhoneApp.hangUpKey(a) && !a.prefs.phoneAppDeclined()) {
            say = "This phone's hang-up key only works with calls in its Phone app.";
            act = "Use it";
            then = () -> {
                a.usePhoneApp(true);
                banner();
            };
            later = true;
        } else if (need != null) {
            say = need.say;
            act = need.act;
            then = need.then;
        }
        banner.setVisibility(say.isEmpty() ? View.GONE : View.VISIBLE);
        bannerLater.setVisibility(later ? View.VISIBLE : View.GONE);
        bannerText.setText(say);
        bannerText.setPadding(0, ui.dp(4), ui.dp(8), ui.dp(4));
        bannerAction.setVisibility(then == null ? View.GONE : View.VISIBLE);
        bannerAction.setText(act);
        Runnable go = then;
        bannerAction.setOnClickListener(v -> {
            if (go != null) go.run();
        });
    }

    /** What Android's settings keep a ringing call from doing. */
    static final class NotificationsNeeded {
        final String say, act;
        final Runnable then;

        private NotificationsNeeded(String say, String act, Runnable then) {
            this.say = say;
            this.act = act;
            this.then = then;
        }

        static NotificationsNeeded of(MainActivity a, Calls calls) {
            if (Prefs.RING_OFF.equals(a.prefs.ringMode()) || calls.phone.on()) return null;
            if (!calls.notes.allowed()) {
                return new NotificationsNeeded("Calls can't show up while notifications are off for Paigr.", "Turn on", () -> {
                    if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        a.requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 1);
                    } else a.tryStart(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()));
                });
            }
            if (!calls.notes.fullScreen()) {
                return new NotificationsNeeded("Let calls open over the lock screen.", "Allow",
                        () -> a.tryStart(new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", Uri.fromParts("package", a.getPackageName(), null))));
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ rows

    /** Calls one after the other with the same person, and the same way round, are one row. */
    static final class Group {
        final List<CallList.Entry> calls = new ArrayList<>();

        CallList.Entry newest() {
            return calls.get(0);
        }

        boolean takes(CallList.Entry e) {
            CallList.Entry n = newest();
            return !e.who().isEmpty() && e.who().equals(n.who()) && e.out == n.out && e.missed() == n.missed() && Format.day(e.ts).equals(Format.day(n.ts));
        }
    }

    static List<Group> grouped(List<CallList.Entry> calls) {
        List<Group> out = new ArrayList<>();
        for (CallList.Entry e : calls) {
            Group last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last == null || !last.takes(e)) out.add(last = new Group());
            last.calls.add(e);
        }
        return out;
    }

    private final class Row extends LinearLayout {
        private final Ui.Keycap key;
        private final TextView name, sub;
        private final ImageView way;
        private final FrameLayout call;

        Row(Context c) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(ui.dp(14), ui.dp(8), ui.dp(6), ui.dp(8));
            setMinimumHeight(ui.dp(62));
            key = new Ui.Keycap(ui);
            addView(key, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));
            LinearLayout texts = new LinearLayout(c);
            texts.setOrientation(VERTICAL);
            name = ui.line("", 15.5f, Ui.BOLD, ui.text);
            texts.addView(name);
            LinearLayout under = new LinearLayout(c);
            under.setGravity(Gravity.CENTER_VERTICAL);
            under.setPadding(0, ui.dp(3), 0, 0);
            way = ui.icon(R.drawable.ic_call_in, ui.text3, 15);
            under.addView(way);
            sub = ui.line("", 13.5f, Ui.BODY, ui.text2);
            sub.setPadding(ui.dp(6), 0, 0, 0);
            under.addView(sub);
            texts.addView(under);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.setMarginStart(ui.dp(12));
            addView(texts, tlp);
            call = ui.iconButton(R.drawable.ic_call, "Call", ui.text2, v -> { });
            call.setFocusable(false);   // the arrows pick rows; the green key calls
            addView(call);
        }

        void bind(Group g) {
            CallList.Entry e = g.newest();
            Model.Conv conv = inbox.convs.get(e.conv);
            String who = CallWords.who(!e.name.isEmpty() ? e.name : conv != null ? conv.name : "", e.num);
            String h = !e.conv.isEmpty() ? e.conv : e.who();
            key.set(h.isEmpty() ? Ui.BRAND : Ui.hueFor(h), who, false);
            if ("Private number".equals(who)) key.setGlyph(R.drawable.ic_person);
            else if ("Voicemail".equals(who)) key.setGlyph(R.drawable.ic_voicemail);
            boolean fresh = e.missed() && e.ts > inbox.calls.seen;
            name.setText(g.calls.size() > 1 ? who + " (" + g.calls.size() + ")" : who);
            name.setTextColor(e.missed() ? ui.bad : ui.text);
            name.setTypeface(ui.face(fresh ? Ui.BLACK : Ui.BOLD));
            way.setImageResource(e.missed() ? R.drawable.ic_call_missed : e.out ? R.drawable.ic_call_out : R.drawable.ic_call_in);
            way.setImageTintList(android.content.res.ColorStateList.valueOf(e.missed() ? ui.bad : ui.text3));
            String how = e.missed() ? "Missed" : "declined".equals(e.how) ? "Declined" : "busy".equals(e.how) ? "Busy" : "noanswer".equals(e.how) ? "No answer"
                    : "failed".equals(e.how) ? "Didn't go through" : CallWords.length(e.secs);
            if (e.home && "answered".equals(e.how)) how += ", on the relay phone";
            sub.setText(how + ", " + Format.listTime(a, e.ts) + (e.sim > 0 && inbox.relay != null && inbox.relay.sims > 1 ? ", SIM " + e.sim : ""));
            call.setVisibility(e.num.isEmpty() && e.conv.isEmpty() ? View.INVISIBLE : View.VISIBLE);
            call.setOnClickListener(v -> call(g));
            call.setContentDescription("Call " + who);
            setContentDescription(who + (g.calls.size() > 1 ? ", " + g.calls.size() + " calls" : "") + ". " + (e.out ? "Outgoing. " : e.missed() ? "" : "Incoming. ") + sub.getText());
        }
    }

    private final class Adapter extends BaseAdapter {
        private List<Group> items = new ArrayList<>();

        void set(List<CallList.Entry> calls) {
            items = grouped(calls);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Group getItem(int i) {
            return items.get(i);
        }

        @Override
        public long getItemId(int i) {
            return items.get(i).newest().k.hashCode();
        }

        @Override
        public View getView(int i, View old, ViewGroup parent) {
            Row r = old instanceof Row ? (Row) old : new Row(parent.getContext());
            r.bind(items.get(i));
            return r;
        }
    }

    /** Tests only: the rows as they stand. */
    List<Group> groupsForTests() {
        return adapter.items;
    }
}
