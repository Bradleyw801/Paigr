package com.textrelay.texts;

import android.content.Context;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Someone to call: a number, on the phone's own keys or the ones drawn here, and as it's typed the people it could be,
 * by their number or by the letters on the keys. On a phone with letter keys, by name.
 */
final class DialScreen extends Screen {
    final EditText field;
    private final FrameLayout erase, pick;
    final ListView list;
    private final LinearLayout pad;
    private final Ui.Segmented sims;
    /** A short screen: the keys are lower, and the number's row is the heading too. */
    private final boolean low;
    private final Adapter adapter = new Adapter();
    private String pickedName;

    DialScreen(MainActivity a) {
        super(a);
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(ui.bg);
        low = a.getResources().getConfiguration().screenHeightDp < 520;
        pick = ui.iconButton(R.drawable.ic_group, "Pick a contact", ui.text2, v -> a.pickContact());
        if (!low) {
            LinearLayout header = new LinearLayout(a);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(ui.dp(4), 0, ui.dp(6), 0);
            header.setMinimumHeight(ui.dp(54));
            header.addView(ui.iconButton(R.drawable.ic_back, "Back", ui.text, v -> a.onBackPressed()));
            TextView title = ui.label("Call", 22f, Ui.BLACK, ui.text);
            title.setLetterSpacing(-0.02f);
            title.setPadding(ui.dp(6), 0, 0, 0);
            header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            header.addView(pick);
            col.addView(header);
        }

        boolean own = keyboard(a) == Configuration.KEYBOARD_12KEY, letters = keyboard(a) == Configuration.KEYBOARD_QWERTY;
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ui.rounded(ui.surface, 22));
        row.setPadding(ui.dp(low ? 2 : 18), 0, ui.dp(4), 0);
        if (low) row.addView(ui.iconButton(R.drawable.ic_back, "Back", ui.text, v -> a.onBackPressed()));
        list = new ListView(a);
        field = new EditText(a);
        field.setHint(letters ? "Name or number" : "Number");
        field.setSingleLine(true);
        field.setInputType(letters ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_FILTER : InputType.TYPE_CLASS_PHONE);
        field.setImeOptions(EditorInfo.IME_ACTION_GO);
        field.setTypeface(ui.face(Ui.HEAVY));
        field.setTextSize(22f);
        field.setTextColor(ui.text);
        field.setHintTextColor(ui.text3);
        field.setBackground(null);
        field.setPadding(0, 0, 0, 0);
        field.setShowSoftInputOnFocus(own || letters);   // its own keys are drawn below
        field.setOnEditorActionListener((v, id, e) -> {
            if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE || e != null && e.getKeyCode() == KeyEvent.KEYCODE_ENTER && e.getAction() == KeyEvent.ACTION_DOWN) {
                call();
                return true;
            }
            return false;
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
                pickedName = null;   // typed over: whoever was picked isn't who this is to
            }

            @Override
            public void afterTextChanged(Editable s) {
                render();
            }
        });
        field.setOnKeyListener((v, code, e) -> {
            if (e.getAction() == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN && adapter.getCount() > 0) {
                list.requestFocus();
                return true;
            }
            return false;
        });
        row.addView(field, new LinearLayout.LayoutParams(0, ui.dp(low ? 44 : 50), 1f));
        erase = ui.iconButton(R.drawable.ic_backspace, "Erase", ui.text2, v -> erase());
        erase.setOnLongClickListener(v -> {
            field.setText("");
            return true;
        });
        row.addView(erase);
        if (low) row.addView(pick);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(ui.dp(low ? 10 : 14), ui.dp(low ? 6 : 4), ui.dp(low ? 10 : 14), ui.dp(4));
        col.addView(row, rlp);

        list.setDivider(null);
        list.setSelector(selector());
        list.setVerticalScrollBarEnabled(false);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> call(adapter.items.get(pos)));
        col.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        sims = ui.segmented(new String[] { "Either SIM", "SIM 1", "SIM 2" }, new String[] { "0", "1", "2" }, v -> {
            a.prefs.setCallSim(Integer.parseInt(v));
            sims();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(4));
        col.addView(sims.view, slp);

        pad = own || letters ? null : pad();
        if (pad != null) col.addView(pad);
        LinearLayout call = new LinearLayout(a);
        call.setGravity(Gravity.CENTER);
        call.setBackground(ui.pressable(ui.rounded(0xFF1E8A5C, 26), 26));
        call.setFocusable(true);
        call.setClickable(true);
        call.setContentDescription("Call");
        call.setOnClickListener(v -> call());
        call.addView(ui.icon(R.drawable.ic_call, 0xFFFFFFFF, 21));
        TextView word = ui.line("Call", 17f, Ui.HEAVY, 0xFFFFFFFF);
        word.setPadding(ui.dp(9), 0, 0, 0);
        call.addView(word);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(low ? 46 : 52));
        clp.setMargins(ui.dp(14), ui.dp(low ? 5 : 8), ui.dp(14), ui.dp(low ? 7 : 12));
        col.addView(call, clp);
        root = col;
    }

    /** The keys this phone has of its own: a keypad, a keyboard with letters, or none to type with. */
    private static int keyboard(Context c) {
        Configuration cfg = c.getResources().getConfiguration();
        return cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_YES ? Configuration.KEYBOARD_NOKEYS : cfg.keyboard;
    }

    private LinearLayout pad() {
        LinearLayout p = new LinearLayout(a);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(ui.dp(10), ui.dp(low ? 1 : 4), ui.dp(10), 0);
        int tall = a.getResources().getConfiguration().screenHeightDp, high = ui.dp(tall < 380 ? 33 : low ? 37 : tall < 620 ? 46 : 56);
        String[][] keys = { { "1", "" }, { "2", "ABC" }, { "3", "DEF" }, { "4", "GHI" }, { "5", "JKL" }, { "6", "MNO" }, { "7", "PQRS" }, { "8", "TUV" }, { "9", "WXYZ" },
                { "*", "" }, { "0", "+" }, { "#", "" } };
        LinearLayout r = null;
        for (int i = 0; i < keys.length; i++) {
            if (i % 3 == 0) {
                r = new LinearLayout(a);
                p.addView(r, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            String k = keys[i][0], under = keys[i][1];
            LinearLayout b = new LinearLayout(a);
            b.setGravity(Gravity.CENTER);
            b.setBackground(ui.pressable(ui.rounded(ui.surface, 16), 16));
            b.setFocusable(true);
            b.setClickable(true);
            b.setContentDescription(k);
            b.addView(ui.label(k, low ? 20f : 23f, Ui.HEAVY, ui.text));
            if (!under.isEmpty()) {
                TextView l = ui.label(under, 11f, Ui.HEAVY, ui.text3);
                l.setPadding(ui.dp(7), 0, 0, 0);
                b.addView(l);
            }
            b.setOnClickListener(v -> type(k));
            if ("0".equals(k)) b.setOnLongClickListener(v -> {
                type("+");
                return true;
            });
            if ("1".equals(k)) b.setOnLongClickListener(v -> {
                if (inbox.relay == null || !inbox.relay.voicemail) return false;
                a.call("voicemail", "", "");
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, high, 1f);
            lp.setMargins(ui.dp(4), ui.dp(low ? 2 : 3), ui.dp(4), ui.dp(low ? 2 : 3));
            r.addView(b, lp);
        }
        return p;
    }

    private void type(String k) {
        int at = Math.max(0, field.getSelectionStart());
        field.getText().insert(at, k);
    }

    private void erase() {
        int at = field.getSelectionStart();
        if (at > 0) field.getText().delete(at - 1, at);
    }

    void open(String with) {
        field.setText(with);
        field.setSelection(field.getText().length());
        pickedName = null;
        render();
    }

    /** A row from the phone's contact picker: called at once would be too quick, so it goes in the field. */
    void picked(Uri row) {
        String number = null, name = null;
        try (Cursor c = a.getContentResolver().query(row, new String[] { ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                number = c.getString(0);
                name = c.getString(1);
            }
        } catch (RuntimeException e) {
            number = null;
        }
        if (number == null || number.trim().isEmpty()) {
            a.say("That contact has no phone number.", 2_500);
            return;
        }
        open(number.trim());
        pickedName = name;
    }

    private void call() {
        String typed = field.getText().toString().trim();
        String num = typed.replaceAll("[\\s().-]", "");
        if (!num.matches("\\+?[0-9*#,;]+")) {
            if (!typed.isEmpty() && adapter.getCount() > 0) call(adapter.items.get(0));   // a name: the first it could be
            else a.say(typed.isEmpty() ? "Enter a number to call." : "Nobody by that name here.", 2_000);
            return;
        }
        a.call(num, pickedName == null ? "" : pickedName, "");
    }

    private void call(Person p) {
        a.call(p.num, p.name, p.conv);
    }

    // ------------------------------------------------------------------ who it could be

    /** Somebody this inbox knows: from its conversations and its calls. */
    static final class Person {
        final String name, num, conv;

        Person(String name, String num, String conv) {
            this.name = name;
            this.num = num;
            this.conv = conv;
        }
    }

    private static final String KEYS = "22233344455566677778889999";

    /** A name as it's typed on a phone's keys: its letters as the digits they share, words apart. */
    static String onKeys(String name) {
        StringBuilder out = new StringBuilder();
        for (char c : java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).toLowerCase(Locale.ROOT).toCharArray()) {
            if (c >= 'a' && c <= 'z') out.append(KEYS.charAt(c - 'a'));
            else if (c >= '0' && c <= '9') out.append(c);
            else if (c == ' ' || c == '-' || c == '.') out.append(' ');
        }
        return out.toString();
    }

    /** People whose number has these digits in it, or one of whose names starts with what was typed. */
    static boolean fits(Person p, String typed) {
        String t = typed.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return true;
        String digits = t.replaceAll("[^0-9]", "");
        if (!digits.isEmpty() && digits.length() == t.replaceAll("[\\s()+.-]", "").length()) {
            if (Numbers.key(p.num).contains(digits) || Numbers.isNumber(p.name) && Numbers.key(p.name).contains(digits)) return true;
            for (String w : onKeys(p.name).split(" ")) if (w.startsWith(digits)) return true;
            return onKeys(p.name).replace(" ", "").startsWith(digits);
        }
        for (String w : p.name.toLowerCase(Locale.ROOT).split("\\s+")) if (w.startsWith(t)) return true;
        return p.name.toLowerCase(Locale.ROOT).startsWith(t);
    }

    private List<Person> people() {
        List<Person> out = new ArrayList<>();
        Set<String> had = new HashSet<>();
        for (CallList.Entry e : inbox.calls.items) {
            if (e.who().isEmpty() || "voicemail".equals(e.num) || !had.add(e.who())) continue;
            if (!e.conv.isEmpty()) had.add(e.conv);
            Model.Conv c = inbox.convs.get(e.conv);
            out.add(new Person(!e.name.isEmpty() ? e.name : c != null ? c.name : Numbers.pretty(e.num), e.num, e.conv));
        }
        for (Model.Conv c : inbox.list(null)) {
            if (c.group || c.filtered || had.contains(c.conv) || c.name.isEmpty() || "Unknown".equals(c.name)) continue;
            if (Numbers.isNumber(c.name) && !had.add(Numbers.key(c.name))) continue;
            out.add(new Person(c.name, Numbers.isNumber(c.name) ? c.name.replaceAll("[^0-9+]", "") : "", c.conv));
        }
        return out;
    }

    private void render() {
        String typed = field.getText().toString();
        List<Person> fit = new ArrayList<>();
        for (Person p : people()) if (fits(p, typed) && fit.size() < 30) fit.add(p);
        adapter.set(fit);
        erase.setVisibility(!typed.isEmpty() ? View.VISIBLE : low ? View.GONE : View.INVISIBLE);
        if (low) pick.setVisibility(typed.isEmpty() ? View.VISIBLE : View.GONE);
        sims();
    }

    private void sims() {
        boolean two = inbox.relay != null && inbox.relay.sims > 1;
        sims.view.setVisibility(two ? View.VISIBLE : View.GONE);
        ui.select(sims, String.valueOf(a.prefs.callSim()));
    }

    // ------------------------------------------------------------------ the screen

    @Override
    void insets(int top, int bottom, boolean keyboard) {
        root.setPadding(0, top, 0, bottom);
    }

    @Override
    void shown() {
        inbox.view = "dial";
        render();
        field.requestFocus();
        if (keyboard(a) == Configuration.KEYBOARD_NOKEYS) hideKeyboard();
    }

    @Override
    void hidden() {
        hideKeyboard();
    }

    @Override
    void changed(int what, boolean end) {
        if ((what & (Inbox.CALLS | Inbox.LIST | Inbox.RELAY)) != 0) render();
    }

    @Override
    boolean typed(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_CALL) {
            int at = list.hasFocus() ? list.getSelectedItemPosition() : -1;
            if (at >= 0 && at < adapter.getCount()) call(adapter.items.get(at));
            else call();
            return true;
        }
        if (printable(e) == 0 || field.hasFocus()) return false;
        field.requestFocus();
        field.setSelection(field.getText().length());
        return false;
    }

    private void hideKeyboard() {
        InputMethodManager im = a.getSystemService(InputMethodManager.class);
        if (im != null) im.hideSoftInputFromWindow(field.getWindowToken(), 0);
    }

    private final class Adapter extends BaseAdapter {
        private List<Person> items = new ArrayList<>();

        void set(List<Person> next) {
            items = next;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Person getItem(int i) {
            return items.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int i, View old, ViewGroup parent) {
            Person p = items.get(i);
            LinearLayout r = new LinearLayout(parent.getContext());
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(ui.dp(20), ui.dp(7), ui.dp(16), ui.dp(7));
            Ui.Keycap k = new Ui.Keycap(ui);
            k.set(Ui.hueFor(!p.conv.isEmpty() ? p.conv : Numbers.key(p.num)), p.name, false);
            r.addView(k, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
            LinearLayout texts = new LinearLayout(parent.getContext());
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(ui.dp(12), 0, 0, 0);
            texts.addView(ui.line(CallWords.who(p.name, p.num), 15f, Ui.BOLD, ui.text));
            String number = CallWords.number(p.name, p.num);
            if (!number.isEmpty()) {
                TextView n = ui.line(number, 13f, Ui.BODY, ui.text2);
                n.setPadding(0, ui.dp(1), 0, 0);
                texts.addView(n);
            }
            r.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            r.setContentDescription("Call " + CallWords.who(p.name, p.num));
            return r;
        }
    }
}
