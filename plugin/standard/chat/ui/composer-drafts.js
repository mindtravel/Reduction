import { sha256Text } from './draft-digest.js';

// Business state and pending metadata commit atomically. Historical draft keys are read explicitly and left intact.
const storageKey = 'reduction.chatComposer.v2';
const previousKey = 'reduction.chatComposer.v1';
const legacyKey = 'reduction.chatDraft';
const identity = () => globalThis.crypto?.randomUUID?.() || 'draft-' + Date.now() + '-' + Math.random().toString(16).slice(2);
const payloadText = payload => JSON.stringify({draft:payload.draft,selected:payload.selected,copies:payload.copies});
const receiptFields = new Set(['eventId','event','draftId','revision','pageInstanceId','source','sha256','digestScope','length','persisted','atUtc','operation','reason']);
function deliverable(value) {
  return value && typeof value === 'object' && !Array.isArray(value) && Object.keys(value).every(key=>receiptFields.has(key)) &&
    ['eventId','draftId','revision','pageInstanceId','source','atUtc'].every(key=>typeof value[key]==='string'&&value[key]) &&
    value.event === 'saved' && value.persisted === true && value.digestScope === 'business_payload' &&
    /^[a-f0-9]{64}$/.test(value.sha256) && Number.isSafeInteger(value.length) && value.length>=0;
}
function versioned(raw) {
  const value=JSON.parse(raw);
  if(value?.schemaVersion!==2 || !value.payload || typeof value.payload.draft!=='string' ||
      !(value.payload.selected===null || typeof value.payload.selected==='string') || !Array.isArray(value.payload.copies) ||
      !value.diagnostic || typeof value.diagnostic.draftId!=='string' || typeof value.diagnostic.revision!=='string' ||
      !Array.isArray(value.diagnostic.pending)) throw Object.assign(Error('Unsupported or unreadable draft container'),{name:'DraftContainerInvalid'});
  return value;
}

export class ComposerDrafts {
  constructor(storage, observe = () => false, pageInstanceId = identity(), options = {}) {
    this.storage=storage; this.pageInstanceId=pageInstanceId;
    this.recover=options.recover===true; this.defer=options.defer===true;
    this.observe=observation=>{try{return Promise.resolve(observe(observation)).catch(()=>false);}catch{return Promise.resolve(false);}};
    this.history=[]; this.selected=null; this.copies=new Map(); this.draft=''; this.generation=0;
    this.draftId=identity(); this.revision=identity(); this.pending=[]; this.confirmed=new Map(); this.pumping=null;
    this.flushTimer=null; this.saveTimer=null; this.dirty=false; this.warning=''; this.digestText=null; this.digestValue='';
    let source='empty_local_storage';
    try {
      const current=storage.getItem(storageKey);
      if(current!==null) {
        const saved=versioned(current);
        this.restoreSaved(saved.payload);
        this.draftId=saved.diagnostic.draftId; this.revision=saved.diagnostic.revision;
        this.pending=saved.diagnostic.pending;
        source='local_storage';
      } else {
        const previous=storage.getItem(previousKey),legacy=storage.getItem(legacyKey);
        this.draft=legacy??'';
        source=legacy===null?'empty_local_storage':'legacy_local_storage';
        if(previous!==null) {
          let saved; try{saved=JSON.parse(previous);}catch{}
          if(saved && typeof saved.draft==='string') { this.restoreSaved(saved); source='previous_local_storage'; }
          else this.observe(this.metadata('failed',this.revision,this.payload(),'previous_local_storage',{operation:'restore',reason:'invalid_saved_draft'}));
        }
      }
    } catch(error) {
      this.observe(this.metadata('failed',this.revision,this.payload(),source,{operation:'restore',reason:error.name||'storage_unavailable'}));
      if(!this.recover) throw error;
      this.warning='草稿损坏或暂不可读，已打开空草稿并保留原文件';
    }
    this.flushDiagnostics();
    this.observe(this.metadata('restored',this.revision,this.payload(),source));
  }

  restoreSaved(saved) {
    this.draft=saved.draft;
    this.selected=typeof saved.selected==='string'?saved.selected:null;
    for(const pair of Array.isArray(saved.copies)?saved.copies:[]) if(Array.isArray(pair)&&typeof pair[0]==='string'&&typeof pair[1]==='string') this.copies.set(pair[0],pair[1]);
  }
  payload() { return {draft:this.draft,selected:this.selected,copies:[...this.copies]}; }
  metadata(event,revision,payload,source='local_storage',extra={}) {
    const text=payloadText(payload);
    if(text!==this.digestText){this.digestText=text;this.digestValue=sha256Text(text);}
    return {eventId:identity(),event,draftId:this.draftId,revision,pageInstanceId:this.pageInstanceId,source,
      sha256:this.digestValue,digestScope:'business_payload',length:text.length,persisted:event!=='failed',
      atUtc:new Date().toISOString(),...extra};
  }

  save() {
    if(this.saveTimer!==null){clearTimeout(this.saveTimer);this.saveTimer=null;}
    this.dirty=false;
    const revision=identity(),payload=this.payload();
    try {
      const current=this.storage.getItem(storageKey);
      const persisted=current===null?[]:versioned(current).diagnostic.pending;
      const combined=[],seen=new Set();
      for(const receipt of [...persisted,...this.pending]) {
        if(receipt?.draftId===this.draftId && receipt?.event==='saved') continue;
        const fingerprint=JSON.stringify(receipt),key=String(receipt?.eventId)+'/'+fingerprint;
        if(seen.has(key) || this.confirmed.get(receipt?.eventId)===fingerprint) continue;
        seen.add(key);combined.push(receipt);
      }
      const receipt=this.metadata('saved',revision,payload);
      const pending=[...combined,receipt];
      const encoded=JSON.stringify({schemaVersion:2,payload,diagnostic:{draftId:this.draftId,revision,pending}});
      this.storage.setItem(storageKey,encoded);
      if(this.storage.getItem(storageKey)!==encoded) throw Object.assign(Error('Draft storage readback did not match'),{name:'DraftReadbackMismatch'});
      this.revision=revision; this.pending=pending;
      if(this.defer) this.scheduleFlush(1500); else this.flushDiagnostics();
    } catch(error) {
      this.observe(this.metadata('failed',revision,payload,'local_storage',{operation:'save',reason:error.name||'storage_unavailable'}));
      throw error;
    }
  }

  requestSave() {
    if(!this.defer){this.save();return;}
    this.dirty=true;
    if(this.flushTimer!==null){clearTimeout(this.flushTimer);this.flushTimer=null;}
    if(this.saveTimer!==null)clearTimeout(this.saveTimer);
    this.saveTimer=setTimeout(()=>{this.saveTimer=null;this.flushSave();},350);
    this.saveTimer?.unref?.();
  }

  flushSave() {
    if(this.saveTimer!==null){clearTimeout(this.saveTimer);this.saveTimer=null;}
    if(!this.dirty)return;
    this.dirty=false;
    try{this.save();}catch(_){}
  }

  persistNow() {
    if(this.saveTimer!==null){clearTimeout(this.saveTimer);this.saveTimer=null;}
    this.dirty=false;
    return this.save();
  }

  scheduleFlush(delay=1500) {
    if(this.flushTimer!==null)clearTimeout(this.flushTimer);
    this.flushTimer=setTimeout(()=>{this.flushTimer=null;this.flushDiagnostics();},delay);
    this.flushTimer?.unref?.();
    return this.flushTimer;
  }

  flushNow() {
    if(this.dirty){try{this.persistNow();}catch(_){}}
    if(this.flushTimer!==null){clearTimeout(this.flushTimer);this.flushTimer=null;}
    return this.flushDiagnostics();
  }

  // Never rewrite business payload asynchronously to remove an acknowledgement. Compact confirmed metadata on the next atomic save.
  flushDiagnostics() {
    if(this.pumping)return this.pumping;
    if(!this.pending.some(item=>deliverable(item)&&this.confirmed.get(item.eventId)!==JSON.stringify(item)))return Promise.resolve();
    this.pumping=(async()=>{
      while(true) {
        const receipt=this.pending.find(item=>deliverable(item)&&this.confirmed.get(item.eventId)!==JSON.stringify(item));
        if(!receipt)return;
        const fingerprint=JSON.stringify(receipt);
        if(await this.observe({...receipt})!==true)return;
        this.confirmed.set(receipt.eventId,fingerprint);
      }
    })().finally(()=>{this.pumping=null;});
    return this.pumping;
  }

  setHistory(messages) {
    this.history=messages.filter(message=>message.role==='user');
    const ids=new Set(this.history.map(message=>message.id));
    let changed=false;
    for(const id of this.copies.keys())if(!ids.has(id)){this.copies.delete(id);changed=true;}
    if(this.selected!==null&&!ids.has(this.selected)){this.selected=null;changed=true;}
    if(changed){this.generation++;this.save();}
  }
  get text() {
    if(this.selected===null)return this.draft;
    return this.copies.get(this.selected)??this.history.find(message=>message.id===this.selected).content;
  }
  edit(value) {
    this.generation++;
    if(this.selected===null)this.draft=value;
    else if(value===this.history.find(message=>message.id===this.selected).content)this.copies.delete(this.selected);
    else this.copies.set(this.selected,value);
    this.requestSave();
  }
  move(direction) {
    const index=this.selected===null?this.history.length:this.history.findIndex(message=>message.id===this.selected);
    if(!this.history.length||(direction==='down'&&this.selected===null))return false;
    const next=direction==='up'?Math.max(0,index-1):index+1;
    this.selected=this.history[next]?.id??null;
    this.generation++;
    this.save();return true;
  }
  take() {
    const snapshot={text:this.text,selected:this.selected};
    if(this.selected!==null)this.copies.delete(this.selected);
    this.selected=null;this.draft='';
    this.generation++;
    snapshot.generation=this.generation;
    if(this.defer){try{this.persistNow();}catch(_){}} else this.save();
    return snapshot;
  }
  matches(snapshot) { return this.generation===snapshot.generation; }
  restore(snapshot) {
    const selected=snapshot.selected!==null&&this.history.some(message=>message.id===snapshot.selected)?snapshot.selected:null;
    if(selected!==null){
      this.selected=selected;
      const original=this.history.find(message=>message.id===selected).content;
      if(snapshot.text===original)this.copies.delete(selected);
      else this.copies.set(selected,snapshot.text);
    } else {
      this.selected=null;this.draft=snapshot.text;
    }
    this.generation++;
    if(this.defer){try{this.persistNow();}catch(_){}} else this.save();
  }
}
