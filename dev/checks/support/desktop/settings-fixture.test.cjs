const {test}=require('node:test');
const assert=require('node:assert/strict');
const {saveSettings}=require('./settings-fixture.cjs');
const snapshot=()=>({settingsContext:{libraryId:'fixture-library'}});
test('desktop setup does not accept a truthy failure receipt or a retired Boolean',async()=>{
  for(const result of [JSON.stringify({version:1,ok:false,code:'revision_conflict',message:'fixed'})]){
    assert.equal(await saveSettings(async(method)=>method==='loadSettings'?JSON.stringify(snapshot()):result,{}),false);
  }
  for(const result of [true,false,'true','{}','not-json']){
    await assert.rejects(saveSettings(async(method)=>method==='loadSettings'?JSON.stringify(snapshot()):result,{}),/receipt/);
  }
});
test('desktop setup requires actual readback in the original current library',async()=>{
  const good=JSON.stringify({version:1,ok:true,settings:snapshot()});
  let reads=0;
  assert.equal(await saveSettings(async(method)=>method==='loadSettings'?(reads++,JSON.stringify(snapshot())):good,{}),true);
  assert.equal(reads,2);
  assert.equal(await saveSettings(async(method)=>method==='loadSettings'?JSON.stringify(snapshot()):
    JSON.stringify({version:1,ok:true,settings:{settingsContext:{libraryId:'foreign'}}}),{}),false);
  reads=0;
  assert.equal(await saveSettings(async(method)=>method==='loadSettings'?JSON.stringify({settingsContext:{libraryId:++reads===1?'fixture-library':'changed'}}):good,{}),false);
});
