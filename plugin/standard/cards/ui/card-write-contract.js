// Generated from card-write-contract.json by dev/build/generate-card-write-contract.mjs.
export const cardWriteSchema = Object.freeze({
  "schema": 2,
  "results": {
    "created": {
      "kind": "success",
      "actions": [
        "create"
      ]
    },
    "saved": {
      "kind": "success",
      "actions": [
        "save"
      ]
    },
    "renamed": {
      "kind": "success",
      "actions": [
        "rename"
      ]
    },
    "moved": {
      "kind": "success",
      "actions": [
        "move"
      ]
    },
    "deleted": {
      "kind": "success",
      "actions": [
        "delete"
      ]
    },
    "restored": {
      "kind": "success",
      "actions": [
        "restore"
      ]
    },
    "version_conflict": {
      "kind": "rejected"
    },
    "path_conflict": {
      "kind": "rejected"
    },
    "scope_changed": {
      "kind": "scope"
    },
    "operation_conflict": {
      "kind": "rejected"
    },
    "not_found": {
      "kind": "rejected"
    },
    "invalid": {
      "kind": "rejected"
    },
    "limit": {
      "kind": "rejected"
    },
    "forbidden": {
      "kind": "rejected"
    }
  },
  "parse": {
    "syntax": "json",
    "topLevel": "object",
    "duplicateFields": "last",
    "invalid": "unconfirmed"
  },
  "discriminator": "status",
  "actions": [
    "create",
    "save",
    "move",
    "delete",
    "restore",
    "rename"
  ],
  "additionalProperties": true,
  "fields": {
    "status": {
      "type": "string",
      "required": true
    },
    "cardId": {
      "type": "string",
      "requiredForKinds": [
        "success"
      ]
    },
    "path": {
      "type": "string"
    },
    "revision": {
      "type": "string"
    },
    "attachmentIds": {
      "type": "array",
      "items": "string"
    },
    "trashId": {
      "type": "string"
    }
  }
});

export const cardWriteContract = cardWriteSchema.results;
export const cardWritePolicy = status => Object.hasOwn(cardWriteContract,status) ? cardWriteContract[status] : undefined;
export const cardWriteSucceeded = (action,status) => cardWritePolicy(status)?.kind === 'success' && cardWritePolicy(status).actions.includes(action);

export function validateCardWriteReceipt(value, action) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
  if (action != null && (typeof action !== 'string' || !cardWriteSchema.actions.includes(action))) return false;
  for (const [name,field] of Object.entries(cardWriteSchema.fields)) {
    if (!Object.hasOwn(value,name)) { if(field.required)return false; continue; }
    const data=value[name];
    if (data===null && field.nullable) continue;
    if (field.type==='string' ? typeof data!=='string' :
        !Array.isArray(data) || data.some(item=>typeof item!==field.items)) return false;
  }
  if (!cardWriteSchema.additionalProperties &&
      Object.keys(value).some(name=>!Object.hasOwn(cardWriteSchema.fields,name))) return false;
  const policy=cardWritePolicy(value[cardWriteSchema.discriminator]);
  if (!policy || action != null && policy.actions && !policy.actions.includes(action)) return false;
  for (const [name,field] of Object.entries(cardWriteSchema.fields))
    if (field.requiredForKinds?.includes(policy.kind) && !Object.hasOwn(value,name)) return false;
  return true;
}
export function classifyCardWriteReceipt(value, action) {
  return validateCardWriteReceipt(value,action) ? cardWritePolicy(value[cardWriteSchema.discriminator]).kind : cardWriteSchema.parse.invalid;
}
export function parseCardWriteReceipt(raw, action) {
  if (typeof raw!=='string') return null;
  try { const value=JSON.parse(raw); return validateCardWriteReceipt(value,action) ? value : null; }
  catch { return null; }
}
