// Translated from pinned 8c32a9d client/draft.tsx (MIT, DeepSeek Harness Team).
export const copy=value=>structuredClone(value);
export const same=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
const isRecord=value=>!!value&&typeof value==='object'&&!Array.isArray(value);
const LIST_KEYS=['id','chatId'];
const named=(list,field)=>list.every(item=>isRecord(item)&&typeof item[field]==='string')&&new Set(list.map(item=>item[field])).size===list.length;

export function merge3(base,mine,theirs,conflicts=[],path=[]){
  if(same(mine,base)||same(mine,theirs))return theirs;
  if(same(theirs,base))return mine;
  if(Array.isArray(mine)&&Array.isArray(theirs)&&(base===undefined||Array.isArray(base))){
    const lists=[base??[],mine,theirs],field=LIST_KEYS.find(name=>lists.every(list=>named(list,name)));
    if(field)return mergeList(lists,field,conflicts,path);
  }
  if(!isRecord(base)||!isRecord(mine)||!isRecord(theirs)){conflicts.push(path);return mine;}
  const merged={};
  for(const key of new Set([...Object.keys(theirs),...Object.keys(mine)])){
    const value=merge3(base[key],mine[key],theirs[key],conflicts,[...path,key]);
    // Preserve literal JSON keys without invoking Object.prototype setters.
    if(value!==undefined)Object.defineProperty(merged,key,{value,enumerable:true,writable:true,configurable:true});
  }
  return merged;
}
function mergeList([base,mine,theirs],field,conflicts,path){
  const name=item=>String(item[field]),[before,ours,others]=[base,mine,theirs].map(list=>new Map(list.map(item=>[name(item),item])));
  const order=theirs.map(name);
  mine.forEach((item,index)=>{if(order.includes(name(item)))return;
    const previous=mine.slice(0,index).map(name).reverse().find(key=>order.includes(key));
    order.splice(previous===undefined?0:order.indexOf(previous)+1,0,name(item));
  });
  return order.flatMap(key=>{const value=merge3(before.get(key),ours.get(key),others.get(key),conflicts,[...path,key]);return value===undefined?[]:[value];});
}
const FAILURES=new Set(['conflict','invalid','failed','unstored']);
export function draftReducer(state,action){
  const {phase,draft,seen}=state;
  switch(action.type){
    case 'edit':{
      if(phase==='saving'||phase==='awaitingRevision')return state;
      if(same(action.value,action.saved))return {phase:'clean',seen};
      const notice=state.notice&&FAILURES.has(state.notice.kind)?state.notice:undefined;
      return {phase:'editing',seen,notice,draft:{base:draft?.base??action.saved,value:action.value,revision:draft?.revision??action.revision??0,
        ...action.meta===undefined?{}:{meta:action.meta}}};
    }
    case 'discard':return phase==='saving'||phase==='awaitingRevision'?state:{phase:'clean',seen};
    case 'submit':return phase==='editing'?{...state,phase:'saving'}:state;
    case 'saved':return phase==='saving'&&draft?{phase:'awaitingRevision',seen,sent:{value:draft.value,revision:action.revision,restarting:action.restarting}}:state;
    case 'refused':return {...state,phase:phase==='saving'?'editing':phase,notice:action.notice};
    case 'revisionArrived':{
      if(phase==='saving')return state;
      const {revision,saved}=action;
      if(state.sent)return revision>=state.sent.revision?{phase:'clean',seen:revision}:{...state,seen:revision};
      if(!draft||draft.revision===revision)return {...state,seen:revision};
      const paths=[],value=merge3(draft.base,draft.value,saved,paths);
      if(same(value,saved))return {phase:'clean',seen:revision};
      return {phase:'editing',seen:revision,draft:{...draft,base:saved,value,revision},
        notice:paths.length?{kind:'conflict',revision,paths}:{kind:'merged',revision}};
    }
  }
}

/** DOM/persistence adapter for the upstream reducer. Scope invalidation is not a business draft phase. */
export function createDraft(key,initialSaved,initialRevision,storage){
  let saved=copy(initialSaved),version=initialRevision,detached=false,state={phase:'clean'};
  const store=()=>storage??globalThis.sessionStorage;
  try{const value=JSON.parse(store().getItem(key)??'null');
    if(value&&'base'in value&&'value'in value&&Number.isInteger(value.revision))state={phase:'editing',draft:value,notice:{kind:'restored'}};
  }catch{/* An unreadable draft is ignored; the host remains authoritative. */}
  state=draftReducer(state,{type:'revisionArrived',saved,revision:version});
  function persist(){
    try{if(state.draft)store().setItem(key,JSON.stringify(state.draft));else store().removeItem(key);}
    catch(error){state=draftReducer(state,{type:'refused',notice:{kind:'unstored',error:String(error.message??error)}});}
  }
  function observed(arrived=false){if(!detached&&state.phase!=='saving'&&(arrived||version!==state.seen))state=draftReducer(state,{type:'revisionArrived',saved,revision:version});}
  function dispatch(action){if(detached)return;state=draftReducer(state,action);observed();persist();}
  return {
    get state(){return {...state,saved,value:state.sent?.value??state.draft?.value??saved,revision:state.draft?.revision??version,
      dirty:state.draft!==undefined,busy:state.phase==='saving'||state.phase==='awaitingRevision',detached,
      conflicts:state.notice?.kind==='conflict'?state.notice.paths:[],meta:state.draft?.meta};},
    receive(value,next){if(detached||next<version)return false;saved=copy(value);version=next;observed(true);persist();return true;},
    edit(value,meta){dispatch({type:'edit',value:copy(value),meta,saved,revision:version});},
    begin(){if(detached||state.phase!=='editing'||!state.draft)return;
      const sent={value:copy(state.draft.value),revision:state.draft.revision};dispatch({type:'submit'});return sent;},
    saved(next,restarting=false){dispatch({type:'saved',revision:next,restarting});},
    refused(notice){dispatch({type:'refused',notice});},
    fail(error){dispatch({type:'refused',notice:{kind:'failed',error}});},
    discard(){dispatch({type:'discard'});},
    detach(){detached=true;persist();}
  };
}
