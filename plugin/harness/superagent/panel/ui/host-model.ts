type ModelDefault={provider:string;model:string;reasoningEffort?:string};
/** Native roles have independent credentials/defaults; this is display selection, not a model allowlist. */
export function roleDefault(value:unknown,role:'orchestrator'|'worker'):ModelDefault|null{
 if(!value||typeof value!=='object')return null;
 const defaults=value as Record<string,unknown>;
 const chosen=Object.hasOwn(defaults,'orchestrator')||Object.hasOwn(defaults,'worker')?defaults[role]:value;
 if(!chosen||typeof chosen!=='object')return null;
 const model=chosen as ModelDefault;return typeof model.provider==='string'&&typeof model.model==='string'?model:null;
}
