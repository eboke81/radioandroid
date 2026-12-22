// Service worker de Mi Radio FM: guarda la app para que abra rápido y también sin conexión.
// No toca los streams ni las APIs externas (siempre van directos a internet).
const CACHE = 'mi-radio-fm-v55';
const APP_FILES = ['./', './index.html', './manifest.webmanifest', './icon-192.png', './icon-512.png'];
const EXTRA_FILES = ['./hls.min.js'];          // si falta alguno, la app se instala igual
const WAIT_MS = 4000;                          // con mala cobertura, abrir la copia guardada en vez de esperar

self.addEventListener('install', e => {
  const fresh = f => new Request(f, { cache: 'reload' });   // sin pasar por la copia de 10 min de GitHub
  e.waitUntil(caches.open(CACHE)
    .then(c => c.addAll(APP_FILES.map(fresh)).then(() => Promise.all(EXTRA_FILES.map(f => c.add(fresh(f)).catch(() => {})))))
    .then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(caches.keys()
    .then(keys => Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', e => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.origin !== self.location.origin) return; // streams, logos y APIs: sin tocar
  const saved = () => caches.match(e.request, { ignoreSearch: true })
    .then(r => r || (e.request.mode === 'navigate' ? caches.match('./index.html') : undefined));
  const net = fetch(e.request.url, { cache: 'no-cache', credentials: 'same-origin' }).then(res => {
    // Solo se guardan respuestas buenas (antes un error de GitHub podía quedarse guardado)
    if (res.ok) { const copy = res.clone(); e.waitUntil(caches.open(CACHE).then(c => c.put(e.request, copy))); }
    return res;
  });
  e.respondWith((async () => {
    const slow = new Promise(r => setTimeout(r, WAIT_MS, null));
    try {
      const res = await Promise.race([net, slow]);
      if (res && res.ok) return res;
      return (await saved()) || res || (await net);
    } catch (err) {
      return (await saved()) || Response.error();
    }
  })());
  e.waitUntil(net.catch(() => {}));
});
