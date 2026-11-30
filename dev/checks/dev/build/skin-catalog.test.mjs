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
const validControls = JSON.parse(readFileSync(new URL('../../../../plugin/skin/classic/skin.json', import.meta.url),'utf8')).controls;
const webAssets = process.env.REDUCTION_WEB_ASSETS ? resolve(process.env.REDUCTION_WEB_ASSETS) :
  fileURLToPath(new URL('../../../../build/generated/webAssets/', import.meta.url));

test('the internal catalogue defaults to Letter Paper and excludes retired skins', () => {
  const assets = skinAssets();
  const { skins, fallback, retired } = catalog(assets);
  assert.equal(fallback, 'letter-paper');
  assert.equal(skins.find(skin => skin.id === fallback).zh, '手写信笺');
  assert.deepEqual(Array.from(retired), [
    'aurora', 'sea-salt',
    'study-cyanotype', 'study-herbarium', 'study-lacquer', 'study-letterpress',
    'study-phosphor', 'study-poster', 'study-radio', 'study-risograph'
  ]);
  for (const id of ['study-airmail', 'study-darkroom']) {
    assert.ok(skins.some(skin => skin.id === id));
  }
  const rivers = skins.find(skin => skin.id === 'study-rivers');
  assert.equal(rivers.pet.shape, 'paper');
  assert.equal(rivers.pet.illustration, 'skins/study-rivers/mountain-seal.webp');
  assert.ok(assets[rivers.pet.illustration].length > 0);
  assert.ok(assets['skin-logos/study-rivers.svg'].includes(assets[rivers.pet.illustration].toString('base64')));
  assert.ok(assets['css/skins.css'].includes('url("../skin-logos/study-rivers.svg")'));
  for (const id of retired) {
    assert.equal(skins.some(skin => skin.id === id), false);
    assert.equal(assets['css/skins.css'].includes(`data-skin="${id}"`), false);
    assert.equal(Object.keys(assets).some(path => path.startsWith(`skins/${id}/`)), false);
  }
});

test('release assets contain Letter Paper, White Theme and Black Theme', () => {
  const assets = skinAssets(undefined, 'release');
  const { fallback, skins } = catalog(assets);
  assert.equal(fallback, 'letter-paper');
  const ids = Array.from(skins, skin => skin.id);
  assert.deepEqual(ids.sort(), ['classic', 'letter-paper', 'minimal']);
  assert.ok(assets['skins/letter-paper/letter-hand.woff2'].length > 0);
  const pet = id => skins.find(skin => skin.id === id).pet;
  assert.equal(pet('letter-paper').shape, 'paper');
  assert.equal(pet('minimal').surface, '#FFFFFF');
  assert.equal(pet('minimal').ink, '#000000');
  assert.equal(pet('classic').surface, '#0e0e0e');
  assert.equal(pet('classic').ink, '#f2f2f2');
  const geometry = readFileSync(new URL('../../../../platform/android/resources/android/values/pet_paper_geometry.xml', import.meta.url), 'utf8');
  const outline = geometry.match(/name="pet_paper_outline"[^>]*>([^<]+)/)[1];
  assert.ok(assets['skin-logos/letter-paper.svg'].includes(`d="${outline}"`));
  assert.deepEqual(Object.keys(assets).filter(path => path.startsWith('skin-logos/')), ['skin-logos/letter-paper.svg']);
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

test('an additional package needs only its directory, manifest, stylesheet and resources', context => {
  const source = mkdtempSync(join(tmpdir(), 'reduction-skin-catalog-'));
  context.after(() => rmSync(source, { recursive: true, force: true }));
  for (const id of ['classic', 'letter-paper', 'minimal', 'study-sample', 'study-other', 'study-herbarium']) {
    const directory = join(source, id);
    mkdirSync(directory);
    const controls = id === 'study-sample' ? { ...validControls, surface: '#17262e', border: '#889999', muted: '#b6bdc2' } : validControls;
    writeFileSync(join(directory, 'skin.json'), JSON.stringify({ zh: '皮肤', en: 'Skin', themeColor: '#112233', controls }));
    writeFileSync(join(directory, 'skin.css'), `html[data-skin="${id}"] { color: #112233; }`);
  }
  const resources = join(source, 'study-sample', 'resources', 'icons');
  mkdirSync(resources, { recursive: true });
  writeFileSync(join(resources, 'example.txt'), 'asset');

  const shared = 'html[data-skin^="study-"] { color: #AABBCC; }';
  writeFileSync(join(source, 'studies.css'), shared);
  const styles = { 'study-sample': 'h1 { color: #AB23CD; }', 'study-herbarium': 'h1 { color: #F0138F; }' };
  for (const [id, css] of Object.entries(styles)) writeFileSync(join(source, id, 'card.css'), css);
  const assets = skinAssets(source);
  const custom = catalog(assets).skins.find(skin => skin.id === 'study-sample');
  assert.deepEqual(JSON.parse(JSON.stringify(custom.pet)), { surface: '#17262e', ink: '#f2f2f2', border: '#889999' });
  assert.deepEqual(Object.entries(generated(assets).ReductionCardSkinStyles), [['study-sample', styles['study-sample']]]);
  assert.equal(assets['css/skins.css'].includes(styles['study-sample']), false);
  assert.equal(assets['skin-catalog.json'].includes(styles['study-sample']), false);
  const release = skinAssets(source, 'release');
  assert.equal(catalog(release).skins.some(skin => skin.id === 'study-sample'), false);
  assert.deepEqual(Object.keys(generated(release).ReductionCardSkinStyles), []);
  assert.equal(assets['skins/study-sample/icons/example.txt'].toString(), 'asset');
  assert.match(assets['css/skins.css'], /html\[data-skin="study-sample"\]/);
  assert.ok(assets['css/skins.css'].startsWith(shared));
  assert.equal(assets['css/skins.css'].split(shared).length, 2);
  assert.equal(skinAssets(source, 'release')['css/skins.css'].includes(shared), false);
});

function controlFixture(context) {
  const source = mkdtempSync(join(tmpdir(),'reduction-control-contract-'));
  context.after(()=>rmSync(source,{recursive:true,force:true}));
  for(const id of ['letter-paper','minimal','classic']) {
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
  const directory = join(source, 'letter-paper');
  const path = join(directory, 'skin.json');
  const manifest = JSON.parse(readFileSync(path, 'utf8'));
  for (const illustration of ['../classic/same.webp', 'missing.webp', 'https://example.com/pet.webp']) {
    writeFileSync(path, JSON.stringify({ ...manifest, pet: { shape: 'paper', illustration } }));
    assert.throws(() => skinAssets(source, 'release'), /Invalid pet illustration for letter-paper/);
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
  const manifestPath=join(source,'letter-paper','skin.json');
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
    assert.throws(()=>skinAssets(source,'release'),/Invalid control tokens for letter-paper/);
  }
  writeFileSync(manifestPath,JSON.stringify(original));
  writeFileSync(join(source,'letter-paper','skin.css'),'html[data-skin="letter-paper"] {--field-surface: white;}');
  assert.throws(()=>skinAssets(source,'release'),/Declare control tokens only in skin.json/);
});
