'use strict';
/* Тестовый сервер: отдаёт web/ и заглушку API (без проверки Telegram-подписи). Порт 8099. */
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const zlib = require('zlib'); /* [UX-B17] gzip текстовой статики — зеркало прод-WebServer */

const root = path.join(__dirname, '..', 'web');
function initialStore() {
    return {
        nextId: 5,
        rev: 1,
        del: [],
        profile: { sex: 'м', age: 30, height: 180, weight: 90 },
        workouts: [],
        templates: [],
        goals: [] /* [GOA-S1] серверный протокол: ключ «ex» (§10.1) — мок хранит как пришло */
    };
}
let store = initialStore();
/* [UX-B17] кэш сырых и сжатых байтов статики (зеркало prod gzipCache): файлы меняются
   только с релизом, инвалидация — рестарт процесса мока */
const staticGzipCache = new Map();
/* [ANA-T5] собранные события онбординга (прод: Stats.inc; здесь список для e2e-проверок) */
let trackedEvents = [];
/* [UX-S16] режим отказа /api/card для негативного e2e (ставится /api/reset?cardfail=1) */
let cardFail = false;
/* [APP-S1] мок аккаунтов (зеркало Java Accounts/WebServer): in-memory, файлы не пишет.
   Отличия от прода: данные пользователей общие (глобальный store тестового чата) —
   в e2e это и нужно; initData:'' без Bearer резолвится как раньше (старые тесты не
   ломаются), Bearer с невалидным токеном → 401 на всех /api/* */
let accounts = {};      // login -> {id, salt, hash, created}
let tokens = {};        // token -> {id, expiresAt}
let authAttempts = {};  // 'ip|login' -> [timestamps]
/* [TRN v6] мок соцслоя «Тренер»: карточки/связки/коды in-memory (зеркало SocialStore v6).
   Модель добра: link.access none|view|view_edit + accessRequested (§8 v6) */
let socCards = {};      // id -> {displayName, spec, bio, status}
let socLinks = [];      // {trainer, student, since, studentName, studentGoal, studentHealth, access, accessRequested}
let socInvites = {};    // code -> trainerId
const soc = {
    card(id) { return socCards[id] || null; },
    linkBetween(a, b) { return socLinks.find(function (l) { return (l.trainer === a && l.student === b) || (l.trainer === b && l.student === a); }) || null; },
    myStudentLink(id) { return socLinks.find(function (l) { return l.student === id; }) || null; },
    studentsOf(id) { return socLinks.filter(function (l) { return l.trainer === id; }); },
    hasTrainer(id) { return socLinks.some(function (l) { l.student === id; }) || socLinks.some(function (l) { return l.student === id; }); }
};
function socBearerId(req) {
    const bt = bearerToken(req);
    if (!bt) return 0;
    return resolveToken(bt);
}
function socAgeOk(id) {
    /* в стабе профиль один (adult) — 18+ считаем выполненным; негативный age-тест
       (403 reason age) покрыт контрактом Java, здесь не дублируется */
    return true;
}
function socMe(id) {
    const card = soc.card(id);
    const asTrainer = soc.studentsOf(id).map(function (l) {
        return { trainer: l.trainer, student: l.student, since: l.since, studentName: l.studentName,
            studentGoal: l.studentGoal, studentHealth: l.studentHealth, access: l.access,
            accessRequested: l.accessRequested, peerName: l.studentName || 'Подопечный' };
    });
    const asStudent = socLinks.filter(function (l) { return l.student === id; }).map(function (l) {
        const tc = soc.card(l.trainer);
        return { trainer: l.trainer, student: l.student, since: l.since, access: l.access,
            accessRequested: l.accessRequested, peerName: tc ? tc.displayName : null,
            trainerSpec: tc ? tc.spec : '' };
    });
    return { ok: true, card: card ? { displayName: card.displayName, spec: card.spec, bio: card.bio, status: card.status } : null,
        linksAsTrainer: asTrainer, linksAsStudent: asStudent,
        inviteCode: (function () { for (const c in socInvites) if (socInvites[c] === id) return c; return null; })() };
}
const AUTH_LIMIT = 5;
const AUTH_WINDOW_MS = 60_000;

function authIp(req) {
    const fwd = req.headers['x-forwarded-for'];
    if (fwd) { const first = String(fwd).split(',')[0].trim(); if (first) return first; }
    return (req.socket && req.socket.remoteAddress) || 'test';
}
function authRateAllow(ip, login, scope) {
    const key = scope + '|' + ip + '|' + String(login || '').toLowerCase();
    const now = Date.now();
    const q = (authAttempts[key] || []).filter(function (t) { return t > now - AUTH_WINDOW_MS; });
    if (q.length >= AUTH_LIMIT) { authAttempts[key] = q; return false; }
    q.push(now);
    authAttempts[key] = q;
    return true;
}
function validLogin(l) { return typeof l === 'string' && /^[A-Za-z0-9_.-]{3,40}$/.test(l); }
function validPass(p) { return typeof p === 'string' && p.length >= 8 && p.length <= 100; }
function pbkdfHash(password, saltB64) {
    return crypto.pbkdf2Sync(password, Buffer.from(saltB64, 'base64'), 120000, 32, 'sha256').toString('base64');
}
function newAccountId() {
    for (;;) {
        const id = 700000000 + Math.floor(Math.random() * 900000000);
        if (!Object.values(accounts).some(function (a) { return a.id === id; })) return id;
    }
}
function newToken() { return crypto.randomBytes(32).toString('base64url'); }
function bearerToken(req) {
    const h = req.headers['authorization'];
    if (!h) return null;
    const m = /^Bearer (.+)$/.exec(h);
    return m ? m[1].trim() : '';
}
function resolveToken(token) {
    const t = tokens[token];
    if (!t) return -1;
    if (t.expiresAt <= Date.now()) { delete tokens[token]; return -1; }
    return t.id;
}
/* Bearer-guard: заголовок есть, но токен не резолвится → 401 (initData-путь не тронут) */
function authReject(req, res) {
    const bt = bearerToken(req);
    if (bt !== null && resolveToken(bt) <= 0) {
        sendJson(res, 401, { ok: false, error: 'unauthorized' });
        return true;
    }
    return false;
}

const types = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'application/javascript; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.jpg': 'image/jpeg',
    '.jpeg': 'image/jpeg',
    '.png': 'image/png',
    '.webmanifest': 'application/manifest+json' /* [APP-T3] PWA-манифест */
};

function sendJson(res, code, obj) {
    /* [UX-B17] зеркало прод-sendJson (WebServer: send(..., "no-store")) — все API-ответы
       no-store; политика кэша менялась только у статики, API не тронуты */
    res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(obj));
}

/* [UX-I16] хелперы мок-страницы /w/<shareId> */
function newShareId() {
    const abc = '0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ';
    const bytes = crypto.randomBytes(22);
    let s = '';
    for (let i = 0; i < 22; i++) s += abc[bytes[i] % abc.length];
    return s;
}
function escHtml(s) {
    return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;')
        .replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}
function shareDate(iso) {
    const MONTHS = ['января', 'февраля', 'марта', 'апреля', 'мая', 'июня', 'июля', 'августа', 'сентября', 'октября', 'ноября', 'декабря'];
    const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(iso || ''));
    return m ? (+m[3]) + ' ' + MONTHS[+m[2] - 1] : String(iso || '');
}
function shareWorkoutHtml(store, w) {
    let vol = 0, reps = 0;
    for (const e of (w.exercises || [])) for (const s of (e.sets || [])) {
        vol += (parseFloat(String(s.w).replace(',', '.')) || 0) * (+s.s || 0) * 8;
        reps += (+s.s || 0) * 8;
    }
    const hero = vol > 0 ? vol : reps;
    const title = 'Тренировка · ' + shareDate(w.date) + (store.shareName && store.shareOwner ? ' · ' + store.shareOwner : '');
    let exHtml = '';
    for (const e of (w.exercises || [])) {
        exHtml += '<div class="expill"><div class="exhead"><span class="ic">🏋️</span><span class="en">' + escHtml(e.name) + '</span></div>';
        for (const s of (e.sets || [])) {
            const wt = parseFloat(String(s.w).replace(',', '.')) || 0;
            exHtml += '<div class="entry"><span class="rt">' + (wt > 0 ? escHtml(s.w) + ' кг × ' : '') + (+s.s || 0) + '×' + escHtml(s.r) + '</span></div>';
        }
        exHtml += '</div>';
    }
    return '<!doctype html>\n<html lang="ru">\n<head>\n<meta charset="utf-8">\n' +
        '<meta name="viewport" content="width=device-width, initial-scale=1">\n' +
        '<meta name="robots" content="noindex, nofollow">\n<title>' + escHtml(title) + '</title>\n' +
        '<meta property="og:title" content="' + escHtml(title) + '">\n' +
        '<meta property="og:description" content="Открытая карточка тренировки — GymHelper, дневник тренировок в Telegram">\n' +
        '<meta property="og:site_name" content="GymHelper">\n</head>\n<body>\n' +
        '<div class="wp"><div class="wp-brand"><b>GymHelper</b><span class="ro">👁 только просмотр</span></div>' +
        '<div class="wp-body"><div class="glass glow"><p class="wdate">' + escHtml(shareDate(w.date)) + '</p>' +
        '<div class="hero-num">' + hero + '</div></div>' +
        '<div class="glass">' + exHtml + '</div>' +
        '<p class="privline">🔒 Карточка видна только по этой ссылке — без входа и без имени.</p>' +
        '</div><div class="cta"><a class="btn" href="https://t.me/MyHelperGymBot/app">🏋️ Попробовать в Telegram</a></div>' +
        '</div>\n</body>\n</html>';
}
function share404Html() {
    return '<!doctype html>\n<html lang="ru">\n<head>\n<meta charset="utf-8">\n' +
        '<meta name="robots" content="noindex, nofollow">\n<title>Тренировка недоступна</title>\n</head>\n<body>\n' +
        '<div class="wp"><div class="na-card"><h2>Тренировка недоступна</h2>' +
        '<p>Ссылка устарела, или владелец удалил тренировку и закрыл доступ.</p></div></div>\n</body>\n</html>';
}

http.createServer(function (req, res) {
    /* [UX-I17 T1] предохранители прогонов: падение обработчика (гонка existsSync/statSync,
       запись в прерванное клиентом соединение) раньше убивало процесс — и весь остаток
       прогона e2e сыпался каскадом ECONNREFUSED. Теперь ошибку отдаём как 500/тихо глотаем */
    req.on('error', function () { /* aborted */ });
    res.on('error', function () { /* client aborted mid-write */ });
    try {
        handle(req, res);
    } catch (e) {
        try {
            res.writeHead(500, { 'Content-Type': 'text/plain' });
            res.end('server error');
        } catch (e2) { /* socket уже мёртв */ }
    }
}).listen(Number(process.env.GYM_TEST_PORT) || 8099, '127.0.0.1', function () {
    console.log('test server: http://127.0.0.1:' + (Number(process.env.GYM_TEST_PORT) || 8099));
});
/* последнее средство: непойманное исключение в async-колбэке (например, JSON.parse вне
   try в будущих правках) не должно ронять сервер посреди прогона */
process.on('uncaughtException', function (e) {
    console.error('test server survived: ' + (e && e.message));
});

function handle(req, res) {
    const raw = req.url;
    const url = raw.split('?')[0];
    if (req.method === 'POST' && url === '/api/reset') {
        store = initialStore();
        trackedEvents = [];
        /* [APP-S1] аккаунты/токены тоже тестовое состояние — изоляция сценариев */
        accounts = {};
        tokens = {};
        authAttempts = {};
        /* [TRN v6] соцслой: карточки/связки/коды — тоже in-memory состояние */
        socCards = {};
        socLinks = [];
        socInvites = {};
        /* [APP-S1] аккаунты/токены тоже тестовое состояние — изоляция сценариев */
        accounts = {};
        tokens = {};
        authAttempts = {};
        /* [UX-S16] /api/reset?cardfail=1 — сброс + /api/card отвечает 429
           (негативная ветка «Картинки»); обычный /api/reset флаг снимает */
        cardFail = (raw.split('?')[1] || '').indexOf('cardfail') >= 0;
        /* [UX-T29] /api/reset?noprofile=1 — сброс без профиля: сценарий новичка
           (в initialStore по умолчанию legacy-профиль age-only для kcal-тестов) */
        if ((raw.split('?')[1] || '').indexOf('noprofile') >= 0) delete store.profile;
        sendJson(res, 200, { ok: true });
        return;
    }
    /* [ANA-T5] мок /api/track: события онбординга (прод: белой список имён + Stats.inc
       за валидацией initData; здесь подпись не проверяем, только собираем) */
    if (req.method === 'POST' && url === '/api/track') {
        if (authReject(req, res)) return;
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            try {
                const j = JSON.parse(body);
                if (Array.isArray(j.events)) trackedEvents.push(...j.events);
                sendJson(res, 200, { ok: true });
            } catch (e) {
                sendJson(res, 400, { ok: false });
            }
        });
        return;
    }
    /* [ANA-T5] просмотр собранных событий в e2e */
    if (req.method === 'GET' && url === '/api/track-events') {
        sendJson(res, 200, trackedEvents);
        return;
    }
    if (req.method === 'GET' && url === '/api/state') {
        sendJson(res, 200, store);
        return;
    }
    /* [ONB-T6] мок /health: кнопка «Проверить сервер» в Помощи (прод: лёгкий эндпоинт WebServer) */
    if (req.method === 'GET' && url === '/health') {
        sendJson(res, 200, { ok: true, uptimeSec: 42, chats: 1 });
        return;
    }
    /* [APP-S1] мок /api/register|login|logout|me — семантика Java Accounts/WebServer */
    if (req.method === 'POST' && (url === '/api/register' || url === '/api/login')) {
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            let j;
            try { j = JSON.parse(body); } catch (e) { sendJson(res, 400, { ok: false, error: 'bad_request' }); return; }
            const login = j.login, password = j.password;
            const ip = authIp(req);
            if (!validLogin(login)) { sendJson(res, 400, { ok: false, error: 'bad_login' }); return; }
            if (url === '/api/register' && !validPass(password)) { sendJson(res, 400, { ok: false, error: 'bad_password' }); return; }
            if (!authRateAllow(ip, login, url === '/api/register' ? 'reg' : 'log')) { sendJson(res, 429, { ok: false, error: 'rate_limited' }); return; }
            if (url === '/api/register') {
                if (accounts[login]) { sendJson(res, 409, { ok: false, error: 'login_taken' }); return; }
                const id = newAccountId();
                const salt = crypto.randomBytes(16).toString('base64');
                accounts[login] = { id: id, salt: salt, hash: pbkdfHash(password, salt), created: Date.now() };
                const token = newToken();
                tokens[token] = { id: id, expiresAt: Date.now() + 30 * 24 * 60 * 60 * 1000 };
                /* [APP-S1 e2e] dublir tokena zagolovkom: route-proxy v testakh chitaet zagolovok (telo otveta nedostupno posle reload) */
                res.setHeader('X-Gym-Token', token);
                sendJson(res, 200, { ok: true, token: token, id: id });
                return;
            }
            const rec = accounts[login];
            if (!rec || typeof password !== 'string' || pbkdfHash(password, rec.salt) !== rec.hash) {
                sendJson(res, 401, { ok: false, error: 'invalid_credentials' });
                return;
            }
            const token = newToken();
            tokens[token] = { id: rec.id, expiresAt: Date.now() + 30 * 24 * 60 * 60 * 1000 };
            res.setHeader('X-Gym-Token', token);
            sendJson(res, 200, { ok: true, token: token, id: rec.id });
        });
        return;
    }
    if (req.method === 'POST' && url === '/api/logout') {
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            try {
                const j = JSON.parse(body);
                if (j && typeof j.token === 'string') delete tokens[j.token];
                sendJson(res, 200, { ok: true });
            } catch (e) {
                sendJson(res, 400, { ok: false, error: 'bad_request' });
            }
        });
        return;
    }
    if (req.method === 'GET' && url === '/api/me') {
        const bt = bearerToken(req);
        const id = bt ? resolveToken(bt) : -1;
        if (id <= 0) { sendJson(res, 401, { ok: false, error: 'unauthorized' }); return; }
        const login = Object.keys(accounts).find(function (l) { return accounts[l].id === id; }) || '';
        sendJson(res, 200, { ok: true, id: id, login: login });
        return;
    }
    /* [TRN v6] мок соцслоя «Тренер — минимум»: зеркально Java WebServer.handleSocial
       (карточка v4 активна сразу; связка кодом + анкета; модель добра §8; ведение
       save-student c author="trainer"). Bearer обязателен (initData-ветки нет). */
    if (url.indexOf('/api/social/') === 0) {
        if (req.method !== 'POST') { sendJson(res, 405, { ok: false }); return; }
        const socId = socBearerId(req);
        if (socId <= 0) { sendJson(res, 401, { ok: false }); return; }
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            let j = {};
            try { j = JSON.parse(body || '{}'); } catch (e) { sendJson(res, 400, { ok: false }); return; }
            const action = j.action || '';
            /* me: моя соцпанель (свежесть после trLoad на входе в Профиль/Тренер) */
            if (url === '/api/social/me') {
                return sendJson(res, 200, socMe(socId));
            }
            /* card: карточка v4 — активна сразу; enabled=false/true — только режим
               (§5.4: выключение через copyOf(prev), карточка не теряется) */
            if (url === '/api/social/card') {
                const c = j.card;
                const prev = socCards[socId] || null;
                if (j.enabled === false) {
                    /* [П.9 15.12] без карточки — идемпотентно: режим уже выключен */
                    if (!prev) { return sendJson(res, 200, { ok: true }); }
                    prev.status = 'hidden';
                    return sendJson(res, 200, { ok: true, card: prev });
                }
                if (j.enabled === true) {
                    if (!prev) { sendJson(res, 400, { ok: false }); return; }
                    prev.status = 'active';
                    return sendJson(res, 200, { ok: true, card: prev });
                }
                if (!c || !c.displayName || !c.spec) { sendJson(res, 400, { ok: false, error: 'bad_fields' }); return; }
                socCards[socId] = { displayName: String(c.displayName).slice(0, 40), spec: String(c.spec).slice(0, 60),
                    bio: String(c.bio || '').slice(0, 300), status: 'active' };
                return sendJson(res, 200, { ok: true, card: socCards[socId] });
            }
            /* invite: create/revoke/peek/use (+анкета подопечного) */
            if (url === '/api/social/invite') {
                if (action === 'create') {
                    if (!soc.card(socId)) { sendJson(res, 403, { ok: false, reason: 'mode_off' }); return; }
                    let code = '';
                    const abc = 'ABCDEFGHJKLMNPRTUVWXY23456789';
                    do { code = ''; for (let i = 0; i < 6; i++) code += abc[Math.floor(Math.random() * abc.length)]; }
                    while (socInvites[code]);
                    socInvites[code] = socId;
                    return sendJson(res, 200, { ok: true, code: code });
                }
                if (action === 'revoke') {
                    for (const c in socInvites) if (socInvites[c] === socId) delete socInvites[c];
                    return sendJson(res, 200, { ok: true });
                }
                const code = String(j.code || '').toUpperCase();
                const trainerId = socInvites[code];
                if (!trainerId) { sendJson(res, 404, { ok: false, error: 'bad_code' }); return; }
                if (action === 'peek') {
                    const tc = soc.card(trainerId);
                    return sendJson(res, 200, { ok: true, trainerName: tc && tc.displayName ? tc.displayName : 'Тренер' });
                }
                if (action === 'use') {
                    if (socId === trainerId) { sendJson(res, 400, { ok: false, error: 'self_code' }); return; }
                    /* [П.6 15.12] несколько тренеров разрешены; дубль с тем же тренером — 409 */
                    if (socLinks.some(function (l) { return l.student === socId && l.trainer === trainerId; })) {
                        sendJson(res, 409, { ok: false, error: 'already_linked' }); return;
                    }
                    socLinks.push({ trainer: trainerId, student: socId, since: new Date().toISOString().slice(0, 10),
                        studentName: String(j.name || '').slice(0, 40), studentGoal: String(j.goal || '').slice(0, 80),
                        studentHealth: String(j.health || '').slice(0, 300), access: 'none', accessRequested: false });
                    delete socInvites[code];
                    return sendJson(res, 200, { ok: true, trainerId: trainerId });
                }
                sendJson(res, 400, { ok: false, error: 'bad_request' });
                return;
            }
            /* link: разрыв связи любой стороной (§7.5) */
            if (url === '/api/social/link') {
                const peerId = parseInt(j.peerId, 10) || 0;
                socLinks = socLinks.filter(function (l) {
                    return !((l.trainer === socId && l.student === peerId) || (l.trainer === peerId && l.student === socId));
                });
                return sendJson(res, 200, { ok: true });
            }
            /* модель добра (§8 v6); [П.6 15.12] trainerId — конкретный тренер,
               без него — первая связка (старые клиенты) */
            if (url === '/api/social/access-request') {
                const wantT = parseInt(j.trainerId, 10) || 0;
                const l = socLinks.find(function (x) {
                    return x.student === socId && (!wantT || x.trainer === wantT);
                });
                if (!l) { sendJson(res, 404, { ok: false, reason: 'nolink' }); return; }
                l.accessRequested = true;
                return sendJson(res, 200, { ok: true, accessRequested: true });
            }
            if (url === '/api/social/access-grant') {
                const studentId = parseInt(j.studentId, 10) || 0;
                const l = soc.linkBetween(socId, studentId);
                if (!l || l.trainer !== socId) { sendJson(res, 404, { ok: false, reason: 'nolink' }); return; }
                const mode = j.mode;
                if (mode !== 'view' && mode !== 'view_edit' && mode !== 'reject') { sendJson(res, 400, { ok: false, error: 'bad_mode' }); return; }
                if (mode === 'reject') { l.accessRequested = false; }
                else { l.access = mode; l.accessRequested = false; }
                return sendJson(res, 200, { ok: true, access: l.access, accessRequested: l.accessRequested });
            }
            if (url === '/api/social/access-revoke') {
                const studentId = parseInt(j.studentId, 10) || 0;
                const l = studentId > 0 ? soc.linkBetween(socId, studentId) : soc.myStudentLink(socId);
                if (!l) { sendJson(res, 404, { ok: false, reason: 'nolink' }); return; }
                l.access = 'none';
                l.accessRequested = false;
                return sendJson(res, 200, { ok: true, access: 'none' });
            }
            /* ведение: student-data (дневник подопечного тренеру) / save-student */
            if (url === '/api/social/student-data' || url === '/api/social/save-student' || url === '/api/social/student') {
                const studentId = parseInt(j.studentId, 10) || 0;
                const l = soc.linkBetween(socId, studentId);
                if (!l || l.trainer !== socId) { sendJson(res, 404, { ok: false, reason: 'nolink' }); return; }
                if (url === '/api/social/student-data' || url === '/api/social/student') {
                    return sendJson(res, 200, { ok: true, studentId: studentId, name: l.studentName || 'Подопечный',
                        goal: l.studentGoal, health: l.studentHealth, access: l.access,
                        nextId: store.nextId, rev: store.rev,
                        workoutCount: (store.workouts || []).length, workouts: store.workouts || [] });
                }
                /* [TRN v7 полноценный экран] bulk-путь ведения: workouts[] + deleteIds[]
                   (зеркало Java mergeStudentWorkout; одиночная ветка ниже — совместимость) */
                const bulkArr = Array.isArray(j.workouts) ? j.workouts : null;
                const delArr = Array.isArray(j.deleteIds) ? j.deleteIds : null;
                if (bulkArr || delArr) {
                    (bulkArr || []).forEach(function (w) {
                        const wid = parseInt(w.id, 10) || 0;
                        const exs = (w.exercises || []).map(function (e) {
                            return { name: e.name, st: new Date().toISOString(), en: '',
                                sets: (e.sets || []).map(function (s) { return { w: String(s.w || ''), s: parseInt(s.s, 10) || 1, r: String(s.r || '') }; }) };
                        });
                        let saved = wid > 0 ? (store.workouts || []).find(function (x) { return x.id === wid; }) : null;
                        if (saved) {
                            if (exs.length) saved.exercises = exs;
                            if (w.title != null) saved.title = w.title;
                            if (w.note != null) saved.note = w.note;
                            saved.finished = !!w.finished || !!saved.finished;
                            if (w.ended) saved.ended = w.ended;
                        } else {
                            saved = { id: store.nextId++, date: w.date || new Date().toLocaleDateString('sv-SE'),
                                started: w.started || new Date().toISOString(), ended: '', finished: false,
                                title: w.title || '', nutrition: '', exercises: exs, author: 'trainer' };
                            (store.workouts = store.workouts || []).push(saved);
                        }
                    });
                    (delArr || []).forEach(function (d) {
                        const did = parseInt(d, 10) || 0;
                        store.workouts = (store.workouts || []).filter(function (x) { return x.id !== did; });
                    });
                    store.rev++;
                    return sendJson(res, 200, { ok: true, rev: store.rev });
                }
                /* save-student: одиночная тренировка с author="trainer" — в общий store */
                const w = j.workout || {};
                const wid = parseInt(w.id, 10) || 0;
                const exs = (w.exercises || []).map(function (e) {
                    return { name: e.name, st: new Date().toISOString(), en: '',
                        sets: (e.sets || []).map(function (s) { return { w: String(s.w || ''), s: parseInt(s.s, 10) || 1, r: String(s.r || '') }; }) };
                });
                let saved;
                if (wid > 0) {
                    saved = (store.workouts || []).find(function (x) { return x.id === wid; });
                    if (saved) saved.exercises = exs;
                } else {
                    /* локальная дата (toISOString даёт UTC-день — расхождение с календарём
                       тренера вечером/ночью в регионах UTC+N) */
                    saved = { id: store.nextId++, date: new Date().toLocaleDateString('sv-SE'),
                        started: new Date().toISOString(), ended: '', finished: false,
                        title: '', nutrition: '', exercises: exs, author: 'trainer' };
                    (store.workouts = store.workouts || []).push(saved);
                }
                return sendJson(res, 200, { ok: true, rev: store.rev, workout: saved });
            }
            /* report: жалоба — запись в память (зеркало Java, без побочных эффектов) */
            if (url === '/api/social/report') {
                return sendJson(res, 200, { ok: true });
            }
            sendJson(res, 404, { ok: false });
        });
        return;
    }
    if (req.method === 'GET' && url === '/api/me') {
        const bt = bearerToken(req);
        const id = bt ? resolveToken(bt) : -1;
        if (id <= 0) { sendJson(res, 401, { ok: false, error: 'unauthorized' }); return; }
        const login = Object.keys(accounts).find(function (l) { return accounts[l].id === id; }) || '';
        sendJson(res, 200, { ok: true, id: id, login: login });
        return;
    }
    if (req.method === 'POST' && url === '/api/init') {
        if (authReject(req, res)) return;
        /* [TRN v7] Bearer-режим: userId — реальный id токена (не 1); social — boot-состояние
           добра/режима (зеркало Java handleInit: ноль доп.запросов после reload) */
        const bt = bearerToken(req);
        const iid = bt ? resolveToken(bt) : 1;
        sendJson(res, 200, { ok: true, userId: iid, rev: store.rev, botUsername: 'GymHelper_bot',
            data: store, social: socMe(iid) });
        return;
    }
    /* [UX-I16] мок /api/share: shareId создаётся лениво на завершённой тренировке,
       повторный вызов возвращает тот же (§4.2). Прод: WebServer.handleShare */
    if (req.method === 'POST' && url === '/api/share') {
        if (authReject(req, res)) return;
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            try {
                const j = JSON.parse(body);
                const w = (store.workouts || []).find(function (x) { return x.id === j.wid; });
                if (!w) { sendJson(res, 404, { ok: false }); return; }
                if (!w.finished) { sendJson(res, 400, { ok: false }); return; }
                if (typeof j.shareName === 'boolean') {
                    store.shareName = j.shareName;
                    if (!j.shareName) store.shareOwner = null;
                }
                /* имя в проде сервер берёт сам из проверенного initData (user.first_name);
                   в e2e initData пуст → shareOwner не заполняется (аноним) */
                if (!w.shareId) w.shareId = newShareId();
                sendJson(res, 200, { ok: true, shareId: w.shareId, url: 'http://' + (req.headers.host || '127.0.0.1:8099') + '/w/' + w.shareId });
            } catch (e) {
                sendJson(res, 400, { ok: false });
            }
        });
        return;
    }
    /* [UX-S16] мок /api/card: сервер «рендерит» постер и шлёт ботом в чат (прод:
       CardRender + data/cards + sendPhoto); здесь — фиксированный ok или отказ
       429 при cardFail (негативная ветка e2e) */
    if (req.method === 'POST' && url === '/api/card') {
        if (authReject(req, res)) return;
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            try {
                const j = JSON.parse(body);
                const w = (store.workouts || []).find(function (x) { return x.id === j.wid; });
                if (!w) { sendJson(res, 404, { ok: false, error: 'Тренировка не найдена' }); return; }
                if (!w.finished) { sendJson(res, 400, { ok: false, error: 'Постер можно сделать для завершённой тренировки' }); return; }
                if (cardFail) { sendJson(res, 429, { ok: false, error: 'Слишком часто: постер можно собирать не чаще 3 раз в час' }); return; }
                sendJson(res, 200, { ok: true });
            } catch (e) {
                sendJson(res, 400, { ok: false });
            }
        });
        return;
    }
    /* [UX-I16] мок GET /w/<shareId>: структура зеркалит Java-страницу SharePage
       (og-теги, noindex, состав §6) — контракт рендера проверяет GymContractTest */
    if (req.method === 'GET' && url.startsWith('/w/')) {
        const sid = url.slice(3);
        const w = (store.workouts || []).find(function (x) { return x.finished && x.shareId === sid; });
        const headers = { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex, nofollow' };
        if (!w) {
            res.writeHead(404, headers);
            res.end(share404Html());
            return;
        }
        res.writeHead(200, headers);
        res.end(shareWorkoutHtml(store, w));
        return;
    }
    if (req.method === 'POST' && url === '/api/save') {
        if (authReject(req, res)) return;
        let body = '';
        req.on('data', function (ch) { body += ch; });
        req.on('end', function () {
            try {
                const j = JSON.parse(body);
                const d = j.data || {};
                if (Array.isArray(d.workouts)) store.workouts = d.workouts;
                if (Array.isArray(d.templates)) store.templates = d.templates;
                /* [GOA-S1] цели — merge по образцу реального WebServer: замещение только
                   при наличии ключа (старый кэш JS — не трогаем); goalRemind — значением */
                if (Array.isArray(d.goals)) store.goals = d.goals;
                if (typeof d.goalRemind === 'boolean') store.goalRemind = d.goalRemind;
                /* [EXR-T13] «Свои»/«Любимые» — merge по образцу goals (замещение при наличии ключа) */
                if (Array.isArray(d.customEx)) store.customEx = d.customEx;
                if (Array.isArray(d.favs)) store.favs = d.favs;
                /* [EXR-T19] томстоны удалённых «своих» — merge по образцу customEx/favs */
                if (Array.isArray(d.customExHidden)) store.customExHidden = d.customExHidden;
                /* restSec: merge-политика реального WebServer — null у клиента (ещё не настраивал)
                   серверное значение не затирает [UX-T4/T5, спека §0.1] */
                if (typeof d.restSec === 'number') store.restSec = d.restSec;
                /* [UX-T40] разминка по дефолту — merge как в проде: явный ключ применяется
                   как есть (включая null «Разминки»), отсутствие ключей значение не трогает */
                if ('warmupFirst' in d) store.warmupFirst = d.warmupFirst;
                if ('warmupEx' in d) store.warmupEx = d.warmupEx;
                /* [UX-S19] настройки возврата — merge как в проде (WebServer §12.3):
                   non-null принимается, null не затирает (старый кэш JS); cadence —
                   явный ключ применяется как есть, включая null («Пока не знаю») */
                if (typeof d.notifyMaster === 'boolean') store.notifyMaster = d.notifyMaster;
                if (typeof d.notifyUnfinished === 'boolean') store.notifyUnfinished = d.notifyUnfinished;
                if (typeof d.notifyComeback === 'boolean') store.notifyComeback = d.notifyComeback;
                if (typeof d.notifyDigest === 'boolean') store.notifyDigest = d.notifyDigest;
                if (typeof d.notifyWhen === 'number') store.notifyWhen = d.notifyWhen;
                if ('cadence' in d) store.cadence = d.cadence == null ? null : d.cadence;
                if (typeof d.nextId === 'number') store.nextId = d.nextId;
                if (Array.isArray(d.del)) store.del = d.del;
                /* ⚠️ отличается от прода: прод делает selective-merge birth-полей ([UX-T29]);
                   мок упрощён — не принимать за контракт */
                if (d.profile) store.profile = d.profile;
                store.rev = (store.rev || 0) + 1;
                sendJson(res, 200, { ok: true, rev: store.rev });
            } catch (e) {
                sendJson(res, 400, { ok: false });
            }
        });
        return;
    }
    /* [EXR-T6] прод декодирует percent-encoding пути (кириллические id каталога типа «pliе»),
       мок должен так же; битый encoding — оставляем как есть → 404 */
    let rel = url === '/' || url === '/app' ? 'index.html' : url.slice(1);
    /* [CNT-T1] рерайт /landing и /landing/ — зеркало прод-WebServer (безредиректно, как
       у / и /app); счётчик landingViews живёт только в проде (Stats.java) — контракт GymContractTest */
    if (rel === 'landing' || rel === 'landing/') rel = 'landing/index.html';
    try { rel = decodeURIComponent(rel); } catch (e) { /* URIError — сырой путь */ }
    /* [EXR-T8] path traversal гвард — как в проде [WebServer]: декодированный путь не содержит
       «..» и канонически остаётся внутри web/; раньше /img/%2e%2e/app.js отдавал соседний файл */
    const file = path.normalize(path.join(root, rel));
    /* [PRO-T1] серверная заглушка конфига аналитики — зеркало prod-WebServer: файл
       некоммиченный (секрет), на CI/свежем клоне его нет; 404 давал console-error
       в браузере и ронял e2e на чистую консоль (§14.15). Точное имя (query отброшен
       выше, ?v= неважно); файл появился на диске — отдаётся он (ниже) */
    if (rel === 'analytics-config.js' && !fs.existsSync(file)) {
        res.writeHead(200, {
            'Content-Type': 'application/javascript; charset=utf-8',
            'Cache-Control': 'public, max-age=31536000, immutable'
        });
        res.end('// [PRO-T1] заглушка: конфиг аналитики не установлен — SDK в no-op (см. analytics-config.example.js)\n'
            + 'window.tmaAnalyticsConfig = window.tmaAnalyticsConfig || { token: \'\', appName: \'\' };\n');
        return;
    }
    if (rel.split(/[\\/]/).indexOf('..') >= 0
        || path.relative(root, file).startsWith('..')
        || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
        res.writeHead(404, { 'Content-Type': 'text/plain' });
        res.end('not found');
        return;
    }
    /* [UX-B17] прод-логика Cache-Control: HTML-документы — no-cache (в index.html ссылки
       на ?v= версионной статики), остальная статика — годовой immutable (JS/CSS с ?v=-бампом
       + неизменяемые img/ассеты); раньше: /img/ и /landing/assets/ — неделя [EXR-T6],
       прочее — no-store.
       [APP-T3] sw.js и manifest.webmanifest — тоже no-cache, зеркало прод-WebServer:
       воркер обязан ре-валидироваться при каждом заходе (immutable здесь = навсегда
       старый воркер), манифест — входная точка PWA; иконки/offline.html — по общим
       правилам (.html no-cache, картинки immutable).
       [EXR-T7] зеркало прод-gzip: клиенту с Accept-Encoding: gzip текстовая статика
       сжимается (Content-Encoding: gzip + Vary, Content-Length — сжатого размера), без
       Accept-Encoding — сырые байты; картинки и HEAD — без сжатия */
    const ct = types[path.extname(file).toLowerCase()] || 'application/octet-stream';
    const cc = ('/' + rel).endsWith('.html') || rel === 'sw.js' || rel === 'manifest.webmanifest'
        || rel === '.well-known/assetlinks.json' /* [APP-T4]: DAL меняется при смене ключа подписи — зеркало prod */
        ? 'no-cache'
        : 'public, max-age=31536000, immutable';
    /* gzipSync крупной статики блокирует однопоточный мок на каждый запрос (на CI —
       десятки мс × десятки загрузок страниц) — байты из кэша, как в prod */
    let staticRaw = staticGzipCache.get('raw:' + rel);
    if (!staticRaw) { staticRaw = fs.readFileSync(file); staticGzipCache.set('raw:' + rel, staticRaw); }
    if (req.method === 'HEAD') {
        res.writeHead(200, { 'Content-Type': ct, 'Cache-Control': cc, 'Vary': 'Accept-Encoding' });
        res.end();
        return;
    }
    const ae = String(req.headers['accept-encoding'] || '');
    /* [APP-T3 фикс №6] зеркало прод-compressible: application/json — с начала строки
       (indexOf === 0); раньше indexOf('json') >= 0 цеплял и manifest+json, который
       прод не жмёт — мок обязан повторять прод-политику байт-в-байт */
    const gz = ae.indexOf('gzip') >= 0
        && (ct.indexOf('text/') === 0 || ct.indexOf('javascript') >= 0 || ct.indexOf('application/json') === 0);
    if (gz) {
        let gzBody = staticGzipCache.get('gz:' + rel);
        if (!gzBody) { gzBody = zlib.gzipSync(staticRaw); staticGzipCache.set('gz:' + rel, gzBody); }
        res.writeHead(200, {
            'Content-Type': ct,
            'Cache-Control': cc,
            'Content-Encoding': 'gzip',
            'Vary': 'Accept-Encoding',
            'Content-Length': gzBody.length
        });
        res.end(gzBody);
        return;
    }
    res.writeHead(200, { 'Content-Type': ct, 'Cache-Control': cc, 'Vary': 'Accept-Encoding' });
    res.end(staticRaw);
}
