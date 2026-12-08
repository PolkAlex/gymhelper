/* ============================================================
   [APP-T3] Service Worker GymHelper — офлайн-оболочка Mini App.
   Схема кэширования:
   - /api/* и telegram-web-app.js — network-only (никогда не кэшируются);
   - навигации (вход в приложение) — сеть, при отказе — офлайн-заглушка offline.html;
   - остальная same-origin статика (JS/CSS с ?v=, img/, иконки, манифест) —
     cache-first с фоновым обновлением кэша.
   Честно про «ревалидацию»: у immutable-статики (?v=, иконки) фоновый fetch
   возвращает ТЕ ЖЕ байты из годового HTTP-кэша браузера — сеть он не пробивает;
   свежий контент доезжает только с новым URL (?v=-бамп) или после бампа
   CACHE_VERSION (activate выкидывает старый кэш целиком). Манифест — исключение:
   сервер отдаёт его с no-cache, его фоновое обновление реально бьётся в сеть.
   Обновление статики: версии в index.html бампятся ?v= (docs/static-caching.md),
   при релизах со сменой набора файлов бампится CACHE_VERSION. Файл отдаётся с
   Cache-Control: no-cache (WebServer), чтобы браузер ре-валидировал воркер и
   не застревал на старой версии.
   ============================================================ */
const CACHE_VERSION = 'v1';
const CACHE_NAME = 'gym-static-' + CACHE_VERSION;
const OFFLINE_URL = '/offline.html';
/* статика по расширению: cache-first с фоновым обновлением; манифест тоже здесь
   (SW-кэш от заголовков не зависит: серверный no-cache даёт его фоновому fetch'у
   реальную сеть, см. шапку) */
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

    /* статика: из кэша мгновенно; фоновый fetch обновляет кэш (для immutable-ресурсов —
       те же байты из HTTP-кэша браузера, см. шапку файла) */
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
