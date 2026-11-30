import { existsSync, mkdirSync, readdirSync, readFileSync, unlinkSync, lstatSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const destination = fileURLToPath(import.meta.url);
const packages = fileURLToPath(new URL('../../plugin/skin', import.meta.url));
const paperVector = new URL('../../platform/android/resources/android/drawable/pet_paper_logo.xml', import.meta.url);
const paperGeometry = new URL('../../platform/android/resources/android/values/pet_paper_geometry.xml', import.meta.url);
const fallback = 'letter-paper';
const releaseSkins = [fallback, 'minimal', 'classic'];
const retiredSkins = [
  'aurora', 'sea-salt',
  'study-cyanotype', 'study-herbarium', 'study-lacquer', 'study-letterpress',
  'study-phosphor', 'study-poster', 'study-radio', 'study-risograph'
];

const fieldColors = {
  surface: 'surface', ink: 'ink', border: 'border', focus: 'focus', arrow: 'arrow',
  hover: 'hover', muted: 'muted', disabledSurface: 'disabled-surface',
  disabledInk: 'disabled-ink', disabledBorder: 'disabled-border',
  highlight: 'highlight', highlightInk: 'highlight-ink'
};
const fieldTextures = {
  none: 'none',
  ruled: 'linear-gradient(90deg, transparent 0 5px, var(--field-border) 5px 6px, transparent 6px 9px, var(--field-disabled-border) 9px 10px, transparent 10px)',
  ribbon: 'repeating-linear-gradient(135deg, var(--field-focus) 0 3px, var(--field-surface) 3px 6px, var(--field-border) 6px 9px, var(--field-surface) 9px 12px)',
  grid: 'repeating-linear-gradient(0deg, var(--field-surface) 0 5px, var(--field-disabled-border) 5px 6px)',
  woven: 'repeating-conic-gradient(var(--field-disabled-border) 0 25%, var(--field-surface) 0 50%)'
};
const controlKeys = [...Object.keys(fieldColors), 'radius', 'borderWidth', 'borderStyle', 'texture'];
function luminance(hex) {
  const rgb = [1,3,5].map(index => parseInt(hex.slice(index,index+2),16)/255)
    .map(value => value <= .04045 ? value/12.92 : ((value+.055)/1.055)**2.4);
  return rgb[0]*.2126+rgb[1]*.7152+rgb[2]*.0722;
}
function contrast(a,b) {
  const values=[luminance(a),luminance(b)].sort((a,b)=>a-b);
  return (values[1]+.05)/(values[0]+.05);
}
function fieldStyles(id, controls) {
  const fail = detail => { throw new Error('Invalid control tokens for '+id+': '+detail); };
  if (!controls || typeof controls !== 'object' || Array.isArray(controls) ||
      Object.keys(controls).length !== controlKeys.length || controlKeys.some(key => !Object.hasOwn(controls,key))) fail('complete controls declaration required');
  for (const key of Object.keys(fieldColors)) if (!/^#[0-9a-f]{6}$/i.test(controls[key])) fail(key+' must be an opaque hex color');
  const radius = Array.isArray(controls.radius) ? controls.radius : [controls.radius];
  if (![1,4].includes(radius.length) || radius.some(value => !Number.isInteger(value) || value < 0 || value > 24)) fail('radius must contain one or four pixel values from 0 to 24');
  if (!Number.isInteger(controls.borderWidth) || controls.borderWidth < 1 || controls.borderWidth > 3 ||
      !['solid','double','dashed','dotted'].includes(controls.borderStyle) ||
      controls.borderStyle === 'double' && controls.borderWidth !== 3) fail('invalid border');
  if (!Object.hasOwn(fieldTextures,controls.texture)) fail('unknown texture');
  // Approved 2026-11-30 form-control contract: docs/plugin/skin/form-controls.md.
  // Palette changes stay theme-specific; control structure stays plain and consistent.
  if (controls.borderWidth !== 1 || controls.borderStyle !== 'solid' ||
      controls.texture !== 'none' || radius.some(value => value !== 6)) {
    fail('approved solid control design requires 1px solid borders, 6px corners and texture none; see docs/plugin/skin/form-controls.md');
  }
  for (const [foreground,background,minimum] of [['ink','surface',4.5],['ink','hover',4.5],['muted','surface',4.5],
    ['arrow','surface',3],['border','surface',3],['focus','surface',3],['disabledInk','disabledSurface',3],['highlightInk','highlight',4.5]]) {
    if (contrast(controls[foreground],controls[background]) < minimum) fail(foreground+'/'+background+' contrast is below '+minimum);
  }
  const declarations = [
    ...Object.entries(fieldColors).map(([key,token]) => ['--field-'+token, controls[key]]),
    ['--field-radius', radius.map(value=>value+'px').join(' ')],
    ['--field-border-width', controls.borderWidth+'px'], ['--field-border-style', controls.borderStyle],
    ['--field-texture', fieldTextures[controls.texture]],
    ['--field-texture-size', ['grid','woven'].includes(controls.texture)?'8px 12px':controls.texture==='ribbon'?'8px 100%':'100% 100%'],
    ['--field-texture-repeat', ['grid','woven'].includes(controls.texture)?'repeat-y':'no-repeat'],
    ['--field-padding-start', controls.texture==='none'?'12px':'18px']
  ];
  return {
    css: 'html[data-skin="'+id+'"] {\n  '+declarations.map(([name,value])=>name+': '+value+';').join('\n  ')+'\n}',
    names: declarations.map(([name])=>name)
  };
}

function readResources(directory, prefix, assets) {
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    const file = join(directory, entry.name);
    const key = prefix + '/' + entry.name;
    if (entry.isDirectory()) readResources(file, key, assets);
    else if (entry.isFile()) assets[key] = readFileSync(file);
  }
}

const pathAttributes = {
  pathData: 'd', fillColor: 'fill', strokeColor: 'stroke', strokeWidth: 'stroke-width',
  strokeLineJoin: 'stroke-linejoin', strokeLineCap: 'stroke-linecap'
};

function paperHeaderLogo(illustration) {
  const outline = readFileSync(paperGeometry, 'utf8').match(/name="pet_paper_outline"[^>]*>([^<]+)/)[1];
  const [, width, height, vector] = readFileSync(paperVector, 'utf8')
    .match(/android:viewportWidth="(\d+)"\s+android:viewportHeight="(\d+)"[^>]*>([\s\S]*)<\/vector>/);
  let logo = vector.replaceAll('@string/pet_paper_outline', outline)
    .replace(/<group\s+([^>]+)>/g, (_, attributes) => {
      const values = Object.fromEntries(Array.from(attributes.matchAll(/android:(\w+)="([\d.]+)"/g), ([, key, value]) => [key, value]));
      const { translateX = 0, translateY = 0, scaleX = 1, scaleY = 1 } = values;
      return `<g transform="translate(${translateX} ${translateY}) scale(${scaleX} ${scaleY})">`;
    })
    .replaceAll('</group>', '</g>')
    .replace(/android:(\w+)=/g, (_, name) => {
      if (!Object.hasOwn(pathAttributes, name)) throw new Error('Unsupported pet vector attribute: ' + name);
      return pathAttributes[name] + '=';
    });
  if (illustration) {
    // Keep the seal composition used by the Android pet within the same paper viewport.
    const stamp = logo.match(/<g [^>]*>([\s\S]*?)<\/g>/)[1];
    logo += `<rect x="23" y="30" width="51" height="50" fill="#fff9e9"/>\n` +
      `<image x="23" y="31" width="51" height="35" href="data:image/webp;base64,${illustration.toString('base64')}"/>\n` +
      `<g transform="translate(44.73 61.73) scale(.052)">${stamp}</g>`;
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${width} ${height}" fill="none">${logo}</svg>\n`;
}

export function skinAssets(directory = packages, channel = 'internal') {
  if (channel !== 'release' && channel !== 'internal') throw new Error('Unknown skin channel: ' + channel);
  const definitions = [];
  const styles = [];
  const assets = {};
  const cardStyles = {};
  let fieldTokenNames;
  const entries = channel === 'release' ? releaseSkins :
    readdirSync(directory, { withFileTypes: true })
      .filter(entry => entry.isDirectory() && !retiredSkins.includes(entry.name))
      .map(entry => entry.name).sort();
  const studyStyles = join(directory, 'studies.css');
  if (entries.some(id => id.startsWith('study-')) && existsSync(studyStyles)) {
    const css = readFileSync(studyStyles, 'utf8').trimEnd();
    if (/--field-[a-z-]+\s*:/.test(css)) throw new Error('Declare control tokens only in skin.json: studies.css');
    styles.push(css);
  }
  for (const id of entries) {
    const folder = join(directory, id);
    const { zh, en, themeColor, order = 100, controls, pet } = JSON.parse(readFileSync(join(folder, 'skin.json'), 'utf8'));
    if (!/^[a-z][a-z0-9-]{0,39}$/.test(id) ||
        typeof zh !== 'string' || !zh.trim() || typeof en !== 'string' || !en.trim() ||
        typeof themeColor !== 'string' || !/^#[0-9a-f]{6}$/i.test(themeColor) ||
        !Number.isSafeInteger(order)) {
      throw new Error('Invalid skin package: ' + id);
    }
    const css = readFileSync(join(folder, 'skin.css'), 'utf8').trimEnd();
    if (/--field-[a-z-]+\s*:/.test(css)) throw new Error('Declare control tokens only in skin.json: '+id);
    const fields = fieldStyles(id,controls);
    styles.push(css, fields.css);
    fieldTokenNames ??= fields.names;
    const cardStylesheet = join(folder, 'card.css');
    if (existsSync(cardStylesheet)) cardStyles[id] = readFileSync(cardStylesheet, 'utf8').trimEnd();
    const resources = join(folder, 'resources');
    if (existsSync(resources)) readResources(resources, 'skins/' + id, assets);
    const petAppearance = { surface: controls.surface, ink: controls.ink, border: controls.border };
    if (pet !== undefined) {
      if (pet?.shape !== 'paper' || Object.keys(pet).some(key => key !== 'shape' && key !== 'illustration')) {
        throw new Error('Invalid pet declaration for ' + id);
      }
      petAppearance.shape = pet.shape;
      if (pet.illustration !== undefined) {
        const resource = 'skins/' + id + '/' + pet.illustration;
        if (typeof pet.illustration !== 'string' || !/^[a-z0-9-]+\.webp$/.test(pet.illustration) || !assets[resource]?.length) {
          throw new Error('Invalid pet illustration for ' + id);
        }
        petAppearance.illustration = resource;
      }
      const logo = 'skin-logos/' + id + '.svg';
      assets[logo] = paperHeaderLogo(assets[petAppearance.illustration]);
      styles.push(`html[data-skin="${id}"] {\n  --logo-image: url("../${logo}");\n  --logo-surface: transparent;\n` +
        '  --logo-border: transparent;\n  --logo-radius: 0;\n  --logo-mark-visibility: hidden;\n}');
    }
    definitions.push({ id, zh, en, themeColor, order, pet: petAppearance });
  }
  if (!definitions.some(skin => skin.id === fallback)) throw new Error('Missing default skin: ' + fallback);
  const skins = definitions.sort((left, right) => left.order - right.order)
    .map(({ order, ...skin }) => skin);
  const catalogue = JSON.stringify({ fallback, retired: retiredSkins, skins });
  return {
    ...assets,
    'skin-catalog.json': catalogue + '\n',
    'css/skins.css': styles.filter(Boolean).join('\n\n') + '\n',
    'js/core/skin-catalog.js': 'globalThis.ReductionSkinCatalog = ' + catalogue + ';\n' +
      'globalThis.ReductionCardSkinStyles = ' + JSON.stringify(cardStyles) + ';\n' +
      'globalThis.ReductionFieldTokens = ' + JSON.stringify(fieldTokenNames) + ';\n'
  };
}

if (process.argv[1] && resolve(process.argv[1]) === destination) {
  const [output, channel] = process.argv.slice(2);
  if (!output) throw new Error('Usage: node dev/build/build-skins.mjs <output directory> [internal|release]');
  const assets = skinAssets(packages, channel);
  // These subtrees contain only generated skin resources.
  function prune(relative) {
    const folder = join(output, relative);
    if (!existsSync(folder) || !lstatSync(folder).isDirectory()) return;
    for (const entry of readdirSync(folder, { withFileTypes: true })) {
      const key = relative + '/' + entry.name;
      if (entry.isDirectory()) prune(key);
      else if (entry.isFile() && !Object.hasOwn(assets, key)) unlinkSync(join(output, key));
    }
  }
  prune('skins');
  prune('skin-logos');
  for (const [file, content] of Object.entries(assets)) {
    const target = join(output, file);
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, content);
  }
}
