// Opens a bound first-level folder's task view the way the desktop client documents it:
// switch to the cards tab, then press 管理 on that folder's row. Phone checks keep the 任务 tab.
//
// Works with both Puppeteer and Playwright pages: it only uses page.evaluate(fn, arg) and
// page.click(selector), which share the same signature on both.
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

async function waitFor(page, predicate, argument) {
  const deadline = Date.now() + 10000;
  while (Date.now() < deadline) {
    if (await page.evaluate(predicate, argument)) return;
    await delay(50);
  }
  throw new Error('Timed out waiting for ' + (argument || predicate.name));
}

async function openFolderTasks(page, folder) {
  await page.click('#tabCards');
  const row = '#cardList .card-folder[data-folder=' + JSON.stringify(folder) + ']';
  const manage = row + ' .directory-manage';
  await waitFor(page, selector => {
    const node = document.querySelector(selector);
    return Boolean(node) && node.getClientRects().length > 0;
  }, manage);
  await page.click(manage);
  await waitFor(page, () => document.querySelector('#runRows')?.dataset.screen === 'tasks');
}

module.exports = {openFolderTasks};
