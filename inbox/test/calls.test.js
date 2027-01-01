// Calls on the inbox server: the sealed words two phones set a call up with, the relay servers' keys and their limits,
// and the list of calls (in-memory harness).
//   node test/calls.test.js
const assert = require("assert");
const path = require("path");
const TR2 = require("../web/tr2.js");
const { caller2, col, rings, pushes, ices, base } = require("./harness");
const v2 = caller2(path.join(__dirname, "../functions/inbox2.js"));
const H = (t) => ({ "x-relay-token": t });

const results = [];
async function check(name, fn) {
  try { await fn(); results.push([name, "ok"]); console.log("ok      " + name); }
  catch (e) { results.push([name, "FAIL"]); console.log("FAIL    " + name + "\n        " + String(e && e.stack || e).split("\n").slice(0, 3).join("\n        ")); }
}

async function newInbox() {
  const relay = { token: TR2.newToken() }, texts = { token: TR2.newToken() };
  const s = await TR2.linkSecrets(TR2.newCode());
  await v2("POST", "/v2/link/ask", { lookup: s.lookup, token: relay.token, role: "relay" });
  const K = TR2.newKey(), tid = TR2.newTid();
  await v2("POST", "/v2/link/adopt", { lookup: s.lookup, answer: await TR2.sealJson(s.boxKey, { v: 2, tid, key: TR2.b64u(K) }, "tr2:box"), create: { tid, token: texts.token } });
  return { tid, relay, texts, keys: await TR2.inboxKeys(K) };
}
const callId = () => require("crypto").randomBytes(16).toString("hex");
const aad = (call, to) => "tr2:call:" + call + ":" + to;

(async () => {
  const ib = await newInbox(), other = await newInbox();
  const post = (who, p, b) => v2("POST", p, b, null, H(who.token)), get = (who, p, q) => v2("GET", p, null, q, H(who.token));

  await check("a word from the relay phone reaches the devices, whole, in the ring itself", async () => {
    const call = callId(), e = await TR2.sealJson(ib.keys.enc, { t: "ring", name: "Ann" }, aad(call, "i"));
    rings.length = 0; pushes.length = 0;
    const r = await post(ib.relay, "/v2/call/signal", { call, e, ring: true });
    assert.strictEqual(r._status, 200, JSON.stringify(r));
    assert.strictEqual(rings.length, 1);
    const [ch, type, p] = rings[0];
    assert.strictEqual(ch, "tr2/" + ib.tid + "/i");
    assert.strictEqual(type, "call");
    assert.strictEqual(p.e, e);
    assert.strictEqual(p.call, call);
    assert.ok(JSON.stringify(p).length < 3600, "fits a 4 KB realtime message");
    const list = await get(ib.texts, "/v2/call/signal", {});
    assert.strictEqual(list.items.length, 1);
    assert.strictEqual(list.items[0].id, p.id);
    assert.deepStrictEqual(await TR2.openJson(ib.keys.enc, list.items[0].e, aad(call, "i")), { t: "ring", name: "Ann" });
    assert.ok(!JSON.stringify([...col("v2-signals").values()]).includes("Ann"));
    assert.strictEqual(pushes.length, 0, "no push subscriptions, no push");
  });

  await check("a browser that's closed hears that a call is coming, and that it stopped, and of a missed one", async () => {
    const a = await newInbox();
    await post(a.texts, "/v2/push/register", { subscriptionId: "apppush_calls" });
    const call = callId(), word = async (w, more) => post(a.relay, "/v2/call/signal", Object.assign({ call, e: await TR2.sealJson(a.keys.enc, w, aad(call, "i")) }, more));
    pushes.length = 0;
    await word({ t: "ring", num: "8015550142", name: "Ann" }, { ring: true });
    await word({ t: "answer" });
    await word({ t: "stop", why: "missed" }, { over: true });
    const said = JSON.stringify(pushes);
    assert.ok(/Incoming call.*Call over/.test(said) && !/Ann|555/.test(said), said);
    assert.strictEqual(pushes.length, 2);
    const at = Date.now();
    await post(a.relay, "/v2/relay/calls", { items: [{ call, at, secs: 0, missed: true, e: await TR2.sealJson(a.keys.enc, { num: "8015550142", how: "missed" }, "tr2:calls:" + call) }] });
    assert.ok(/Missed call/.test(JSON.stringify(pushes[2])));
    // a device can't have the others' browsers told anything
    await post(a.texts, "/v2/call/signal", { call, e: await TR2.sealJson(a.keys.enc, { t: "decline" }, aad(call, "o")), ring: true, over: true });
    assert.strictEqual(pushes.length, 3);
  });

  await check("a device's word goes to the relay phone only, and a long one is fetched", async () => {
    const call = callId(), e = await TR2.sealJson(ib.keys.enc, { t: "offer", sdp: "x".repeat(6000) }, aad(call, "o"));
    rings.length = 0;
    const r = await post(ib.texts, "/v2/call/signal", { call, e });
    assert.strictEqual(r._status, 200);
    assert.strictEqual(rings[0][0], "tr2/" + ib.tid + "/o");
    assert.strictEqual(rings[0][2].e, undefined);
    assert.strictEqual(rings[0][2].id, r.id);
    assert.strictEqual((await get(ib.relay, "/v2/call/signal", { call })).items[0].e, e);
    assert.ok(!(await get(ib.texts, "/v2/call/signal", { call })).items.length, "devices don't get what was said to the relay phone");
    assert.strictEqual((await get(other.relay, "/v2/call/signal", {})).items.length, 0, "nor does anyone else's inbox");
  });

  await check("a word sealed one way never opens the other way, or for another call", async () => {
    const call = callId(), e = await TR2.sealJson(ib.keys.enc, { t: "take" }, aad(call, "o"));
    await assert.rejects(TR2.openJson(ib.keys.enc, e, aad(call, "i")));
    await assert.rejects(TR2.openJson(ib.keys.enc, e, aad(callId(), "o")));
  });

  await check("words older than two and a half minutes are gone", async () => {
    const call = callId(), e = await TR2.sealJson(ib.keys.enc, { t: "ring" }, aad(call, "i"));
    await post(ib.relay, "/v2/call/signal", { call, e });
    const real = Date.now;
    try {
      Date.now = () => real() + 151000;
      assert.strictEqual((await get(ib.texts, "/v2/call/signal", { call })).items.length, 0);
    } finally { Date.now = real; }
  });

  await check("only sealed words, for a real call id, from a linked device", async () => {
    const call = callId(), e = await TR2.sealJson(ib.keys.enc, { t: "ring" }, aad(call, "i"));
    assert.strictEqual((await post(ib.relay, "/v2/call/signal", { call: "x", e }))._status, 400);
    assert.strictEqual((await post(ib.relay, "/v2/call/signal", { call, e: "hello" }))._status, 400);
    assert.strictEqual((await post(ib.relay, "/v2/call/signal", { call, e: "e1." + "A".repeat(25000) }))._status, 400);
    assert.strictEqual((await v2("POST", "/v2/call/signal", { call, e }, null, H(TR2.newToken())))._status, 403);
  });

  await check("relay servers come with keys for a few hours, counted", async () => {
    ices.length = 0;
    const r = await get(ib.texts, "/v2/call/ice");
    assert.strictEqual(r._status, 200);
    assert.strictEqual(r.iceServers[0].username, "u1");
    assert.strictEqual(ices[0].ttlSeconds, 4 * 3600);
    assert.strictEqual((await get(ib.relay, "/v2/call/ice"))._status, 200);
    const use = [...col("v2-state").entries()].find(([k]) => k.startsWith(ib.tid + "/use:"))[1];
    assert.strictEqual(use.ice, 2);
  });

  await check("no relay servers to be had still lets a call try", async () => {
    const was = base.rtc;
    try {
      base.rtc = { iceServers: async () => { throw new Error("quota"); } };
      const r = await get(ib.texts, "/v2/call/ice");
      assert.strictEqual(r._status, 200);
      assert.deepStrictEqual(r.iceServers, []);
      base.rtc = undefined;
      assert.deepStrictEqual((await get(ib.texts, "/v2/call/ice")).iceServers, []);
    } finally { base.rtc = was; }
  });

  await check("the everyday limit, an inbox's own plan, and calls switched off", async () => {
    col("v2-config").set("calls", { on: true, icePerDay: 3 });
    const a = await newInbox();
    for (let i = 0; i < 3; i++) assert.strictEqual((await get(a.texts, "/v2/call/ice"))._status, 200);
    const no = await get(a.texts, "/v2/call/ice");
    assert.deepStrictEqual([no._status, no.code], [429, "limit"]);
    col("v2-state").set(a.tid + "/plan", { on: true, icePerDay: 100, minutes: 2 });
    assert.strictEqual((await get(a.texts, "/v2/call/ice"))._status, 200);
    const e = await TR2.sealJson(a.keys.enc, { num: "1" }, "tr2:calls:" + "a".repeat(32));
    await post(a.relay, "/v2/relay/calls", { items: [{ call: "a".repeat(32), e, at: Date.now(), secs: 121 }] });
    const over = await get(a.texts, "/v2/call/ice");
    assert.deepStrictEqual([over._status, over.code], [429, "minutes"]);
    col("v2-state").set(a.tid + "/plan", { on: false });
    const off = await get(a.texts, "/v2/call/ice");
    assert.deepStrictEqual([off._status, off.code], [402, "plan"]);
    const beat = await post(a.relay, "/v2/relay/heartbeat", { listening: true, calls: { state: "ready", sims: 1, voicemail: true } });
    assert.strictEqual(beat.callsAllowed, false);
    assert.deepStrictEqual((await get(a.texts, "/v2/usage")), { _status: 200, month: new Date().toISOString().slice(0, 7).replace("-", ""), calls: 1, minutes: 3, plan: { calls: false, minutes: 0 } });
    col("v2-config").delete("calls");
    assert.strictEqual((await get(other.texts, "/v2/call/ice"))._status, 200);
  });

  await check("a finished call is in the list once, in the log, and in the month's figures once", async () => {
    const a = await newInbox(), call = callId(), at = Date.now() - 60000;
    const e = await TR2.sealJson(a.keys.enc, { num: "+15550100", name: "Ann", out: false, why: "missed" }, "tr2:calls:" + call);
    const feed = (await get(a.texts, "/v2/inbox")).feed;
    rings.length = 0;
    for (let i = 0; i < 2; i++) {
      const r = await post(a.relay, "/v2/relay/calls", { items: [{ call, e, at, secs: 40, missed: true }] });
      assert.deepStrictEqual(r.results, [{ call, ok: true }]);
    }
    assert.strictEqual(rings.filter(x => x[1] === "calls").length, 1);
    const list = await get(a.texts, "/v2/calls", {});
    assert.strictEqual(list.items.length, 1);
    assert.strictEqual(list.items[0].k, "c:" + at + ":" + call);
    assert.strictEqual(list.seen, 0);
    const s = await get(a.texts, "/v2/sync", { feed });
    assert.strictEqual(s.calls.length, 1);
    assert.strictEqual(s.calls[0].e, e);
    assert.deepStrictEqual(s.items, [], "an older app sees no message it can't read");
    assert.strictEqual((await get(a.texts, "/v2/usage")).calls, 1);
  });

  await check("seen on one device is seen on all, and a call can be taken off the list", async () => {
    const a = await newInbox(), now = Date.now();
    const items = [];
    for (let i = 0; i < 3; i++) { const call = callId(); items.push({ call, at: now - i * 1000, e: await TR2.sealJson(a.keys.enc, { num: "" + i }, "tr2:calls:" + call), secs: 0 }); }
    await post(a.relay, "/v2/relay/calls", { items });
    await post(a.texts, "/v2/calls/seen", { at: now });
    await post(a.texts, "/v2/calls/seen", { at: now - 5000 });
    const feed = "f:" + String(now - 60000).padStart(13, "0");
    let s = await get(a.texts, "/v2/sync", { feed });
    assert.ok(s.calls.some(c => c.k === "calls-seen" && c.seenAt === now));
    assert.strictEqual((await get(a.texts, "/v2/calls", {})).seen, now);
    const k = "c:" + (now - 1000) + ":" + items[1].call;
    await post(a.texts, "/v2/calls/clear", { k });
    assert.strictEqual((await get(a.texts, "/v2/calls", {})).items.length, 2);
    s = await get(a.texts, "/v2/sync", { feed });
    assert.ok(s.calls.some(c => c.k === k && c.gone));
    assert.strictEqual((await post(a.texts, "/v2/calls/clear", {}))._status, 400);
    await post(a.texts, "/v2/calls/clear", { all: true });
    assert.strictEqual((await get(a.texts, "/v2/calls", {})).items.length, 0);
    assert.strictEqual((await post(a.relay, "/v2/calls/clear", { all: true }))._status, 403, "the list is the devices' to clear");
  });

  await check("older calls come a page at a time", async () => {
    const a = await newInbox(), now = Date.now();
    for (let p = 0; p < 4; p++) {
      const items = [];
      for (let i = 0; i < 20; i++) { const call = callId(); items.push({ call, at: now - (p * 20 + i) * 1000, e: await TR2.sealJson(a.keys.enc, { n: p * 20 + i }, "tr2:calls:" + call) }); }
      await post(a.relay, "/v2/relay/calls", { items });
    }
    const one = await get(a.texts, "/v2/calls", {});
    assert.deepStrictEqual([one.items.length, one.more], [50, true]);
    const two = await get(a.texts, "/v2/calls", { before: one.items[49].k });
    assert.deepStrictEqual([two.items.length, two.more], [30, false]);
    assert.ok(two.items[0].at < one.items[49].at);
  });

  await check("the relay phone's word on whether calls work reaches devices as a code, never its own text", async () => {
    await post(ib.relay, "/v2/relay/heartbeat", { listening: true, calls: { state: "ready", sims: 2, voicemail: true } });
    assert.deepStrictEqual((await get(ib.texts, "/v2/status")).relay.calls, { state: "ready", sims: 2, voicemail: true });
    // open devices hear of a change at once, and only of a change
    rings.length = 0;
    await post(ib.relay, "/v2/relay/heartbeat", { listening: true, calls: { state: "ready", sims: 2, voicemail: true } });
    assert.ok(!rings.some(r => r[1] === "relay"), "nothing new, nothing said");
    await post(ib.relay, "/v2/relay/heartbeat", { listening: true, calls: { state: "shizuku_stopped", sims: 2, voicemail: true } });
    assert.deepStrictEqual(rings.filter(r => r[1] === "relay").map(r => r[0]), ["tr2/" + ib.tid + "/i"]);
    await post(ib.relay, "/v2/relay/heartbeat", { listening: true, calls: { state: "Call me at 555!", sims: 1 } });
    assert.strictEqual((await get(ib.texts, "/v2/status")).relay.calls, undefined);
    await post(ib.relay, "/v2/relay/heartbeat", { listening: true });
    assert.strictEqual((await get(ib.texts, "/v2/status")).relay.calls, undefined, "an older relay app says nothing about calls");
  });

  const bad = results.filter(r => r[1] !== "ok").length;
  console.log(bad ? bad + " failed" : results.length + " checks passed");
  process.exit(bad ? 1 : 0);
})();
