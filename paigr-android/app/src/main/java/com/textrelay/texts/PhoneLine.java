package com.textrelay.texts;

import android.net.Uri;
import android.os.Bundle;
import android.telecom.CallAudioState;
import android.telecom.Conference;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Paigr's calls as Android's own Phone app has them, when the person chose that (PhoneApp): what it asks of a call goes
 * to Calls, and what Calls says of it goes back. Android binds this while there is one. Everything is on the main thread.
 */
public final class PhoneLine extends ConnectionService {
    private static PhoneLine service;
    /** The calls the Phone app shows, by the relay phone's id for them. */
    private static final Map<String, Line> LINES = new HashMap<>();
    private static Together together;

    static boolean has(String id) {
        return LINES.containsKey(id);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        service = this;
    }

    @Override
    public void onDestroy() {
        if (service == this) service = null;
        super.onDestroy();
    }

    private final class Line extends Connection {
        final String id;
        /** It was hung up here. */
        private boolean mine;

        Line(String id, Uri address, String name) {
            this.id = id;
            setConnectionProperties(PROPERTY_HIGH_DEF_AUDIO);
            setConnectionCapabilities(CAPABILITY_MUTE | CAPABILITY_SUPPORT_HOLD | CAPABILITY_HOLD);
            setAudioModeIsVoip(true);
            if (address != null) setAddress(address, TelecomManager.PRESENTATION_ALLOWED);
            else setAddress(null, TelecomManager.PRESENTATION_RESTRICTED);
            if (name != null && !name.isEmpty()) setCallerDisplayName(name, TelecomManager.PRESENTATION_ALLOWED);
            LINES.put(id, this);
        }

        private Calls calls() {
            return Calls.get(PhoneLine.this);
        }

        /** Whether this is the call the phone is in, rather than a second one. */
        private boolean first() {
            return calls().state().call.equals(id);
        }

        @Override
        public void onAnswer() {
            if (!calls().mayHear()) {
                // Without the microphone there's nothing to talk with: Paigr's own screen asks for it.
                CallActivity.open(PhoneLine.this, CallActivity.ANSWER);
                return;
            }
            if (first()) calls().answer();
            else calls().answerSecond();
        }

        @Override
        public void onReject() {
            if (first()) calls().decline();
            else calls().declineSecond();
        }

        @Override
        public void onDisconnect() {
            mine = true;
            if (LINES.size() > 1 && getState() != STATE_RINGING) calls().hangUpOne(id);
            else calls().hangUp();
        }

        @Override
        public void onAbort() {
            mine = true;
            calls().hangUp();
        }

        @Override
        public void onHold() {
            calls().holdOne(id, true);
        }

        @Override
        public void onUnhold() {
            calls().holdOne(id, false);
        }

        @Override
        public void onPlayDtmfTone(char c) {
            calls().key(c);
        }

        @Override
        public void onCallAudioStateChanged(CallAudioState s) {
            if (s != null) calls().mute(s.isMuted());
        }

        void over(DisconnectCause why) {
            LINES.remove(id);
            if (getConference() != null) getConference().removeConnection(this);
            setDisconnected(mine && why.getCode() == DisconnectCause.REMOTE ? new DisconnectCause(DisconnectCause.LOCAL) : why);
            destroy();
        }
    }

    /** Several calls made one on the relay phone. */
    private final class Together extends Conference {
        final String id;

        Together(PhoneAccountHandle account, String id) {
            super(account);
            this.id = id;
            setConnectionCapabilities(Connection.CAPABILITY_MUTE | Connection.CAPABILITY_SUPPORT_HOLD | Connection.CAPABILITY_HOLD);
            setActive();
        }

        @Override
        public void onDisconnect() {
            Calls.get(PhoneLine.this).hangUp();
        }

        @Override
        public void onHold() {
            Calls.get(PhoneLine.this).holdOne(id, true);
        }

        @Override
        public void onUnhold() {
            Calls.get(PhoneLine.this).holdOne(id, false);
        }

        @Override
        public void onPlayDtmfTone(char c) {
            Calls.get(PhoneLine.this).key(c);
        }

        @Override
        public void onCallAudioStateChanged(CallAudioState s) {
            if (s != null) Calls.get(PhoneLine.this).mute(s.isMuted());
        }
    }

    // ------------------------------------------------------------------ what Android asks

    @Override
    public Connection onCreateIncomingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Bundle b = request == null ? null : request.getExtras();
        String id = b == null ? "" : b.getString(PhoneApp.EXTRA_ID, "");
        Handset.State s = Calls.get(this).state();
        boolean first = s.phase == Handset.Phase.RINGING && s.call.equals(id);
        boolean second = s.waiting != null && s.waiting.id.equals(id);
        if (!first && !second) return Connection.createCanceledConnection();   // it stopped meanwhile
        String num = first ? s.num : s.waiting.num, name = first ? s.name : s.waiting.name;
        Line l = new Line(id, num.isEmpty() ? null : Uri.fromParts(PhoneAccount.SCHEME_TEL, num, null), name);
        l.setRinging();
        return l;
    }

    @Override
    public void onCreateIncomingConnectionFailed(PhoneAccountHandle account, ConnectionRequest request) {
        Bundle b = request == null ? null : request.getExtras();
        if (b != null) Calls.get(this).phone.wontTake(b.getString(PhoneApp.EXTRA_ID, ""));
    }

    @Override
    public Connection onCreateOutgoingConnection(PhoneAccountHandle account, ConnectionRequest request) {
        Calls calls = Calls.get(this);
        Uri to = request.getAddress();
        boolean voicemail = to != null && PhoneAccount.SCHEME_VOICEMAIL.equals(to.getScheme());
        String num = voicemail ? "voicemail" : to == null ? "" : to.getSchemeSpecificPart();
        Handset.State s = calls.state();
        boolean another = s.phase == Handset.Phase.TALKING && s.held == null && s.waiting == null;   // a second call, beside the one there is
        String no = !calls.usable() ? "This phone isn't connected to your relay phone." : s.busy() && !another ? "Paigr is on another call."
                : !calls.mayHear() ? "Open Paigr and allow the microphone." : calls.emergency(num) ? "Paigr can't call emergency numbers." : null;
        if (no != null) return Connection.createFailedConnection(new DisconnectCause(DisconnectCause.ERROR, "Not through Paigr", no, no));
        String id = PhoneApp.newCall();
        Line l = new Line(id, to, "");
        l.setInitializing();
        calls.shownByPhoneApp();
        calls.dial(id, num, "", "", request.getExtras() == null ? 0 : request.getExtras().getInt("sim", 0));
        return l;
    }

    @Override
    public void onConference(Connection a, Connection b) {
        Calls.get(this).merge();
    }

    // ------------------------------------------------------------------ what the calls are doing

    /** Everything the Phone app shows, brought in line with this. */
    static void changed(Handset.State s) {
        if (LINES.isEmpty()) return;
        Map<String, Handset.Line> now = new HashMap<>();
        for (Handset.Line l : s.all) now.put(l.id, l);
        List<Line> joined = new ArrayList<>(), apart = new ArrayList<>();
        for (Line l : new ArrayList<>(LINES.values())) {
            boolean first = l.id.equals(s.call);
            Handset.Line on = now.get(l.id);
            if (!s.busy()) {
                l.over(first ? cause(s.why) : new DisconnectCause(DisconnectCause.REMOTE));
                continue;
            }
            if (on == null) {
                // The one this began with isn't on the relay phone's list while it is only being set up.
                boolean early = first && (s.phase == Handset.Phase.RINGING || s.phase == Handset.Phase.ANSWERING || s.phase == Handset.Phase.STARTING);
                if (!early) l.over(new DisconnectCause(DisconnectCause.REMOTE));
                continue;
            }
            if (on.is("active") || on.is("joined")) {
                l.setRingbackRequested(false);
                if (l.getState() != Connection.STATE_ACTIVE) l.setActive();
            } else if (on.is("held")) {
                if (l.getState() != Connection.STATE_HOLDING) l.setOnHold();
            } else if (on.is("dialing")) {
                if (l.getState() != Connection.STATE_DIALING) l.setDialing();
                l.setRingbackRequested(!s.heard);
            }
            (on.is("joined") ? joined : apart).add(l);
        }
        // Two calls apart can be made one; several that are one have a Conference to show it.
        for (Line l : apart) {
            List<Connection> others = new ArrayList<>();
            for (Line o : apart) if (o != l && o.getState() != Connection.STATE_RINGING && l.getState() != Connection.STATE_RINGING) others.add(o);
            l.setConferenceableConnections(others);
        }
        if (joined.isEmpty()) {
            if (together != null) {
                together.setDisconnected(new DisconnectCause(DisconnectCause.LOCAL));
                together.destroy();
                together = null;
            }
            return;
        }
        PhoneLine here = service;
        if (here == null) return;
        if (together == null) {
            String id = "";
            for (Handset.Line l : s.all) if (!LINES.containsKey(l.id) && (l.is("active") || l.is("held"))) id = l.id;
            together = here.new Together(PhoneApp.handle(here), id);
            for (Line l : joined) {
                l.setConferenceableConnections(Collections.emptyList());
                together.addConnection(l);
            }
            here.addConference(together);
        }
    }

    private static DisconnectCause cause(String why) {
        switch (why) {
            case "over": return new DisconnectCause(DisconnectCause.REMOTE);
            case "declined": return new DisconnectCause(DisconnectCause.REJECTED);
            case "missed": return new DisconnectCause(DisconnectCause.MISSED);
            case "elsewhere":
            case "home":
            case "moved": return new DisconnectCause(DisconnectCause.ANSWERED_ELSEWHERE);
            case "busy": return new DisconnectCause(DisconnectCause.BUSY);
            default: {
                Handset.State s = new Handset.State();
                s.why = why;
                String words = CallWords.over(s);
                return new DisconnectCause(DisconnectCause.ERROR, words, words + ".", why);
            }
        }
    }
}
