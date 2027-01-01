package com.textrelay.calls;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.Loggable;
import org.webrtc.Logging;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpCapabilities;
import org.webrtc.audio.AudioDeviceModule;

import java.util.ArrayList;
import java.util.List;

/**
 * WebRTC, set up once per process: what carries a call's sound between the two phones, encrypted from one to the
 * other (the fingerprints both sides check travel sealed with the inbox key, so nothing in between can sit in).
 */
public final class Rtc {
    private static final String TAG = "PaigrCalls";
    private static boolean loaded;
    /** Tests run where no system says which networks there are. */
    public static volatile PeerConnectionFactory.Options optionsForTests;

    final PeerConnectionFactory factory;
    final AudioSource voice;

    /**
     * @param sound     where sound comes from and goes to
     * @param processed whether what goes out came from a microphone, and needs echo and noise taken out
     */
    public Rtc(Context context, AudioDeviceModule sound, boolean processed) {
        load(context);
        PeerConnectionFactory.Builder b = PeerConnectionFactory.builder().setAudioDeviceModule(sound);
        if (optionsForTests != null) b.setOptions(optionsForTests);
        factory = b.createPeerConnectionFactory();
        MediaConstraints c = new MediaConstraints();
        if (!processed) {
            for (String k : new String[] { "googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter" }) {
                c.mandatory.add(new MediaConstraints.KeyValuePair(k, "false"));
            }
        }
        voice = factory.createAudioSource(c);
    }

    private static synchronized void load(Context context) {
        if (loaded) return;
        // Its own log names addresses; only what went wrong is kept.
        Loggable quiet = (message, severity, tag) -> {
            if (!message.contains("non-STUN packet") && !message.contains("for backwards compatibility")) Log.w(TAG, tag + ": " + message);
        };
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.getApplicationContext())
                .setInjectableLogger(quiet, Logging.Severity.LS_ERROR)
                .createInitializationOptions());
        loaded = true;
    }

    /** Opus and nothing else: both ends of every call have it, and a short description travels faster. */
    List<RtpCapabilities.CodecCapability> codecs() {
        List<RtpCapabilities.CodecCapability> out = new ArrayList<>();
        for (RtpCapabilities.CodecCapability c : factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs) {
            if ("opus".equalsIgnoreCase(c.name)) out.add(c);
        }
        return out;
    }

    /** The relay servers the inbox gave out for this call ({ iceServers: [{ urls, username, credential }] }). */
    public static List<PeerConnection.IceServer> servers(JSONObject ice) {
        List<PeerConnection.IceServer> out = new ArrayList<>();
        JSONArray list = ice != null ? ice.optJSONArray("iceServers") : null;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            List<String> urls = new ArrayList<>();
            JSONArray many = s.optJSONArray("urls");
            if (many != null) for (int j = 0; j < many.length(); j++) urls.add(many.optString(j));
            else urls.add(s.optString("urls", s.optString("url", "")));
            urls.removeIf(u -> !u.matches("(stun|stuns|turn|turns):[^\\s]{3,300}"));
            if (urls.isEmpty()) continue;
            PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urls);
            if (!s.optString("username", "").isEmpty()) b.setUsername(s.optString("username"));
            if (!s.optString("credential", "").isEmpty()) b.setPassword(s.optString("credential"));
            out.add(b.createIceServer());
        }
        return out;
    }
}
