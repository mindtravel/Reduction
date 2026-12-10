import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { runInNewContext } from 'node:vm';
import { skinAssets } from '../../../build/build-skins.mjs';

function generated(assets) {
  const script = {};
  runInNewContext(assets['js/core/skin-catalog.js'], script);
  assert.equal(JSON.stringify(script.ReductionSkinCatalog) + '\n', assets['skin-catalog.json']);
  return script;
}

const catalog = assets => generated(assets).ReductionSkinCatalog;
const validControls = JSON.parse(readFileSync(new URL('../../../../plugin/skin/black_minimal/skin.json', import.meta.url),'utf8')).controls;
const webAssets = process.env.REDUCTION_WEB_ASSETS ? resolve(process.env.REDUCTION_WEB_ASSETS) :
  fileURLToPath(new URL('../../../../build/generated/webAssets/', import.meta.url));

test('both channels install the three kept skins and map identifiers saved before the rename', () => {
  for (const channel of ['internal', 'release']) {
    const { skins, fallback, renamed } = catalog(skinAssets(undefined, channel));
    assert.equal(fallback, 'handwritten_letter');
    assert.deepEqual(Array.from(skins, skin => skin.zh), ['白色主题', '黑色主题', '手写信笺']);
    assert.deepEqual({...renamed}, { classic: 'black_minimal', minimal: 'white_minimal', 'letter-paper': 'handwritten_letter' });
    for (const id of Object.values(renamed)) assert.ok(skins.some(skin => skin.id === id), id);
  }
});

test('release assets contain Letter Paper, White Theme and Black Theme', () => {
  const assets = skinAssets(undefined, 'release');
  const { fallback, skins } = catalog(assets);
  assert.equal(fallback, 'handwritten_letter');
  const ids = Array.from(skins, skin => skin.id);
  assert.deepEqual(ids.sort(), ['black_minimal', 'handwritten_letter', 'white_minimal']);
  assert.ok(assets['skins/handwritten_letter/letter-hand.woff2'].length > 0);
  const pet = id => skins.find(skin => skin.id === id).pet;
  assert.equal(pet('handwritten_letter').shape, 'paper');
  assert.equal(pet('white_minimal').surface, '#FFFFFF');
  assert.equal(pet('white_minimal').ink, '#000000');
  assert.equal(pet('black_minimal').surface, '#0e0e0e');
  assert.equal(pet('black_minimal').ink, '#f2f2f2');
  const geometry = readFileSync(new URL('../../../../platform/android/resources/android/values/pet_paper_geometry.xml', import.meta.url), 'utf8');
  const outline = geometry.match(/name="pet_paper_outline"[^>]*>([^<]+)/)[1];
  assert.ok(assets['skin-logos/handwritten_letter.svg'].includes(`d="${outline}"`));
  assert.deepEqual(Object.keys(assets).filter(path => path.startsWith('skin-logos/')), ['skin-logos/handwritten_letter.svg']);
  for (const id of ids) {
    const css = readFileSync(new URL('../../../../plugin/skin/'+id+'/skin.css',import.meta.url),'utf8').trimEnd();
    assert.ok(assets['css/skins.css'].includes(css));
    assert.ok(assets['css/skins.css'].includes('html[data-skin="'+id+'"] {\n  --field-surface:'));
  }
  for (const path of Object.keys(assets).filter(path => path.startsWith('skins/'))) {
    assert.ok(ids.includes(path.split('/')[1]), path);
  }
});

test('shared application and field styles do not depend on any skin ID', () => {
  for (const file of ['app.css', 'text-field.css']) {
    const css = readFileSync(join(webAssets, 'css', file), 'utf8');
    assert.doesNotMatch(css, /\[\s*data-skin\s*=/, file);
  }
});

test('the single divider form is declared once and no skin reintroduces doubled or curved rules', () => {
  const app = readFileSync(join(webAssets, 'css', 'app.css'), 'utf8');
  for (const token of ['--divider-weight: 1px', '--divider-color: var(--border)', '--divider-slant: 0.4deg'])
    assert.equal(app.split(token).length, 2, 'shared divider token must be declared exactly once: ' + token);
  for (const id of ['handwritten_letter', 'white_minimal', 'black_minimal']) {
    const css = readFileSync(new URL('../../../../plugin/skin/' + id + '/skin.css', import.meta.url), 'utf8');
    assert.doesNotMatch(css, /border[^;]*\bdouble\b/, id + ' must not draw a doubled divider');
  }
  const letter = readFileSync(new URL('../../../../plugin/skin/handwritten_letter/skin.css', import.meta.url), 'utf8');
  assert.doesNotMatch(letter, /\.directory-row\s*\{[^}]*border-bottom:\s*1px solid (?!transparent)/, 'the folder row divider must not use a rounded border again');
  assert.match(letter, /--letter-writing:[^;]*var\(--divider-slant\)/, 'the writing margin uses the shared slant');
});

test('an additional package needs only its directory, manifest, stylesheet and resources', context => {
  const source = mkdtempSync(join(tmpdir(), 'reduction-skin-catalog-'));
  context.after(() => rmSync(source, { recursive: true, force: true }));
  for (const id of ['black_minimal', 'handwritten_letter', 'white_minimal', 'study-sample', 'study-other', 'study-herbarium']) {
    const directory = join(source, id);
    mkdirSync(directory);
    const controls = id === 'study-sample' ? { ...validControls, surface: '#17262e', border: '#889999', muted: '#b6bdc2' } : validControls;
    writeFileSync(join(directory, 'skin.json'), JSON.stringify({ zh: '皮肤', en: 'Skin', themeColor: '#112233', controls }));
    writeFileSync(join(directory, 'skin.css'), `html[data-skin="${id}"] { color: #112233; }`);
  }
  const resources = join(source, 'study-sample', 'resources', 'icons');
  mkdirSync(resources, { recursive: true });
  writeFileSync(join(resources, 'example.txt'), 'asset');

  const styles = { 'study-sample': 'h1 { color: #AB23CD; }', 'study-herbarium': 'h1 { color: #F0138F; }' };
  for (const [id, css] of Object.entries(styles)) writeFileSync(join(source, id, 'card.css'), css);
  const assets = skinAssets(source);
  const custom = catalog(assets).skins.find(skin => skin.id === 'study-sample');
  assert.deepEqual(JSON.parse(JSON.stringify(custom.pet)), { surface: '#17262e', ink: '#f2f2f2', border: '#889999' });
  assert.deepEqual(Object.entries(generated(assets).ReductionCardSkinStyles), Object.entries(styles).sort(([a],[b]) => a < b ? -1 : 1));
  assert.equal(assets['css/skins.css'].includes(styles['study-sample']), false);
  assert.equal(assets['skin-catalog.json'].includes(styles['study-sample']), false);
  const release = skinAssets(source, 'release');
  assert.equal(catalog(release).skins.some(skin => skin.id === 'study-sample'), false);
  assert.deepEqual(Object.keys(generated(release).ReductionCardSkinStyles), []);
  assert.equal(assets['skins/study-sample/icons/example.txt'].toString(), 'asset');
  assert.match(assets['css/skins.css'], /html\[data-skin="study-sample"\]/);
});

function controlFixture(context) {
  const source = mkdtempSync(join(tmpdir(),'reduction-control-contract-'));
  context.after(()=>rmSync(source,{recursive:true,force:true}));
  for(const id of ['handwritten_letter','white_minimal','black_minimal']) {
    const folder=join(source,id);mkdirSync(folder);
    writeFileSync(join(folder,'skin.json'),JSON.stringify({zh:id,en:id,themeColor:'#112233',controls:validControls}));
    writeFileSync(join(folder,'skin.css'),'html[data-skin="'+id+'"] {}');
  }
  return source;
}

test('new skin packages cannot reintroduce textures, decorative edges or a different base radius', context => {
  const source = controlFixture(context), id = 'study-control-regression';
  const directory = join(source, id); mkdirSync(directory);
  const manifestPath = join(directory, 'skin.json');
  const valid = {zh:'Control contract', en:'Control contract', themeColor:'#112233',
    controls:{...validControls, texture:'none', borderWidth:1, borderStyle:'solid', radius:6}};
  writeFileSync(join(directory, 'skin.css'), 'html[data-skin="'+id+'"] {}');
  writeFileSync(manifestPath, JSON.stringify(valid));
  assert.ok(catalog(skinAssets(source)).skins.some(skin => skin.id === id), 'A new conforming skin remains installable');
  for(const radius of [[6],[6,6,6,6]]) {
    writeFileSync(manifestPath,JSON.stringify({...valid,controls:{...valid.controls,radius}}));
    assert.ok(catalog(skinAssets(source)).skins.some(skin=>skin.id===id),
      'Equivalent six-pixel corner declarations remain valid');
  }
  const invalidShapes = [
    ...['ruled','ribbon','grid','woven'].map(texture => ({texture})),
    {borderStyle:'double',borderWidth:3}, {borderStyle:'dashed'}, {borderStyle:'dotted'},
    {borderWidth:2}, {borderWidth:3},
    {radius:0}, {radius:8}, {radius:16}, {radius:[6,6,6,8]}
  ];
  for (const shape of invalidShapes) {
    writeFileSync(manifestPath, JSON.stringify({...valid, controls:{...valid.controls,...shape}}));
    assert.throws(() => skinAssets(source), /Invalid control tokens for study-control-regression/,
      'New skin must reject '+JSON.stringify(shape));
  }
  writeFileSync(manifestPath, JSON.stringify(valid));
  assert.ok(catalog(skinAssets(source)).skins.some(skin => skin.id === id));
});

test('pet illustrations must come from the same skin package', context => {
  const source = controlFixture(context);
  const directory = join(source, 'handwritten_letter');
  const path = join(directory, 'skin.json');
  const manifest = JSON.parse(readFileSync(path, 'utf8'));
  for (const illustration of ['../black_minimal/same.webp', 'missing.webp', 'https://example.com/pet.webp']) {
    writeFileSync(path, JSON.stringify({ ...manifest, pet: { shape: 'paper', illustration } }));
    assert.throws(() => skinAssets(source, 'release'), /Invalid pet illustration for handwritten_letter/);
  }
});

test('every installed skin explicitly supplies the same validated semantic field tokens',()=>{
  const assets=skinAssets();
  const declared=[...new Set([...assets['css/skins.css'].matchAll(/(--field-[a-z-]+):/g)].map(match=>match[1]))].sort();
  assert.deepEqual(Array.from(generated(assets).ReductionFieldTokens).sort(),declared);
  for(const {id} of catalog(assets).skins) {
    const manifest=JSON.parse(readFileSync(new URL('../../../../plugin/skin/'+id+'/skin.json',import.meta.url),'utf8'));
    assert.deepEqual({texture:manifest.controls.texture,borderWidth:manifest.controls.borderWidth,
      borderStyle:manifest.controls.borderStyle},
      {texture:'none',borderWidth:1,borderStyle:'solid'},id+' plain control shape');
    const radius=Array.isArray(manifest.controls.radius)?manifest.controls.radius:[manifest.controls.radius];
    assert([1,4].includes(radius.length)&&radius.every(value=>value===6),id+' all base corners remain six pixels');
    for(const field of ['surface','ink','border','focus','arrow','hover','muted','disabledSurface','disabledInk','disabledBorder','highlight','highlightInk'])
      assert.match(manifest.controls[field],/^#[0-9a-f]{6}$/i,id+' '+field);
    for(const token of ['surface','ink','border','focus','arrow','disabled-surface','disabled-ink','disabled-border','radius','texture'])
      assert.ok(assets['css/skins.css'].includes('--field-'+token+':'),id+' '+token);
  }
  const css=readFileSync(join(webAssets,'css','text-field.css'),'utf8');
  assert.match(css,/:where\(select\)/);
  assert.match(css,/appearance: none/);
  assert.match(css,/forced-colors: active/);
  assert.doesNotMatch(css,/--text-field-focus|#[0-9a-f]{3,8}\b/i);
});

test('incomplete, invalid and unreadable control palettes fail generation instead of inheriting browser white',context=>{
  const source=controlFixture(context);
  const manifestPath=join(source,'handwritten_letter','skin.json');
  const original=JSON.parse(readFileSync(manifestPath,'utf8'));
  for(const mutate of [
    value=>delete value.controls,
    value=>delete value.controls.arrow,
    value=>value.controls.ink='var(--missing-color)',
    value=>value.controls.surface='white; color:red',
    value=>value.controls.borderStyle='ridge',
    value=>value.controls.radius=-2,
    value=>value.controls.texture='url(external)',
    value=>value.controls.ink=value.controls.surface,
    value=>value.controls.highlightInk=value.controls.highlight,
    value=>value.controls.extra='#ffffff',
  ]) {
    const manifest=structuredClone(original);mutate(manifest);
    writeFileSync(manifestPath,JSON.stringify(manifest));
    assert.throws(()=>skinAssets(source,'release'),/Invalid control tokens for handwritten_letter/);
  }
  writeFileSync(manifestPath,JSON.stringify(original));
  writeFileSync(join(source,'handwritten_letter','skin.css'),'html[data-skin="handwritten_letter"] {--field-surface: white;}');
  assert.throws(()=>skinAssets(source,'release'),/Declare control tokens only in skin.json/);
});
