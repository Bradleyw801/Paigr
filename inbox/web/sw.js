/* Paigr service worker: notifications, and a cached shell so the app opens offline. */
const SHELL = "texts-shell-v16";
const SHELL_FILES = ["/", "/index.html", "/app.js", "/tr2.js", "/handset.js", "/calls.js", "/styles.css", "/fonts/Figtree.woff2", "/manifest.webmanifest"];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(SHELL).then((c) => c.addAll(SHELL_FILES)).catch(() => {}));
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== SHELL).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== location.origin) return;
  if (url.pathname.startsWith("/api/") || url.pathname.startsWith("/v2/") || url.pathname.startsWith("/__hedy/") || url.pathname.startsWith("/downloads/")) return;
  // Sealed files (a self-hosted server serves them from its own address, signed) are never kept here.
  if (url.pathname.startsWith("/_files/") || url.pathname.startsWith("/_upload/") || url.search) return;
  // Network first for the shell, falling back to the cache when offline; only the shell's own files are kept.
  const shell = SHELL_FILES.includes(url.pathname);
  event.respondWith(
    fetch(event.request).then((res) => {
      if (res.ok && shell) {
        const copy = res.clone();
        caches.open(SHELL).then((c) => c.put(event.request, copy)).catch(() => {});
      }
      return res;
    }).catch(() => caches.match(event.request).then((hit) => hit || caches.match("/index.html")))
  );
});

// What a push may say. The words are this page's own: a push the server sends with anything else says only "New text"
// (the server can't read texts, so it never has anything more to say; it could try to say something misleading).
const PUSH_WORDS = {
  "New text": "Open Paigr to read it.",
  "Relay phone offline": "",
  "Relay phone is back": "Texts are flowing again.",
  "Incoming call": "Open Paigr to answer.",
  "Missed call": "Open Paigr to see who.",
  "Call over": "",
  "Text Relay": "Notifications are working on this device."
};

/** A notification opens the inbox, its calls, or one conversation in it: "/", "/?calls=1" or "/?conv=<id>", never any other address. */
function ownUrl(u) {
  try {
    const url = new URL(String(u || "/"), location.origin);
    const conv = url.searchParams.get("conv");
    if (url.origin !== location.origin) return "/";
    if (url.searchParams.get("calls") === "1") return "/?calls=1";
    return conv && /^[a-z0-9_-]{4,64}$/.test(conv) ? "/?conv=" + conv : "/";
  } catch { return "/"; }
}

/** What the page says is on screen: a push for that conversation, while it's visible, shows nothing over it. */
let viewing = { conv: null, visible: false };
self.addEventListener("message", (event) => {
  const d = event.data;
  if (d && d.type === "viewing") viewing = { conv: typeof d.conv === "string" ? d.conv : null, visible: !!d.visible };
});

self.addEventListener("push", (event) => {
  let data = {};
  try { data = event.data ? event.data.json() : {}; } catch { data = {}; }
  const many = typeof data.title === "string" && /^([1-9]\d?) missed calls$/.exec(data.title);
  const known = !many && typeof data.title === "string" && Object.prototype.hasOwnProperty.call(PUSH_WORDS, data.title);
  const title = many ? many[0] : known ? data.title : "New text";
  const said = typeof data.body === "string" ? data.body : "";
  // The offline notice takes only how long from the server; every sentence is the page's own.
  const minutes = /^No check-in for (\d{1,6}) min/.exec(said);
  const body = many ? PUSH_WORDS["Missed call"] : !known ? PUSH_WORDS["New text"]
    : title === "Relay phone offline" ? (minutes ? "No check-in for " + minutes[1] + " minutes. " : "") + "Open Paigr and tap Reconnect, or check its Wi-Fi and power."
    : PUSH_WORDS[title];
  const options = {
    body,
    tag: typeof data.tag === "string" && /^[a-z0-9:-]{1,80}$/i.test(data.tag) ? data.tag : "texts",
    renotify: true,
    icon: "/icons/texts-192.png",
    badge: "/icons/texts-192.png",
    data: { url: ownUrl(data.url) }
  };
  // The server's own title for a test push still names the app as it was first called.
  const conv = new URL(options.data.url, location.origin).searchParams.get("conv");
  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((list) => {
      // The conversation is on screen in a visible window: the text is being read as it arrives.
      const onScreen = conv && viewing.visible && viewing.conv === conv && list.some((c) => c.visibilityState === "visible");
      if (onScreen) return;
      if (title === "Call over") {
        // It stopped ringing: that notification goes. A push has to show something, so this one shows for a moment.
        if (list.some((c) => c.visibilityState === "visible")) return;
        return self.registration.showNotification(title, { tag: options.tag, silent: true, icon: options.icon, badge: options.badge, data: options.data })
          .then(() => new Promise((r) => setTimeout(r, 1200))).then(() => self.registration.getNotifications({ tag: options.tag }))
          .then((there) => there.forEach((n) => { if (n.title === title) n.close(); }));
      }
      if (title !== "Incoming call") return self.registration.showNotification(title === "Text Relay" ? "Paigr" : title, options);
      // A page that's open rings by itself, and its own notification says who: that one stays.
      if (list.some((c) => c.visibilityState === "visible")) return;
      options.requireInteraction = true;
      return self.registration.getNotifications({ tag: options.tag }).then((there) => there.length ? undefined : self.registration.showNotification(title, options));
    })
  );
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const url = ownUrl(event.notification.data && event.notification.data.url);
  const asks = new URL(url, location.origin).searchParams;
  const conv = asks.get("conv"), calls = asks.get("calls") === "1";
  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((list) => {
      for (const client of list) {
        if ("focus" in client) {
          client.focus();
          if (conv) client.postMessage({ conv });
          else if (calls) client.postMessage({ calls: true });
          return;
        }
      }
      return self.clients.openWindow(url);
    })
  );
});
