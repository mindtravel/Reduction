import { parseCardWriteReceipt } from './card-write-contract.js';

const PREFIX = 'reduction.card.write:';
const scopePattern = /^[0-9a-f]{64}$/;

/** Persisted operation identity and retry policy, independent of browser and native transport. */
export class CardWriteQueue {
  constructor({storage, scope, submit, newId = () => crypto.randomUUID()}) {
    Object.assign(this,{storage, scope, submit, newId});
  }
  currentScope() {
    try { const value=this.scope(); return typeof value==='string' && scopePattern.test(value) ? value : undefined; }
    catch { return undefined; }
  }
  pending(key) {
    try { const raw=this.storage().getItem(PREFIX+key); return raw ? JSON.parse(raw) : null; }
    catch { return null; }
  }
  lifecycle() {
    const pending=[], store=this.storage();
    for(let index=0;index<store.length;index++){
      const storedKey=store.key(index);
      if(!storedKey?.startsWith(PREFIX+'lifecycle:'))continue;
      const key=storedKey.slice(PREFIX.length), request=this.pending(key);
      if(request)pending.push({key,request});
    }
    return pending;
  }
  pendingKeys() {
    const keys=[], store=this.storage();
    for(let index=0;index<store.length;index++){
      const storedKey=store.key(index);
      if(!storedKey?.startsWith(PREFIX))continue;
      const key=storedKey.slice(PREFIX.length);
      if(this.pending(key))keys.push(key);
    }
    return keys;
  }
  run(key,input,expectedScope,onSubmitted=()=>{}) {
    const store=this.storage(), storageKey=PREFIX+key;
    let request,serialized;
    try {
      serialized=store.getItem(storageKey);
      request=serialized?JSON.parse(serialized):null;
      if(serialized && (!request?.operationId || !request.scope))return {status:'storage_error'};
    } catch { return {status:'storage_error'}; }
    try {
      const scope=this.currentScope();
      if(!scope)return {status:request?'pending':'unavailable',request};
      if((request?.scope || expectedScope) && (request?.scope || expectedScope)!==scope)
        return {status:'scope_changed',request};
      if(!request){
        if(!input)return {status:'not_found'};
        request={...input,scope,operationId:this.newId()};
        serialized=JSON.stringify(request);
        try { store.setItem(storageKey,serialized); } catch { return {status:'storage_error'}; }
      }
      onSubmitted(request);
      const result=parseCardWriteReceipt(this.submit(serialized),request.action);
      if(result===null)return {status:'pending',request};
      return {...result,request};
    } catch { return {status:request?'pending':'unavailable',request}; }
  }
  forget(key,request) {
    if(request && this.pending(key)?.operationId===request.operationId)this.storage().removeItem(PREFIX+key);
  }
}
