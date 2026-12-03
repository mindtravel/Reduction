// Open the exported PDF in Chrome once and save a page image for human review.
import {pathToFileURL} from 'node:url';
import {createRequire} from 'node:module';
const require = createRequire(new URL('../../../../../dev/checks/package.json', import.meta.url));
const puppeteer = require('puppeteer-core');

const [pdf, output] = process.argv.slice(2);
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/mnt/d/tools/chrome/chrome-linux64/chrome',
  args: ['--no-sandbox', '--disable-dev-shm-usage'],
});
try {
  const page = await browser.newPage();
  await page.setViewport({ width: 1100, height: 1200, deviceScaleFactor: 1 });
  await page.goto(pathToFileURL(pdf).href, { waitUntil: 'networkidle0' });
  await new Promise(resolve => setTimeout(resolve, 1500));
  await page.screenshot({ path: output });
  console.log(output);
} finally {
  await browser.close();
}
