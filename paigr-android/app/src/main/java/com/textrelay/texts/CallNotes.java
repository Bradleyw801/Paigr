package com.textrelay.texts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Calls in the notification shade: one coming in, which opens the call screen over a locked phone and can be answered
 * or declined where it is; the one that's on; and those that were missed, until the list of calls is looked at on any
 * of the inbox's devices. None of them makes a sound: Ringer does, while there's something to ring for.
 */
final class CallNotes {
    static final String CHANNEL = "calls", CHANNEL_ON = "calls-on", CHANNEL_MISSED = "calls-missed";
    static final int INCOMING_ID = 20, ONGOING_ID = 21, MISSED_ID = 22;

    private final Context context;
    private final NotificationManager nm;
    private final Prefs prefs;
    /** What the ongoing notification says now, so it isn't posted again for every small change. */
    private String said = "";

    CallNotes(Context context) {
        this.context = context;
        nm = context.getSystemService(NotificationManager.class);
        prefs = new Prefs(context);
        channel(CHANNEL, R.string.channel_calls, NotificationManager.IMPORTANCE_HIGH);
        channel(CHANNEL_ON, R.string.channel_calls_on, NotificationManager.IMPORTANCE_DEFAULT);
        channel(CHANNEL_MISSED, R.string.channel_calls_missed, NotificationManager.IMPORTANCE_DEFAULT);
    }

    private void channel(String id, int name, int importance) {
        NotificationChannel c = new NotificationChannel(id, context.getString(name), importance);
        c.setSound(null, null);
        c.enableVibration(false);
        c.setShowBadge(CHANNEL_MISSED.equals(id));
        c.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(c);
    }

    /** Whether a call coming in can be shown at all. */
    boolean allowed() {
        NotificationChannel c = nm.getNotificationChannel(CHANNEL);
        return nm.areNotificationsEnabled() && (c == null || c.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    /** Whether it may open over the lock screen by itself: Android 14 and later ask. */
    boolean fullScreen() {
        return Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent();
    }

    void incoming(Handset.State s) {
        String who = CallWords.who(s.name, s.num), number = CallWords.number(s.name, s.num);
        PendingIntent show = CallActivity.pending(context, null), answer = CallActivity.pending(context, CallActivity.ANSWER), decline = act(Actions.DECLINE);
        Notification.Builder b = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_call)
                .setColor(Ui.BRAND.base)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentTitle(who)
                .setContentText(number.isEmpty() ? "Incoming call" : "Incoming call, " + number)
                .setContentIntent(show)
                .setFullScreenIntent(show, true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setShowWhen(false);
        if (Build.VERSION.SDK_INT >= 31) b.setStyle(Notification.CallStyle.forIncomingCall(person(who, s.num), decline, answer));
        else b.addAction(action(R.drawable.ic_call_end, "Decline", decline)).addAction(action(R.drawable.ic_call, "Answer", answer));
        nm.notify(INCOMING_ID, b.build());
    }

    void incomingGone() {
        nm.cancel(INCOMING_ID);
    }

    Notification ongoing(Handset.State s) {
        String who = CallWords.who(s.name, s.num);
        boolean talking = s.phase == Handset.Phase.TALKING;
        Notification.Builder b = new Notification.Builder(context, CHANNEL_ON)
                .setSmallIcon(R.drawable.ic_call)
                .setColor(Ui.BRAND.base)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentTitle(who)
                .setContentText(s.onHold ? "On hold" : talking ? "On a call" : s.out ? "Calling" : "Connecting")
                .setContentIntent(CallActivity.pending(context, null))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(talking && s.since > 0);
        if (talking && s.since > 0) b.setUsesChronometer(true).setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - s.since));
        PendingIntent hang = act(Actions.HANG_UP);
        // Android allows this style only for a service's own notification, which this is.
        if (Build.VERSION.SDK_INT >= 31) b.setStyle(Notification.CallStyle.forOngoingCall(person(who, s.num), hang));
        else b.addAction(action(R.drawable.ic_call_end, "Hang up", hang));
        said = key(s);
        return b.build();
    }

    private static String key(Handset.State s) {
        return s.phase + "|" + s.num + "|" + s.name + "|" + s.onHold + "|" + (s.since > 0);
    }

    /** The ongoing notification again, when what it says has changed and its service is there to have it. */
    void update(Handset.State s) {
        if (CallService.running() && !key(s).equals(said)) nm.notify(ONGOING_ID, ongoing(s));
    }

    void ongoingGone() {
        said = "";
    }

    private Person person(String who, String num) {
        Person.Builder b = new Person.Builder().setName(who).setImportant(true);
        if (num != null && !num.isEmpty()) b.setUri("tel:" + num);
        return b.build();
    }

    private Notification.Action action(int icon, String label, PendingIntent pi) {
        return new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon), label, pi).build();
    }

    private PendingIntent act(String what) {
        return PendingIntent.getBroadcast(context, what.hashCode(), new Intent(context, Actions.class).setAction(what),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // ------------------------------------------------------------------ missed calls

    /** Calls that came while nobody answered, newest last: { k, num, name, conv, ts }. */
    synchronized void missed(List<JSONObject> more) {
        JSONArray all = prefs.missedCalls();
        for (JSONObject m : more) all.put(m);
        while (all.length() > 20) all.remove(0);
        prefs.setMissedCalls(all);
        showMissed(all);
    }

    /** The list was looked at, here or on another device: those up to then are no news. */
    synchronized void missedSeen(long upTo) {
        JSONArray all = prefs.missedCalls(), left = new JSONArray();
        for (int i = 0; i < all.length(); i++) if (all.optJSONObject(i) != null && all.optJSONObject(i).optLong("ts") > upTo) left.put(all.optJSONObject(i));
        if (left.length() == all.length()) return;
        prefs.setMissedCalls(left);
        showMissed(left);
    }

    synchronized void clear() {
        prefs.setMissedCalls(new JSONArray());
        nm.cancel(MISSED_ID);
        nm.cancel(INCOMING_ID);
    }

    private void showMissed(JSONArray all) {
        if (all.length() == 0 || Prefs.RING_OFF.equals(prefs.ringMode())) {
            nm.cancel(MISSED_ID);
            return;
        }
        JSONObject last = all.optJSONObject(all.length() - 1);
        String who = CallWords.who(last.optString("name"), last.optString("num"));
        List<String> names = new ArrayList<>();
        for (int i = all.length() - 1; i >= 0; i--) {
            String n = CallWords.who(all.optJSONObject(i).optString("name"), all.optJSONObject(i).optString("num"));
            if (!names.contains(n)) names.add(n);
        }
        boolean one = names.size() == 1;
        Notification.Builder b = new Notification.Builder(context, CHANNEL_MISSED)
                .setSmallIcon(R.drawable.ic_call_missed)
                .setColor(Ui.BRAND.base)
                .setCategory(Build.VERSION.SDK_INT >= 31 ? Notification.CATEGORY_MISSED_CALL : Notification.CATEGORY_CALL)
                .setContentTitle(all.length() == 1 ? "Missed call" : all.length() + " missed calls")
                .setContentText(String.join(", ", names))
                .setWhen(last.optLong("ts"))
                .setShowWhen(true)
                .setNumber(all.length())
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open(MainActivity.EXTRA_CALLS, "1", 31))
                .setDeleteIntent(act(Actions.MISSED_SEEN));
        if (one) {
            String num = last.optString("num"), conv = last.optString("conv");
            if (!num.isEmpty() || !conv.isEmpty()) b.addAction(action(R.drawable.ic_call, "Call back", CallActivity.pendingDial(context, num, last.optString("name"), conv)));
            if (!conv.isEmpty()) b.addAction(action(R.drawable.ic_sms, "Text", open(MainActivity.EXTRA_CONV, conv, 32)));
        }
        nm.notify(MISSED_ID, b.build());
    }

    private PendingIntent open(String extra, String value, int code) {
        Intent i = new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(extra, value);
        return PendingIntent.getActivity(context, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** What the notifications' buttons do that needs no screen. */
    public static final class Actions extends BroadcastReceiver {
        static final String DECLINE = "com.textrelay.texts.CALL_DECLINE", HANG_UP = "com.textrelay.texts.CALL_HANG_UP",
                MISSED_SEEN = "com.textrelay.texts.CALLS_MISSED_SEEN";

        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent == null ? null : intent.getAction();
            Calls c = Calls.get(context);
            if (DECLINE.equals(a)) c.decline();
            else if (HANG_UP.equals(a)) c.hangUp();
            else if (MISSED_SEEN.equals(a)) c.notes.missedSeen(Long.MAX_VALUE);
        }
    }
}
