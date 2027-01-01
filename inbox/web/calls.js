/*
 * Calls on the inbox page (PROTOCOL.md, Calls): a call coming in, the one you're in, the list of them, and a pad to
 * dial on. handset.js does the calling; this shows it, and is the page's ringer, microphone and ear. app.js starts it
 * with what it needs of the page. Who called comes sealed from the relay phone, and is never the server's word.
 */
(function () {
  "use strict";

  /** Up to this many calls of the list are kept on the page. */
  const KEEP = 400;
  const RING = "relay.ring", SIM = "relay.callSim";
  const CALL = /^[0-9a-f]{32}$/, KEY = /^c:[0-9]{13}:[0-9a-f]{32}$/;
  const inAad = (call) => "tr2:call:" + call + ":i", outAad = (call) => "tr2:call:" + call + ":o";

  // ------------------------------------------------------------ words

  /** Why a call ended, in a few words. */
  const OVER = {
    over: "Call ended", declined: "Declined", missed: "Missed call", home: "Answered on the relay phone", elsewhere: "Answered on another device",
    moved: "Now on your other device", busy: "Busy", line: "Your relay phone is on another call", off: "Calls are off on the relay phone",
    number: "That number can't be called", emergency: "Not from Paigr: use your phone's own dialer", unreachable: "Couldn't reach your relay phone",
    lost: "The connection was lost", permission: "Paigr Relay isn't allowed to make calls", mic: "Paigr needs the microphone",
    plan: "Calls aren't part of this inbox's plan", minutes: "This month's call minutes are used up", limit: "Too many calls today"
  };
  /** Ends that need no explaining: the call just goes. */
  const FINE = new Set(["over", "declined", "missed", "home", "elsewhere", "moved"]);
  const CANT = {
    busy: "There's no room for another call.", number: "That number can't be called.", emergency: "Paigr can't call emergency numbers. Use your phone's own dialer."
  };
  /** What keeps the relay phone from carrying calls, and what to do about it. */
  const PROBLEM = {
    ready: "", off: "Calls are off. In Paigr Relay on the relay phone, open Calls and turn them on.", android: "The relay phone needs Android 12 or later to carry calls.",
    no_phone: "The relay phone can't make phone calls.", tor: "The relay phone connects through Tor, which can't carry calls.", plan: "Calls aren't part of this inbox's plan.",
    shizuku_missing: "Calls need Shizuku on the relay phone. Open Paigr Relay there, then Calls.",
    shizuku_stopped: "Shizuku isn't running on the relay phone. Maybe that phone restarted. Open Shizuku there and start it.",
    shizuku_old: "Shizuku on the relay phone is too old. Update it there.", starting: "The relay phone is getting ready for calls."
  };
  const EMERGENCY = new Set(["911", "112", "999", "000", "933"]);

  const isNumber = (n) => TR2.numbers.isNumber(n);
  /** Who a call is with: the name, else the number as people write it. */
  function who(name, num) {
    if (name && !isNumber(name)) return name;
    if (num === "voicemail") return "Voicemail";
    const n = num || name;
    return n ? TR2.numbers.pretty(n) : "Private number";
  }
  /** The line under it: the number, when the title is a name. */
  const under = (name, num) => !num || num === "voicemail" || !name || isNumber(name) ? "" : TR2.numbers.pretty(num);
  const two = (n) => String(n).padStart(2, "0");
  function clock(ms) {
    const s = Math.max(0, Math.floor(ms / 1000)), h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60;
    return h ? h + ":" + two(m) + ":" + two(s % 60) : m + ":" + two(s % 60);
  }
  const length = (s) => s < 60 ? s + " sec" : s < 3600 ? Math.floor(s / 60) + " min" : Math.floor(s / 3600) + " h " + Math.floor(s / 60) % 60 + " min";
  const text = (v, max) => typeof v === "string" ? v.slice(0, max || 200) : "";

  /** A name as it's typed on a phone's keys: its letters as the digits they share, words apart. */
  function onKeys(name) {
    return String(name).normalize("NFD").toLowerCase().replace(/[^a-z0-9 .-]/g, "").replace(/[.-]/g, " ")
      .replace(/[a-z]/g, c => "22233344455566677778889999"[c.charCodeAt(0) - 97]);
  }
  /** People whose number has these digits in it, or one of whose names starts with what was typed. */
  function fits(p, typed) {
    const t = typed.trim().toLowerCase();
    if (!t) return true;
    const digits = t.replace(/[^0-9]/g, "");
    if (digits && digits.length === t.replace(/[\s()+.-]/g, "").length) {
      if (p.num && TR2.numbers.key(p.num).includes(digits) || isNumber(p.name) && TR2.numbers.key(p.name).includes(digits)) return true;
      const k = onKeys(p.name);
      return k.split(" ").some(w => w.startsWith(digits)) || k.replace(/ /g, "").startsWith(digits);
    }
    const n = String(p.name).toLowerCase();
    return n.startsWith(t) || n.split(/\s+/).some(w => w.startsWith(t));
  }

  // ------------------------------------------------------------ on the page

  function start(page) {
    const { $, el, icon, api, state, toast } = page;
    const can = typeof RTCPeerConnection === "function" && typeof WebSocket === "function";
    let items = [], seen = 0, more = false, loaded = false, loading = false;
    let call = { phase: "idle" }, last = null, small = false, padOpen = false, typed = "", typedAt = 0, noteSeen = 0, silenced = false;
    let pickedName = "", adding = false, micState = "";
    const heardAlready = new Set();

    const line = () => state.relay && state.relay.calls && typeof state.relay.calls === "object" ? state.relay.calls : null;
    const stateOfLine = () => line() && typeof line().state === "string" ? line().state : "";
    const ready = () => can && stateOfLine() === "ready";
    /** Calls have something to do with this inbox: its relay phone carries them, or is meant to, or has. */
    const used = () => can && !!state.link && ((stateOfLine() !== "" && stateOfLine() !== "off") || items.length > 0);
    const problem = () => stateOfLine() === "" ? "Update Paigr Relay on the relay phone to make and take its calls here."
      : Object.prototype.hasOwnProperty.call(PROBLEM, stateOfLine()) ? PROBLEM[stateOfLine()] : "Something keeps calls from going through. Open Paigr Relay on the relay phone, then Calls.";
    const mode = () => { const m = page.storageGet(RING); return m === "silent" || m === "off" ? m : "ring"; };
    const busy = () => call.phase !== "idle" && call.phase !== "ended";
    const inCall = () => busy() && call.phase !== "ringing";
    const missed = () => items.filter(e => e.missed && e.ts > seen).length;

    // ------------------------------------------------------------ what the handset needs of the page

    const handset = new Handset({
      async signal(id, words) {
        const e = await TR2.sealJson(state.keys.enc, words, outAad(id));
        for (let i = 0; ; i++) {
          try {
            await api("/v2/call/signal", { method: "POST", body: { call: id, e }, timeoutMs: 10000 });
            return;
          } catch (err) {
            if (err.auth) page.unlinked(err.message);
            if (!err.network || i >= 3) return;
            await new Promise(r => setTimeout(r, 300 << i));
          }
        }
      },
      ice: () => api("/v2/call/ice", { timeoutMs: 8000 }),
      async mic() {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) throw new Error("no microphone here");
        const s = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
        micState = "granted";
        return s.getAudioTracks()[0];
      },
      play(stream) {
        const a = $("call-audio");
        a.srcObject = stream;
        if (stream) a.play().catch(() => { /* allowed since the tap that answered */ });
      },
      changed: (s) => show(s),
      Peer: typeof RTCPeerConnection === "function" ? RTCPeerConnection : null
    });

    // ------------------------------------------------------------ what comes from the relay phone

    /** One sealed word, opened as the call's it says it is; null when it was heard already, or isn't this inbox's. */
    async function open(id, e) {
      if (!CALL.test(id) || typeof e !== "string" || e.length < 30 || !state.keys) return null;
      const end = e.slice(-22);
      if (heardAlready.has(end)) return null;
      heardAlready.add(end);
      if (heardAlready.size > 500) heardAlready.delete(heardAlready.values().next().value);
      try {
        const w = await TR2.openJson(state.keys.enc, e, inAad(id));
        return w && typeof w === "object" ? w : null;
      } catch { return null; }
    }

    function hear(id, w) {
      if (w.t === "ring" && mode() === "off") return;
      handset.heardFromRelay(id, { t: text(w.t, 12), leg: text(w.leg, 40), i: w.i, sdp: text(w.sdp, 60000), c: w.c, why: text(w.why, 24), num: text(w.num, 80), name: text(w.name), conv: text(w.conv, 80), sim: Number(w.sim) || 0, ts: w.ts });
    }

    /** The doorbell rang for a call: the words came with it, or wait at the inbox. */
    async function rang(p) {
      if (!can || !p) return;
      if (typeof p.e !== "string") return catchUp();
      const w = await open(p.call, p.e);
      if (w) hear(p.call, w);
    }

    /** What was said in the last two minutes and didn't get here: the page was closed, or the words were too long for the doorbell. */
    async function catchUp() {
      if (!can || !state.link) return;
      let got = null;
      try { got = await api("/v2/call/signal", { timeoutMs: 10000 }); } catch { return; }
      const words = [];
      for (const s of got && got.items || []) {
        const w = s && await open(s.call, s.e);
        if (w) words.push([s.call, w]);
      }
      const over = new Set(words.filter(([, w]) => w.t === "stop").map(([id]) => id));
      for (const [id, w] of words) if (w.t !== "ring" || !over.has(id)) hear(id, w);   // rang and stopped meanwhile: no ring now
    }

    // ------------------------------------------------------------ the list

    /** The list as the inbox has it, each call opened here: { k, num, name, conv, out, ts, secs, how, home, sim, missed }. */
    async function entry(c) {
      if (!c || typeof c.k !== "string" || !KEY.test(c.k) || typeof c.e !== "string") return null;
      let v = null;
      try { v = await TR2.openJson(state.keys.enc, c.e, "tr2:calls:" + c.k.slice(16)); } catch { return null; }
      if (!v || typeof v !== "object") return null;
      const how = ["answered", "missed", "declined", "noanswer", "busy", "failed"].includes(v.how) ? v.how : "answered";
      return { k: c.k, num: text(v.num, 80), name: text(v.name), conv: text(v.conv, 80), out: !!v.out, ts: Number(v.ts) || Number(c.k.slice(2, 15)), secs: Math.max(0, Math.floor(Number(v.secs) || 0)),
        how, home: !!v.home, sim: Number(v.sim) || 0, missed: !v.out && how === "missed" };
    }

    const whoKey = (e) => e.num ? TR2.numbers.key(e.num) : e.conv;

    function put(e) {
      const i = items.findIndex(x => x.k <= e.k);
      if (i >= 0 && items[i].k === e.k) return;
      if (i < 0) items.push(e); else items.splice(i, 0, e);
      if (items.length > KEEP) { items.length = KEEP; more = true; }
    }

    async function load(older) {
      if (!can || !state.link || loading || (older && (!more || !items.length))) return;
      loading = true;
      const link = state.link;
      try {
        const r = await api("/v2/calls" + (older ? "?before=" + encodeURIComponent(items[items.length - 1].k) : ""));
        const page1 = (await Promise.all((r.items || []).map(entry))).filter(Boolean);
        if (state.link !== link) return;
        if (!older) items = [];
        for (const e of page1) put(e);
        more = !!r.more;
        seen = Math.max(seen, Number(r.seen) || 0);
        loaded = true;
      } catch (e) {
        if (e.auth) page.unlinked(e.message);
      } finally {
        loading = false;
      }
      listChanged();
    }

    /** What the inbox's log says happened to the list since. */
    async function apply(news) {
      if (!can || !Array.isArray(news) || !news.length) return;
      for (const n of news) {
        if (!n || typeof n.k !== "string") continue;
        if (n.k === "calls-seen") seen = Math.max(seen, Number(n.seenAt) || 0);
        else if (n.k === "calls-cleared") { items = items.filter(e => e.ts > (Number(n.upTo) || 0)); more = false; }
        else if (n.gone) items = items.filter(e => e.k !== n.k);
        else { const e = await entry(n); if (e) put(e); }
      }
      listChanged();
    }

    /** The list is on screen: missed calls are no news any more, here or on the other devices. */
    function look() {
      const newest = Math.max(0, ...items.filter(e => e.missed).map(e => e.ts));
      if (newest <= seen || document.visibilityState !== "visible") return;
      seen = newest;
      tabs();
      api("/v2/calls/seen", { method: "POST", body: { at: newest } }).catch(() => {});
      closeNotes("missed");
    }

    async function remove(list, all) {
      const was = items;
      items = all ? [] : items.filter(e => !list.includes(e));
      if (all) more = false;
      listChanged();
      try {
        if (all) await api("/v2/calls/clear", { method: "POST", body: { all: true } });
        else for (const e of list) await api("/v2/calls/clear", { method: "POST", body: { k: e.k } });
      } catch (e) {
        items = was;
        listChanged();
        toast(e.message, 3000);
      }
    }

    /** Calls one after the other with the same person, the same way round and on one day, are one row. */
    function grouped() {
      const out = [];
      for (const e of items) {
        const g = out[out.length - 1], n = g && g[0];
        if (n && whoKey(e) && whoKey(e) === whoKey(n) && e.out === n.out && e.missed === n.missed && new Date(e.ts).toDateString() === new Date(n.ts).toDateString()) g.push(e);
        else out.push([e]);
      }
      return out;
    }

    function listChanged() {
      tabs();
      if (state.view === "inbox" && state.list === "calls") { renderList(); look(); }
      if (state.view === "dial") people();
    }

    function tabs() {
      const on = used();
      $("inbox-title").hidden = on;
      $("list-tabs").hidden = !on;
      if (!on && state.list === "calls") state.list = "texts";
      const calls = state.list === "calls";
      $("view-inbox").dataset.list = calls ? "calls" : "texts";
      let unread = 0;
      for (const c of state.convs.values()) if (!c.filtered) unread += c.unread || 0;
      for (const [id, active, n, kind] of [["tab-texts", !calls, calls ? unread : 0, "unread"], ["tab-calls", calls, calls ? 0 : missed(), "missed"]]) {
        const b = $(id);
        b.classList.toggle("active", active);
        b.setAttribute("aria-selected", active ? "true" : "false");
        const badge = b.querySelector(".badge");
        badge.hidden = !n;
        badge.textContent = n > 99 ? "99+" : String(n);
        b.setAttribute("aria-label", b.dataset.name + (n ? ", " + n + " " + kind : ""));
      }
    }

    function list(which) {
      state.list = which;
      tabs();
      if (which === "calls") { closeNotes("missed"); renderList(); load(); look(); }
      else page.renderInbox();
    }

    let openRow = "";
    function renderList() {
      const ul = $("call-list");
      ul.innerHTML = "";
      for (const g of grouped()) ul.appendChild(row(g));
      const none = loaded && !items.length;
      $("calls-empty").hidden = !none;
      $("calls-empty").textContent = "No calls yet";
      if (more) {
        const li = el("li", "calls-more");
        const b = el("button", "load-more", "Earlier calls");
        b.type = "button";
        b.addEventListener("click", () => load(true));
        li.appendChild(b);
        ul.appendChild(li);
      }
      $("calls-clear").hidden = !items.length;
      banner();
    }

    function avatarOf(node, name, num, conv) {
      const w = who(name, num);
      page.fillAvatar(node, { conv: conv || (num ? TR2.numbers.key(num) : ""), name: w });
      if (w === "Private number" || w === "Voicemail") { node.textContent = ""; node.appendChild(icon(w === "Voicemail" ? "i-voicemail" : "i-person")); }
      return node;
    }

    function row(g) {
      const e = g[0], conv = state.convs.get(e.conv), name = e.name || (conv ? conv.name : "");
      const w = who(name, e.num), known = !!(e.num || e.conv), fresh = e.missed && e.ts > seen;
      const li = page.paint(el("li", "call-row" + (e.missed ? " missed" : "") + (fresh ? " fresh" : "")), e.conv || whoKey(e));
      const main = el("button", "call-main");
      main.type = "button";
      main.appendChild(avatarOf(el("span", "avatar"), name, e.num, e.conv));
      const lines = el("span", "conv-main");
      lines.appendChild(el("span", "conv-name", g.length > 1 ? w + " (" + g.length + ")" : w));
      const how = e.missed ? "Missed" : { declined: "Declined", busy: "Busy", noanswer: "No answer", failed: "Didn't go through" }[e.how] || length(e.secs);
      const sub = el("span", "conv-snippet call-sub");
      sub.appendChild(icon(e.missed ? "i-call-missed" : e.out ? "i-call-out" : "i-call-in"));
      sub.appendChild(el("span", "", how + (e.home && e.how === "answered" ? ", on the relay phone" : "") + ", " + page.fmtTime(e.ts) + (e.sim && line() && line().sims > 1 ? ", SIM " + e.sim : "")));
      lines.appendChild(sub);
      main.appendChild(lines);
      main.setAttribute("aria-label", w + (g.length > 1 ? ", " + g.length + " calls" : "") + ". " + (e.out ? "Outgoing. " : e.missed ? "" : "Incoming. ") + sub.textContent);
      main.setAttribute("aria-expanded", openRow === e.k ? "true" : "false");
      const actions = el("div", "call-actions");
      actions.hidden = openRow !== e.k;
      main.addEventListener("click", () => {
        openRow = openRow === e.k ? "" : e.k;
        renderList();
        const again = [...$("call-list").querySelectorAll(".call-main")].find(b => b.getAttribute("aria-expanded") === "true");
        if (again) again.focus();
      });
      li.appendChild(main);
      const b = el("button", "icon-btn call-again");
      b.type = "button";
      b.setAttribute("aria-label", "Call " + w);
      b.appendChild(icon("i-call"));
      b.disabled = !known;
      b.style.visibility = known ? "" : "hidden";
      b.addEventListener("click", () => place({ num: e.num, name, conv: e.conv }));
      li.appendChild(b);
      const act = (label, fn, off) => {
        if (off) return;
        const a = el("button", "chip-btn", label);
        a.type = "button";
        a.addEventListener("click", fn);
        actions.appendChild(a);
      };
      act("Text", () => textThem(e, name), !known || e.num === "voicemail");
      act("Copy the number", () => navigator.clipboard.writeText(e.num).then(() => toast("Copied.", 1500), () => toast("The browser didn't allow copying.", 2500)), !e.num || e.num === "voicemail" || !navigator.clipboard);
      act(g.length > 1 ? "Remove these" : "Remove", () => { openRow = ""; remove(g); });
      li.appendChild(actions);
      return li;
    }

    async function textThem(e, name) {
      if (e.conv && state.convs.has(e.conv)) return page.openThread(e.conv);
      const conv = e.num ? await page.startConversation(e.num, isNumber(name) ? "" : name) : null;
      if (conv) page.openThread(conv);
      else toast("That number can't be texted.", 2500);
    }

    /** The first thing that keeps calls from ringing or going out, and what to do about it. */
    function banner() {
      const b = $("calls-banner");
      let say = "", act = "", then = null;
      if (problem()) say = problem();
      else if (!navigator.mediaDevices) say = "This address isn't secure (https), so the browser keeps the microphone from it.";
      else if (micState === "denied") say = "The browser keeps the microphone from Paigr. Allow it in this site's settings.";
      else if (micState === "prompt") { say = "Allow the microphone, so you can answer."; act = "Allow"; then = askMic; }
      b.hidden = !say;
      b.innerHTML = "";
      if (!say) return;
      b.appendChild(el("span", "label", say));
      if (then) {
        const a = el("button", "", act);
        a.type = "button";
        a.addEventListener("click", then);
        b.appendChild(a);
      }
    }

    async function askMic() {
      try {
        const s = await navigator.mediaDevices.getUserMedia({ audio: true });
        for (const t of s.getTracks()) t.stop();
        micState = "granted";
      } catch { micState = "denied"; }
      banner();
      settings();
    }

    async function watchMic() {
      try {
        const p = await navigator.permissions.query({ name: "microphone" });
        micState = p.state;
        p.onchange = () => { micState = p.state; if (state.list === "calls") banner(); settings(); };
      } catch { /* this browser doesn't say: it asks when a call is answered */ }
    }

    // ------------------------------------------------------------ calling someone

    /** Calls a number, or whoever a conversation is with. Says why when it can't. */
    function place(to) {
      const num = to.num === "voicemail" ? "voicemail" : String(to.num || "").replace(/[\s().-]/g, "");
      if (EMERGENCY.has(num.replace(/[,;].*$/, "").replace(/[^0-9]/g, ""))) return toast("Paigr can't make emergency calls: the relay phone isn't where you are. Use your phone's own dialer.", 7000);
      if (!ready()) return toast(problem(), 6000);
      if (!navigator.mediaDevices) return toast("This address isn't secure (https), so the browser keeps the microphone from it.", 6000);
      const sim = line().sims > 1 ? Number(page.storageGet(SIM)) || 0 : 0;
      if (call.phase === "talking") {
        handset.add({ num, conv: to.conv, sim });
        toast("Calling " + who(to.name, num) + ". " + who(call.name, call.num) + " waits on hold.", 3000);
      } else if (busy()) return toast("You're on another call.", 3000);
      else handset.dial({ num, name: to.name || "", conv: to.conv || "", sim });
      if (state.view === "dial") page.show("inbox");
      small = false;
      render();
    }

    /** Everyone this inbox knows: from its calls and its conversations. */
    function known() {
      const out = [], had = new Set();
      for (const e of items) {
        const k = whoKey(e);
        if (!k || e.num === "voicemail" || had.has(k)) continue;
        had.add(k);
        if (e.conv) had.add(e.conv);
        const c = state.convs.get(e.conv);
        out.push({ name: e.name || (c ? c.name : TR2.numbers.pretty(e.num)), num: e.num, conv: e.conv });
      }
      for (const c of [...state.convs.values()].sort((a, b) => (b.lastTs || 0) - (a.lastTs || 0))) {
        if (c.group || c.filtered || !c.name || c.name === "Unknown" || had.has(c.conv)) continue;
        if (isNumber(c.name)) { const k = TR2.numbers.key(c.name); if (had.has(k)) continue; had.add(k); }
        out.push({ name: c.name, num: isNumber(c.name) ? c.name.replace(/[^0-9+]/g, "") : "", conv: c.conv });
      }
      return out;
    }

    let drawn = "";
    function people() {
      const ul = $("dial-people"), t = $("dial-input").value, list = known().filter(x => fits(x, t)).slice(0, 30);
      const now = JSON.stringify(list);
      if (now !== drawn) ul.innerHTML = "";   // drawn again only when it differs: a finger may be on its way to a name
      for (const p of now === drawn ? [] : list) {
        const li = el("li"), b = el("button", "dial-person"), w = who(p.name, p.num), n = under(p.name, p.num);
        b.type = "button";
        b.appendChild(avatarOf(el("span", "avatar small"), p.name, p.num, p.conv));
        const lines = el("span", "conv-main");
        lines.appendChild(el("span", "conv-name", w));
        if (n) lines.appendChild(el("span", "conv-snippet", n));
        b.appendChild(lines);
        b.setAttribute("aria-label", "Call " + w);
        b.addEventListener("click", () => place(p));
        li.appendChild(b);
        ul.appendChild(li);
      }
      drawn = now;
      $("dial-erase").hidden = !t;
      const two = line() && line().sims > 1;
      $("dial-sims").hidden = !two;
      for (const b of $("dial-sims").querySelectorAll("button")) {
        const on = b.dataset.sim === (page.storageGet(SIM) || "0");
        b.classList.toggle("on", on);
        b.setAttribute("aria-checked", on ? "true" : "false");
      }
    }

    function openDial(withNumber) {
      adding = call.phase === "talking";
      if (busy()) { small = true; render(); }
      $("dial-title").textContent = adding ? "Add a call" : "Call";
      $("dial-input").value = withNumber || "";
      pickedName = "";
      page.show("dial");
      people();
      if (window.matchMedia("(hover: hover)").matches) $("dial-input").focus();
    }

    function dialNow() {
      const t = $("dial-input").value.trim(), num = t.replace(/[\s().-]/g, "");
      if (/^\+?[0-9*#,;]+$/.test(num)) return place({ num, name: pickedName });
      const first = t && known().find(x => fits(x, t));
      if (first) place(first);
      else toast(t ? "Nobody by that name here." : "Enter a number to call.", 2000);
    }

    // ------------------------------------------------------------ the call on screen

    let ticking = null, wake = null, bye = null, byeLeg = "";

    /** Something about the call did: the handset says so, and all of the page that shows it follows. */
    function show(s) {
      const was = call;
      call = s;
      if (s.call !== was.call) { padOpen = false; typed = ""; noteSeen = s.note || 0; last = null; silenced = false; small = false; }
      if (s.call !== was.call && s.call) $("toast").hidden = true;   // what was said before is about something else
      if (s.phase === "ringing" && was.phase !== "ringing") ring(true);
      if (s.phase !== "ringing" && was.phase === "ringing") ring(false);
      if (s.phase === "ended" && was.phase !== "ended") {
        if (!FINE.has(s.why)) { last = s; clearTimeout(show.later); show.later = setTimeout(() => { if (last === s) { last = null; render(); } }, 9000); }
        bye = null; byeLeg = "";
      }
      if (s.note && s.note !== noteSeen) { noteSeen = s.note; toast(CANT[s.cant] || "The relay phone couldn't do that.", 4000); }
      if (inCall() && handset.leg && handset.leg.id !== byeLeg) sealBye(s.call, handset.leg.id);
      lock(inCall());
      render();
      if (s.phase !== was.phase && !$("call").hidden) focus();
      page.callChanged();
    }

    /** Closed mid-call, this page has no time to seal a last word: it's ready from the start. */
    async function sealBye(id, leg) {
      byeLeg = leg;
      bye = null;
      const e = await TR2.sealJson(state.keys.enc, { t: "bye", leg }, outAad(id));
      if (byeLeg === leg) bye = { call: id, e };
    }

    async function lock(on) {
      if (on === !!wake) return;
      if (!on) { const w = wake; wake = null; if (w && w.release) w.release().catch(() => {}); return; }
      wake = {};
      try { const w = await navigator.wakeLock.request("screen"); if (wake) wake = w; else w.release().catch(() => {}); } catch { /* the screen may go dark */ }
    }

    const shown = () => last && !busy() ? last : call;

    function control(id, on, label, glyph, pressed) {
      const b = $(id);
      b.hidden = !on;
      if (!on) return;
      b.classList.toggle("on", !!pressed);
      b.setAttribute("aria-pressed", pressed ? "true" : "false");
      b.querySelector(".word").textContent = label;
      b.querySelector("use").setAttribute("href", "#" + glyph);
    }

    function render() {
      const s = shown(), box = $("call"), strip = $("call-strip");
      const ended = s.phase === "ended", bad = ended && !FINE.has(s.why), rings = s.phase === "ringing", talks = s.phase === "talking", inn = busy() && !rings;
      const visible = s.phase !== "idle" && !(small && !rings);
      box.hidden = !visible;
      strip.hidden = !(small && inn);
      document.querySelector(".app").inert = visible;
      tick();
      if (s.phase === "idle") return;
      const many = (s.people || []).length > 0;
      const w = many ? s.people.map(p => who(p.name, p.num)).join(", ") : who(s.name, s.num);
      page.paint(box, s.conv || (s.num ? TR2.numbers.key(s.num) : ""));
      const av = $("call-avatar");
      if (many) { av.textContent = ""; av.appendChild(icon("i-group")); } else { avatarOf(av, s.name, s.num, s.conv); page.paint(av, s.conv || ""); }
      $("call-name").textContent = w;
      // Keys pressed with the keypad closed show for a moment where the number is.
      const sub = typed && !padOpen && Date.now() - typedAt < 4000 ? typed : many ? "Conference call" : under(s.name, s.num);
      $("call-num").textContent = sub;
      $("call-num").hidden = !sub;
      const hint = talks && s.sound === "none" ? "No sound from the relay phone. Tap \"No sound?\" to try another way."
        : bad && s.why === "mic" ? "Allow it for this site in the browser's settings." : rings && s.sim && line() && line().sims > 1 ? "On SIM " + s.sim : "";
      $("call-hint").textContent = hint;
      $("call-hint").hidden = !hint;
      $("call-typed").textContent = typed;
      $("call-pad").hidden = !(inn && padOpen);
      const other = inn && s.waiting ? "waiting" : inn && s.held ? "held" : "";
      $("call-other").hidden = !other;
      if (other) {
        const o = s[other];
        $("call-other-name").textContent = who(text(o.name), text(o.num)) + (other === "waiting" ? " is calling" : " on hold");
        $("call-other-a").textContent = other === "waiting" ? "Decline" : "Swap";
        $("call-other-b").textContent = other === "waiting" ? "Answer and hold" : "Merge";
      }
      $("call-controls").hidden = !inn;
      control("call-mute", true, s.muted ? "Muted" : "Mute", "i-mic-off", s.muted);
      control("call-keys", true, "Keypad", "i-dialpad", padOpen);
      control("call-hold", talks && !s.held && !padOpen, s.onHold ? "Resume" : "Hold", s.onHold ? "i-play" : "i-pause", s.onHold);
      control("call-add", talks && !s.held && !s.waiting && !padOpen, "Add call", "i-plus");
      control("call-fix", talks && !s.onHold && !padOpen, "No sound?", "i-retry");
      $("call-text").hidden = !(rings && (s.conv || (s.num && s.num !== "voicemail")));
      $("call-min").hidden = !inn;
      for (const [id, on] of [["call-decline", rings], ["call-answer", rings], ["call-hang", inn], ["call-close", bad], ["call-again", bad && s.why !== "emergency" && (s.num || s.conv)]]) $(id).hidden = !on;
      box.classList.toggle("quiet", ended && !bad);
    }

    /** The line that says how it's going: once a second while someone is talking. */
    function tick() {
      clearTimeout(ticking);
      const s = shown(), talking = s.phase === "talking" && busy();
      const t = s.phase === "ringing" ? "Incoming call" : s.phase === "answering" ? "Answering" : s.phase === "starting" ? "Reaching your relay phone" : s.phase === "calling" ? "Calling"
        : talking ? (s.onHold ? "On hold" : s.link === "shaky" ? "Reconnecting" : s.sound === "opening" ? "Connecting the sound" : clock(Date.now() - s.since))
        : s.phase === "ended" ? OVER[s.why] || "The call didn't go through" : "";
      if ($("call-state").textContent !== t) $("call-state").textContent = t;
      const name = s.phase === "idle" ? "" : (s.people || []).length ? "Conference call" : who(s.name, s.num);
      $("call-strip").textContent = name + ", " + t + ". Tap to return";
      if (talking) ticking = setTimeout(tick, 1000 - (Date.now() - s.since) % 1000);
      document.title = busy() ? t + ", " + name : "Paigr";
    }

    function focus() {
      for (const id of ["call-answer", "call-close", "call-mute"]) if (!$(id).hidden && $(id).offsetParent) { $(id).focus({ preventScroll: true }); return; }
    }

    function key(k) {
      if (!"0123456789*#".includes(k) || !inCall()) return;
      handset.keys(k);
      typed += k;
      typedAt = Date.now();
      render();
      if (!padOpen) setTimeout(() => { if (busy()) render(); }, 4100);
    }

    async function textInstead() {
      const s = call;
      handset.decline();
      await textThem({ conv: s.conv, num: s.num }, s.name);
    }

    // ------------------------------------------------------------ ringing

    let audio = null, ringing = null;

    /** Two bars of three notes and a rest, over and over: this page's own ringtone. */
    function bar() {
      if (!audio || silenced || mode() !== "ring") return;
      const t0 = audio.currentTime + 0.03;
      [[659.3, 0], [830.6, 0.16], [987.8, 0.32], [659.3, 0.72], [830.6, 0.88], [987.8, 1.04]].forEach(([hz, at]) => {
        const o = audio.createOscillator(), g = audio.createGain();
        o.type = "triangle";
        o.frequency.value = hz;
        g.gain.setValueAtTime(0.0001, t0 + at);
        g.gain.exponentialRampToValueAtTime(0.28, t0 + at + 0.015);
        g.gain.exponentialRampToValueAtTime(0.0001, t0 + at + 0.34);
        o.connect(g).connect(audio.destination);
        o.start(t0 + at);
        o.stop(t0 + at + 0.36);
      });
    }

    function ring(on) {
      clearInterval(ringing);
      ringing = null;
      if (!on) {
        if (navigator.vibrate) navigator.vibrate(0);
        if (audio && audio.state === "running") audio.suspend().catch(() => {});   // the last note too
        closeNotes("call");
        return;
      }
      if (mode() !== "off") note();
      if (mode() !== "ring") return;
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!audio && AC) audio = new AC();
      if (audio) audio.resume().then(() => { if (call.phase === "ringing") bar(); }).catch(() => {});
      const buzz = () => { if (navigator.vibrate && !silenced) navigator.vibrate([500, 200, 500]); };
      buzz();
      ringing = setInterval(() => { bar(); buzz(); }, 2600);
    }

    /** A call while the page is behind something else: a notification that says who, as only this page can. */
    async function note() {
      if (document.visibilityState === "visible" || !("Notification" in window) || Notification.permission !== "granted") return;
      try {
        const reg = await navigator.serviceWorker.ready;
        if (call.phase !== "ringing") return;
        await reg.showNotification("Incoming call", { body: who(call.name, call.num), tag: "call", renotify: true, requireInteraction: true, icon: "/icons/texts-192.png", badge: "/icons/texts-192.png", data: { url: "/?calls=1" } });
      } catch { /* the tab's title says it */ }
    }

    async function closeNotes(tag) {
      try {
        const reg = await navigator.serviceWorker.getRegistration();
        if (reg && reg.getNotifications) for (const n of await reg.getNotifications({ tag })) n.close();
      } catch { /* no notifications here */ }
    }

    // ------------------------------------------------------------ settings

    function settings() {
      const on = can && !!state.link && stateOfLine() !== "";
      $("calls-head").hidden = !on;
      $("calls-group").hidden = !on;
      if (!on) return;
      const say = problem() || (!navigator.mediaDevices ? "This address isn't secure (https), so the browser keeps the microphone from it."
        : micState === "denied" ? "The browser keeps the microphone from Paigr. Allow it in this site's settings." : "");
      $("calls-title").textContent = say ? "Calls can't get through" : "Calls are ready";
      $("calls-sub").textContent = say || "They ring here while this page is open, and go out on your relay phone's number.";
      $("calls-row").querySelector(".chip").className = "chip " + (say ? "warn" : "ok");
      for (const b of $("calls-group").querySelectorAll("[data-ring]")) {
        const is = b.dataset.ring === mode();
        b.classList.toggle("on", is);
        b.setAttribute("aria-checked", is ? "true" : "false");
      }
      $("ring-sub").textContent = { ring: "A ringtone from this page.", silent: "They show here without a sound.", off: "Calls don't ring here. You can still call." }[mode()];
      $("calls-mic").hidden = micState !== "prompt";
    }

    // ------------------------------------------------------------ wiring

    $("tab-texts").addEventListener("click", () => list("texts"));
    $("tab-calls").addEventListener("click", () => list("calls"));
    $("dial-btn").addEventListener("click", () => openDial(""));
    $("calls-clear").addEventListener("click", () => { if (confirm("Clear the list of calls? It goes from all your devices. The relay phone keeps its own.")) remove([], true); });
    $("dial-back").addEventListener("click", () => { page.show("inbox"); if (adding && inCall()) { small = false; render(); } });
    $("dial-form").addEventListener("submit", e => { e.preventDefault(); dialNow(); });
    $("dial-input").addEventListener("input", () => { pickedName = ""; people(); });
    $("dial-erase").addEventListener("click", () => { const i = $("dial-input"); i.value = i.value.slice(0, -1); people(); });
    for (const b of document.querySelectorAll("#dial-pad [data-key]")) {
      let held = null;
      const long = b.dataset.key === "0" ? "+" : "";
      const typeIt = (k) => { $("dial-input").value += k; people(); };
      b.addEventListener("pointerdown", () => { if (long) held = setTimeout(() => { held = "done"; typeIt(long); }, 500); });
      for (const t of ["pointerup", "pointerleave", "pointercancel"]) b.addEventListener(t, () => { if (held !== "done") { clearTimeout(held); held = null; } });
      b.addEventListener("click", () => { if (held === "done") held = null; else typeIt(b.dataset.key); });
    }
    for (const b of $("dial-sims").querySelectorAll("button")) b.addEventListener("click", () => { page.storageSet(SIM, b.dataset.sim); people(); });
    for (const b of document.querySelectorAll("#call-pad [data-key]")) b.addEventListener("click", () => key(b.dataset.key));
    $("call-answer").addEventListener("click", () => handset.answer());
    $("call-decline").addEventListener("click", () => handset.decline());
    $("call-text").addEventListener("click", textInstead);
    $("call-hang").addEventListener("click", () => handset.hangUp());
    $("call-close").addEventListener("click", () => { last = null; render(); });
    $("call-again").addEventListener("click", () => { const s = last; last = null; place({ num: s.num, name: s.name, conv: s.conv }); });
    $("call-mute").addEventListener("click", () => handset.mute(!call.muted));
    $("call-keys").addEventListener("click", () => { padOpen = !padOpen; typedAt = 0; render(); });
    $("call-hold").addEventListener("click", () => handset.hold(!call.onHold));
    $("call-add").addEventListener("click", () => openDial(""));
    $("call-fix").addEventListener("click", () => { handset.fixSound(); toast("Trying another way to the call's sound on the relay phone.", 3000); });
    $("call-min").addEventListener("click", () => { small = true; render(); });
    $("call-strip").addEventListener("click", () => { small = false; render(); focus(); });
    $("call-other-a").addEventListener("click", () => call.waiting ? handset.declineSecond() : handset.swap());
    $("call-other-b").addEventListener("click", () => call.waiting ? handset.answerSecond() : handset.merge());
    $("thread-call-btn").addEventListener("click", () => { const c = state.convs.get(state.current), s = state.started.get(state.current); if (c) place({ num: isNumber(c.name) ? c.name : s ? s.number : "", name: c.name, conv: c.conv }); });
    $("calls-mic").addEventListener("click", askMic);
    for (const b of $("calls-group").querySelectorAll("[data-ring]")) b.addEventListener("click", () => { page.storageSet(RING, b.dataset.ring); settings(); page.callChanged(); });
    document.addEventListener("keydown", e => {
      if ($("call").hidden || e.ctrlKey || e.metaKey || e.altKey) return;
      if (e.key === "Escape") { e.stopPropagation(); if (call.phase === "ringing") { silenced = true; ring(false); } else if (inCall()) { small = true; render(); } return; }
      if (e.key.length === 1) key(e.key);
    }, true);
    // A browser only lets a page make a sound once it was touched: from then on it can ring.
    window.addEventListener("pointerdown", () => {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!audio && AC && used()) { audio = new AC(); audio.suspend().catch(() => {}); }
    }, { once: false, passive: true });
    window.addEventListener("online", () => handset.networkChanged());
    window.addEventListener("beforeunload", e => { if (inCall()) { e.preventDefault(); e.returnValue = ""; } });
    window.addEventListener("pagehide", () => {
      if (!inCall() || !bye || !state.link) return;
      fetch("/v2/call/signal", { method: "POST", keepalive: true, headers: { "content-type": "application/json", "x-relay-token": state.link.token }, body: JSON.stringify(bye) }).catch(() => {});
    });
    if (can) watchMic();

    return {
      rang, catchUp, apply, load, tabs, settings, openDial, place,
      /** The relay phone's state changed, or the inbox did. */
      refresh() {
        tabs();
        $("thread-call-btn").hidden = !canCall(state.current);
        if (state.view === "inbox" && state.list === "calls") banner();
        if (state.view === "settings") settings();
        if (state.view === "dial") people();
      },
      /** Whether whoever this conversation is with can be called from here. */
      canCall: (conv) => canCall(conv),
      /** Whether this page has to hear the doorbell while it's in the background: a call could come, or is on. */
      listening: () => can && (busy() || (stateOfLine() === "ready" && mode() !== "off")),
      busy,
      list,
      /** Another inbox, or none: nothing of this one's stays. */
      forget() {
        if (busy()) handset.hangUp();
        items = []; seen = 0; more = loaded = false; openRow = "";
        state.list = "texts";
        tabs();
      }
    };

    function canCall(conv) {
      const c = conv && state.convs.get(conv);
      return !!c && !c.group && used();
    }
  }

  window.PaigrCalls = { start, who, under, clock, length, onKeys, fits };
})();
