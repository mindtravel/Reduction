import { cardWriteSucceeded } from './card-write-contract.js';

export const CARD_DRAFT_PREFIX = 'reduction.card.draft.id:';
export const editorBase = snapshot => ({text:snapshot.content,path:snapshot.path,revision:snapshot.revision,scope:snapshot.scope});
export const normalizedCardName = value => value.trim().replace(/\s*\/\s*/g,'/');

/**
 * Owns a single frontend editing session. It knows fields, revisions, drafts and receipts,
 * but never reads DOM, chooses a merge, or writes a card outside the host protocol.
 */
export class CardEditorSession {
  constructor({storage,writes,decodeDraft=JSON.parse,settle=()=>{},observe=()=>{}}) {
    Object.assign(this,{storage,writes,decodeDraft,settle,observe});
    this.base={text:'',path:''};this.rejected=undefined;this.undoStack=[];this.current=null;this.state='Draft';
  }
  event(event,state) { this.state=state;this.observe({event,state}); }
  get key() { return CARD_DRAFT_PREFIX+this.id; }
  pending() { return this.writes.pending(this.key); }
  open({id,base,fields,containsDraft=(saved,draft)=>saved===draft}) {
    this.id=id;this.creating=!id;this.base=base;this.current={...fields};this.rejected=undefined;this.undoStack=[];
    this.state='Draft';
    const stored=this.storage().getItem(this.key),pending=this.pending();
    if(!stored && !pending)return {restored:false,pending:null};
    const draft=stored?this.decodeDraft(stored):{original:base,name:pending.path||base.path,text:pending.content};
    this.rejected=draft.rejected;
    const sameCard=draft.original.scope===base.scope && draft.name===base.path;
    if(!pending && !this.rejected && sameCard && containsDraft(base.text,draft.text)){
      this.storage().removeItem(this.key);return {restored:false,draft,pending:null};
    }
    this.base=!draft.original.revision && draft.original.text===base.text && draft.original.path===base.path
      ?base:draft.original;
    this.current={name:draft.name,text:draft.text,stagedAttachments:draft.stagedAttachments};
    this.event(pending?'CE08':'CE11',pending?'Pending':'Draft');
    return {restored:true,draft,pending};
  }
  rebase(base) { this.base=base;this.rejected=undefined; }
  applyMerge({snapshot, fields}) {
    // A title still showing the old path was never typed by the user: it follows the outside
    // rename instead of reading as an intent to rename the card back.
    const name=normalizedCardName(fields.name)===this.base.path?snapshot.path:fields.name;
    this.base=editorBase(snapshot);
    this.rejected=undefined;
    this.current={...fields,name};
    const dirty=fields.text!==this.base.text || normalizedCardName(name)!==this.base.path;
    if (dirty) this.persist(this.current, undefined);
    else this.discardDraft();
    return {dirty,name};
  }
  rememberMergeConflict(fields) {
    this.rejected=undefined;
    this.current={...fields};
    try { this.persist(this.current, undefined); }
    catch { return {status:'storage_error'}; }
    return {status:'draft'};
  }
  markConflict(fields,status='version_conflict') {
    this.rejected=status;this.current={...fields};
    try { this.persist(this.current,status); }
    catch { return {status:'storage_error'}; }
    return {status:'conflict'};
  }
  resetUndo(fields) { this.current={...fields};this.undoStack.length=0; }
  takeUndo() { return this.undoStack.pop(); }
  retainedTexts(text=this.current?.text) { return [text,...this.undoStack.map(item=>item.text)]; }
  persist(fields,rejected=this.rejected,key=this.key,base=this.base) {
    this.storage().setItem(key,JSON.stringify({...fields,original:base,...(rejected?{rejected}:{})}));
  }
  record(fields,remember=true,{undo=false}={}) {
    const rejected=this.rejected==='version_conflict'?this.rejected:undefined;
    this.rejected=rejected;
    if(remember && this.current){this.undoStack.push(this.current);if(this.undoStack.length>100)this.undoStack.shift();}
    this.current={...fields};
    const pending=this.pending();
    try { this.persist(this.current,rejected); }
    catch { this.event(pending?'CE15':'CE06','StorageBlocked');return {status:'storage_error'}; }
    if(pending)this.event('CE09','Pending');
    else if(undo)this.event('CE12','Draft');
    else this.state='Draft';
    return {status:'draft',pending};
  }
  refresh({snapshot,content,path,fields,containsDraft=(saved,draft)=>saved===draft}) {
    if(this.pending())return {pending:true};
    const dirty=this.hasUnsaved(fields);
    const included=!this.rejected && dirty && fields.name===path && typeof content==='string' &&
      containsDraft(content,fields.text);
    if(typeof content!=='string'||(dirty&&!included))return {accepted:false};
    const bodyChanged=content!==this.base.text;
    if(included)this.discardDraft();
    this.rebase(snapshot?editorBase(snapshot):{text:content,path});
    return {accepted:true,bodyChanged,draftIncluded:included};
  }
  hasUnsaved(fields) {
    return fields.text!==this.base.text || normalizedCardName(fields.name)!==this.base.path ||
      Boolean(this.storage().getItem(this.key)||this.pending());
  }
  discardDraft() { this.storage().removeItem(this.key); }
  stopRetry(fields) {
    const request=this.pending();
    this.persist(fields,'scope_changed');
    this.rejected='scope_changed';this.current={...fields};
    this.writes.forget(this.key,request);
  }
  save(fields,{retry=false}={}) {
    this.current={...fields};
    const key=this.key,pending=this.pending(),creating=this.creating;
    const name=normalizedCardName(fields.name),text=fields.text;
    if(pending && retry!==true)return {status:'pending',request:pending};
    if(!pending){
      try {
        if(!name || !this.storage().getItem(key) || this.rejected)return {status:'unchanged'};
        this.persist(fields);
      } catch { this.event('CE06','StorageBlocked');return {status:'storage_error'}; }
    }
    if(!pending&&!creating&&!this.base.revision)return {status:'version_conflict'};
    const input=creating?{action:'create',path:name,content:text}:
      {action:'save',cardId:this.id,revision:this.base.revision,content:text};
    let submitted=false;
    const result=this.writes.run(key,input,this.base.scope,()=>{
      submitted=true;this.event(pending?'CE04':'CE01','Waiting');
    });
    const {status,request}=result;
    if(status==='unavailable')return result;
    if(status==='pending'){if(submitted)this.event('CE03','Pending');return result;}
    if(status==='storage_error'){this.event(pending?'CE15':'CE06','StorageBlocked');return result;}
    if(status==='scope_changed'){
      this.event(submitted?'CE14':pending?'CE13':'CE07','ScopeBlocked');
      return result;
    }
    if(!cardWriteSucceeded(creating?'create':'save',status)){
      if(request){
        try {this.persist(fields,status);this.writes.forget(key,request);}
        catch {this.state='StorageBlocked';return {...result,status:'storage_error'};}
        this.rejected=status;
      }
      this.event('CE05','Conflict');
      return result;
    }
    if(typeof result.revision!=='string'||!result.revision){
      if(request){
        try {this.persist(fields,'invalid');this.writes.forget(key,request);}
        catch {this.state='StorageBlocked';return {...result,status:'storage_error'};}
        this.rejected='invalid';
      }
      this.event('CE05','Conflict');
      return {...result,status:'invalid'};
    }
    const id=result.cardId;
    const savedPath=result.path??this.base.path;
    const latest=this.current;
    const laterEdit=text!==request.content ||
      Boolean(latest&&latest.text!==fields.text);
    const namePending=!creating && normalizedCardName(name)!==savedPath;
    const retainDraft=laterEdit||namePending;
    const retained=retainDraft&&latest?latest:fields;
    const previousPath=this.base.path;
    const base={text:request.content,path:savedPath,revision:result.revision,scope:request.scope};
    try {
      if(retainDraft)this.persist(retained,undefined,CARD_DRAFT_PREFIX+id,base);
      else this.storage().removeItem(CARD_DRAFT_PREFIX+id);
      this.settle(this.retainedTexts(retained.text),result.attachmentIds,request.scope);
      if(id!==this.id)this.storage().removeItem(key);
      // Consume only after the current draft/baseline has been preserved.
      this.writes.forget(key,request);
    } catch {this.state='StorageBlocked';return {...result,status:'storage_error',receiptApplied:false};}
    this.base=base;this.rejected=undefined;
    this.id=id;this.creating=false;
    if(!retainDraft)this.current={...fields,name:base.path,text:base.text};
    this.event(retainDraft?'CE10':'CE02',retainDraft?'Draft':'Saved');
    return {...result,applied:true,base,fields:this.current,retainDraft,laterEdit,namePending,
      reopen:creating||savedPath!==previousPath};
  }
  applyRename({path,revision}) {
    if(!this.base)return;
    this.base={...this.base,path,...(revision?{revision}:{})};
    this.rejected=undefined;
    if(this.current)this.current={...this.current,name:path};
    try { this.discardDraft(); } catch {}
  }
}
