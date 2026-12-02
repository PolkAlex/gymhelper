// Рендер avatара-вариантов: node render-variant.js <file.html> <out.png>
const { chromium } = require('playwright');
const path = require('path');

(async () => {
  const htmlPath = path.resolve(process.argv[2]);
  const out = path.resolve(process.argv[3]);
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 512, height: 512 } });
  await page.goto('file:///' + htmlPath.replace(/\\/g, '/'));
  await page.waitForTimeout(300);
  await page.screenshot({ path: out });
  console.log('saved', path.basename(out));
  await browser.close();
})();
