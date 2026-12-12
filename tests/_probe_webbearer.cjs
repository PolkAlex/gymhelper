/* [TRN-S1 dobor] probe: web-account (Bearer) i razdel Trener. Vremennyi instrument,
   v kommit ne idet. Zapusk: node tests/_probe_webbearer.cjs */
const { chromium } = require('@playwright/test');
const { spawn } = require('child_process');
const http = require('http');

const PORT = 8165;
const BASE = 'http://127.0.0.1:' + PORT;

function waitServer() {
    return new Promise(function (resolve, reject) {
        let n = 0;
        const t = setInterval(function () {
            http.get(BASE + '/health', function (r) { clearInterval(t); r.resume(); resolve(); })
                .on('error', function () { if (++n > 60) { clearInterval(t); reject(new Error('server not up')); } });
        }, 250);
    });
}

(async function main() {
    const srv = spawn('node', ['tests/server-test.js'], {
        env: Object.assign({}, process.env, { GYM_TEST_PORT: String(PORT) }),
        stdio: 'ignore'
    });
    await waitServer();
    const browser = await chromium.launch();
    const ctx = await browser.newContext();
    const page = await ctx.newPage();
    const socialCalls = [];
    page.on('request', function (r) {
        if (r.url().indexOf('/api/social') >= 0) {
            socialCalls.push({ url: r.url().replace(BASE, ''), auth: (r.headers()['authorization'] || 'NET') });
        }
    });
    const dbg = [];
    await ctx.addInitScript(function () {
        try {
            localStorage.setItem('gymOnbDone', '1');
            localStorage.setItem('gymWnOff', '1');
            localStorage.setItem('gymHelpSeen', '1');
            localStorage.setItem('gymCadenceAsk', '1');
        } catch (e) { /* noop */ }
    });    page.on('console', function (m) { if (m.type() === 'error') dbg.push(m.text()); });

    await page.route('**/api/init', function (route) {
        return route.fulfill({ status: 401, contentType: 'application/json; charset=utf-8',
            body: JSON.stringify({ ok: false, error: 'unauthorized' }) });
    }, { times: 1 });
    await page.goto(BASE + '/');
    await page.locator('.authcard').waitFor({ state: 'visible', timeout: 10000 });
    await page.locator('.authseg .seg-btn').nth(1).click();
    await page.locator('#aLogin').fill('probeuser');
    await page.locator('#aPass').fill('supersecret1');
    await page.locator('[data-act="authSubmit"]').click();
    await page.locator('#app .hero, #app .pcard').first().waitFor({ state: 'visible', timeout: 10000 });
    const tok = await page.evaluate(function () { return localStorage.getItem('gymToken'); });
    console.log('registered, gymToken =', tok ? tok.slice(0, 12) + '...' : 'OTSUTSTVUET');

    await page.locator('.nav .nbtn[data-act=switchTab][data-a=profile]').click();
    const findBtn = page.locator('[data-act="trFind"]');
    const findVisible = await findBtn.isVisible().catch(function () { return false; });
    console.log('Knopka trFind vidna:', findVisible);
    if (findVisible) {
        await page.route('**/api/social/**', function (route) {
            return route.fulfill({ status: 200, contentType: 'application/json; charset=utf-8',
                body: JSON.stringify({ ok: true, card: null, linksAsTrainer: [], linksAsStudent: [],
                    requests: [], myRequest: null, inviteCode: null }) });
        });
        await findBtn.click();
        await page.waitForTimeout(2500);
        const title = await page.locator('.tb-title').textContent().catch(function () { return '(net)'; });
        console.log('Zagolovok podekrana:', JSON.stringify(title));
    }
    console.log('Social zaprosy web-akkounta:', socialCalls.length ? JSON.stringify(socialCalls) : 'NET - trLoad ne vyzval /api/social/me (geyt !INIT)');
    console.log('Console errors:', dbg.length ? JSON.stringify(dbg) : 'net');

    await browser.close();
    srv.kill();
    process.exit(0);
})().catch(function (e) { console.error('PROBE FAIL:', e.message); process.exit(1); });