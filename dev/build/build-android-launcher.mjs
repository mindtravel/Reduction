import {mkdirSync, readdirSync, readFileSync, unlinkSync, writeFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {skinAssets} from './build-skins.mjs';

const skinDirectory = fileURLToPath(new URL('../../plugin/skin/', import.meta.url));
const logo = readFileSync(new URL('../../platform/android/resources/android/drawable/ic_launcher_foreground.xml', import.meta.url), 'utf8');
const android = 'http://schemas.android.com/apk/res/android';
const componentPrefix = 'com.mindtravel.reduction.platform.android.ui.launcher.Skin_';
const mainActivity = 'com.mindtravel.reduction.platform.android.ui.activity.MainActivity';
const [resources, manifest, channel] = process.argv.slice(2);
if (!resources || !manifest || !channel) {
  throw new Error('Usage: node dev/build/build-android-launcher.mjs <resource directory> <manifest file> <internal|release>');
}

const assets = skinAssets(skinDirectory, channel);
const catalog = JSON.parse(assets['skin-catalog.json']);
// The first registry entry is also the manifest-enabled fallback on a fresh install.
const skins = [
  catalog.skins.find(({id}) => id === catalog.fallback),
  ...catalog.skins.filter(({id}) => id !== catalog.fallback)
];
const aliases = [];
const colors = [];
const files = new Map();
for (const {id, pet} of skins) {
  const suffix = id.replaceAll('-', '_');
  const name = 'launcher_skin_' + suffix;
  const {surface, ink, shape, illustration} = pet;
  const paper = shape === 'paper';
  const monochrome = paper ? 'launcher_paper_foreground' : 'ic_launcher_foreground';
  const foreground = paper && !illustration ? monochrome : name;
  colors.push('    <color name="' + name + '_background">' + surface + '</color>');
  if (!paper) {
    files.set('drawable/' + name + '.xml', logo.replace('<vector ', '<vector android:tint="' + ink + '" '));
  } else if (illustration) {
    files.set('drawable-nodpi/' + name + '_art.webp', assets[illustration]);
    files.set('drawable/' + name + '.xml', `<?xml version="1.0" encoding="utf-8"?>
<layer-list xmlns:android="${android}" android:paddingMode="stack">
    <item android:drawable="@drawable/launcher_paper_foreground" />
    <item>
        <inset android:drawable="@drawable/${name}_art"
            android:insetLeft="35%" android:insetRight="35%"
            android:insetTop="42%" android:insetBottom="37%" />
    </item>
</layer-list>
`);
  }
  files.set('mipmap-anydpi-v26/' + name + '.xml', `<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="${android}">
    <background android:drawable="@color/${name}_background" />
    <foreground android:drawable="@drawable/${foreground}" />
    <monochrome android:drawable="@drawable/${monochrome}" />
</adaptive-icon>
`);
  aliases.push(`        <activity-alias
            android:name="${componentPrefix}${suffix}"
            android:targetActivity="${mainActivity}"
            android:enabled="${id === catalog.fallback}"
            android:exported="true"
            android:icon="@mipmap/${name}">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity-alias>`);
}

files.set('values/launcher_skins.xml', `<?xml version="1.0" encoding="utf-8"?>
<resources>
${colors.join('\n')}
    <string-array name="launcher_skin_ids" translatable="false">
${skins.map(({id}) => '        <item>' + id + '</item>').join('\n')}
    </string-array>
</resources>
`);

for (const folder of ['drawable', 'drawable-nodpi', 'mipmap-anydpi-v26', 'values']) {
  const location = join(resources, folder);
  mkdirSync(location, {recursive: true});
  for (const old of readdirSync(location, {withFileTypes: true})) {
    if (old.isFile() && old.name.startsWith('launcher_skin_') && !files.has(folder + '/' + old.name)) {
      unlinkSync(join(location, old.name));
    }
  }
}
for (const [relative, content] of files) writeFileSync(join(resources, relative), content);

mkdirSync(dirname(manifest), {recursive: true});
writeFileSync(manifest, `<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="${android}">
    <application>
${aliases.join('\n')}
    </application>
</manifest>
`);
