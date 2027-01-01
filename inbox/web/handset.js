// A device's side of calls (PROTOCOL.md, Calls): the relay phone carries them on its SIM, and this puts one through to
// this browser. It rings when the relay phone says a call is coming in, connects to that phone while it rings, and has
// it answer once the person does; or asks it to call someone. What the two say to set up goes through the inbox,
// sealed; the sound goes straight between them, encrypted with keys whose fingerprints were in those sealed words.
//
// It draws nothing and knows nothing of the page: app.js and calls.js do. Written to be run by the tests on its own.
(function (root, make) {
  if (typeof module === "object" && module.exports) module.exports = make();
  else root.Handset = make();
})(typeof self !== "undefined" ? self : this, function () {
  "use strict";

  const hex = (n) => Array.from(crypto.getRandomValues(new Uint8Array(n)), b => b.toString(16).padStart(2, "0")).join("");

  /** How long the relay phone has to answer this device's first word, and the two to get through to each other. */
  const ANSWER_MS = 11000, CONNECT_MS = 20000;
  /** While it rings, a device that can't get through tries afresh this often. */
  const AGAIN_MS = 7000;
  /** A connection that went quiet: another round after this long, and again this often, until it's given up. */
  const SHAKY_MS = 2500, ROUND_MS = 6000, LOST_MS = 33000;
  /** One the relay phone closed: how long its word for why has to get here before it's asked. */
  const CLOSED_MS = 400;
  const RING_MS = 100000;
  const HANGUP_MS = 1500;
  /** What the last call's connection gets for its last words, when another call begins at once. */
  const LINGER_MS = 800;
  const GATHER_MS = 120, BATCH_MS = 120;
  const OVER_MS = 2600;
  /** A ring older than this is for a call that's long over (phones' clocks differ by a little). */
  const FRESH_MS = 10 * 60000;

  /**
   * deps: signal(call, words) sends words to the relay phone, one after the other; ice() resolves to { iceServers }; mic() resolves to the
   * microphone's track, or rejects; play(stream) lets a stream be heard, play(null) stops; changed(state) is called
   * whenever anything about the call did; Peer is RTCPeerConnection.
   */
  class Handset {
    constructor(deps) {
      this.deps = deps;
      this.over = new Map();     // calls that are done, so a late word about one starts nothing
      this.said = Promise.resolve();
      this.timers = new Set();
      this.next = null;          // { call, s, at }: one that came in while this device was busy, to ring once that's over
      this.leg = null;
      this.reset();
    }

    reset() {
      this.phase = "idle";       // idle, ringing, answering, starting, calling, talking, ended
      this.call = "";
      this.num = this.name = this.conv = "";
      this.out = false;
      this.sim = 0;
      this.why = "";
      this.endedBy = "";         // the other side was busy, or the network wouldn't: for the last word
      this.calls = [];           // every call the relay phone is in, as it last said
      this.sound = "";
      this.heard = false;
      this.muted = false;
      this.link = "";            // "", "connecting", "ok", "shaky"
      this.since = 0;            // when it was answered, by this device's clock
      this.cant = "";            // the last thing the relay phone couldn't do in this call, as a code, and how many such there were
      this.note = 0;
      this.track = null;
      this.take = false;
    }

    /** What a screen needs to know, all at once. */
    get state() {
      const main = this.main(), second = this.calls.find(c => c.state === "ringing" && (!main || c.id !== main.id) && this.phase === "talking");
      const held = this.calls.find(c => c.state === "held" && (!main || c.id !== main.id));
      const own = !main || main.id === this.call;   // the call this began with, which this device may know a name for
      return {
        phase: this.phase, call: this.call, num: main && main.num || (own ? this.num : ""), name: main && main.name || (own ? this.name : ""),
        conv: main && main.conv || (own ? this.conv : ""), out: main ? !!main.out : this.out, sim: main && main.sim || this.sim, why: this.why,
        link: this.link, sound: this.sound, heard: this.heard, muted: this.muted, since: this.since,
        onHold: !!main && main.state === "held", waiting: second || null, held: held || null,
        people: this.calls.filter(c => c.state === "joined"),   // in the conference this is, each with a line of their own
        cant: this.cant, note: this.note, all: this.calls
      };
    }

    get busy() { return this.phase !== "idle" && this.phase !== "ended"; }

    main() {
      for (const s of ["active", "dialing", "held"]) {
        const c = this.calls.find(x => x.state === s);
        if (c) return c;
      }
      return this.calls.find(c => c.id === this.call) || null;
    }

    changed() { this.deps.changed(this.state); }

    /** To the relay phone through the inbox, in order: what's found later never overtakes the description it belongs to. */
    signal(call, words) {
      this.said = this.said.then(() => this.deps.signal(call, words)).catch(() => {});
    }

    later(fn, ms) {
      const t = setTimeout(() => { this.timers.delete(t); fn(); }, ms);
      this.timers.add(t);
      return t;
    }

    cancel(t) {
      clearTimeout(t);
      this.timers.delete(t);
    }

    // ------------------------------------------------------------ what the relay phone says through the inbox

    /** Words from the relay phone, opened with the inbox's key as this call's. */
    heardFromRelay(call, s) {
      if (s.t === "ring") return this.ring(call, s);
      if (s.t === "stop") {
        this.over.set(call, true);
        if (this.over.size > 60) this.over.delete(this.over.keys().next().value);
        if (this.next && this.next.call === call) this.next = null;
        if (this.call !== call || !this.busy || (this.leg && s.leg === this.leg.id)) return;
        if (this.phase === "ringing" || this.phase === "answering") this.end(s.why === "answered" ? "elsewhere" : s.why || "missed");
        return;
      }
      const leg = this.leg;
      if (!leg || this.call !== call || s.leg !== leg.id) return;
      if (s.t === "answer") leg.answered(s.i, s.sdp);
      else if (s.t === "cand") leg.candidates(s.i, s.c);
      else if (s.t === "no") this.refused(s.why || "failed");
    }

    ring(call, s) {
      if (this.over.has(call)) return;
      if (this.busy) {
        if (this.call !== call) this.next = { call, s, at: Date.now() };
        return;
      }
      if (typeof s.ts === "number" && Math.abs(Date.now() - s.ts) > FRESH_MS) return;
      this.letGo();
      this.stopTimers();
      this.reset();
      this.phase = "ringing";
      this.call = call;
      this.num = s.num || "";
      this.name = s.name || "";
      this.conv = s.conv || "";
      this.sim = s.sim || 0;
      this.changed();
      this.connect({ for: "ring" });
      this.later(() => { if (this.call === call && this.phase === "ringing") this.end("missed"); }, RING_MS);
    }

    /** The relay phone's word for why it's over, as this device has it. */
    endOf(why) {
      if (why === "answered") return "elsewhere";
      if (why === "busy") return "line";
      if (why === "over") return this.phase === "ringing" || this.phase === "answering" ? "missed" : this.endedBy || "over";
      return why;
    }

    /** It can't be done, or is over, and why. While it still rings, that only means trying once more. */
    refused(why) {
      if (this.phase === "ended") return this.finish();
      if (this.phase === "ringing" && why !== "over" && why !== "answered") {
        this.dropLeg();
        this.link = "connecting";
        this.later(() => { if (this.phase === "ringing" && !this.leg) this.connect({ for: "ring" }); }, 1500);
        return;
      }
      this.end(this.endOf(why));
    }

    // ------------------------------------------------------------ what the person does

    /** Answers the call that's ringing. */
    async answer() {
      if (this.phase !== "ringing") return;
      const call = this.call;
      this.phase = "answering";
      this.take = true;
      this.changed();
      if (!(await this.openMic(call))) return;
      this.takeNow();
      this.later(() => { if (this.call === call && this.phase === "answering" && !(this.leg && this.leg.open)) this.leave("unreachable"); }, CONNECT_MS);
    }

    takeNow() {
      if (!this.take || !this.leg || !this.leg.open || !this.track) return;
      this.take = false;
      this.leg.sound(this.track);
      this.leg.say({ t: "take", id: this.call });
    }

    decline() {
      if (this.phase !== "ringing") return;
      if (this.leg) this.leg.say({ t: "decline", id: this.call });
      this.signal(this.call, { t: "decline" });   // both ways: the connection closes now, and may take the word with it
      this.end("declined");
    }

    /** Calls a number, or the person a conversation is with. */
    async dial(to) {
      if (this.busy) return false;
      this.letGo();
      this.stopTimers();
      this.reset();
      this.phase = "starting";
      this.out = true;
      this.call = hex(16);
      this.num = to.num || "";
      this.name = to.name || "";
      this.conv = to.conv || "";
      this.sim = to.sim || 0;
      this.changed();
      const call = this.call;
      if (!(await this.openMic(call))) return true;
      this.connect({ for: "dial", num: this.num || undefined, conv: this.num ? undefined : this.conv, sim: this.sim || undefined });
      return true;
    }

    hangUp() {
      if (!this.busy) return;
      if (this.phase === "ringing") return this.decline();
      const leg = this.leg, call = this.call;
      if (leg && leg.open) {
        leg.say({ t: "hang" });
        const sure = this.link === "ok";
        if (!sure) this.bye();    // over a connection that struggles it may not get there
        this.phase = "ended";     // nothing more to say; the relay phone's own word closes it
        this.why = "over";
        this.mute(true);
        this.changed();
        this.later(() => {
          if (this.call !== call) return;
          if (sure) this.bye();   // no word back: it didn't get there after all
          this.finish();
        }, HANGUP_MS);
        return;
      }
      if (this.phase === "answering") this.signal(call, { t: "decline" });
      this.leave("over");
    }

    /** Tells the relay phone through the inbox that this device is done, whatever became of the connection. */
    bye() { if (this.leg) this.signal(this.call, { t: "bye", leg: this.leg.id }); }

    mute(on) {
      this.muted = on;
      if (this.track) this.track.enabled = !on;
      this.changed();
    }

    keys(digits) { this.say({ t: "tone", d: digits }); }
    hold(on) { const c = this.main(); if (c) this.say({ t: "hold", id: c.id, on }); }
    /** The call on hold takes the place of the one talking. */
    swap() { const s = this.state; if (s.held) this.say({ t: "hold", id: s.held.id, on: false }); }
    merge() { this.say({ t: "merge" }); }
    /** Calls someone else from the call that's on, which waits on hold meanwhile. */
    add(to) { this.say({ t: "call", id: hex(16), num: to.num || undefined, conv: to.num ? undefined : to.conv, sim: to.sim || undefined }); }
    answerSecond() { const w = this.state.waiting; if (w) this.say({ t: "take", id: w.id }); }
    declineSecond() { const w = this.state.waiting; if (w) this.say({ t: "decline", id: w.id }); }
    /** Nothing is heard: the relay phone tries another way to the call's sound. */
    fixSound() { this.say({ t: "sound" }); }
    say(words) { return !!this.leg && this.leg.say(words); }

    async openMic(call) {
      try {
        const track = await this.deps.mic();
        if (this.call !== call || !this.busy) { track.stop(); return false; }
        this.track = track;
        return true;
      } catch {
        if (this.call === call) this.leave("mic");
        return false;
      }
    }

    // ------------------------------------------------------------ the connection

    async connect(want) {
      const call = this.call;
      this.link = "connecting";
      let ice = this.ice && this.ice.call === call && Date.now() - this.ice.at < 3600000 ? this.ice.servers : null;
      if (!ice) {
        try {
          ice = (await this.deps.ice()).iceServers || [];
          this.ice = { call, at: Date.now(), servers: ice };
        } catch (e) {
          if (this.call !== call || !this.busy) return;
          if (e && e.code) return this.end(e.code);   // the inbox's plan or limit, in a word of ours
          ice = [];                                    // on one network the two connect without
        }
      }
      if (this.call !== call || !this.busy || this.leg) return;
      const leg = new Leg(this, ice, want);
      this.leg = leg;
      leg.offer();
      const ringing = this.phase === "ringing";
      this.later(() => {
        if (this.leg !== leg || leg.was) return;
        if (this.phase === "ringing" || (this.phase === "answering" && ringing)) {
          this.dropLeg();
          this.connect({ for: "ring" });
        } else if (!leg.remote) this.leave("unreachable");
      }, ringing ? AGAIN_MS : ANSWER_MS);
      this.later(() => { if (this.leg === leg && !leg.was && this.phase === "starting") this.leave("unreachable"); }, CONNECT_MS);
    }

    dropLeg() {
      const leg = this.leg;
      this.leg = null;
      if (leg) leg.close();
    }

    /** Another call begins before the relay phone closed the last one's connection: that one gets a moment to say so. */
    letGo() {
      const leg = this.leg;
      this.leg = null;
      if (leg) setTimeout(() => leg.close(), LINGER_MS);
      if (this.track) this.track.stop();
      this.track = null;
      this.deps.play(null);
    }

    opened(leg) {
      if (leg !== this.leg) return;
      this.link = "ok";
      this.takeNow();
      if (this.out && this.track) this.leg.sound(this.track);
      this.changed();
    }

    /** What the relay phone says once the two are connected. */
    told(leg, m) {
      if (leg !== this.leg) return;   // the last call's, still being closed
      if (m.t === "gone") return this.phase === "ended" ? this.finish() : this.end(this.endOf(m.why || "over"));
      if (m.t === "cant") {
        this.cant = m.why || "failed";
        this.note++;
        return this.changed();
      }
      if (m.t !== "state" || !Array.isArray(m.calls)) return;
      const ended = m.calls.find(c => c && c.state === "ended");
      if (ended) this.endedBy = ended.why === "busy" || ended.why === "failed" ? ended.why : "";
      this.calls = m.calls.filter(c => c && typeof c === "object" && c.state !== "ended");
      this.sound = m.sound || "";
      this.heard = !!m.heard;
      if (this.phase === "ended") return;
      const c = this.main();
      if (c) {
        if (this.phase !== "ringing" && (c.state === "active" || c.state === "held")) {
          this.phase = "talking";
          if (typeof c.secs === "number") {
            const began = Date.now() - c.secs * 1000;
            if (!this.since || Math.abs(began - this.since) > 1500) this.since = began;   // whole seconds: no jumping back and forth
          }
        } else if (this.phase === "starting" && c.state === "dialing") this.phase = "calling";
      }
      this.changed();
    }

    connectionIs(leg, s) {
      if (!this.busy || leg !== this.leg) return;
      if (s === "connected") {
        this.cancel(this.roundTimer);
        this.cancel(this.lostTimer);
        this.roundTimer = this.lostTimer = null;
        this.link = "ok";
      } else if ((s === "disconnected" || s === "failed") && this.leg && this.leg.was) {
        return this.struggles(s === "failed" ? 0 : SHAKY_MS);
      } else return;
      this.changed();
    }

    struggles(wait) {
      this.link = "shaky";
      if (!this.lostTimer) this.lostTimer = this.later(() => this.leave("lost"), LOST_MS);
      if (!this.roundTimer) this.rounds(wait);
      this.changed();
    }

    /**
     * The relay phone closed its end, or its app is gone. Its word for why may be on its way; if not, asking for another
     * round brings it: for a connection that's no more the answer is that it's over.
     */
    closed(leg) {
      if (leg !== this.leg) return;
      if (this.phase === "ended") this.finish();
      else if (this.busy) this.struggles(CLOSED_MS);
    }

    /** Another round, and another, until it's through or given up. */
    rounds(wait) {
      this.roundTimer = this.later(() => {
        if (!this.leg || this.link !== "shaky") return;
        this.leg.offer(true);
        this.rounds(ROUND_MS);
      }, wait);
    }

    /** This device has another network now: the connection finds it without waiting to miss the old one. */
    networkChanged() {
      if (this.busy && this.leg && this.leg.was) this.leg.offer(true);
    }

    // ------------------------------------------------------------ the end

    /** Leaves it, for a reason of this device's own: the relay phone may still be in it, and hears so. */
    leave(why) {
      if (!this.busy) return;
      this.bye();
      this.end(why);
    }

    end(why) {
      if (!this.busy) return;
      this.over.set(this.call, true);
      this.phase = "ended";
      this.why = why;
      this.finish();
    }

    finish() {
      this.stopTimers();
      this.dropLeg();
      if (this.track) this.track.stop();
      this.track = null;
      this.deps.play(null);
      this.changed();
      const call = this.call;
      if (this.next) this.later(() => {
        const n = this.next;
        this.next = null;
        if (n && Date.now() - n.at < RING_MS) this.ring(n.call, n.s);
      }, 400);
      this.later(() => {
        if (this.call !== call || this.phase !== "ended") return;
        this.reset();
        this.changed();
      }, OVER_MS);
    }

    stopTimers() {
      for (const t of this.timers) clearTimeout(t);
      this.timers.clear();
      this.roundTimer = this.lostTimer = null;
    }
  }

  /** One connection to the relay phone: the sound, and a channel the two talk over. */
  class Leg {
    constructor(handset, iceServers, want) {
      this.h = handset;
      this.want = want;
      this.call = handset.call;
      this.id = hex(8);
      this.round = 0;
      this.open = this.was = this.closed = this.remote = false;
      this.found = [];
      this.waiting = [];
      const pc = this.pc = new handset.deps.Peer({ iceServers, bundlePolicy: "max-bundle", rtcpMuxPolicy: "require" });
      const ch = this.ch = pc.createDataChannel("paigr", { negotiated: true, id: 0 });
      // Described as sending from the start, so answering needs no more words between the two, with nothing to send yet.
      this.voice = pc.addTransceiver("audio", { direction: "sendrecv" });
      try {
        const Receiver = typeof RTCRtpReceiver !== "undefined" ? RTCRtpReceiver : null;
        const opus = Receiver && Receiver.getCapabilities ? Receiver.getCapabilities("audio").codecs.filter(c => /\/opus$/i.test(c.mimeType)) : [];
        if (opus.length && this.voice.setCodecPreferences) this.voice.setCodecPreferences(opus);
      } catch { /* the relay phone picks Opus anyway */ }
      ch.onopen = () => {
        if (this.closed) return;
        this.open = this.was = true;
        handset.opened(this);
      };
      ch.onclose = () => {
        const was = this.open;
        this.open = false;
        if (was && !this.closed) handset.closed(this);
      };
      ch.onmessage = (e) => {
        if (this.closed || typeof e.data !== "string" || e.data.length > 32768) return;
        let m = null;
        try { m = JSON.parse(e.data); } catch { return; }
        if (m && typeof m === "object") handset.told(this, m);
      };
      pc.ontrack = (e) => { this.stream = e.streams[0] || new MediaStream([e.track]); };
      pc.onconnectionstatechange = () => { if (!this.closed) handset.connectionIs(this, pc.connectionState); };
      pc.onicecandidate = (e) => {
        if (this.closed || !e.candidate || !e.candidate.candidate) return;
        this.found.push({ m: e.candidate.sdpMid || "0", i: e.candidate.sdpMLineIndex || 0, c: e.candidate.candidate });
        if (this.sent && !this.batch) this.batch = setTimeout(() => this.flush(), BATCH_MS);
      };
    }

    async offer(again) {
      const round = ++this.round;
      this.sent = this.remote = false;
      this.found = [];
      this.waiting = [];
      try {
        await this.pc.setLocalDescription(await this.pc.createOffer(again ? { iceRestart: true } : undefined));
        await new Promise(r => setTimeout(r, GATHER_MS));
        if (this.closed || round !== this.round) return;
        this.found = [];   // what was found so far is in the description
        this.sent = true;
        this.h.signal(this.call, Object.assign({ t: "offer", leg: this.id, i: round, sdp: this.pc.localDescription.sdp, ts: Date.now() }, this.want));
      } catch (e) {
        if (!this.closed && this.h.leg === this) this.h.refused("failed");
      }
    }

    flush() {
      this.batch = null;
      if (this.closed || !this.found.length) return;
      this.h.signal(this.call, { t: "cand", leg: this.id, i: this.round, c: this.found.splice(0) });
    }

    async answered(round, sdp) {
      if (this.closed || round !== this.round || this.remote || typeof sdp !== "string") return;
      this.remote = true;
      try {
        await this.pc.setRemoteDescription({ type: "answer", sdp });
        const list = this.waiting.splice(0);
        for (const c of list) this.add(c);
        this.ready = true;
      } catch {
        if (!this.closed && this.h.leg === this) this.h.refused("failed");
      }
    }

    candidates(round, list) {
      if (this.closed || round !== this.round || !Array.isArray(list)) return;
      for (const c of list.slice(0, 60)) {
        if (!c || typeof c.c !== "string") continue;
        if (this.remote && this.pc.remoteDescription && this.pc.signalingState === "stable") this.add(c);
        else this.waiting.push(c);
      }
    }

    add(c) { this.pc.addIceCandidate({ candidate: c.c, sdpMid: c.m, sdpMLineIndex: c.i }).catch(() => {}); }

    /** From here on this device is heard, and hears. */
    sound(track) {
      this.voice.sender.replaceTrack(track).catch(() => {});
      if (this.stream) this.h.deps.play(this.stream);
    }

    say(words) {
      if (!this.open || this.closed) return false;
      try { this.ch.send(JSON.stringify(words)); return true; } catch { return false; }
    }

    close() {
      if (this.closed) return;
      this.closed = true;
      this.open = false;
      clearTimeout(this.batch);
      try { this.ch.close(); } catch { /* closed */ }
      try { this.pc.close(); } catch { /* closed */ }
    }
  }

  Handset.LOST_MS = LOST_MS;
  Handset.newCall = () => hex(16);
  return Handset;
});
