// The desktop settings page receives only the source of the credential.
export function bindResearchSettings(request) {
  const sheet=document.getElementById('settingsSheet');
  const section=document.getElementById('researchSettings');
  const details=document.getElementById('alphaXivSettings');
  const input=document.getElementById('alphaXivKey');
  const status=document.getElementById('alphaXivStatus');
  const save=document.getElementById('saveAlphaXivKey');
  const clear=document.getElementById('clearAlphaXivKey');
  section.classList.remove('hidden');
  let source='none', busy=false;
  function controls() {
    const managed=source==='environment';
    input.disabled=busy || managed;
    save.disabled=input.disabled || !input.value.trim();
    clear.hidden=source!=='file';
    clear.disabled=busy;
  }
  async function update(action) {
    if(busy)return;
    busy=true;
    controls();
    try {
      const body=action==='save' ? {action,key:input.value.trim()} : {action};
      source=(await request(body)).source;
      status.textContent=({file:'已保存',environment:'由启动环境配置',none:'未配置'})[source];
      if(action!=='status')input.value='';
    } catch {
      status.textContent='读取或保存失败，请检查本机插件配置后重试';
    } finally {
      busy=false;
      controls();
    }
  }
  input.addEventListener('input',controls);
  save.onclick=()=>update('save');
  clear.onclick=()=>update('clear');
  details.ontoggle=()=>{if(details.open)update('status');else input.value='';};
  new MutationObserver(()=>{
    if(sheet.classList.contains('hidden')){details.open=false;input.value='';controls();}
  }).observe(sheet,{attributes:true,attributeFilter:['class']});
  controls();
}
