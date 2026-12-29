
importScripts('./astryx/shell.js');
const cacheName = 'pip-panel-v11';
const shell = ['./index.html', './debug.html', './manifest.webmanifest',
  './icons/pip-192.png', './icons/pip-512.png', './icons/pip-180.png', ...self.pipAstryxAssets];
const cached = [...shell, './firmware/firmware.js', './vendor/esptool-0.7.1.js'];
const shellPaths = new Set(cached.map(path => new URL(path, self.registration.scope).pathname));

self.addEventListener('install', event => {
  event.waitUntil(caches.open(cacheName).then(cache => cache.addAll(shell)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', event => {
  event.waitUntil(caches.keys().then(keys => Promise.all(keys
    .filter(key => key.startsWith('pip-panel-') && key !== cacheName).map(key => caches.delete(key))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', event => {
  const request = event.request;
  const url = new URL(request.url);
  if (request.method !== 'GET' || url.origin !== self.location.origin) return;
  const root = new URL(self.registration.scope).pathname;
  const path = url.pathname === root ? root + 'index.html' : url.pathname;
  if (!shellPaths.has(path) || url.search) return;
  const canonical = new URL(path, url.origin).href;
  const network = fetch(request);
  // Clone before the response body can be consumed by the page.
  event.waitUntil(network.then(async response => {
    if (!response.ok) return;
    const copy = response.clone();
    await (await caches.open(cacheName)).put(canonical, copy);
  }).catch(() => {}));
  event.respondWith(network.catch(async () =>
    (await caches.match(canonical)) || Response.error()));
});

self.addEventListener('push', event => {
  let payload = {};
  try { payload = event.data?.json() || {}; } catch {}
  event.waitUntil(self.registration.showNotification('Пип', {
    body: typeof payload.body === 'string' ? payload.body.slice(0, 200) : 'Откройте панель, чтобы проверить брелок.',
    icon: './icons/pip-192.png',
    tag: typeof payload.kind === 'string' ? payload.kind.slice(0, 32) : 'pip',
  }));
});

self.addEventListener('notificationclick', event => {
  event.notification.close();
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({type: 'window', includeUncontrolled: true});
    const panel = windows.find(client => client.url.startsWith(self.registration.scope));
    if (panel) await panel.focus();
    else await self.clients.openWindow(new URL('./index.html', self.registration.scope).href);
  })());
});
