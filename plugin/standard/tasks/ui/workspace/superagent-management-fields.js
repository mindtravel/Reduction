export const words=value=>typeof value==='string'?value:value?.zh??value?.en??'';
export function element(tag,text,className){const node=document.createElement(tag);if(text!==undefined)node.textContent=String(text);if(className)node.className=className;return node;}
let sequence=0;
export function button(label,action,className='secondary-btn'){
  const node=element('button',label,className);node.type='button';node.addEventListener('click',action);return node;
}
export function input(name,value,change,attributes={}){
  const node=element(attributes.multiline?'textarea':'input');node.name=name;
  if(node.tagName==='INPUT')node.type=attributes.type??'text';
  for(const [key,val]of Object.entries(attributes))if(!['multiline','type'].includes(key))node[key]=val;
  if(node.type==='checkbox')node.checked=value===true;else node.value=value??'';
  node.addEventListener('input',()=>change(node.type==='checkbox'?node.checked:node.value));return node;
}
export function select(name,value,options,change){
  const node=element('select');node.name=name;
  for(const option of options)node.add(new Option(words(option.label??option.name??option.value),option.value??option.id));
  if(value!==undefined&&value!==null&&!options.some(option=>(option.value??option.id)===String(value)))node.add(new Option(String(value),String(value)));
  node.value=value??'';node.addEventListener('change',()=>change(node.value));return node;
}
export function field(label,control,hint){
  const box=element('div',undefined,'management-field'),title=element('label',words(label));
  control.id='management-field-'+(++sequence);title.htmlFor=control.id;
  box.append(title,control);if(hint)box.append(element('small',words(hint)));return box;
}
export function modelFields(value,catalog,onChange,role){
  const box=element('div',undefined,'management-model'),grid=element('div',undefined,'management-grid');
  const fallback=catalog?.default?.[role]??(catalog?.default?.provider?catalog.default:null);
  box.append(element('p',fallback?'留空时使用本机默认模型：'+fallback.provider+' / '+fallback.model+(fallback.localReady===false?'（本机配置未就绪）':''):'本机尚未提供默认模型。','management-note'));
  box.append(element('p','目录来自本机配置；保存时仍需宿主校验模型。','management-note'));
  for(const failure of catalog?.failures??[])box.append(element('p',typeof failure==='string'?failure:failure.message??failure.reason??failure.error??failure.provider,'management-error'));
  const current={provider:value?.provider??'',model:value?.model??'',reasoningEffort:value?.reasoningEffort??''};
  const controls={},lists={};
  function options(){
    const group=catalog?.groups?.find(group=>group.id===current.provider.trim());
    // role describes whose saved credentials were inspected, not an override allowlist.
    const models=group?.models??[],matches=models.filter(model=>model.id===current.model.trim());
    const model=matches.find(model=>model.role===role)??matches[0];
    for(const [key,rows]of Object.entries({provider:catalog?.groups??[],model:models,reasoningEffort:model?.reasoning?.efforts??[]})){
      lists[key].replaceChildren(...rows.map(row=>new Option((words(row.name)||row.id)+(row.role?' · '+(row.role==='orchestrator'?'主会话配置':'执行器配置'):'')+(row.localReady===false?' · 本机配置未就绪':''),row.id)));
    }
  }
  for(const [key,label]of [['provider','提供方'],['model','模型'],['reasoningEffort','推理强度']]){
    const control=input(role+'.'+key,current[key],text=>{
      current[key]=text;
      onChange(Object.values(current).some(value=>value.trim())?{provider:current.provider,model:current.model,...current.reasoningEffort?{reasoningEffort:current.reasoningEffort}:{}}:null);
      options();
    },{spellcheck:false,placeholder:key==='reasoningEffort'?'使用模型默认值':'使用本机默认模型'});
    const list=element('datalist');list.id='management-model-options-'+(++sequence);control.setAttribute('list',list.id);
    controls[key]=control;lists[key]=list;grid.append(field(label,control),list);
  }
  options();box.append(grid);return box;
}

// Direct JavaScript translation of pinned client/prompt-config.ts lineDiff.
export function lineDiff(before,after){
  const a=before.split('\n'),b=after.split('\n');
  const lcs=Array.from({length:a.length+1},()=>new Array(b.length+1).fill(0));
  for(let i=a.length-1;i>=0;i--)for(let j=b.length-1;j>=0;j--)lcs[i][j]=a[i]===b[j]?lcs[i+1][j+1]+1:Math.max(lcs[i+1][j],lcs[i][j+1]);
  const lines=[];
  for(let i=0,j=0;i<a.length||j<b.length;){
    if(i<a.length&&j<b.length&&a[i]===b[j]){lines.push({kind:'same',text:a[i]});i++;j++;}
    else if(j<b.length&&(i===a.length||lcs[i][j+1]>=lcs[i+1][j]))lines.push({kind:'ins',text:b[j++]});
    else lines.push({kind:'del',text:a[i++]});
  }
  const folded=[];
  for(let k=0;k<lines.length;){let end=k;while(end<lines.length&&lines[end].kind==='same')end++;
    if(end-k>4)folded.push(lines[k],{kind:'fold',count:end-k-2},lines[end-1]);else folded.push(...lines.slice(k,Math.max(end,k+1)));
    k=Math.max(end,k+1);
  }
  return folded;
}

export function schemaFields(specs,values,{labels={},facts={},onChange,rerender}){
  const box=element('div',undefined,'management-fields');
  let current=structuredClone(values??{});
  for(const spec of specs??[]){
    const value=current[spec.key],change=next=>{current={...current,[spec.key]:next};onChange(current);};let control;
    if(spec.type==='fact'){
      const fact=element('output',words(facts[spec.key])||'未提供');box.append(field(spec.label,fact,spec.hint));continue;
    }
    if(spec.type==='rows'){
      const group=element('fieldset',undefined,'management-rows'),legend=element('legend',words(spec.label));group.append(legend);
      if(spec.hint)group.append(element('p',words(spec.hint),'management-note'));
      const rows=Array.isArray(value)?value:[];
      rows.forEach((row,index)=>{
        const line=element('div',undefined,'management-row');
        for(const col of spec.columns??[]){
          const update=next=>change(current[spec.key].map((old,i)=>i===index?{...old,[col.key]:next}:old));
          const cell=col.type==='select'?select(spec.key+'.'+index+'.'+col.key,row[col.key],col.options??[],update):
            input(spec.key+'.'+index+'.'+col.key,row[col.key],update,{required:!col.optional,pattern:col.pattern??'.*',spellcheck:false});
          line.append(field(col.label,cell));
        }
        line.append(button('删除',()=>{change(current[spec.key].filter((_,i)=>i!==index));rerender();}));group.append(line);
      });
      group.append(button('添加一项',()=>{change([...(current[spec.key]??[]),Object.fromEntries((spec.columns??[]).map(col=>[col.key,'']))]);rerender();}));box.append(group);continue;
    }
    if(spec.type==='switch')control=input(spec.key,value,change,{type:'checkbox'});
    else if(spec.type==='select')control=select(spec.key,value,spec.options??[],change);
    else if(spec.type==='number')control=input(spec.key,value,text=>change(text===''?'':Number(text)),{type:'number',required:true,min:spec.min,max:spec.max});
    else if(spec.type==='text'){
      control=spec.choose&&Object.keys(labels).length?select(spec.key,value,[{value:'',label:words(spec.choose)},...Object.entries(labels).map(([id,name])=>({value:id,label:name}))],change):
        input(spec.key,value,change,{readOnly:spec.readonly===true,pattern:spec.pattern??'.*',spellcheck:false});
    }else{box.append(element('p',words(spec.label)+ '：此字段暂不支持编辑，原值会保留。','management-note'));continue;}
    const row=field(spec.label,control,spec.hint);
    if(spec.advanced){const details=element('details'),summary=element('summary',words(spec.label));details.append(summary,row);box.append(details);}else box.append(row);
  }
  return box;
}

// Pinned admission options: listed addressed requests are explicit and have no editable cell.
const admissionOptions={listedUnaddressed:['inferred','ignore'],unlistedAddressed:['explicit','inferred','ignore'],unlistedUnaddressed:['inferred','ignore']};
const admissionDefaults={listedUnaddressed:'inferred',unlistedAddressed:'ignore',unlistedUnaddressed:'ignore'};
const admissionLabels={explicit:'明确请求',inferred:'作为候选评估',ignore:'忽略'};
export function admissionFields(policy,table,onChange){
  const box=element('div',undefined,'management-admission');
  let current=structuredClone(table);
  if(policy.explicit)box.append(element('p',words(policy.explicit),'management-note'));
  for(const row of policy.rows??[]){
    const group=element('fieldset');group.append(element('legend',words(row.label)||row.id));
    if(row.note)group.append(element('small',words(row.note)));
    for(const [cell,label]of [['listedUnaddressed','名单内，未点名'],['unlistedAddressed','名单外，已点名'],['unlistedUnaddressed','名单外，未点名']]){
      if(!row.cells?.[cell])continue;
      group.append(field(label,select('admission.'+row.id+'.'+cell,table[row.id]?.[cell]??admissionDefaults[cell],
        admissionOptions[cell].map(value=>({value,label:admissionLabels[value]})),value=>{current={...current,[row.id]:{...current[row.id],[cell]:value}};onChange(current);} )));
    }
    box.append(group);
  }
  return box;
}
