import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';

const source = new URL('../../../../docs/overview/interaction-states-simple.html', import.meta.url);
const image = name => fileURLToPath(new URL(name, source));
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/usr/bin/google-chrome',
  headless: true,
  args: ['--no-sandbox', '--disable-dev-shm-usage']
});
try {
  const page = await browser.newPage();
  await page.setViewport({width: 1500, height: 1100, deviceScaleFactor: 1.5});
  await page.goto(source.href);
  await page.waitForFunction(() => Array.from(document.querySelectorAll('.mermaid')).every(node =>
    node.querySelector('svg') && !node.querySelector('.error-icon')));
  await page.evaluate(() => document.fonts.ready);

  const chinese = await page.waitForSelector('#role-architecture');
  await chinese.screenshot({path: image('agent-company-roles.png')});

  const english = await page.waitForSelector('#role-architecture-en');
  await english.screenshot({path: image('interaction-states-simple.en.png')});
  await english.evaluate(node => { node.hidden = true; });
  await page.screenshot({path: image('interaction-states-simple.png'), fullPage: true});
} finally {
  await browser.close();
}
