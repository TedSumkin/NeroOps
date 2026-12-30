const CACHE_NAME = "neroops-shell-v3";
const APP_SHELL = ["/manifest.webmanifest", "/icon.svg", "/icon-192.png", "/icon-512.png"];

async function cacheShell() {
  // The initial load happens before the service worker controls the page.
  const cache = await caches.open(CACHE_NAME);
  const index = await fetch("/", { cache: "reload" });
  if (!index.ok) throw new Error("Could not load the application shell");
  const html = await index.clone().text();
  const assets = Array.from(html.matchAll(/(?:src|href)="(\/assets\/[^"]+)"/g), (match) => match[1]);
  await cache.addAll([...APP_SHELL, ...new Set(assets)]);
  await cache.put("/", index);
}

self.addEventListener("install", (event) => {
  event.waitUntil(cacheShell());
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((key) => key.startsWith("neroops-shell-") && key !== CACHE_NAME).map((key) => caches.delete(key)))),
  );
  self.clients.claim();
});

async function loadShellResource(request) {
  let response;
  try {
    response = await fetch(request);
  } catch {
    // An offline request has no HTTP response.
  }
  if (!response || response.status >= 500) {
    const cached = await caches.match(request);
    if (cached) return cached;
    if (request.mode === "navigate") {
      const index = await caches.match("/");
      if (index) return index;
    }
    return response || Response.error();
  }
  if (response.ok) {
    try {
      const cache = await caches.open(CACHE_NAME);
      await cache.put(request, response.clone());
    } catch {
      // Storage pressure must not prevent an online load.
    }
  }
  return response;
}

self.addEventListener("fetch", (event) => {
  const request = event.request;
  const url = new URL(request.url);
  if (request.method !== "GET" || url.origin !== self.location.origin || url.pathname.startsWith("/api/")) return;

  event.respondWith(loadShellResource(request));
});


self.addEventListener("notificationclick", (event) => {
  if (!event.notification.tag.startsWith("neroops-reminder-")) return;
  event.notification.close();
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    const home = windows.find((client) => new URL(client.url).pathname === "/");
    if (home) return home.focus();
    return self.clients.openWindow("/");
  })());
});
