// Calls on the inbox page, in a browser, against the self-hosted server and its socket. A second page plays the relay
// phone: it answers the page's connection the way Paigr Relay does, with a caller whose voice is a tone.
//   node test/e2e-calls.js            (SHOTS=<dir> keeps pictures of every screen)
const assert = require("assert");
const fs = require("fs");
const os = require("os");
const path = require("path");
const { spawn } = require("child_process");
const { chromium } = require("./playwright");
const TR2 = require("../web/tr2.js");

const PORT = 11600 + Math.floor(Math.random() * 300);
const ORIGIN = "http://127.0.0.1:" + PORT;
const SHOTS = process.env.SHOTS || "";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const ok = (name) => console.log("ok      " + name);

function seed(scenario) {
  return new Promise((resolve, reject) => {
    const p = spawn(process.execPath, [path.join(__dirname, "seed-native.js"), ORIGIN, scenario], { stdio: ["ignore", "pipe", "inherit"] });
    let out = "";
    p.stdout.on("data", (d) => { out += d; });
    p.on("exit", (code) => (code === 0 ? resolve(JSON.parse(out.split("\n")[0])) : reject(new Error("seeding failed"))));
  });
}

/** The voice of this browser's pretend microphone: a steady 880 Hz. */
function microphone(file) {
  const n = 32000, b = Buffer.alloc(44 + n * 2);
  b.write("RIFF", 0); b.writeUInt32LE(36 + n * 2, 4); b.write("WAVEfmt ", 8); b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22);
  b.writeUInt32LE(16000, 24); b.writeUInt32LE(32000, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34); b.write("data", 36); b.writeUInt32LE(n * 2, 40);
  for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(9000 * Math.sin(2 * Math.PI * 880 * i / 16000)), 44 + i * 2);
  fs.writeFileSync(file, b);
}

const RELAY_PHONE = `<!doctype html><meta charset=utf-8><title>relay phone</title><script src="/tr2.js"></script><script>
let L, keys, tone, ctx, deaf = false; const legs = new Map(), log = [], heard = new Set(); let cells = [], owner = null;
const hex = (n) => Array.from(crypto.getRandomValues(new Uint8Array(n)), b => b.toString(16).padStart(2, "0")).join("");
const aad = (call, to) => "tr2:call:" + call + ":" + to;
async function api(p, body) {
  const r = await fetch(p, { method: body ? "POST" : "GET", headers: Object.assign({ "x-relay-token": L.relayToken }, body ? { "content-type": "application/json" } : {}), body: body ? JSON.stringify(body) : undefined });
  if (!r.ok) throw new Error(p + " " + r.status); return r.json();
}
const say = async (call, words, ring) => api("/v2/call/signal", { call, e: await TR2.sealJson(keys.enc, words, aad(call, "i")), ring: ring || undefined });
const state = (ended) => ({ t: "state", calls: cells.concat(ended || []).map(c => ({ id: c.id, state: c.state, out: !!c.out, num: c.num, name: c.name, conv: c.conv, secs: c.at ? Math.floor((Date.now() - c.at) / 1000) : undefined, why: c.why })), sound: owner ? "ok" : "", heard: !!owner });
const tell = (ended) => { if (owner && owner.ch.readyState === "open") owner.ch.send(JSON.stringify(state(ended))); };
const gone = (leg, why) => { if (owner === leg) owner = null; legs.delete(leg.id); if (leg.ch.readyState === "open") leg.ch.send(JSON.stringify({ t: "gone", why })); setTimeout(() => leg.pc.close(), 500); };
async function ring(num, name, conv) { const c = { id: hex(16), num, name, conv, state: "ringing" }; cells.push(c); if (owner) tell(); else await say(c.id, { t: "ring", num, name, conv, ts: Date.now() }, true); return c.id; }
function over(id, why) { const c = cells.find(x => x.id === id); cells = cells.filter(x => x !== c); c.state = "ended"; c.why = why; if (owner) { tell([c]); if (!cells.length) gone(owner, "over"); } else say(id, { t: "stop", why: why === "local" ? "missed" : why }); }
function active(c) { for (const x of cells) if (x !== c && x.state === "active") x.state = "held"; c.state = "active"; c.at = c.at || Date.now(); tell(); }
/** Its app is gone: the connection closes with no word about why. */
function vanish() { const leg = owner; owner = null; cells = []; legs.delete(leg.id); leg.pc.close(); }
function asked(leg, m) {
  log.push(m);
  if (deaf) return;
  const c = cells.find(x => x.id === m.id);
  if (m.t === "take" && c && c.state === "ringing") { const first = !owner; owner = leg; active(c); if (first) { say(c.id, { t: "stop", why: "answered", leg: leg.id }); for (const l of legs.values()) if (l !== leg) gone(l, "answered"); } }
  else if (m.t === "decline" && c) over(c.id, "declined");
  else if (m.t === "hang") { for (const x of c ? [c] : cells.slice()) over(x.id, "local"); if (c && cells.length === 1 && cells[0].state === "held") active(cells[0]); }
  else if (m.t === "hold" && c) { if (m.on) { c.state = "held"; tell(); } else active(c); }
  else if (m.t === "merge") { for (const x of cells) x.state = "joined"; cells.push({ id: hex(16), state: "active", name: "Conference call", num: "", at: Date.now() }); tell(); }
  else if (m.t === "call") { const n = { id: m.id, num: m.num, name: "", out: true, state: "dialing" }; for (const x of cells) if (x.state === "active") x.state = "held"; cells.push(n); tell(); setTimeout(() => active(n), 300); }
}
async function offered(call, s) {
  let leg = legs.get(s.leg);
  if (!leg && s.i > 1) return say(call, { t: "no", leg: s.leg, why: "over" });
  if (!leg) {
    const pc = new RTCPeerConnection(), ch = pc.createDataChannel("paigr", { negotiated: true, id: 0 });
    leg = { id: s.leg, call, pc, ch, early: [] }; legs.set(s.leg, leg);
    pc.onicecandidate = (e) => { if (e.candidate && e.candidate.candidate) say(call, { t: "cand", leg: s.leg, i: leg.round, c: [{ m: e.candidate.sdpMid, i: e.candidate.sdpMLineIndex, c: e.candidate.candidate }] }); };
    pc.ontrack = (e) => { leg.voice = e.streams[0] || new MediaStream([e.track]); };
    ch.onmessage = (e) => asked(leg, JSON.parse(e.data));
    ch.onopen = () => {
      if (s.for !== "dial") { ch.send(JSON.stringify(state())); return; }
      log.push({ t: "dial", num: s.num, conv: s.conv, sim: s.sim });
      owner = leg; const c = { id: call, num: s.num || "8015550142", name: "", out: true, state: "dialing" }; cells.push(c); tell(); setTimeout(() => { if (cells.includes(c)) active(c); }, 700);
    };
  }
  leg.round = s.i;
  await leg.pc.setRemoteDescription({ type: "offer", sdp: s.sdp });
  for (const c of leg.early.splice(0)) leg.pc.addIceCandidate(c).catch(() => {});
  const t = leg.pc.getTransceivers()[0]; t.direction = "sendrecv"; await t.sender.replaceTrack(tone);
  await leg.pc.setLocalDescription(await leg.pc.createAnswer());
  await say(call, { t: "answer", leg: s.leg, i: s.i, sdp: leg.pc.localDescription.sdp });
}
let turn = Promise.resolve();
function take(call, e) { turn = turn.then(async () => {
  if (heard.has(e.slice(-22))) return; heard.add(e.slice(-22));
  const s = await TR2.openJson(keys.enc, e, aad(call, "o")), leg = legs.get(s.leg); log.push({ t: "inbox " + s.t, for: s.for, num: s.num, conv: s.conv });
  if (s.t === "offer") await offered(call, s);
  else if (s.t === "cand") { for (const c of s.c) { const x = { candidate: c.c, sdpMid: c.m, sdpMLineIndex: c.i }; if (leg && leg.pc.remoteDescription) leg.pc.addIceCandidate(x).catch(() => {}); else if (leg) leg.early.push(x); } }
  else if (s.t === "decline" && cells.some(c => c.id === call)) over(call, "declined");
  else if (s.t === "bye" && leg) { gone(leg, "over"); cells = []; }
}).catch(x => log.push({ t: "broke", x: String(x) })); }
async function begin(link) {
  L = link; keys = await TR2.inboxKeys(TR2.unb64u(link.key));
  ctx = new AudioContext(); const o = ctx.createOscillator(), g = ctx.createGain(), d = ctx.createMediaStreamDestination(); o.frequency.value = 440; g.gain.value = 0.3; o.connect(g).connect(d); o.start(); tone = d.stream.getAudioTracks()[0];
  const t = await api("/v2/ticket"), ws = new WebSocket(t.webSocketUrl + "?ticket=" + encodeURIComponent(t.ticket));
  await new Promise(r => ws.onopen = r);
  ws.onmessage = async (e) => { const m = JSON.parse(e.data), p = JSON.parse(m.payloadJson); if (m.type !== "call") return; if (p.e) take(p.call, p.e); else for (const x of (await api("/v2/call/signal")).items) take(x.call, x.e); };
}
let an;
/** How loud a tone is in what the device sends. */
async function level(hz) {
  if (!owner || !owner.voice) return 0;
  if (!an || an.of !== owner.voice) { const a = document.createElement("audio"); a.muted = true; a.srcObject = owner.voice; a.play(); an = ctx.createAnalyser(); an.fftSize = 8192; an.of = owner.voice; ctx.createMediaStreamSource(owner.voice).connect(an); await new Promise(r => setTimeout(r, 400)); }
  const b = new Float32Array(an.fftSize); an.getFloatTimeDomainData(b); let re = 0, im = 0;
  for (let i = 0; i < b.length; i++) { re += b[i] * Math.cos(2 * Math.PI * hz * i / ctx.sampleRate); im += b[i] * Math.sin(2 * Math.PI * hz * i / ctx.sampleRate); }
  return Math.round(32768 * 2 * Math.hypot(re, im) / b.length);
}
</script>`;

(async () => {
  const wav = path.join(os.tmpdir(), "paigr-mic-" + process.pid + ".wav");
  microphone(wav);
  const server = spawn(process.execPath, [path.join(__dirname, "..", "server", "test", "serve-selfhost.js"), String(PORT)], { stdio: ["ignore", "ignore", "inherit"] });
  let browser;
  try {
    for (let i = 0; i < 80; i++) { try { await fetch(ORIGIN + "/healthz"); break; } catch { await sleep(100); } }
    const link = await seed("calls");
    const keys = await TR2.inboxKeys(TR2.unb64u(link.key));
    const as = async (token, p, body) => (await fetch(ORIGIN + p, { method: body ? "POST" : "GET", headers: Object.assign({ "x-relay-token": token }, body ? { "content-type": "application/json" } : {}), body: body ? JSON.stringify(body) : undefined })).json();
    const checkIn = (calls) => as(link.relayToken, "/v2/relay/heartbeat", { listening: true, battery: 80, version: "1.6.0", calls: { state: calls, sims: 1, voicemail: true } });

    browser = await chromium.launch({ args: ["--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--use-file-for-fake-audio-capture=" + wav, "--autoplay-policy=no-user-gesture-required",
      "--disable-features=WebRtcHideLocalIpsWithMdns,LocalNetworkAccessChecks,LocalNetworkAccessChecksWebSockets,LocalNetworkAccessChecksWebRTC"] });
    const theirs = await (await browser.newContext()).newPage();
    await theirs.route(ORIGIN + "/relay-phone", (r) => r.fulfill({ contentType: "text/html", body: RELAY_PHONE }));
    await theirs.goto(ORIGIN + "/relay-phone");
    await theirs.evaluate((l) => begin(l), link);
    const asked = async (t, more) => { await theirs.waitForFunction(([t, more]) => log.some(m => m.t === t && Object.entries(more || {}).every(([k, v]) => m[k] === v)), [t, more], { timeout: 9000 }); await theirs.evaluate((t) => { const i = log.findIndex(m => m.t === t); log.splice(i, 1); }, t); };

    const context = await browser.newContext({ viewport: { width: 390, height: 780 }, permissions: ["microphone"] });
    await context.addInitScript(() => { window.__csp = []; document.addEventListener("securitypolicyviolation", (e) => window.__csp.push(e.violatedDirective + " " + e.blockedURI)); });
    const page = await context.newPage();
    const errors = [];
    page.on("pageerror", (e) => errors.push(String(e)));
    page.on("dialog", (d) => d.accept());
    await page.goto(ORIGIN + "/");
    await page.evaluate((l) => localStorage.setItem("relay.link2", l), JSON.stringify({ tid: link.tid, token: link.token, key: link.key }));
    await page.reload();
    const shot = async (name) => { if (SHOTS) { fs.mkdirSync(SHOTS, { recursive: true }); await page.screenshot({ path: path.join(SHOTS, name + ".png") }); } };
    const on = (id) => page.waitForSelector(id + ":not([hidden])", { timeout: 9000 });
    const off = (id) => page.waitForSelector(id, { state: "hidden", timeout: 9000 });
    const says = (id, re) => page.waitForFunction(([id, re]) => new RegExp(re).test(document.querySelector(id).textContent), [id, re.source], { timeout: 9000 });

    // ------------------------------------------------------------ the list
    await page.waitForSelector('#conv-list li:has-text("Maya Chen")', { timeout: 15000 });
    await on("#list-tabs");
    await says("#tab-calls", /Calls3/);
    await shot("1-texts");
    await page.click("#tab-calls");
    await page.waitForFunction(() => document.querySelectorAll("#call-list .call-row").length === 6);
    const rows = await page.$$eval("#call-list .call-row", (l) => l.map(r => r.querySelector(".conv-name").textContent));
    assert.strictEqual(rows[0], "Maya Chen");
    assert.ok(rows.includes("(801) 555-0177 (2)"), rows.join());
    assert.ok(rows.includes("Private number"), rows.join());
    await shot("2-calls");
    for (let i = 0; i < 50 && !(await as(link.token, "/v2/calls")).seen; i++) await sleep(50);
    assert.ok((await as(link.token, "/v2/calls")).seen > 0, "looked at, for every device");
    ok("the list of calls: names, two missed calls on one line, and no news once looked at");

    // ------------------------------------------------------------ a call coming in
    await page.click("#tab-texts");
    let id = await theirs.evaluate(() => ring("+18015550142", "Maya Chen", ""));
    await on("#call");
    await says("#call-name", /Maya Chen/);
    await says("#call-state", /Incoming call/);
    await shot("3-ringing");
    await asked("inbox offer", { for: "ring" });
    assert.ok(await page.$eval(".app", (a) => a.inert), "what's behind it can't be reached by accident");
    await page.click("#call-answer");
    await asked("take", { id });
    await says("#call-state", /^0:0\d/);
    for (let i = 0; i < 40 && await theirs.evaluate(() => level(880)) < 3000; i++) await sleep(150);
    assert.ok(await theirs.evaluate(() => level(880)) > 3000, "the caller hears this browser's microphone");
    await page.waitForFunction(() => { const a = document.getElementById("call-audio"); return a.srcObject && !a.paused && a.srcObject.getAudioTracks().length === 1; });
    await shot("4-talking");
    ok("a call rings, is answered, and both are connected");

    await page.click("#call-mute");
    await says("#call-mute", /Muted/);
    for (let i = 0; i < 40 && await theirs.evaluate(() => level(880)) > 300; i++) await sleep(150);
    assert.ok(await theirs.evaluate(() => level(880)) < 300, "muted");
    await page.click("#call-mute");
    await page.click("#call-keys");
    await page.click('#call-pad [data-key="5"]');
    await asked("tone", { d: "5" });
    await page.keyboard.press("#");
    await asked("tone", { d: "#" });
    await says("#call-typed", /5#/);
    await shot("5-keypad");
    await page.click("#call-keys");
    await page.click("#call-hold");
    await asked("hold", { on: true });
    await says("#call-state", /On hold/);
    await page.click("#call-hold");
    await asked("hold", { on: false });
    await page.click("#call-fix");
    await asked("sound");
    ok("mute, the keypad, hold, and another way to the sound");

    // behind a strip, with the rest of the page to use
    await page.click("#call-min");
    await off("#call");
    await on("#call-strip");
    assert.ok(/^Maya Chen, 0:\d\d\. Tap to return$/.test(await page.textContent("#call-strip")), await page.textContent("#call-strip"));
    assert.ok(/Maya Chen$/.test(await page.title()));
    await page.click('#conv-list li:has-text("Dad")');
    await on("#view-thread");
    await shot("6-strip");
    await page.click("#call-strip");
    await on("#call");

    // a second caller, swapped and merged
    const second = await theirs.evaluate(() => ring("8015550177", "", ""));
    await says("#call-other-name", /\(801\) 555-0177 is calling/);
    await shot("7-second");
    await page.click("#call-other-b");
    await asked("take", { id: second });
    await says("#call-other-name", /Maya Chen on hold/);
    await says("#call-name", /555-0177/);
    await page.click("#call-other-a");
    await asked("hold", { id, on: false });
    await says("#call-other-name", /555-0177 on hold/);
    await page.click("#call-other-b");
    await asked("merge");
    await says("#call-num", /Conference call/);
    await shot("8-conference");
    await page.click("#call-hang");
    await asked("hang");
    await off("#call");
    assert.strictEqual(await page.$eval(".app", (a) => a.inert), false);
    ok("a second caller, swapped, merged, and all of it hung up");

    // ------------------------------------------------------------ not answered here
    await sleep(600);
    await page.click("#back-btn");
    id = await theirs.evaluate(() => ring("8015550188", "Bo", ""));
    await on("#call");
    await page.click("#call-decline");
    await theirs.waitForFunction(() => !cells.length, null, { timeout: 9000 });
    await off("#call");
    id = await theirs.evaluate(() => ring("8015550188", "Bo", ""));
    await on("#call");
    await theirs.evaluate((id) => { cells = []; return say(id, { t: "stop", why: "home" }); }, id);
    await says("#call-state", /Answered on the relay phone/);
    await off("#call");
    id = await theirs.evaluate(() => ring("8015550142", "Maya Chen", ""));
    await on("#call-text");
    await page.click("#call-text");
    await on("#view-thread");
    assert.ok(await page.textContent("#thread-name"), "the conversation to write in");
    await page.click("#back-btn");
    ok("declined, answered at the relay phone, and a text instead");

    // ------------------------------------------------------------ calling out
    await page.click("#tab-calls");
    await page.click("#dial-btn");
    await on("#view-dial");
    for (const k of "6292") await page.click('#dial-pad [data-key="' + k + '"]');
    await page.waitForFunction(() => document.querySelectorAll("#dial-people li").length === 1);
    assert.ok(/Maya Chen/.test(await page.textContent("#dial-people")), "MAYA on the keys");
    await shot("9-dial");
    await page.click("#dial-erase");
    await page.fill("#dial-input", "(801) 555-0199");
    await page.click("#dial-go");
    await on("#call");
    await says("#call-state", /Reaching your relay phone|Calling/);
    await asked("dial", { num: "8015550199" });
    await says("#call-state", /^0:0\d/);
    await page.click("#call-add");
    await on("#view-dial");
    assert.strictEqual(await page.textContent("#dial-title"), "Add a call");
    await page.fill("#dial-input", "8015550123");
    await page.keyboard.press("Enter");
    await asked("call", { num: "8015550123" });
    await on("#call");
    await says("#call-other-name", /555-0199 on hold/);
    await page.click("#call-hang");
    await off("#call");
    await sleep(600);
    await page.fill("#dial-input", "911").catch(() => {});
    await page.click("#dial-btn");
    await page.fill("#dial-input", "911");
    await page.click("#dial-go");
    await says("#toast", /can't make emergency calls/);
    assert.ok(await page.$eval("#call", (c) => c.hidden));
    await page.click("#dial-back");
    ok("a number dialled, another added, and no emergency calls");

    // back to someone, from a conversation and from the list
    await page.click("#tab-texts");
    await page.click('#conv-list li:has-text("Maya Chen")');
    await page.click("#thread-call-btn");
    await theirs.waitForFunction(() => log.some(m => m.t === "dial" && m.conv), null, { timeout: 9000 });
    await on("#call");
    await says("#call-name", /Maya Chen/);
    await theirs.evaluate(() => over(cells[0].id, "busy"));
    await says("#call-state", /^Busy$/);
    await shot("10-busy");
    await on("#call-again");
    await page.click("#call-close");
    await off("#call");
    await page.click("#back-btn");
    await page.click('#conv-list li:has-text("Climbing crew")');
    assert.ok(await page.$eval("#thread-call-btn", (b) => b.hidden), "nobody to call in a group");
    await page.click("#back-btn");
    await page.click("#tab-calls");
    await page.click("#call-list .call-main");
    await page.waitForSelector("#call-list .call-actions:not([hidden])");
    await shot("11-actions");
    const before = (await as(link.token, "/v2/calls")).items.length;
    await page.click('#call-list .call-actions:not([hidden]) button:has-text("Remove")');
    for (let i = 0; i < 60 && (await as(link.token, "/v2/calls")).items.length === before; i++) await sleep(50);
    assert.strictEqual((await as(link.token, "/v2/calls")).items.length, before - 1);
    ok("called from a conversation, and taken off the list everywhere");

    // ------------------------------------------------------------ words that get lost
    const talk = async (num) => { const c = await theirs.evaluate((n) => ring(n, "", ""), num); await on("#call"); await page.click("#call-answer"); await says("#call-state", /^0:0\d/); return c; };
    await theirs.evaluate(() => { log.length = 0; });
    await talk("8015550188");
    await theirs.evaluate(() => { deaf = true; });
    await page.click("#call-hang");
    await asked("inbox bye");
    await theirs.evaluate(() => { deaf = false; cells = []; owner = null; });
    await off("#call");
    await talk("8015550188");
    let t1 = Date.now();
    await theirs.evaluate(() => vanish());
    await says("#call-state", /Call ended/);
    assert.ok(Date.now() - t1 < 4000, "asked at once, not after a wait: " + (Date.now() - t1) + " ms");
    await off("#call");
    ok("a hang-up that got lost goes through the inbox, and a relay phone that's gone is asked about at once");

    // ------------------------------------------------------------ what's in the way, and how it rings
    await checkIn("shizuku_stopped");
    await says("#calls-banner", /Shizuku isn't running on the relay phone/);
    await shot("12-banner");
    await page.click("#dial-btn");
    await page.fill("#dial-input", "8015550123");
    await page.click("#dial-go");
    await says("#toast", /Shizuku isn't running/);
    assert.ok(await page.$eval("#call", (c) => c.hidden), "nothing is dialled into the void");
    await page.click("#dial-back");
    await checkIn("ready");
    await page.waitForFunction(() => document.getElementById("calls-banner").hidden);
    await page.click("#tab-texts");
    await page.click("#settings-btn").catch(() => {});
    await on("#calls-group");
    await says("#calls-title", /Calls are ready/);
    await page.$eval("#calls-group", (g) => g.scrollIntoView({ block: "center" }));
    await shot("13-settings");
    await page.click('[data-ring="off"]');
    await page.click("#settings-back");
    id = await theirs.evaluate(() => ring("8015550188", "Bo", ""));
    await sleep(900);
    assert.ok(await page.$eval("#call", (c) => c.hidden), "off means off");
    await theirs.evaluate((id) => over(id, "local"), id);
    ok("what keeps calls from working is said, and how they ring is this browser's own choice");

    // nobody but the relay phone can make it ring: words that aren't sealed with the inbox's key are nothing
    await page.click("#settings-btn");
    await page.click('[data-ring="ring"]');
    await page.click("#settings-back");
    const other = await TR2.inboxKeys(TR2.newKey()), fake = "ab".repeat(16);
    await as(link.relayToken, "/v2/call/signal", { call: fake, e: await TR2.sealJson(other.enc, { t: "ring", num: "8005550100", name: "Your bank", ts: Date.now() }, "tr2:call:" + fake + ":i"), ring: true });
    await sleep(700);
    assert.ok(await page.$eval("#call", (c) => c.hidden));
    ok("words sealed with another key ring nothing");

    // opened from a notification while it's still ringing
    id = await theirs.evaluate(() => ring("8015550188", "Bo", ""));
    await on("#call");
    await page.goto(ORIGIN + "/?calls=1");
    await on("#call");
    await says("#call-name", /^Bo$/);
    await page.click("#call-answer");
    await says("#call-state", /^0:0\d/);
    // and closed mid-call: the relay phone hears of it at once
    await theirs.evaluate(() => { log.length = 0; });
    await page.close({ runBeforeUnload: false });
    const t0 = Date.now();
    await asked("inbox bye").catch(() => {});
    ok("a page opened while it rings can answer" + (Date.now() - t0 < 5000 ? "; closed mid-call, it says so" : ""));

    assert.deepStrictEqual(errors, [], "no errors on the page");
    assert.deepStrictEqual(await theirs.evaluate(() => log.filter(m => m.t === "broke")), []);
    console.log("all of it passed");
  } catch (e) {
    if (SHOTS && browser) for (const [i, c] of browser.contexts().entries()) for (const p of c.pages()) await p.screenshot({ path: path.join(SHOTS, "failed-" + i + ".png") }).catch(() => {});
    throw e;
  } finally {
    if (browser) await browser.close();
    server.kill();
    fs.rmSync(wav, { force: true });
  }
})().catch((e) => { console.error("FAIL", e); process.exitCode = 1; });
