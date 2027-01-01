package com.textrelay.calls;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.RTCStats;
import org.webrtc.RtpParameters;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One connection between the relay phone and a device: the call's sound, and a channel the two talk over. The device
 * offers, the relay phone answers; what each needs to say first goes through the inbox (Events.onLocal, onCandidates).
 *
 * <p>No sound moves until setSound(true): a phone that is only ringing is connected already, with its microphone and
 * its speaker untouched. Everything here runs on the one thread it was given, and every event arrives on it.
 */
public final class Leg implements Connection {
    private static final String TAG = "PaigrCalls";
    /** How long the first description waits for this phone's own addresses, so most calls need nothing more. */
    private static final long GATHER_MS = 120;
    private static final long BATCH_MS = 120;
    /** What the voice may use, in bits a second: clear speech in 16 kHz Opus. */
    private static final int VOICE_BPS = 28_000;

    private final String id;
    private final ScheduledExecutorService exec;
    private final Events events;
    private final Rtc rtc;
    private final boolean offers;
    private PeerConnection pc;
    private DataChannel channel;
    private AudioTrack voice;
    private RtpTransceiver sound;
    private State state = State.CONNECTING;
    private boolean closed, open, soundOn;
    /** Which offer and answer this is: a late one from an earlier round is dropped. */
    private int round;
    private boolean localSent, remoteSet;
    private final List<JSONObject> found = new ArrayList<>();
    private final List<IceCandidate> waiting = new ArrayList<>();
    private ScheduledFuture<?> batch;

    public Leg(Rtc rtc, String id, boolean offers, List<PeerConnection.IceServer> servers, ScheduledExecutorService exec, Events events) {
        this.rtc = rtc;
        this.id = id;
        this.offers = offers;
        this.exec = exec;
        this.events = events;
        PeerConnection.RTCConfiguration c = new PeerConnection.RTCConfiguration(servers);
        c.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        c.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        c.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        c.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
        // A phone that leaves its Wi-Fi mid-call finds its new network without being asked.
        c.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        c.turnPortPrunePolicy = PeerConnection.PortPrunePolicy.PRUNE_BASED_ON_PRIORITY;
        c.audioJitterBufferMaxPackets = 60;
        c.audioJitterBufferFastAccelerate = true;
        c.enableCpuOveruseDetection = false;
        pc = rtc.factory.createPeerConnection(c, new Watch());
        if (pc == null) throw new IllegalStateException("no peer connection");
        DataChannel.Init init = new DataChannel.Init();
        init.negotiated = true;   // the same channel on both sides from the start: nothing to announce
        init.id = 0;
        channel = pc.createDataChannel("paigr", init);
        channel.registerObserver(new Words());
        voice = rtc.factory.createAudioTrack("voice", rtc.voice);
        voice.setEnabled(false);
        if (offers) {
            // Described as sending from the start, so answering needs no more words between the phones, but not sending:
            // the library opens the microphone for a sender that is, track or no track.
            sound = pc.addTransceiver(voice, new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                    Collections.singletonList("paigr"), Collections.singletonList(new RtpParameters.Encoding(null, false, null))));
            sound.setCodecPreferences(rtc.codecs());
            pc.setAudioPlayout(false);   // one device, one call; the relay phone's other legs would go quiet with it
        }
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public State state() {
        return state;
    }

    @Override
    public boolean isOpen() {
        return open && !closed;
    }

    // ------------------------------------------------------------------ the first words, through the inbox

    @Override
    public void offer() {
        if (closed || !offers) return;
        guard(() -> {
            round++;
            startRound();
            pc.createOffer(made(sdp -> local(sdp, "offer")), new MediaConstraints());
        });
    }

    @Override
    public void restart() {
        if (closed || !offers) return;
        guard(pc::restartIce);
        offer();
    }

    @Override
    public void accept(int offered, String sdp) {
        if (closed || offers || offered <= round) return;
        round = offered;
        startRound();
        int mine = round;
        guard(() -> pc.setRemoteDescription(set(() -> {
            if (mine != round) return;
            for (RtpTransceiver t : pc.getTransceivers()) {
                if (t.getMediaType() != MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) continue;
                boolean first = sound == null;
                sound = t;   // asked for them again, the library lets go of the ones it gave out before
                if (first) {
                    t.getSender().setTrack(voice, false);
                    sending(false);
                }
                t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV);
                t.setCodecPreferences(rtc.codecs());
                break;
            }
            remoteIsSet();
            pc.createAnswer(made(a -> local(a, "answer")), new MediaConstraints());
        }), new SessionDescription(SessionDescription.Type.OFFER, sdp)));
    }

    @Override
    public void answered(int answered, String sdp) {
        if (closed || !offers || answered != round || remoteSet) return;
        int mine = round;
        guard(() -> pc.setRemoteDescription(set(() -> {
            if (mine == round) remoteIsSet();
        }), new SessionDescription(SessionDescription.Type.ANSWER, sdp)));
    }

    @Override
    public void candidates(int forRound, JSONArray list) {
        if (closed || list == null || forRound < round) return;
        for (int i = 0; i < list.length() && i < 60; i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null || o.optString("c", "").isEmpty()) continue;
            IceCandidate c = new IceCandidate(o.optString("m", "0"), o.optInt("i", 0), o.optString("c"));
            if (remoteSet && forRound == round) pc.addIceCandidate(c);
            else if (waiting.size() < 200) waiting.add(c);
        }
    }

    private void startRound() {
        localSent = false;
        remoteSet = false;
        found.clear();
        if (offers) waiting.clear();
    }

    private void remoteIsSet() {
        remoteSet = true;
        for (IceCandidate c : waiting) pc.addIceCandidate(c);
        waiting.clear();
    }

    private void local(SessionDescription sdp, String type) {
        int mine = round;
        pc.setLocalDescription(set(() -> {
            if (!offers && sound != null) sending(soundOn);   // the library starts an answer's sender by itself
            later(() -> {
                if (mine != round || localSent) return;
                SessionDescription now = pc.getLocalDescription();
                localSent = true;
                found.clear();   // what was found so far is in the description
                events.onLocal(this, type, mine, now != null ? now.description : sdp.description);
            }, GATHER_MS);
        }), sdp);
    }

    // ------------------------------------------------------------------ sound and words

    @Override
    public void setSound(boolean on) {
        if (closed || sound == null || soundOn == on) return;
        soundOn = on;
        guard(() -> {
            voice.setEnabled(on);
            sending(on);
            MediaStreamTrack theirs = sound.getReceiver().track();
            if (theirs != null) theirs.setEnabled(on);
            if (offers) pc.setAudioPlayout(on);
        });
    }

    /** Whether anything is sent at all: the library records only while some leg sends. */
    private void sending(boolean on) {
        RtpSender sender = sound.getSender();
        RtpParameters p = sender.getParameters();
        if (p == null || p.encodings.isEmpty()) return;
        p.encodings.get(0).active = on;
        p.encodings.get(0).maxBitrateBps = VOICE_BPS;
        sender.setParameters(p);
    }

    @Override
    public void setMuted(boolean muted) {
        if (!closed && soundOn) guard(() -> voice.setEnabled(!muted));
    }

    @Override
    public boolean send(JSONObject message) {
        if (closed || !open) return false;
        try {
            return channel.send(new DataChannel.Buffer(ByteBuffer.wrap(message.toString().getBytes(StandardCharsets.UTF_8)), false));
        } catch (IllegalStateException e) {
            return false;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        open = false;
        state = State.CLOSED;
        if (batch != null) batch.cancel(false);
        try {
            channel.unregisterObserver();
            pc.close();
            channel.dispose();
            pc.dispose();
            voice.dispose();
        } catch (RuntimeException e) {
            Log.w(TAG, "closing a leg: " + e);
        }
    }

    @Override
    public void stats(Consumer<JSONObject> then) {
        if (closed) return;
        pc.getStats(report -> {
            JSONObject o = new JSONObject();
            try {
                String local = null;
                for (RTCStats s : report.getStatsMap().values()) {
                    java.util.Map<String, Object> m = s.getMembers();
                    if ("candidate-pair".equals(s.getType()) && Boolean.TRUE.equals(m.get("nominated")) && "succeeded".equals(m.get("state"))) {
                        if (m.get("currentRoundTripTime") instanceof Number) o.put("rtt", Math.round(((Number) m.get("currentRoundTripTime")).doubleValue() * 1000));
                        local = String.valueOf(m.get("localCandidateId"));
                    } else if ("inbound-rtp".equals(s.getType())) {
                        for (String[] k : new String[][] { { "packetsReceived", "got" }, { "packetsLost", "lost" }, { "totalAudioEnergy", "energy" }, { "concealedSamples", "filled" } }) {
                            if (m.get(k[0]) instanceof Number) o.put(k[1], ((Number) m.get(k[0])).doubleValue());
                        }
                    } else if ("outbound-rtp".equals(s.getType()) && m.get("packetsSent") instanceof Number) {
                        o.put("sent", ((Number) m.get("packetsSent")).longValue());
                    }
                }
                RTCStats c = local != null ? report.getStatsMap().get(local) : null;
                if (c != null) o.put("route", "relay".equals(c.getMembers().get("candidateType")) ? "relay" : "direct");
            } catch (JSONException ignored) {
                // numbers only
            }
            run(() -> then.accept(o));
        });
    }

    // ------------------------------------------------------------------ what WebRTC reports, on this leg's thread

    /** What goes wrong in here is this connection lost, and never more than that. */
    private void guard(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            Log.e(TAG, "a connection broke", e);
            later(() -> set(State.LOST), 0);
        }
    }

    private void safely(Runnable r) {
        if (closed) return;
        try {
            r.run();
        } catch (RuntimeException e) {
            Log.e(TAG, "in a connection", e);
        }
    }

    private void run(Runnable r) {
        try {
            exec.execute(() -> safely(r));
        } catch (RejectedExecutionException ignored) {
            // the app is going away
        }
    }

    private ScheduledFuture<?> later(Runnable r, long ms) {
        try {
            return exec.schedule(() -> safely(r), ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    private void set(State s) {
        if (state == s || closed) return;
        state = s;
        events.onState(this, s);
    }

    private SdpObserver made(Consumer<SessionDescription> then) {
        return new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                run(() -> guard(() -> then.accept(sdp)));
            }

            @Override
            public void onSetSuccess() {
            }

            @Override
            public void onCreateFailure(String why) {
                failed("describe", why);
            }

            @Override
            public void onSetFailure(String why) {
            }
        };
    }

    private SdpObserver set(Runnable then) {
        return new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
            }

            @Override
            public void onSetSuccess() {
                run(() -> guard(then));
            }

            @Override
            public void onCreateFailure(String why) {
            }

            @Override
            public void onSetFailure(String why) {
                failed("apply", why);
            }
        };
    }

    private void failed(String what, String why) {
        Log.w(TAG, "couldn't " + what + " a description: " + why);
        run(() -> set(State.LOST));
    }

    private final class Watch implements PeerConnection.Observer {
        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState s) {
            run(() -> {
                switch (s) {
                    case CONNECTED: set(State.CONNECTED); break;
                    case DISCONNECTED: set(State.SHAKY); break;
                    case FAILED: set(State.LOST); break;
                    default: break;
                }
            });
        }

        @Override
        public void onIceCandidate(IceCandidate c) {
            run(() -> {
                try {
                    found.add(new JSONObject().put("m", c.sdpMid).put("i", c.sdpMLineIndex).put("c", c.sdp));
                } catch (JSONException e) {
                    return;
                }
                if (localSent && batch == null) batch = later(this::flush, BATCH_MS);
            });
        }

        private void flush() {
            batch = null;
            if (found.isEmpty()) return;
            JSONArray a = Wire.array(new ArrayList<>(found));
            found.clear();
            events.onCandidates(Leg.this, round, a);
        }

        @Override
        public void onSignalingChange(PeerConnection.SignalingState s) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] c) {
        }

        @Override
        public void onAddStream(MediaStream s) {
        }

        @Override
        public void onRemoveStream(MediaStream s) {
        }

        @Override
        public void onDataChannel(DataChannel c) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }
    }

    private final class Words implements DataChannel.Observer {
        @Override
        public void onBufferedAmountChange(long before) {
        }

        @Override
        public void onStateChange() {
            run(() -> {
                boolean now = channel.state() == DataChannel.State.OPEN;
                if (now == open) return;
                open = now;
                if (now) events.onOpen(Leg.this);
                else events.onClosed(Leg.this);
            });
        }

        @Override
        public void onMessage(DataChannel.Buffer b) {
            byte[] bytes = new byte[b.data.remaining()];
            b.data.get(bytes);
            if (bytes.length > 32_768) return;
            run(() -> {
                try {
                    events.onMessage(Leg.this, new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
                } catch (JSONException ignored) {
                    // not one of ours
                }
            });
        }
    }
}
