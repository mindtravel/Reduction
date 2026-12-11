const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const {openFolderTasks} = require('../../support/browser/folder-task-entry.cjs');

module.exports = async function verifyOrderPaperUI(host,identifier,checksum) {
  const {chromium} = require('playwright');
  const browser = await chromium.launch({executablePath:process.env.REDUCTION_TEST_BROWSER,headless:true});
  try {
    const page=await browser.newPage({viewport:{width:1200,height:900}});
    await page.goto(host);
    await openFolderTasks(page,'beta');
    const tasks=page.locator('#runRows');
    await tasks.getByText('Scoped delivery',{exact:true}).click();
    const paper=tasks.getByRole('region',{name:'arXiv '+identifier});
    assert.equal(await paper.getByRole('link').getAttribute('href'),'https://arxiv.org/pdf/'+identifier);
    await paper.getByText('原文校验值',{exact:true}).click();
    await paper.getByText(checksum,{exact:true}).waitFor();

    const [download]=await Promise.all([page.waitForEvent('download'),paper.getByRole('button',{name:'下载已核对的 PDF'}).click()]);
    assert.equal(download.suggestedFilename(),'arXiv-'+identifier.replaceAll('/','_')+'.pdf');
    const hash=createHash('sha256');
    for await(const chunk of await download.createReadStream())hash.update(chunk);
    assert.equal(hash.digest('hex'),checksum);

    await paper.getByRole('button',{name:'确认将此 PDF 保存为卡片'}).click();
    await paper.getByText('已保存到卡片「arXiv '+identifier+'」',{exact:true}).waitFor();
    assert.equal(await paper.getByRole('button',{name:'确认将此 PDF 保存为卡片'}).count(),0);
    console.log('PASS original order displayed one versioned PDF, downloaded verified bytes and saved the card from its own row');
  } finally { await browser.close(); }
};
