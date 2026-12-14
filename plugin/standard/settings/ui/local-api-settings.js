// Each connection is a local settings transaction. Reads and writes never probe the endpoint.
if (document.documentElement.classList.contains('desktop-client')) {
  for (const root of document.querySelectorAll('[data-local-api-root]')) {
    for (const details of root.querySelectorAll('[data-local-api]')) bind(details);
    for (const details of root.querySelectorAll('[data-integration-api]')) bindIntegration(details);
  }
}

function bind(details) {
  const id = details.dataset.localApi;
  const fields = document.createElement('div');
  fields.className = 'settings-fields';
  function input(label, name, type) {
    const wrapper = document.createElement('label');
    wrapper.className = 'field settings-wide';
    const title = document.createElement('span');
    title.textContent = label;
    const field = document.createElement('input');
    field.name = name;
    field.type = type;
    field.autocomplete = 'off';
    field.spellcheck = false;
    wrapper.append(title, field);
    fields.append(wrapper);
    return field;
  }
  const endpoint = input(id === 'mika' ? '服务地址（留空使用 USB）' : '服务地址', 'endpoint', 'url');
  const credential = id === 'dot' ? null : input(id === 'mika' ? '令牌文件路径' : id === 'realtime' ? 'OpenAI API 密钥' : '此服务的 API 密钥','credential','password');
  const controls = document.createElement('div');
  controls.className = 'settings-actions';
  function button(text, handler) {
    const value = document.createElement('button');
    value.type = 'button';
    value.className = 'secondary-btn';
    value.textContent = text;
    value.onclick = handler;
    controls.append(value);
    return value;
  }
  const status = document.createElement('p');
  status.setAttribute('role','status');
  const save = button('保存连接',()=>request('save'));
  const discard = button('放弃修改',()=>render(saved));
  const clear = credential && button(id==='mika'?'改用 USB':'清除凭据',()=>{
    clearRequested=true;
    credential.value='';
    if(id==='mika')endpoint.value='';
    refresh();
  });
  button('重新读取',()=>request('read'));
  fields.append(controls,status);
  details.append(fields);
  let saved, busy=false,clearRequested=false;
  function refresh() {
    const dirty = Boolean(saved && (endpoint.value!==saved.endpoint || credential?.value || clearRequested));
    details.dataset.localApiState = busy?'pending':dirty?'dirty':'ready';
    endpoint.disabled = !saved || busy;
    if(credential)credential.disabled=endpoint.disabled;
    save.disabled = discard.disabled = busy || !dirty;
    if(clear)clear.disabled=busy || !saved;
  }
  function render(record) {
    if(!record)return;
    saved=record;
    endpoint.value=record.endpoint;
    if(credential){credential.value='';credential.placeholder=record.credentialSet?'已保存，留空保留':'未配置';}
    clearRequested=false;
    refresh();
    status.textContent=id==='mika' && !record.endpoint?'当前使用 USB':'已读取保存值';
  }
  async function request(action) {
    if(busy)return;
    const change={action,id};
    if(action==='save'){
      change.revision=saved.revision;
      change.endpoint=endpoint.value.trim();
      change.credentialAction=clearRequested?'clear':credential?.value?'replace':'keep';
      if(change.credentialAction==='replace')change.credential=credential.value;
    }
    busy=true;refresh();
    try{
      const response=await fetch('/chief/local-api-settings',{method:'POST',headers:{'Content-Type':'application/json','X-Reduction':'1'},cache:'no-store',body:JSON.stringify(change)});
      const value=await response.json();
      if(!response.ok || !value.ok || value.id!==id || !Number.isSafeInteger(value.revision) ||
          action==='save' && value.revision!==change.revision+1)throw Error(value.error||'未收到匹配的设置回执');
      render(value);
      if(action==='save')status.textContent='连接配置已保存';
    }catch(error){status.textContent=error.message||'连接配置操作失败';}
    finally{busy=false;refresh();}
  }
  fields.oninput=event=>{if(event.target===credential)clearRequested=false;refresh();};
  details.ontoggle=()=>{if(details.open&&!saved)request('read');};
  refresh();
}

function bindIntegration(details) {
  const id=details.dataset.integrationApi;
  const box=document.createElement('div');
  box.className='settings-fields';
  details.append(box);
  let snapshot, controls=[],busy=false;
  function changes() {
    const result={};
    for(const {field,input,clear} of controls) {
      if(clear?.checked)result[field.key]='';
      else if(clear ? input.value!=='' : input.value!==field.value)result[field.key]=input.value;
    }
    return result;
  }
  async function request(action) {
    if(busy)return;
    busy=true;
    const status=box.querySelector('[role=status]');
    try{
      const body={id,action};
      if(action==='save')Object.assign(body,{revision:snapshot.revision,changes:changes()});
      box.querySelectorAll('input,button').forEach(e=>e.disabled=true);
      const response=await fetch('/chief/integration-api-settings',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},cache:'no-store',body:JSON.stringify(body)});
      const value=await response.json();
      if(!response.ok || !value.ok || value.id!==id || !Array.isArray(value.fields))throw Error(value.error||'未收到设置回执');
      snapshot=value;render();
    }catch(e){
      if(status)status.textContent=e.message;
      else {box.textContent=e.message;const retry=document.createElement('button');retry.type='button';retry.textContent='重新读取';retry.onclick=()=>request('read');box.append(retry);}
    }finally{
      busy=false;box.querySelectorAll('input,button').forEach(e=>e.disabled=false);
      update();
    }
  }
  function update() {
    const dirty=Boolean(snapshot && Object.keys(changes()).length);
    details.dataset.localApiState=busy?'pending':dirty?'dirty':'ready';
    box.querySelectorAll('[data-draft]').forEach(b=>b.disabled=busy||!dirty);
  }
  function render() {
    box.replaceChildren();controls=[];
    for(const field of snapshot.fields) {
      const label=document.createElement('label');label.className='field settings-wide';label.append(field.label);
      const input=document.createElement('input');input.name=field.key;
      const secret=field.type.startsWith('secret');
      input.type=secret?'password':field.type==='url'?'url':field.type==='port'?'number':'text';
      input.autocomplete='off';input.spellcheck=false;
      if(secret)input.placeholder=field.configured?'已保存，留空保留':'未配置';
      else input.value=field.value;
      label.append(input);box.append(label);
      let clear=null;
      if(secret){
        const clearLabel=document.createElement('label');clearLabel.className='switch-row';
        clear=document.createElement('input');clear.type='checkbox';clearLabel.append('清除'+field.label,clear);box.append(clearLabel);
        input.oninput=()=>{clear.checked=false;update();};clear.onchange=()=>{if(clear.checked)input.value='';update();};
      }
      controls.push({field,input,clear});
    }
    const status=document.createElement('p');status.setAttribute('role','status');status.textContent='已读取保存值';box.append(status);
    for(const [text,handler,draft] of [['保存',()=>request('save'),true],['放弃修改',render,true],['重新读取',()=>request('read'),false]]){
      const b=document.createElement('button');b.type='button';b.className='secondary-btn';b.textContent=text;b.onclick=handler;
      if(draft)b.dataset.draft='true';box.append(b);
    }
    update();
  }
  box.addEventListener('input',update);
  details.ontoggle=()=>{if(details.open&&!snapshot)request('read');};
}
