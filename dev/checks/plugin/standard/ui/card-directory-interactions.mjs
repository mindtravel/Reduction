import assert from 'node:assert/strict';

// The directory view gets card and source fixtures, with a mount which recovers on retry.
export async function verifyCardDirectory(browser, host) {
  for (const width of [390,1180]) {
    const page = await browser.newPage();
    try {
      await page.setViewport({width,height:760,hasTouch:width===390,isMobile:width===390});
      await page.goto(host+'/?capture=1',{waitUntil:'domcontentloaded'});
      await page.evaluate(async()=>{
        const {renderCardList}=await import('/js/features/cards/card-list.js');
        const list=document.createElement('div');
        list.id='directory-fixture';
        list.className='card-list';
        list.style.cssText='position:fixed;inset:0;z-index:99999;background:var(--bg);overflow:auto';
        document.body.append(list);
        let available=false;
        // Folders start collapsed; this check works on an already unfolded tree.
        const opened=new Set(['个人','个人/阅读','个人/阅读/研究方法']),openedSources=new Set();
        const cards=['个人','个人/阅读','个人/阅读/研究方法/布局','个人/阅读/研究方法/布局','个人/阅读/研究方法/'+('多语言笔记'.repeat(15))];
        const actions={openedSources,rememberFolders(){},
          openDocument:reference=>list.dataset.opened=reference.kind==='card'?reference.name:reference.folder+'/'+reference.relative,
          readDirectory(folder,path){
            if(!available){available=true;return null;}
            if(path==='空') return [];
            return path ? [{name:'笔记.md',directory:false}] : [{name:'空',directory:true},{name:'阅读',directory:true}];
          }};
        window.redrawDirectory=()=>renderCardList(list,cards.map((name,i)=>({name,id:"document-"+i})),[{folder:'Knowledge',label:'Knowledge'}],opened,actions);
        window.redrawDirectory();
      });
      const tree='#directory-fixture ';
      const key=value=>tree+'[data-key='+JSON.stringify(value)+']';
      const mount=key('source:'+JSON.stringify(['shortcut','Knowledge','']));
      const folder=key('folder:个人/阅读');
      const click=selector=>width===390?page.tap(selector):page.click(selector);
      await click(mount);
      await click(tree+'.directory-retry');
      assert.equal(await page.$(tree+'.directory-retry'),null);
      assert.equal(await page.$eval(mount,el=>el===document.activeElement),true);
      await click(key('source:'+JSON.stringify(['shortcut','Knowledge','空'])));
      assert.equal(await page.$eval(tree+'[role=status]',el=>el.textContent),'空目录');
      await click(key('source:'+JSON.stringify(['shortcut','Knowledge','阅读'])));
      await click(key('file:'+JSON.stringify(['shortcut','Knowledge','阅读/笔记.md'])));
      assert.equal(await page.$eval('#directory-fixture',el=>el.dataset.opened),'Knowledge/阅读/笔记.md');
      await click(folder);
      assert.equal(await page.$(key('card:document-2')),null);
      await page.evaluate(()=>window.redrawDirectory());
      assert.equal(await page.$eval(folder,el=>el.getAttribute('aria-expanded')),'false');
      await page.focus(folder);
      await page.keyboard.press('ArrowRight');
      await page.keyboard.press('ArrowRight');
      assert.equal(await page.evaluate(()=>document.activeElement.dataset.key),'folder:个人/阅读/研究方法');
      await page.keyboard.press('ArrowLeft');
      await page.keyboard.press('Space');
      await page.keyboard.press('ArrowRight');
      await page.keyboard.press('Enter');
      assert.equal(await page.$eval('#directory-fixture',el=>el.dataset.opened),'document-2');
      await click(key('card:document-3'));
      assert.equal(await page.$eval('#directory-fixture',el=>el.dataset.opened),'document-3');
      const layout=await page.$eval('#directory-fixture',list=>{
        const rows=[...list.querySelectorAll('.directory-row')];
        const fonts=rows.map(row=>[Number(row.dataset.depth),parseFloat(getComputedStyle(row).fontSize)]);
        return {fonts,rootHeight:rows[0].offsetHeight,overflow:list.scrollWidth>list.clientWidth};
      });
      const sizes=new Map(layout.fonts);
      assert(layout.fonts.every(([depth,size])=>sizes.get(depth)===size));
      for(let depth=1;depth<sizes.size;depth++)assert(sizes.get(depth)>sizes.get(depth-1));
      assert(layout.rootHeight<=(width===390?36:30));
      assert.equal(layout.overflow,false);
      console.log('PASS directory retry, duplicate card/folder names, source files, keyboard, deep type and compact rows at '+width+'px');
    } finally { await page.close(); }
  }
}
