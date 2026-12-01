// Рендер аватара: HTML → PNG 512×512 (Playwright headless).
// Использование (из корня репо): node docs/marketing/avatar/render-avatar.js
const { chromium } = require('playwright');
const path = require('path');

(async () => {
  const htmlPath = path.resolve(__dirname, 'avatar.html');
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 512, height: 512 } });
  await page.goto('file:///' + htmlPath.replace(/\\/g, '/'));
  await page.waitForTimeout(300);
  await page.screenshot({ path: path.join(__dirname, 'avatar-512.png') });
  console.log('saved avatar-512.png (512x512)');
  await browser.close();
})();
