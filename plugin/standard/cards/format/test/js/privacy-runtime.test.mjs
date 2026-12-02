import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync, mkdtempSync, writeFileSync, existsSync, rmSync, mkdirSync, copyFileSync, chmodSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createRequire} from 'node:module';
import {spawnSync} from 'node:child_process';
import {inspectHtml, projectHtml, inspectMarkdown, projectMarkdown} from '../../../../../../build/generated/webAssets/plugins/card/privacy.js';

const root = fileURLToPath(new URL('../../../../../../', import.meta.url));
const fixturePath = path.join(root, 'plugin/standard/cards/format/test/resources/com/mindtravel/reduction/plugin/standard/cards/format/privacy-cases.json');
const cases = JSON.parse(readFileSync(fixturePath, 'utf8')).cases;
const marked = createRequire(import.meta.url)(path.join(root, 'build/generated/webAssets/vendor/marked.umd.js'));
const inspect = row => row.format === 'markdown' ? inspectMarkdown(row.source, marked) : inspectHtml(row.source);
const project = (row, reject = false) => row.format === 'markdown'
  ? projectMarkdown(row.source, marked, reject) : projectHtml(row.source, reject);
const python = process.env.REDUCTION_PYTHON || (process.platform === 'win32' ? 'python' : 'python3');

test('CARD privacy JS follows every shared accepted and rejected case', () => {
  for (const row of cases) {
    if (!row.valid) { assert.throws(() => project(row), undefined, row.id); continue; }
    assert.equal(inspect(row).hasPrivate, row.hasPrivate, row.id);
    assert.equal(project(row), row.public, row.id);
    assert.equal(project({...row, source:row.public}), row.public, row.id + ': idempotence');
    if (row.hasPrivate) assert.throws(() => project(row, true), undefined, row.id + ': reject policy');
    else assert.equal(project(row, true), row.source, row.id + ': unchanged bytes');
  }
  // These mutations are known-bad projections: the corpus must catch both.
  assert(cases.some(row => row.valid && !row.hasPrivate && /data-card-privacy/.test(row.source)));
  assert(cases.some(row => !row.valid && /<card-private>/.test(row.source)));
});

test('Python adapter uses the same cases and preserves Unicode audit locations', () => {
  const program = `import json,sys\nfrom pathlib import Path\nsys.path.insert(0,sys.argv[1])\nfrom card_privacy import _inspect\nfrom privacy import project\nrows=json.loads(Path(sys.argv[2]).read_text(encoding='utf-8'))['cases']\nfor row in rows:\n try:\n  result=_inspect(row['source'],format=row.get('format','html'))\n except ValueError:\n  assert not row['valid'],row['id']\n else:\n  assert row['valid'],row['id']\n  assert result['public']==row['public'] and result['hasPrivate']==row['hasPrivate'],row['id']\ntext='😀 visible\\n<card-private><p>hidden</p></card-private>tail'\npublic,audit=project(text)\nassert public=='😀 visible\\ntail' and audit==[{'line':2,'original':'<p>hidden</p>'}],audit\nprint('PASS',len(rows),'shared Python cases and Unicode audit')`;
  const result = spawnSync(python, ['-B', '-c', program, path.join(root, 'app/desktop-host/card'), fixturePath],
    {encoding:'utf8', env:{...process.env, REDUCTION_NODE:process.execPath}, timeout:60000});
  assert.equal(result.status, 0, result.error?.message || result.stdout + result.stderr);
});

test('standalone Python rejection does not create public or audit files', () => {
  const directory = mkdtempSync(path.join(tmpdir(), 'card-privacy-reject-'));
  try {
    const source = path.join(directory, 'input.html'), output = path.join(directory, 'public.html'), audit = path.join(directory, 'audit.json');
    writeFileSync(source, '<p>visible</p><card-private>unclosed');
    const result = spawnSync(python, ['-B', path.join(root, 'app/desktop-host/card/privacy.py'), source, output, audit],
      {encoding:'utf8', env:{...process.env, REDUCTION_NODE:process.execPath}, timeout:20000});
    assert.notEqual(result.status, 0);
    assert(!existsSync(output) && !existsSync(audit));
  } finally { rmSync(directory, {recursive:true, force:true}); }
});

test('HTML implicit paragraph endings remain allowed outside private ranges', () => {
  const source = '<p>one<p>two<card-private><table><tr><td>secret</td></tr></table></card-private>';
  assert.equal(projectHtml(source), '<p>one<p>two');
  for (const source of ['<card-private><b>secret</card-private>tail</b>',
    '<table><tr><card-private><td>secret</td></card-private></tr></table>'])
    assert.throws(() => projectHtml(source));
});

test('nested Markdown lists retain authored bytes while distinguishing code and actual containers', () => {
  const documents = ['- first\n  continued\n  - nested\n    continued\n',
    '> quoted\n>\n> - nested\n>   second\n',
    '- line\n  continued\n  - `<card-private>example</card-private>`\n    tail\n',
    '> quoted\n>\n> - `data-card-privacy <card-private>example</card-private>`\n>   second\n'];
  for (const source of documents) assert.equal(projectMarkdown(source, marked), source);
  const source = '- line\n  continued\n  - <card-private>secret</card-private>\n    tail\n';
  assert.equal(projectMarkdown(source, marked), source.replace('<card-private>secret</card-private>', ''));
  const quoted = '> quoted\n>\n> - <card-private>secret</card-private>\n>   second\n';
  assert.equal(projectMarkdown(quoted, marked), quoted.replace('<card-private>secret</card-private>', ''));
});

test('Python projection runs from the packaged layout in an empty working directory', () => {
  const directory = mkdtempSync(path.join(tmpdir(), 'card-privacy-package-'));
  try {
    const runtime = path.join(directory, 'card-runtime'), scripts = path.join(runtime, 'desktop/card');
    mkdirSync(scripts, {recursive:true});
    for (const file of ['card_privacy.py', 'privacy.py']) copyFileSync(path.join(root, 'app/desktop-host/card', file), path.join(scripts, file));
    for (const file of ['plugins/card/privacy-cli.mjs', 'plugins/card/privacy.js', 'plugins/card/privacy-parser.js', 'plugins/card/resource-address.js',
      'plugins/card/package.json', 'vendor/marked.umd.js']) {
      const output = path.join(runtime, 'shared/web/assets', file);
      mkdirSync(path.dirname(output), {recursive:true}); copyFileSync(path.join(root, 'build/generated/webAssets', file), output);
    }
    mkdirSync(path.join(runtime, 'node')); copyFileSync(process.execPath, path.join(runtime, 'node/node.exe'));
    chmodSync(path.join(runtime, 'node/node.exe'), 0o755);
    const cwd = path.join(directory, 'empty'); mkdirSync(cwd);
    const env = {...process.env}; delete env.REDUCTION_NODE; delete env.NODE_PATH; delete env.NODE_OPTIONS; delete env.PYTHONPATH;
    const program = `import sys\nsys.path.insert(0,sys.argv[1])\nfrom card_privacy import project_html,project_markdown\nassert project_html('<p>public</p><card-private><table><tr><td>secret</td></tr></table></card-private>')=='<p>public</p>'\nsample='x '+chr(96)+'data-card-privacy'+chr(96)\nassert project_markdown(sample)==sample\nprint('packaged parser passed')`;
    const result = spawnSync(python, ['-I', '-B', '-c', program, scripts], {cwd, env, encoding:'utf8', timeout:20000});
    assert.equal(result.status, 0, result.error?.message || result.stdout + result.stderr);
  } finally { rmSync(directory, {recursive:true, force:true}); }
});

test('standalone article filters the actual carried source before writing any page', () => {
  const directory = mkdtempSync(path.join(tmpdir(), 'card-privacy-article-'));
  try {
    const specimens = [
      {ext:'html', source:'<!doctype html><html><body><pre>data-card-privacy data-card-derived-from</pre><card-private><table><tr><td>HIDDEN_ARTICLE</td></tr></table></card-private><p>public</p></body></html>'},
      {ext:'md', source:'# Visible\n\n`<card-private>example</card-private>` and `data-card-derived-from` and $x+y$\n\n<card-private>\n<p>HIDDEN_ARTICLE</p>\n</card-private>\n'}
    ];
    for (const specimen of specimens) {
      const source = path.join(directory, 'source.' + specimen.ext), output = path.join(directory, 'page-' + specimen.ext + '.html');
      writeFileSync(source, specimen.source);
      const result = spawnSync(process.execPath, [path.join(root, 'dev/build/article/render.mjs'), source, '--html', output, '--html-only'], {encoding:'utf8', timeout:20000});
      assert.equal(result.status, 0, result.stdout + result.stderr);
      const expected = specimen.ext === 'html' ? projectHtml(specimen.source) : projectMarkdown(specimen.source, marked);
      assert(readFileSync(output, 'utf8').includes(Buffer.from(JSON.stringify({source:expected,media:{}})).toString('base64')));
      assert(!expected.includes('HIDDEN_ARTICLE'));
    }
    const broken = path.join(directory, 'broken.html'), rejected = path.join(directory, 'must-not-exist.html');
    writeFileSync(broken, '<card-private><p>unclosed');
    const result = spawnSync(process.execPath, [path.join(root, 'dev/build/article/render.mjs'), broken, '--html', rejected, '--html-only'], {encoding:'utf8', timeout:20000});
    assert.notEqual(result.status, 0); assert(!existsSync(rejected));
  } finally { rmSync(directory, {recursive:true, force:true}); }
});

test('standalone HTML and Markdown producers reject reused private originals without creating artifacts', () => {
  const directory = mkdtempSync(path.join(tmpdir(), 'card-privacy-originals-'));
  const id = '1'.repeat(32);
  const wrap = body => '<!doctype html><html><body>' + body + '</body></html>';
  const cases = [
    {id:'direct', ext:'html', source:wrap('<card-private><img data-attachment="media:' + id + '"></card-private><img src="/card-media/file/' + id + '">')},
    {id:'different-id', ext:'html', source:wrap('<card-private><img data-attachment="media:' + id + '"></card-private><img src="media:' + '2'.repeat(32) + '">')},
    {id:'encoded', ext:'html', source:wrap('<card-private><img src="media:' + id + '"></card-private><a href="/card-media/file/' + '%31'.repeat(32) + '">again</a>')},
    {id:'derived', ext:'html', source:wrap('<figure data-card-derived-from="' + id + '"><p>public<card-private>secret excerpt</card-private></p></figure>')},
    {id:'direct', ext:'md', source:'<card-private>\n\n![private](media:' + id + ')\n\n</card-private>\n\n![public reuse](media:' + id + ')\n'},
    {id:'different-id', ext:'md', source:'<card-private>\n\n![private](media:' + id + ')\n\n</card-private>\n\n![different reference](media:' + '2'.repeat(32) + ')\n'},
    {id:'derived', ext:'md', source:'<figure data-card-derived-from="' + id + '">\n<p>public<card-private>secret excerpt</card-private></p>\n</figure>\n'}
  ];
  try {
    for (const row of cases) {
      const stem = path.join(directory, row.id + '-' + row.ext), source = stem + '.' + row.ext;
      writeFileSync(source, row.source);
      const article = stem + '-page.html', publicFile = stem + '-public.' + row.ext, audit = stem + '-audit.json';
      const rendered = spawnSync(process.execPath, [path.join(root, 'dev/build/article/render.mjs'), source, '--html', article, '--html-only'], {encoding:'utf8', timeout:20000});
      assert.notEqual(rendered.status, 0, row.id + ': article must reject');
      assert.match(rendered.stderr, /应用内/);
      const copied = spawnSync(python, ['-B', path.join(root, 'app/desktop-host/card/privacy.py'), source, publicFile, audit],
        {encoding:'utf8', env:{...process.env, REDUCTION_NODE:process.execPath}, timeout:20000});
      assert.notEqual(copied.status, 0, row.id + ': public-file CLI must reject');
      assert.match(copied.stderr, /应用内/);
      assert(!existsSync(article) && !existsSync(publicFile) && !existsSync(audit), row.id);
    }
    for (const ext of ['html', 'md']) {
      const body = ext === 'html' ? wrap('<p>public data-card-privacy data-card-derived-from</p><card-private><img src="media:' + id + '"></card-private>')
        : 'public data-card-privacy data-card-derived-from\r\n\r\n<card-private>\r\n\r\n![private](media:' + id + ')\r\n\r\n</card-private>\r\n';
      const source = path.join(directory, 'private-only.' + ext), output = path.join(directory, 'private-only-' + ext + '.html');
      const publicFile = path.join(directory, 'public-only.' + ext), audit = path.join(directory, 'private-only-' + ext + '.json');
      writeFileSync(source, body);
      const expected = ext === 'html' ? projectHtml(body) : projectMarkdown(body, marked);
      const rendered = spawnSync(process.execPath, [path.join(root, 'dev/build/article/render.mjs'), source, '--html', output, '--html-only'], {encoding:'utf8', timeout:20000});
      assert.equal(rendered.status, 0, rendered.stderr);
      assert(readFileSync(output, 'utf8').includes(Buffer.from(JSON.stringify({source:expected,media:{}})).toString('base64')));
      const copied = spawnSync(python, ['-B', path.join(root, 'app/desktop-host/card/privacy.py'), source, publicFile, audit],
        {encoding:'utf8', env:{...process.env, REDUCTION_NODE:process.execPath}, timeout:20000});
      assert.equal(copied.status, 0, copied.stderr);
      assert.deepEqual(readFileSync(publicFile), Buffer.from(expected));
      assert(!expected.includes(id));
    }
    for (const ext of ['html', 'md']) {
      const body = ext === 'html' ? wrap('<p>public data-card-privacy</p><img src="media:' + id + '">')
        : '# Public\n\n![public original](media:' + id + ')\n';
      const source = path.join(directory, 'unmarked.' + ext), output = path.join(directory, 'unmarked-' + ext + '.html');
      const publicFile = path.join(directory, 'unmarked-public.' + ext), audit = path.join(directory, 'unmarked-' + ext + '.json');
      writeFileSync(source, body);
      const rendered = spawnSync(process.execPath, [path.join(root, 'dev/build/article/render.mjs'), source, '--html', output, '--html-only'], {encoding:'utf8', timeout:20000});
      assert.equal(rendered.status, 0, rendered.stderr);
      assert(readFileSync(output, 'utf8').includes(Buffer.from(JSON.stringify({source:body,media:{}})).toString('base64')));
      const copied = spawnSync(python, ['-B', path.join(root, 'app/desktop-host/card/privacy.py'), source, publicFile, audit],
        {encoding:'utf8', env:{...process.env, REDUCTION_NODE:process.execPath}, timeout:20000});
      assert.equal(copied.status, 0, copied.stderr);
      assert.deepEqual(readFileSync(publicFile), Buffer.from(body));
      assert.deepEqual(JSON.parse(readFileSync(audit, 'utf8')), []);
    }
  } finally { rmSync(directory, {recursive:true, force:true}); }
});
