/* ============================================================
   [APP-T3] Service Worker GymHelper — офлайн-оболочка Mini App.
   Схема кэширования:
   - /api/* и telegram-web-app.js — network-only (никогда не кэшируются);
   - навигации (вход в приложение) — сеть, при отказе — офлайн-заглушка offline.html;
   - остальная same-origin статика (JS/CSS с ?v=, img/, иконки, манифест) —
     cache-first с фоновой ревалидацией (stale-while-revalidate).
   Обновление статики: версии в index.html бампятся ?v= (docs/static-caching.md),
   при релизах со сменой набора файлов бампится CACHE_VERSION — старые кэши
   удаляются в activate. Файл отдаётся с Cache-Control: no-cache (WebServer),
   чтобы браузер ре-валидировал воркер и не застревал на старой версии.
   ============================================================ */
const CACHE_VERSION = 'v1';
const CACHE_NAME = 'gym-static-' + CACHE_VERSION;
const OFFLINE_URL = '/offline.html';
/* статика по расширению: cache-first с ревалидацией; manifest — тоже (long-cache) */
const STATIC_EXT = /\.(js|css|png|jpg|jpeg|svg|webp|ico|gif|woff2?|ttf|otf|webmanifest)$/;

self.addEventListener('install', function (event) {
    /* офлайн-заглушка кладётся в кэш заранее — нужна, когда сети нет вовсе */
    event.waitUntil(
        caches.open(CACHE_NAME).then(function (cache) { return cache.add(OFFLINE_URL); })
    );
    self.skipWaiting();
});

self.addEventListener('activate', function (event) {
    event.waitUntil(
        caches.keys().then(function (keys) {
            return Promise.all(keys.map(function (key) {
                return key === CACHE_NAME ? null : caches.delete(key);
            }));
        }).then(function () { return self.clients.claim(); })
    );
});

self.addEventListener('fetch', function (event) {
    const request = event.request;
    if (request.method !== 'GET') return; /* POST /api/* — всегда сеть */
    const url = new URL(request.url);
    if (url.origin !== self.location.origin) return; /* внешние ресурсы не трогаем */
    /* network-only: API-данные и Telegram SDK (гвард e2e: [APP-T3] в index.html) */
    if (url.pathname === '/telegram-web-app.js' || url.pathname.startsWith('/api/')) return;

    /* навигации (открытие Mini App / PWA с домашнего экрана, в т.ч. вне Telegram):
       сеть → офлайн-заглушка */
    if (request.mode === 'navigate') {
        event.respondWith(
            fetch(request).catch(function () { return caches.match(OFFLINE_URL); })
        );
        return;
    }

    /* статика: из кэша мгновенно, сеть параллельно обновляет кэш (ревалидация) */
    if (STATIC_EXT.test(url.pathname)) {
        event.respondWith(
            caches.match(request).then(function (hit) {
                const refresh = fetch(request).then(function (response) {
                    if (response && response.ok) {
                        const copy = response.clone();
                        caches.open(CACHE_NAME).then(function (cache) { cache.put(request, copy); });
                    }
                    return response;
                }).catch(function () { return null; });
                return hit || refresh.then(function (response) { return response || Response.error(); });
            })
        );
    }
});
