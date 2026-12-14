import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const catalog = new URL('resources/com/mindtravel/reduction/plugin/standard/cards/format/', import.meta.url);
export const diagramFile = new URL('routes.md', import.meta.url);
const hostNames = {windows:'Windows', android:'Android'};
const stages = {
  original:'保存原件与稳定 ID', sidecar:'只挂原件，保留在清单', body:'CARD 正文及原件清单', read:'作者视图（同一渲染核心）',
  public:'公开正文与获准交付的原件', components:'共享组件渲染',
  still:'静态媒体、图注与海报',
  semantic:'从正文转换 Markdown', archive:'按 PDF 渲染并打包允许交付的原件',
  html:'交回演示附件原网页并写入已保存修改',
};

export async function loadRoutes() {
  const read = async name => JSON.parse(await readFile(new URL(name, catalog), 'utf8'));
  const [inputs, outputs] = await Promise.all([read('attachment-routes.json'), read('export-routes.json')]);
  return buildRoutes(inputs, outputs);
}

export function buildRoutes(input, output) {
  assert.equal(input.schema, 1);
  const rules = input.rules;
  const kindNames = input.kinds;
  assert.ok(kindNames && typeof kindNames === 'object', 'Missing component names');
  assert.ok(rules?.length && rules.at(-1).kind === 'file' && rules.at(-1).fallback === true,
    'Unknown attachments need a final file fallback');
  const claims = new Set();
  const extensions = new Map();
  const mimeGroups = new Set(), mimePrefixes = new Set();
  const kinds = new Set();
  for (const [index, rule] of rules.entries()) {
    assert.ok(Object.hasOwn(kindNames, rule.kind), 'Missing component for ' + rule.kind);
    kinds.add(rule.kind);
    let matches = 0;
    for (const field of ['mime','mimeGroups','mimePrefixes','extensions']) {
      for (const value of rule[field] ?? []) {
        assert.ok(typeof value === 'string' && value && value === value.trim().toLowerCase(), 'Invalid input selector');
        if (field === 'mime' || field === 'mimePrefixes') {
          assert.ok(!mimeGroups.has(value.split('/')[0]) && ![...mimePrefixes].some(prefix => value.startsWith(prefix)),
            'Unreachable MIME selector ' + value);
        }
        const condition = field === 'extensions' && rule.extensionWhenMime ? [...rule.extensionWhenMime].sort().join('|') : '*';
        const key = [field, value, condition].join(':');
        assert.ok(!claims.has(key), 'Duplicate input rule ' + key);
        claims.add(key);
        if (field === 'extensions') {
          const masks = extensions.get(value) ?? [];
          const mask = rule.extensionWhenMime;
          assert.ok(!masks.some(previous => !previous || !mask || previous.some(type => mask.includes(type))),
            'Overlapping extension rules for .' + value);
          masks.push(mask);
          extensions.set(value, masks);
        }
        matches++;
      }
    }
    if (rule.fallback) assert.ok(index === rules.length - 1 && matches === 0, 'Fallback must be last and unconditional');
    else assert.ok(matches > 0, 'Empty input rule for ' + rule.kind);
    for (const group of rule.mimeGroups ?? []) mimeGroups.add(group);
    for (const prefix of rule.mimePrefixes ?? []) mimePrefixes.add(prefix);
  }
  assert.deepEqual(new Set(Object.keys(kindNames)), kinds, 'Unused or missing attachment kind');

  const formats = new Map();
  const mimeOwners = new Map();
  for (const entry of output.formats) {
    assert.match(entry.id, /^[a-z][a-z0-9]*$/);
    assert.ok(!formats.has(entry.id), 'Duplicate export ' + entry.id);
    assert.ok(entry.hosts?.length && new Set(entry.hosts).size === entry.hosts.length &&
      entry.hosts.every(host => Object.hasOwn(hostNames, host)), 'Invalid hosts for ' + entry.id);
    assert.ok(entry.label && entry.mime, 'Missing delivery description for ' + entry.id);
    assert.ok(!mimeOwners.has(entry.mime), 'Duplicate export MIME ' + entry.mime + '; register a template profile for alternate layouts');
    mimeOwners.set(entry.mime, entry.id);
    let tail;
    switch (entry.pipeline) {
      case 'visual':
        assert.ok(['interactive','static'].includes(entry.view), 'Visual export requires a render view: ' + entry.id);
        tail = ['components','still'];
        break;
      case 'markdown': tail = ['semantic']; break;
      case 'html': tail = ['html']; break;
      case 'archive': tail = ['components','still','archive']; break;
      default: throw Error('No implementation for pipeline ' + entry.pipeline);
    }
    assert.ok(entry.pipeline === 'visual' || !entry.view, 'Unexpected render view for ' + entry.id);
    formats.set(entry.id, {...entry, steps:['body','public',...tail,'out_' + entry.id]});
  }
  assert.ok(formats.size > 0);
  const profiles = new Map();
  for (const profile of output.profiles ?? []) {
    assert.match(profile.id, /^[a-z][a-z0-9_]*$/);
    assert.ok(profile.label && !profiles.has(profile.id), 'Duplicate or unnamed template ' + profile.id);
    const target = formats.get(profile.format);
    assert.ok(target?.view === 'static' && target.pipeline === 'visual', 'Template has no static visual encoder: ' + profile.id);
    profiles.set(profile.id, {...profile, steps:[...target.steps.slice(0,-1),'template_' + profile.id,'profile_' + profile.id]});
  }
  return {rules, kinds:[...kinds], kindNames, formats, profiles, legacyMedia:input.legacyMarkdownMedia ?? {}};
}

export function deliveryPath(model, kind, host, format) {
  assert.ok(model.kinds.includes(kind), 'Unknown component ' + kind);
  const route = model.formats.get(format);
  if (!route?.hosts.includes(host)) throw Error('Unsupported export: ' + host + '/' + format);
  return ['original','in_' + kind,...route.steps];
}

const code = text => '\x60' + text + '\x60';
const fence = '\x60\x60\x60';
export function graph(model) {
  const nodes = new Map(Object.entries(stages));
  const edges = new Set();
  const add = route => route.slice(1).forEach((to, i) => edges.add(route[i] + ' --> ' + to));
  for (const key of model.kinds) {
    const examples = model.rules.filter(rule => rule.kind === key).flatMap(rule => rule.extensions ?? []);
    const suffixes = examples.slice(0, key === 'source' ? 4 : 2).map(x => '.' + x).join(' / ');
    nodes.set('in_' + key, model.kindNames[key] + (suffixes ? ' · ' + suffixes : ' · 原件链接'));
    add(['original','in_' + key,'body']);
  }
  for (const route of model.formats.values()) {
    nodes.set('out_' + route.id, route.label + (route.pipeline === 'markdown' ? '（含附件时为 ZIP）' : ''));
    add(route.steps);
  }
  for (const profile of model.profiles.values()) {
    nodes.set('template_' + profile.id, '模板 · ' + profile.id);
    nodes.set('profile_' + profile.id, profile.label);
    add(profile.steps);
  }
  add(['original','sidecar','body']);
  add(['body','read']);
  return {nodes, edges:[...edges].map(edge => edge.split(' --> '))};
}

export function mermaid(model) {
  const {nodes, edges} = graph(model);
  return ['flowchart LR', ...[...nodes].map(([key, label]) => '  ' + key + '["' + label + '"]'),
    ...edges.map(([from, to]) => '  ' + from + ' --> ' + to),
    '  classDef input fill:#edf4fa,stroke:#7094ae,color:#17364b',
    '  classDef policy fill:#fff0ce,stroke:#a4742b,color:#443117',
    '  classDef output fill:#e8f4ec,stroke:#6b9679,color:#214b32',
    '  class ' + model.kinds.map(k => 'in_' + k).join(',') + ' input',
    '  class public,body policy',
    '  class ' + [...model.formats.keys()].map(id => 'out_' + id).concat([...model.profiles.keys()].map(id => 'profile_' + id)).join(',') + ' output',
  ].join('\n');
}

export function renderDiagram(model) {
  const diagram = mermaid(model);
  const inputRows = model.rules.map(rule => {
    const when = [...(rule.mime ?? []), ...(rule.mimeGroups ?? []).map(x => x + '/*'),
      ...(rule.mimePrefixes ?? []).map(x => x + '*'), ...(rule.extensions ?? []).map(x => '.' + x)].map(code).join('、');
    const scope = rule.extensionWhenMime ? '（扩展名用于 ' + rule.extensionWhenMime.map(x => x ? code(x) : '空 MIME').join(' 或 ') + '）' : '';
    return '| ' + (rule.fallback ? '前面的规则均未匹配' : when + scope) + ' | ' + model.kindNames[rule.kind] + ' |';
  });
  const outputs = [...model.formats.values()].map(route => '| ' + code(route.id) + ' | ' +
    route.hosts.map(x => hostNames[x]).join('、') + ' | ' + route.steps.slice(2,-1).map(x => stages[x]).join(' → ') + ' |');
  for (const profile of model.profiles.values()) {
    outputs.push('| ' + profile.label + ' | 独立模板 ' + code(profile.id) + ' | ' +
      model.formats.get(profile.format).steps.slice(2,-1).map(x => stages[x]).join(' → ') + ' → 模板 → ' + code(profile.format) + ' |');
  }
  return ['# CARD 附件、渲染与导出路径','',
    '把附件插入卡片时，手机和电脑先保存原始字节，再由输入规则选择组件。只挂载文件时，原件直接进入卡片清单。打开卡片可查看作者正文，对外交付先确定本次可公开的正文和原件。',
    '',fence + 'mermaid',diagram,fence,'',
    '## 附件如何进入 CARD','',
    '从上到下匹配。文本解码失败时，正文显示可取回的原件。已有 CARD 通过附件 ID 继续读取原件。',
    '', '| 输入条件 | 正文组件 |','| --- | --- |',...inputRows,'',
    '已有 Markdown 媒体引用的扩展名兼容项为 ' + Object.entries(model.legacyMedia).map(([ext, tag]) => code('.' + ext) + ' → ' + code(tag)).join('、') + '。',
    '',
    '## 同一张卡可以交付什么','',
    '| 请求格式 | 支持的设备 | 公开快照之后的处理 |','| --- | --- | --- |',...outputs,'',
    '一张 CARD 一个交付单位。ZIP 导出先按 PDF 路径渲染，再把 PDF 与允许交付的原件装入压缩包；PDF 的附件链接使用包内相对路径，包内不含卡片源码或卡片正文 HTML。HTML 导出只用于带演示附件的卡片：先经过公开快照与隐私投影，再把演示附件原网页交回，并写入卡片保存的改字；播放程序保持不变。Markdown 交付含原件时，将转换后的文稿与允许交付的原件装入 ZIP。设备在发布临时文件前再次校验版本和公开范围。Android 使用 WebView 和系统 PDF 写入器，Windows 使用 Chromium 打印与截图。',
    '', '## 维护规则','',
    '给已有组件增加扩展名或 MIME 时，只改[输入匹配表](resources/com/mindtravel/reduction/plugin/standard/cards/format/attachment-routes.json)并加入原件样例。新增交付格式时，在[导出路由表](resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json)登记处理方式、设备和 MIME，并实现及验证最终编码。设备菜单和工具从该表取值。添加一种真正不同的处理阶段时，同时登记它允许调用的出口并加入绕行失败用例。','',
    '执行 ' + code('node plugin/standard/cards/format/routes.mjs --write') + ' 更新本图。' + code('./gradlew :plugin:standard:cards:format:standaloneCheck') + ' 检查登记冲突、公开路径、生产出口与文档一致性，并将 SVG 写入 ' + code('plugin/standard/cards/format/build/card-suite/routes.svg') + '。',''].join('\n');
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const markdown = renderDiagram(await loadRoutes());
  if (process.argv[2] === '--write') await writeFile(diagramFile, markdown);
  else assert.equal((await readFile(diagramFile, 'utf8')).replaceAll('\r\n','\n'), markdown, 'Run node plugin/standard/cards/format/routes.mjs --write');
}
