// Spark Pad Service Worker — Network-First shell for seamless hot updates, Cache-First MP3 audio for instant offline playback.
const APP_VERSION = 'v1.1.0';
const SHELL_CACHE = 'spark-pad-shell-v1.1.0';
const AUDIO_CACHE = 'spark-pad-audio-v1';

const SHELL_ASSETS = [
  './',
  './index.html',
  './manifest.webmanifest',
  './audio/manifest.js',
  './icons/icon-192.png',
  './icons/icon-512.png'
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(SHELL_CACHE).then((cache) => cache.addAll(SHELL_ASSETS)).then(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(
        keys
          .filter((k) => k !== SHELL_CACHE && k !== AUDIO_CACHE)
          .map((k) => caches.delete(k))
      )
    ).then(() => self.clients.claim())
  );
});

function isAudioAsset(url) {
  return url.pathname.endsWith('.mp3') && url.pathname.includes('/audio/');
}

function isShellOrCode(url) {
  return (
    url.pathname.endsWith('/') ||
    url.pathname.endsWith('.html') ||
    url.pathname.endsWith('.js') ||
    url.pathname.endsWith('.webmanifest') ||
    url.pathname.endsWith('.json')
  );
}

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  // Audio MP3s: Cache-First (auto-cache on first play for offline use)
  if (isAudioAsset(url)) {
    event.respondWith(
      caches.open(AUDIO_CACHE).then(async (cache) => {
        const cached = await cache.match(req);
        if (cached) return cached;
        const resp = await fetch(req);
        if (resp && resp.ok) {
          cache.put(req, resp.clone());
        }
        return resp;
      })
    );
    return;
  }

  // Shell / HTML / JS / Manifest: Network-First so hot updates apply automatically on next open
  if (isShellOrCode(url) || req.mode === 'navigate') {
    event.respondWith(
      fetch(req)
        .then(async (resp) => {
          if (resp && resp.ok) {
            const cache = await caches.open(SHELL_CACHE);
            cache.put(req, resp.clone());
          }
          return resp;
        })
        .catch(async () => {
          const cache = await caches.open(SHELL_CACHE);
          const cached = await cache.match(req, { ignoreSearch: true });
          if (cached) return cached;
          if (req.mode === 'navigate') {
            return cache.match('./index.html');
          }
          return Response.error();
        })
    );
    return;
  }

  // Static icons / images: Stale-While-Revalidate
  event.respondWith(
    caches.open(SHELL_CACHE).then(async (cache) => {
      const cached = await cache.match(req);
      const networkPromise = fetch(req)
        .then((resp) => {
          if (resp && resp.ok) cache.put(req, resp.clone());
          return resp;
        })
        .catch(() => cached);
      return cached || networkPromise;
    })
  );
});

let precaching = false;

self.addEventListener('message', (event) => {
  const data = event.data;
  if (!data || !data.type) return;

  if (data.type === 'SKIP_WAITING') {
    self.skipWaiting();
    return;
  }

  if (data.type === 'GET_AUDIO_CACHE_COUNT') {
    caches.open(AUDIO_CACHE).then(async (cache) => {
      const keys = await cache.keys();
      const source = event.source;
      if (source) {
        source.postMessage({ type: 'AUDIO_CACHE_COUNT', count: keys.length, version: APP_VERSION });
      }
    });
    return;
  }

  if (data.type === 'PRECACHE_AUDIO') {
    if (precaching) return;
    const urls = Array.isArray(data.urls) ? [...new Set(data.urls)] : [];
    const total = urls.length;
    precaching = true;

    const broadcast = async (payload) => {
      const clients = await self.clients.matchAll({ includeUncontrolled: true });
      clients.forEach((c) => c.postMessage(payload));
    };

    event.waitUntil((async () => {
      try {
        const cache = await caches.open(AUDIO_CACHE);
        let done = 0;
        let cachedNew = 0;
        let failed = 0;
        const CONCURRENCY = 6;
        let cursor = 0;

        async function worker() {
          while (cursor < urls.length) {
            const idx = cursor++;
            const u = urls[idx];
            try {
              const existing = await cache.match(u);
              if (existing) {
                done++;
              } else {
                const resp = await fetch(u);
                if (resp && resp.ok) {
                  await cache.put(u, resp);
                  cachedNew++;
                } else {
                  failed++;
                }
                done++;
              }
            } catch (e) {
              failed++;
              done++;
            }
            if (done % 12 === 0 || done === total) {
              await broadcast({
                type: 'PRECACHE_PROGRESS',
                done,
                total,
                cachedNew,
                failed
              });
            }
          }
        }

        const workers = [];
        for (let i = 0; i < CONCURRENCY; i++) workers.push(worker());
        await Promise.all(workers);

        const finalKeys = await cache.keys();
        await broadcast({
          type: 'PRECACHE_DONE',
          done,
          total,
          cachedNew,
          failed,
          cachedCount: finalKeys.length
        });
      } finally {
        precaching = false;
      }
    })());
  }
});
