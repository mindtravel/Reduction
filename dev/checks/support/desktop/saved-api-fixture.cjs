const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');

function postTo(base) {
  return async (route, body) => {
    const response = await fetch(base + route,{method:'POST',headers:{'Content-Type':'application/json','X-Reduction':'1'},body:JSON.stringify(body)});
    assert.equal(response.status,200,route);
    return response.json();
  };
}
async function saveLocalApi(post,id,endpoint,credential) {
  const route='/chief/local-api-settings';
  const read=await post(route,{action:'read',id});
  assert(read.ok);
  const change={action:'save',id,endpoint,revision:read.revision,credentialAction:credential?'replace':'keep'};
  if(credential)change.credential=credential;
  const receipt=await post(route,change);
  assert(receipt.ok);assert.equal(receipt.endpoint,endpoint);
  assert.deepEqual(await post(route,{action:'read',id}),receipt);
}
async function saveAudio(post,endpoint,credential) {
  for(const id of ['asr','tts']){
    await saveLocalApi(post,id,endpoint,credential);
  }
}
module.exports={postTo,saveLocalApi,saveAudio};
