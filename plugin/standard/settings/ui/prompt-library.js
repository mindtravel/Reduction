import { MODEL_PROFILES } from '../../core/settings-defaults.js';

const version = document.getElementById('promptVersion');
const text = document.getElementById('promptText');
const profile = document.getElementById('assistantProfile');
const model = document.getElementById('assistantModel');
let draft;

function currentModel() {
  return MODEL_PROFILES[profile.value]?.model ?? model.value.trim();
}

function active() {
  return draft.versions.find(v => v.id === draft.assistantId);
}

function show() {
  const chosen = active();
  version.replaceChildren(new Option('无补充提示词', ''));
  for (const [i, v] of draft.versions.entries()) {
    version.add(new Option(v.model ? `v${i + 1} · ${v.model}` : `v${i + 1}`, v.id));
  }
  version.value = draft.assistantId;
  text.value = chosen?.text || '';
}

function capture() {
  const previous = active();
  if (text.value !== (previous?.text || '')) {
    const entry = { id: crypto.randomUUID(), model: currentModel(), text: text.value };
    draft.versions.push(entry);
    draft.assistantId = entry.id;
  }
}

export function openPromptLibrary(library) {
  draft = JSON.parse(JSON.stringify(library));
  show();
}

export function promptLibraryValue() {
  capture();
  return draft;
}

version.addEventListener('change', () => {
  const id = version.value;
  capture();
  draft.assistantId = id;
  show();
});
