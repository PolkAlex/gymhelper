/* [PRO-T6] Reels-пакет №1 «Дневник за 20 секунд» — рендер: скринкаст Mini App (путь Б).
   Запуск из корня репо: node docs/marketing/reels/01-dnevnik-20s/render.mjs
   Пайплайн: тест-сервер (мок API) → сид данных → скринкаст Playwright (360×640 ×dpr3
   → видео 1080×1920) → интро/аутро HTML-кадры → PNG → ffmpeg (плашки drawtext на
   кириллице Segoe UI Semibold, фейды, concat) → reel.mp4 (без звука — музыка
   добавляется владельцем в Instagram). Документ: docs/marketing/reels/01-dnevnik-20s/. */
import { spawn, execSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from '@playwright/test';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, '..', '..', '..', '..');
const OUT = HERE;
const TMP = path.join(OUT, '.tmp');
const PORT = 8191;
const BASE = 'http://127.0.0.1:' + PORT;
const EX = 'Жим штанги лёжа';
const BRAND = '@gym___helper';

const CAPTIONS = [
    /* [текст, от, до, y] — секунды от начала основного сегмента (после -ss trim), y — px в кадре.
       Тексты ≤6 слов на экране (решение владельца 25.11); позиции — по факту кадров */
    { f: 'cap1.txt', t: 'Новая тренировка', from: 2.0, to: 3.4, y: 90 },
    { f: 'cap2.txt', t: 'Вес — в один тап', from: 7.9, to: 9.2, y: 90 },
    { f: 'cap3.txt', t: 'Сохраняется само', from: 9.6, to: 11.0, y: 1000 },
    { f: 'cap4.txt', t: 'Мышцы и объём — посчитаны', from: 11.4, to: 12.9, y: 80 },
    { f: 'cap5.txt', t: 'Календарь помнит всё', from: 19.2, to: 20.5, y: 1450 },
];

const log = (...a) => console.log('[reel]', ...a);
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const run = (cmd) => { execSync(cmd, { stdio: ['ignore', 'ignore', 'pipe'] }); };

function seedData() {
    const mk = (id, date, name, w, s, r) => ({
        id, date, started: date + 'T18:00:00', ended: date + 'T19:00:00', finished: true,
        title: '', nutrition: '',
        exercises: [{ name, st: date + 'T18:01:00', en: date + 'T18:59:00', sets: [{ w, s, r, t: date + 'T18:20:00' }] }]
    });
    return {
        nextId: 5, del: [],
        profile: { sex: 'м', age: 30, height: 180, weight: 80 },
        workouts: [
            mk(1, '2026-12-01', EX, '95', 3, '8'),
            mk(2, '2026-12-03', EX, '97.5', 3, '8'),
            mk(3, '2026-12-05', EX, '100', 3, '8'),   /* префилл в модалке: 100 / 3 / 8 */
            mk(4, '2026-12-07', 'Становая тяга', '120', 5, '5')
        ]
    };
}

/* HTML-кадры интро/аутро — стиль ig-carousel (тёмный GymHelper, неон #39d353) */
function frameHtml(kind) {
    const inner = kind === 'intro'
        ? `<div class="badge">GymHelper</div>
           <h1>Ведёшь дневник<br>в заметках?</h1>
           <p class="sub">Посмотри, как это делает приложение 👇</p>`
        : `<div class="badge">GymHelper</div>
           <h1>Дневник<br>тренировок</h1>
           <p class="big">Бесплатно · в Telegram</p>
           <p class="link">t.me/MyHelperGymBot</p>`;
    return '<!doctype html><html><head><meta charset="utf-8"><style>' +
        'body{margin:0;width:1080px;height:1920px;background:#0f1115;display:flex;flex-direction:column;' +
        'justify-content:center;padding:0 110px;box-sizing:border-box;font-family:"Segoe UI",sans-serif;}' +
        '.badge{display:inline-block;width:fit-content;padding:14px 34px;border:3px solid #39d353;border-radius:999px;' +
        'color:#39d353;font-size:40px;font-weight:700;letter-spacing:4px;margin-bottom:70px;}' +
        'h1{color:#f0f6fc;font-size:118px;line-height:1.12;margin:0 0 56px;font-weight:800;}' +
        '.sub{color:#8b949e;font-size:46px;line-height:1.35;margin:0;font-weight:400;}' +
        '.big{color:#39d353;font-size:58px;font-weight:700;margin:0 0 46px;}' +
        '.link{color:#f0f6fc;font-size:48px;margin:0;font-weight:600;}' +
        '.brand{position:absolute;bottom:90px;left:110px;color:#8b949e;font-size:38px;font-weight:600;}' +
        '</style></head><body>' + inner + '<div class="brand">' + BRAND + '</div></body></html>';
}

async function shot(browser, htmlFile, pngFile) {
    const page = await browser.newPage({ viewport: { width: 1080, height: 1920 } });
    await page.goto('file:///' + htmlFile.replace(/\\/g, '/'));
    await page.waitForTimeout(250);
    await page.screenshot({ path: pngFile, clip: { x: 0, y: 0, width: 1080, height: 1920 } });
    await page.close();
    log('кадр:', pngFile);
}

async function waitForHealth() {
    for (let i = 0; i < 40; i++) {
        try { const r = await fetch(BASE + '/health'); if (r.ok) return; } catch (e) { /* ещё нет */ }
        await sleep(250);
    }
    throw new Error('тест-сервер не поднялся');
}

async function main() {
    fs.rmSync(TMP, { recursive: true, force: true });
    fs.mkdirSync(TMP, { recursive: true });
    fs.mkdirSync(OUT, { recursive: true });

    /* 1. тест-сервер + сид */
    const srv = spawn(process.execPath, ['tests/server-test.js'],
        { cwd: ROOT, env: { ...process.env, GYM_TEST_PORT: String(PORT) }, stdio: 'ignore' });
    const browser = await chromium.launch();
    try {
        await waitForHealth();
        const saveRes = await fetch(BASE + '/api/save', {
            method: 'POST', headers: { 'content-type': 'application/json' },
            body: JSON.stringify({ initData: '', rev: 1, data: seedData() })
        });
        if (!saveRes.ok) throw new Error('seed /api/save: HTTP ' + saveRes.status);
        log('сервер на ' + PORT + ', сид записан');

    /* 2. интро/аутро → PNG */
    const introHtml = path.join(TMP, 'intro.html'), outroHtml = path.join(TMP, 'outro.html');
    fs.writeFileSync(introHtml, frameHtml('intro'));
    fs.writeFileSync(outroHtml, frameHtml('outro'));
    const introPng = path.join(TMP, 'intro.png'), outroPng = path.join(TMP, 'outro.png');
    await shot(browser, introHtml, introPng);
    await shot(browser, outroHtml, outroPng);

    /* 3. скринкаст: viewport 1080×1920 + zoom на <html> ПОСЛЕ theme-инициализации приложения
       (до загрузки app.js сбрасывает html.style). Playwright video рисует контент 1:1 без dpr,
       поэтому CSS-zoom 1.93 = мобильная вёрстка (viewport 560 CSS) на весь кадр; html-zoom
       масштабирует ВСЁ равномерно, включая fixed-модалки и nav. html-узел переживает render() */
    const ctx = await browser.newContext({
        viewport: { width: 1080, height: 1920 }, deviceScaleFactor: 1,
        recordVideo: { dir: TMP, size: { width: 1080, height: 1920 } }
    });
    await ctx.addInitScript(function () {
        try {
            localStorage.setItem('gymOnbDone', '1');
            localStorage.setItem('gymWnOff', '1');
            localStorage.setItem('gymHelpSeen', '1');
            localStorage.setItem('gymCadenceAsk', '1');
            localStorage.setItem('gymImportSeen', '1');
        } catch (e) { /* noop */ }
    });
    const page = await ctx.newPage();
    const t0 = Date.now();                          /* видео пишется с создания страницы */
    await page.goto(BASE + '/', { waitUntil: 'domcontentloaded' });
    await page.locator('#app .hero, #app .pcard').first().waitFor({ state: 'visible', timeout: 10000 });
    const applyZoom = () => page.evaluate(function () { document.documentElement.style.zoom = '1.9286'; });
    await applyZoom();                              /* мобильная вёрстка на весь кадр 1080×1920 */
    const trim = ((Date.now() - t0) / 1000 + 0.35).toFixed(2);   /* отрезаем белый старт загрузки */
    log('trim (белый старт):', trim + 's');
    const mark = (m) => log('t=' + (((Date.now() - t0) / 1000 - Number(trim))).toFixed(2), m);

    const tap = (loc) => loc.evaluate(el => el.click());   /* с html-zoom координатные клики ненадёжны — кликаем нодой */
    await page.waitForTimeout(1600); await applyZoom(); mark('история');
    await tap(page.locator('.nav .nfab')); await page.waitForTimeout(1500); await applyZoom(); mark('шит новая тренировка');
    await tap(page.locator('.modal.open button', { hasText: 'С пустого списка' })); await page.waitForTimeout(1400); await applyZoom(); mark('карточка + пикер');
    await tap(page.locator('.modal.open .secrow .chip', { hasText: 'Все' }).first()); await page.waitForTimeout(800);
    await tap(page.locator('.modal.open .excard', { hasText: EX }).first()); await page.waitForTimeout(1600); await applyZoom(); mark('модалка ввода');
    await tap(page.locator('[data-act="wSet"][data-a="100"]')); await page.waitForTimeout(700);
    await tap(page.locator('[data-act="setsSet"][data-a="3"]')); await page.waitForTimeout(700);
    await tap(page.locator('[data-act="repsSet"][data-a="8"]')); await page.waitForTimeout(700); mark('чипы 100×3×8');
    await tap(page.locator('[data-act="saveEntry"]')); await page.waitForTimeout(1600); await applyZoom(); mark('подход добавлен');
    await tap(page.locator('.backbar [data-act="finishWorkout"]')); await page.waitForTimeout(2200); await applyZoom(); mark('завершено');
    await tap(page.locator('.backbar [data-act="closeHistory"]')); await page.waitForTimeout(1600); await applyZoom(); mark('история');
    await tap(page.locator('[aria-label="Календарь"]')); await page.waitForTimeout(6500); await applyZoom(); mark('календарь');

    await page.close();
    await ctx.close();                              /* сброс видео на диск */
    const webm = fs.readdirSync(TMP).filter(f => f.endsWith('.webm'))
        .map(f => ({ f, s: fs.statSync(path.join(TMP, f).replace(/\\/g, '/')).size }))
        .sort((a, b) => b.s - a.s)[0].f;
    log('скринкаст:', webm);

    /* 4. ffmpeg: сегменты → concat → reel.mp4. ВАЖНО: cwd=TMP и все пути относительные —
       двоеточия в абсолютных путях ломают парсер filtergraph (drawtext/fontfile) */
    fs.copyFileSync('C:\\Windows\\Fonts\\seguisb.ttf', path.join(TMP, 'seguisb.ttf'));
    const runFfmpeg = (args) => execSync('ffmpeg -y ' + args, { cwd: TMP, stdio: ['ignore', 'ignore', 'pipe'] });
    const capArgs = CAPTIONS.map(c => {
        fs.writeFileSync(path.join(TMP, c.f), c.t);
        return `drawtext=fontfile=seguisb.ttf:textfile=${c.f}:fontsize=46:fontcolor=0xF0F6FC:` +
            `box=1:boxcolor=0x0F1115@0.82:boxborderw=20:x=(w-text_w)/2:y=${c.y}:` +
            `enable='between(t,${c.from},${c.to})'`;
    }).join(', ');

    const vcodec = '-c:v libx264 -pix_fmt yuv420p -r 30 -an -movflags +faststart';
    runFfmpeg(`-loop 1 -t 2.6 -i intro.png -vf "scale=1080:1920,fade=t=in:st=0:d=0.35,fade=t=out:st=2.25:d=0.35" ${vcodec} seg-intro.mp4`);
    runFfmpeg(`-ss ${trim} -i "${webm}" -vf "fps=30,scale=1080:1920,${capArgs},fade=t=in:st=0:d=0.3,fade=t=out:st=20.6:d=0.4" ${vcodec} seg-main.mp4`);
    runFfmpeg(`-loop 1 -t 4.5 -i outro.png -vf "scale=1080:1920,fade=t=in:st=0:d=0.35" ${vcodec} seg-outro.mp4`);

    fs.writeFileSync(path.join(TMP, 'list.txt'), `file 'seg-intro.mp4'\nfile 'seg-main.mp4'\nfile 'seg-outro.mp4'\n`);
    runFfmpeg(`-f concat -safe 0 -i list.txt -c copy ../reel.mp4`);

    const probe = execSync('ffprobe -v error -select_streams v:0 -show_entries stream=width,height,duration -of csv=p=0 ../reel.mp4', { cwd: TMP }).toString().trim();
    const size = (fs.statSync(path.join(OUT, 'reel.mp4')).size / 1024 / 1024).toFixed(1);
    log('reel.mp4: ' + probe.replace(/\r?\n/g, ' × ') + ' | ' + size + ' MB');

    } finally {
        try { await browser.close(); } catch (e) { /* уже закрыт */ }
        srv.kill();
        fs.rmSync(TMP, { recursive: true, force: true });   /* промежуточные файлы — не для репо */
    }
    log('готово: ' + path.join(OUT, 'reel.mp4'));
}

main().catch(e => { console.error(e); process.exit(1); });
