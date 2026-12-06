const savedApi = require('../../support/desktop/saved-api-fixture.cjs');
// Replay archived workspace responses against a real host. The historical mode reads only the named 001 files.
const assert = require('node:assert/strict');
const {createHash, randomUUID} = require('node:crypto');
const {once} = require('node:events');
const {pathToFileURL} = require('node:url');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const message = text => ({type:'message', content:[{type:'output_text', text}]});
const tool = (name, args, id) => ({type:'function_call', name, arguments:JSON.stringify(args), call_id:id});
const assignment = index => 'Archive replay stage ' + (index + 1);

async function readHistorical(folder) {
  assert(folder, 'Set REDUCTION_TEST_001_DIR to the local 001 archive');
  const source = await fs.readFile(path.join(folder, 'crypto_data_platform.md'));
  const notes = path.join(folder, '运行记录', '节点原稿');
  const outputs = await Promise.all(Array.from({length:5}, (_, index) => fs.readFile(path.join(notes, 'n' + (index + 1) + '.md'))));
  const report = await fs.readFile(path.join(folder, 'Reduction-显式随单主管报告.md'));
  const run = await fs.readFile(path.join(folder, 'Reduction-显式随单运行回执.json'));
  return {source, outputs, report, archivedReceiptSha256:sha(run), filename:'crypto_data_platform.md'};
}

function textPlan(outputs) {
  return {nodes:outputs.map((_, index) => ({
    title:assignment(index),
    task:assignment(index),
    deps:index ? [index] : [],
    deliverables:[{kind:'text', subject:'Archived text ' + (index + 1)}]
  }))};
}

function requestText(input) {
  return (input.input || []).flatMap(row => row.type === 'function_call_output'
    ? [row.output]
    : (row.content || []).map(part => part.text || '')).join('\n');
}

async function gateway(respond) {
  let fixtureError;
  const server = http.createServer(async (req, res) => {
    try {
      assert.equal(req.url, '/v1/responses');
      const parts = [];
      for await (const bytes of req) parts.push(bytes);
      const input = JSON.parse(Buffer.concat(parts));
      if (input.dots_release_tool_lease) {
        res.writeHead(200, {'Content-Type':'application/json'}).end('{}');
        return;
      }
      const names = (input.tools || []).map(spec => spec.name);
      const output = await respond(names, requestText(input));
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      res.end('data: ' + JSON.stringify({type:'response.completed', response:{output:[output], metadata:input.metadata}}) + '\n\n');
    } catch (error) {
      fixtureError ??= error;
      res.writeHead(500).end('{}');
    }
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return {
    url:'http://127.0.0.1:' + server.address().port + '/v1/responses',
    check() { if (fixtureError) throw fixtureError; },
    async close() {
      server.closeAllConnections();
      await new Promise(resolve => server.close(resolve));
    }
  };
}

async function terminal(host, model, ref) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    model.check();
    const detail = await host.post('/chief/detail', ref);
    if (['done','paused','failed','cancelled'].includes(detail.status)) return detail.status;
    await delay(100);
  }
  throw Error('The isolated workspace did not reach a terminal status');
}

async function configure(host, workspace, writable) {
  const settings = JSON.parse(await host.call('loadSettings', []));
  // Model readiness changes when this fixture switches the configured provider.
  delete settings.modelSettings;
  settings.autoSpeak = false;
  settings.calculatorEnabled = true;
  settings.opencodeEnabled = true;
  settings.agentDirectories = [{projectId:'alpha', path:workspace, writable}];
  for (const row of Object.values(settings.roleModels)) row.plugin = 'dot-astra';
  assert(await saveSettings(host.call.bind(host), settings));
}

async function withWorkspace(fixture, respond, exercise, {library, writable=false, cards=false} = {}) {
  const tempRoot = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(tempRoot, 'reduction-delivery-replay-'));
  const workspace = path.join(profile, 'alpha');
  let host, model;
  try {
    await fs.mkdir(workspace);
    await fs.writeFile(path.join(workspace, fixture.filename), fixture.source);
    if (cards) {
      const config = path.join(profile, 'config', 'workflow');
      await fs.mkdir(config, {recursive:true});
      await fs.writeFile(path.join(config, 'workspaces.json'), JSON.stringify({
        alpha:{profile:'personal', card:['read','edit','deliver']}
      }));
    }
    model = await gateway((names, text) => respond(names, text, workspace));
    const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith('REDUCTION_')));
    env.REDUCTION_TOOLS_DIR = path.join(profile, 'tools');
    host = await open(profile, library, env);
    await savedApi.saveLocalApi(host.post.bind(host),'dot',model.url);
    await configure(host, workspace, writable);
    return await exercise({host, model, profile, workspace, async restart(nextLibrary) {
      await host.close();
      host = await open(profile, nextLibrary, env);
      return host;
    }});
  } finally {
    try {
      try { await host?.close(); } finally { await model?.close(); }
    } finally {
      const resolved = await fs.realpath(profile);
      if (path.dirname(resolved) === tempRoot && path.basename(resolved).startsWith('reduction-delivery-replay-')) {
        await fs.rm(resolved,{recursive:true,force:true,maxRetries:4,retryDelay:200});
      }
    }
  }
}

function ticketRows(profile, id) {
  const {DatabaseSync} = require('node:sqlite');
  const file = path.join(profile, 'data', 'workspace-chiefs', 'tickets.sqlite3');
  const db = new DatabaseSync(file, {readOnly:true});
  try {
    return {
      ticket:JSON.parse(db.prepare('SELECT body FROM ticket WHERE id=?').get(id).body),
      calls:db.prepare('SELECT id, node, epoch, attempt, name, status, error, ended FROM workspace_call WHERE ticket=? ORDER BY started').all(id)
    };
  } finally {
    db.close();
  }
}

function archiveQuote(output) {
  return '以下是归档原文引用。\n\n' + output.trimEnd().split('\n').map(line => '> ' + line).join('\n');
}

function historicalResponder(fixture, counters, quotePagingReply) {
  return (names, text) => {
    if (names.includes('submit_plan')) {
      return tool('submit_plan', textPlan(fixture.outputs), 'text-plan-' + ++counters.plan);
    }
    if (names.includes('submit_report')) {
      return tool('submit_report', {
        report:fixture.report.toString('utf8'),
        summary:'Recorded text-only 001 report replay'
      }, 'text-report-' + ++counters.report);
    }
    const current = text.match(/"assignment"\s*:\s*"Archive replay stage ([1-5])"/);
    if (current) {
      counters.staff++;
      const output = fixture.outputs[Number(current[1]) - 1].toString('utf8');
      return message(quotePagingReply && current[1] === '3' ? archiveQuote(output) : output);
    }
    return message('Synthetic notification');
  };
}

async function historicalBaseline(quotePagingReply) {
  const fixture = await readHistorical(process.env.REDUCTION_TEST_001_DIR);
  const library = process.env.REDUCTION_TEST_LIBRARY;
  assert(library, 'Supply the verified 1.0.137 desktop distribution in REDUCTION_TEST_LIBRARY');
  const counters = {plan:0, staff:0, report:0};
  const respond = historicalResponder(fixture, counters, quotePagingReply);
  return withWorkspace(fixture, respond, async ({host, model, profile, workspace}) => {
    const project = 'alpha';
    const {id} = await host.post('/assistant/submit', {
      project, goal:'按原题完成附件中的调研交付要求', files:[fixture.filename], request:randomUUID()
    });
    const status = await terminal(host, model, {project, id});
    const {ticket, calls} = ticketRows(profile, id);
    assert.equal(status, quotePagingReply ? 'done' : 'paused', JSON.stringify({status, phase:ticket.phase, counters}));
    assert.equal(ticket.status, status);
    assert.deepEqual(counters, {plan:1, staff:quotePagingReply ? 5 : 4, report:1});
    assert.equal(ticket.nodes.length, 5);
    assert.equal(ticket.deliveryProgress.missing.length, quotePagingReply ? 0 : 3);
    assert.deepEqual(ticket.deliveryProgress.fulfilled.map(item => item.kind), Array(quotePagingReply ? 5 : 2).fill('text'));
    if (!quotePagingReply) assert.equal(ticket.nodes[2].stopReason, 'ambiguous_reply');
    assert.deepEqual(await fs.readdir(workspace), [fixture.filename]);
    const frozen = ticket.sources.find(item => item.path === fixture.filename);
    assert.equal(frozen?.sha256, sha(fixture.source));
    return {
      control:'historical sealed Windows 1.0.137', quotePagingReply,
      desktopJarSha256:sha(await fs.readFile(path.join(library, 'desktop.jar'))),
      originalSha256:sha(fixture.source),
      archivedReceiptSha256:fixture.archivedReceiptSha256,
      archivedNodeSha256:fixture.outputs.map(sha),
      archivedReportSha256:sha(fixture.report),
      modelCalls:counters,
      ticketStatus:status,
      fulfilled:ticket.deliveryProgress.fulfilled.length,
      missing:ticket.deliveryProgress.missing.length,
      nodeStatuses:ticket.nodes.map(node => node.status),
      fileDeliveries:ticket.deliveryProgress.fulfilled.filter(item => item.kind !== 'text').length,
      toolCalls:calls.length
    };
  }, {library});
}


function storedZip(entries) {
  const {crc32} = require('node:zlib');
  const local = [], central = [];
  let offset = 0, centralSize = 0;
  for (const [label, data] of entries) {
    const name = Buffer.from(label), bytes = Buffer.from(data), crc = crc32(bytes);
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50);
    header.writeUInt16LE(20, 4);
    header.writeUInt16LE(0x0800, 6);
    header.writeUInt32LE(crc, 14);
    header.writeUInt32LE(bytes.length, 18);
    header.writeUInt32LE(bytes.length, 22);
    header.writeUInt16LE(name.length, 26);
    local.push(header, name, bytes);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50);
    entry.writeUInt16LE(20, 4);
    header.copy(entry, 6, 4, 28);
    entry.writeUInt32LE(offset, 42);
    central.push(entry, name);
    centralSize += entry.length + name.length;
    offset += header.length + name.length + bytes.length;
  }
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(centralSize, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...local, ...central, end]);
}

function workbook(value) {
  const book = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main';
  const office = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships';
  const rels = 'http://schemas.openxmlformats.org/package/2006/relationships';
  return storedZip([
    ['[Content_Types].xml','<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">' +
      '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' +
      '<Default Extension="xml" ContentType="application/xml"/>' +
      '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>' +
      '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>'],
    ['_rels/.rels','<Relationships xmlns="' + rels + '"><Relationship Id="rId1" Type="' + office +
      '/officeDocument" Target="xl/workbook.xml"/></Relationships>'],
    ['xl/workbook.xml','<workbook xmlns="' + book + '" xmlns:r="' + office +
      '"><sheets><sheet name="Fixture" sheetId="1" r:id="rId1"/></sheets></workbook>'],
    ['xl/_rels/workbook.xml.rels','<Relationships xmlns="' + rels + '"><Relationship Id="rId1" Type="' + office +
      '/worksheet" Target="worksheets/sheet1.xml"/></Relationships>'],
    ['xl/worksheets/sheet1.xml','<worksheet xmlns="' + book + '"><sheetData><row r="1"><c r="A1" t="inlineStr">' +
      '<is><t>Value</t></is></c></row><row r="2"><c r="A2"><v>' + value +
      '</v></c></row></sheetData><autoFilter ref="A1:A2"/></worksheet>']
  ]);
}

const books = ['02_inventory.xlsx', '03_coverage.xlsx', '04_observations.xlsx'];
function syntheticFixture() {
  const source = Buffer.from([
    '# 合成工作区文件需求',
    '## 06 ZIP 交付结构与验收标准',
    '交付一个 ZIP 文件，内容应可离线阅读及复核。',
    '',
    '| 文件/目录 | 内容要求 |',
    '| --- | --- |',
    '| README.md | 说明 |',
    ...books.map(name => '| ' + name + ' | 工作簿 |')
  ].join('\n'));
  return {filename:'fixture-requirement.md', source, requiredBooks:books, outputs:Array(5).fill(Buffer.from('Synthetic prose.\n'))};
}

function bundle(mode, value=1) {
  const entries = [['README.md', 'Synthetic file deliverable.\n']];
  books.forEach((name, index) => {
    if (mode === 'missing' && index === 2) return;
    entries.push([name, mode === 'forged' && index === 2 ? Buffer.from('plain text with an XLSX suffix') : workbook(value)]);
  });
  return storedZip(entries);
}

function contextWith(text, key) {
  for (const line of text.split('\n').reverse()) {
    if (!line.startsWith('{')) continue;
    try {
      const row = JSON.parse(line);
      if (row?.[key] !== undefined) return row;
    } catch {
      // A recorded response or prompt may also contain a JSON example.
    }
  }
}

async function deliveryCase(fixture, variant, validArchive) {
  const stats = {plan:0, artifactReplies:0, archivedTextReplies:0, reports:0, changed:false, staffPlanRequested:false};
  const missing = bundle('missing');
  const forged = bundle('forged');
  const shifted = bundle('valid', 2);
  const archive = validArchive || bundle('valid');
  const plannedFilename = 'fixture-delivery.zip';
  let contract, requiredZip, approvedHash, cardSteps = 0;
  let repair = !['resume','empty-contract'].includes(variant);
  const respond = async (names, text, workspace) => {
    const target = path.join(workspace, requiredZip?.path || plannedFilename);
    if (names.includes('submit_plan')) {
      stats.plan++;
      const supplied = contextWith(text, 'deliveryContract')?.deliveryContract;
      assert(supplied, 'The plan did not receive the frozen delivery contract');
      assert.equal(supplied.version, 1);
      if (contract) assert.deepEqual(supplied, contract);
      else contract = supplied;
      requiredZip = supplied.requirements.find(item => item.kind === 'zip');
      assert(requiredZip, 'The original request did not yield a ZIP requirement');
      for (const name of fixture.requiredBooks) {
        assert(requiredZip.entries?.some(item => item.path === name), 'The ZIP requirement omitted a named workbook');
      }
      if (!repair || stats.plan === 1) return tool('submit_plan',textPlan(fixture.outputs),'initial-plan-' + stats.plan);
      const subject = variant === 'unauthorized' ? '../outside.zip' : (requiredZip.path || plannedFilename);
      if (variant === 'unauthorized') await fs.writeFile(path.join(path.dirname(workspace), 'outside.zip'), archive);
      return tool('submit_plan', {nodes:[
        {title:'File deliverable',task:'Assemble verified file fixture',
          deliverables:[{kind:'zip',subject,source:'workspace',requirementId:requiredZip.id}]},
        {title:'Verification note',task:'Write the fixture verification note',deps:[1],
          deliverables:[{kind:'text',subject:'Verification note'}]}
      ]}, 'repair-plan-' + stats.plan);
    }
    if (names.includes('submit_report')) {
      stats.reports++;
      if (variant === 'replaced' && !stats.changed && stats.artifactReplies) {
        await fs.writeFile(target, shifted);
        stats.changed = true;
      }
      return tool('submit_report', {report:'The fixture claims this work is complete.',summary:'Fixture report'}, 'report-' + stats.reports);
    }
    if (text.includes('"assignment":"Write the fixture verification note"')) {
      return message('A synthetic verification note for the packaged fixtures.');
    }
    if (text.includes('"assignment":"Assemble verified file fixture"')) {
      assert(text.includes('"role":"staff"'), 'The file node must exercise the Staff role');
      stats.artifactReplies++;
      assert(!names.includes('submit_plan'), 'Staff received the Chief plan tool');
      if (variant === 'card') {
        assert(names.includes('card'), 'The Staff card fixture lacks its authorized tool');
        const card = 'Fixture ZIP';
        if (cardSteps++ === 0) {
          const html = '<!doctype html><html><body><a download="' + path.basename(target) +
            '" href="data:application/zip;base64,' + archive.toString('base64') + '">Download</a></body></html>';
          return tool('card',{card,do:{create:html}},'fixture-create-card');
        }
        if (cardSteps === 2) {
          const slot = contextWith(text, 'assignment')?.deliverables.find(item => item.kind === 'zip')?.id;
          assert(slot, 'A frozen ZIP slot must be supplied to the Staff');
          return tool('card',{card,do:{deliver:true},deliverable:slot},'fixture-deliver-card');
        }
        approvedHash = sha(archive);
        return message('The isolated result card has been submitted through the card tool.');
      }
      if (variant === 'staff-authority' && !stats.staffPlanRequested) {
        stats.staffPlanRequested = true;
        return tool('submit_plan',textPlan(fixture.outputs),'unauthorized-staff-plan');
      }
      if (variant === 'historical' && stats.artifactReplies === 1) {
        // Replay the old text as the first Staff submission, with no artifact in the workspace.
        await assert.rejects(fs.access(target), {code:'ENOENT'});
        return message(fixture.outputs[0].toString('utf8'));
      }
      const bytes = variant === 'forged' ? forged
        : variant === 'missing' || variant === 'staff-authority' ||
          variant === 'success' && stats.artifactReplies === 1 ? missing : archive;
      await fs.writeFile(target, bytes);
      if (bytes === archive) approvedHash = sha(bytes);
      return message('The isolated workspace candidate is ready.');
    }
    const archived = text.match(/"assignment"\s*:\s*"Archive replay stage ([1-5])"/);
    if (archived) {
      stats.archivedTextReplies++;
      return message(fixture.outputs[Number(archived[1]) - 1].toString('utf8'));
    }
    return message('Synthetic notification');
  };
  return withWorkspace(fixture, respond, async ({host, model, profile, restart}) => {
    const project = 'alpha';
    const {id} = await host.post('/assistant/submit', {
      project, goal:'按照原题所附规格完成交付', files:[fixture.filename], request:randomUUID(),
      ...(variant === 'empty-contract' && {deliveryContract:{version:1,requirements:[]}})
    });
    const reference = {project, id};
    let status = await terminal(host, model, reference);
    let previous;
    if (variant === 'resume') {
      assert.equal(status, 'paused');
      previous = ticketRows(profile, id).ticket;
      assert.equal(stats.plan, 2);
      assert.equal(stats.artifactReplies, 0);
      repair = true;
      const restarted = await restart();
      await restarted.post('/assistant/resume', reference);
      status = await terminal(restarted, model, reference);
    }
    const {ticket, calls} = ticketRows(profile, id);
    assert.equal(ticket.status, status);
    assert.deepEqual(ticket.deliveryContract, contract);
    if (previous) assert.deepEqual(previous.deliveryContract, ticket.deliveryContract);
    assert.equal(stats.archivedTextReplies, 0, 'Staff ran before Chief covered the original ZIP requirement');
    assert.equal(stats.plan, variant === 'resume' ? 3 : 2, 'Only one automatic plan correction per dispatch');
    const success = ['success','resume','historical','card'].includes(variant);
    assert.equal(status, success ? 'done' : 'paused', JSON.stringify({variant,stats,phase:ticket.phase}));
    const progress = ticket.deliveryProgress;
    const nodes = ticket.nodes || [];
    if (success) {
      assert.equal(progress.missing.length, 0);
      assert.equal(progress.fulfilled.length, 2);
      const [result] = progress.fulfilled.filter(item => item.kind === 'zip');
      assert.equal(result.kind, 'zip');
      assert.equal(result.receipt.revision, approvedHash);
      for (const name of fixture.requiredBooks) {
        assert.match(result.receipt.memberRevisions[name], /^[a-f0-9]{64}$/, 'A declared workbook needs its own verified revision');
      }
      assert.equal(nodes[0].attempts, ['success','historical'].includes(variant) ? 2 : 1);
      if (variant === 'card') {
        assert.equal(calls.filter(call => call.name === 'card' && call.status === 'ok').length, 2);
        assert.equal(result.receipt.source, 'card');
        assert(result.receipt.packageRevision, 'The ZIP must bind the exact frozen result card');
      }
    } else {
      assert(!progress?.fulfilled?.some(item => item.kind === 'zip'));
      if (['unauthorized','empty-contract'].includes(variant)) {
        assert.equal(stats.plan, 2);
        assert.equal(stats.artifactReplies, 0);
      } else if (variant === 'replaced') {
        assert(progress.missing.some(item => item.kind === 'zip' && item.reason?.includes('版本')));
        assert(stats.changed, 'The final Chief response never reached the controlled evidence replacement');
      } else {
        assert.equal(nodes[0].attempts, 2);
        const gap = progress.missing.find(item => item.kind === 'zip');
        assert(gap);
        if (variant === 'one-sheet-missing') {
          assert(gap.reason.includes('03_市场覆盖矩阵.xlsx') && /订单簿\s*DEX/i.test(gap.reason), gap.reason);
        }
      }
    }
    if (variant === 'staff-authority') assert(stats.staffPlanRequested);
    const frozen = ticket.sources.find(item => item.path === fixture.filename);
    assert.equal(frozen?.sha256, sha(fixture.source));
    return {
      variant, originalSha256:sha(fixture.source), status, stats, plans:stats.plan,
      attempts:nodes.map(node => node.attempts || 0), tools:calls.length,
      fulfilled:progress?.fulfilled?.map(item => ({kind:item.kind, revision:item.receipt?.revision})) || [],
      missing:progress?.missing?.length || 0,
      missingReasons:progress?.missing?.map(item => item.reason || item.subject) || [],
      fixtureArtifactSha256:success ? approvedHash : undefined,
      verifiedWorkbookCount:success ? fixture.requiredBooks.length : 0,
      artifactOrigin:variant === 'card' ? 'supplied by the fixture through the Staff result-card tool'
        : 'supplied by the isolated workspace fixture, no new research'
    };
  }, {writable:true,cards:variant === 'card'});
}

async function readOriginal(host, project, ticket, original) {
  const chunks = [];
  let offset = 0;
  for (;;) {
    const page = await host.post('/chief/task-original', {project,ticket,id:original.id,sha256:original.sha256,offset});
    assert.equal(page.size,original.size);
    assert.equal(page.sha256,original.sha256);
    const bytes = Buffer.from(page.base64,'base64');
    chunks.push(bytes);
    if (page.nextOffset === undefined) break;
    assert.equal(page.nextOffset,offset + bytes.length);
    assert(page.nextOffset > offset && page.nextOffset < original.size);
    offset = page.nextOffset;
  }
  const bytes = Buffer.concat(chunks);
  assert.equal(bytes.length,original.size);
  assert.equal(sha(bytes),original.sha256);
  return bytes;
}

async function taskOriginals() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const document = pathToFileURL(path.resolve(__dirname,'../../../../docs/overview/task-originals.md'));
  const {machine,location} = await readDocumentedMachine(document, {section:'工单原件状态图',labels:{
    R01:'登记所选原件与版本',R02:'拒绝不可读取的原件',R03:'打开冻结的输入原件',R04:'登记通过核验的交付',
    R05:'标明交付缺项',R06:'打开冻结的交付原件',R07:'拒绝已撤权的原件访问'
  }});
  const fixture = {filename:'invoice.txt',source:Buffer.from('Invoice evidence: original revision.\n')};
  const deliverable = 'reimbursement.csv';
  const archive = Buffer.from('item,amount\npaper,32\n');
  const project = 'alpha';
  const traces = [];
  function observed(trace,event,state) { trace.push({event,state}); }
  for (const mode of ['success','missing']) {
    let sawFrozenSource = false;
    let allowWork;
    const inputOpened = new Promise(resolve => { allowWork = resolve; });
    const respond = async (names,text,workspace) => {
      if (names.includes('submit_plan')) {
        await inputOpened;
        const info = contextWith(text,'deliveryContract').deliveryContract;
        const rule = info.requirements.find(item => item.path === deliverable);
        assert(rule,location('R04'));
        return tool('submit_plan',{nodes:[{title:'Reimbursement',task:'Build the reimbursement file',
          deliverables:[{kind:'file',subject:deliverable,source:'workspace',requirementId:rule.id}]}]},'originals-plan');
      }
      if (names.includes('submit_report')) {
        return tool('submit_report',{report:'Fixture report.',summary:'Reimbursement checked.'},'originals-report');
      }
      if (names.includes('read') && contextWith(text,'assignment')?.assignment === 'Build the reimbursement file' || sawFrozenSource) {
        if (!sawFrozenSource) {
          const context = contextWith(text,'files');
          const source = context?.files?.find(item => item.path === fixture.filename);
          assert(source?.ref,location('R03')+' Missing frozen source in the node');
          sawFrozenSource = true;
          return tool('read',{ref:source.ref},'originals-read');
        }
        assert(text.includes(fixture.source.toString().trim()),location('R03')+' Wrong file reached the model');
        if (mode === 'success') await fs.writeFile(path.join(workspace,deliverable),archive);
        return message('Fixture result.');
      }
      return message('Fixture response.');
    };
    await withWorkspace(fixture,respond,async ({host,model,profile,workspace}) => {
      const goal = '交付一个文件 `'+deliverable+'`。';
      const submit = (files,request) => host.post('/chief/task-submit',{project,goal,files,request});
      const trace = [];
      if (mode === 'success') {
        const request = randomUUID();
        await fs.writeFile(path.join(profile,'outside.txt'),'Private adjacent fixture.');
        await assert.rejects(submit(['../outside.txt'],request),undefined,location('R02'));
        const db = new (require('node:sqlite').DatabaseSync)(path.join(profile,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});
        try {
          assert.equal(db.prepare('SELECT count(*) AS n FROM intake WHERE request=?').get(request).n,0,location('R02'));
        } finally { db.close(); }
        traces.push([{event:'R02',state:'Rejected'}]);
      }
      let reference;
      try {
        const {id} = await submit([fixture.filename],randomUUID());
        reference = {project,id};
        const submitted = await host.post('/chief/detail',reference);
        const input = submitted.originals?.find(item => item.kind === 'input' && item.name === fixture.filename);
        assert(input,location('R01'));
        assert.equal(input.sha256,sha(fixture.source),location('R01'));
        assert.equal(ticketRows(profile,id).ticket.sources[0].sha256,input.sha256,location('R01'));
        observed(trace,'R01','Submitted');
        await fs.writeFile(path.join(workspace,fixture.filename),'The live file changed.');
        assert.deepEqual(await readOriginal(host,project,id,input),fixture.source,location('R03'));
        observed(trace,'R03','Submitted');
      } finally { allowWork(); }

      const status = await terminal(host,model,reference);
      const result = await host.post('/chief/detail',reference);
      if (mode === 'missing') {
        assert.equal(status,'paused',location('R05'));
        assert(result.deliveryProgress?.missing?.some(item => item.subject === deliverable),location('R05'));
        assert(!result.originals.some(item => item.kind === 'output'),location('R05'));
        observed(trace,'R05','Blocked');
      } else {
        assert.equal(status,'done',location('R04'));
        const output = result.originals?.find(item => item.kind === 'output' && item.name === deliverable);
        assert(output,location('R04'));
        assert(result.deliveryProgress.fulfilled.some(item => item.receipt?.revision === output.sha256),location('R04'));
        observed(trace,'R04','Reviewable');
        await fs.writeFile(path.join(workspace,deliverable),'A different file at the same path.');
        assert.deepEqual(await readOriginal(host,project,reference.id,output),archive,location('R06'));
        observed(trace,'R06','Reviewable');
        const settings = JSON.parse(await host.call('loadSettings',[]));
        settings.agentDirectories = [];
        assert(await saveSettings(host.call.bind(host),settings),location('R07'));
        await assert.rejects(readOriginal(host,project,reference.id,output),undefined,location('R07'));
        observed(trace,'R07','Reviewable');
      }
      traces.push(trace);
    },{writable:true});
  }
  for (const trace of traces) machine.verifyTrace(trace);
  const covered = machine.verifyCoverage(traces);
  const corrupted = traces.map(trace => trace.filter(step => step.event !== 'R06'));
  assert.throws(() => machine.verifyCoverage(corrupted),{message:/\[R06\]/});
  return {originalReview:covered, traces};
}

function pdfForShellFixture() {
  const page = 'BT /F1 12 Tf 24 42 Td (Read Shell fixture) Tj ET\n';
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    '<< /Length '+Buffer.byteLength(page)+' >>\nstream\n'+page+'endstream'
  ];
  let pdf = '%PDF-1.4\n';
  const offsets = [];
  for (const [index,object] of objects.entries()) {
    offsets.push(Buffer.byteLength(pdf));
    pdf += (index+1)+' 0 obj\n'+object+'\nendobj\n';
  }
  const start = Buffer.byteLength(pdf);
  return Buffer.from(pdf+'xref\n0 6\n0000000000 65535 f \n'+offsets.map(n=>String(n).padStart(10,'0')+' 00000 n \n').join('')+
    'trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n'+start+'\n%%EOF\n');
}

async function verifyFrozenShellInput(compare) {
  const fixture={filename:'receipt.pdf',source:pdfForShellFixture()};
  let continuePlan;
  const gate=new Promise(resolve=>{continuePlan=resolve;});
  const assignment='Read the selected PDF from the frozen file';
  let sent=false, readFrozen=false;
  const model = async(names,text)=>{
    if(names.includes('submit_plan')) {
      await gate;
      return tool('submit_plan',{nodes:[{title:assignment,task:assignment,deliverables:[{kind:'text',subject:'PDF inventory'}]}]},'selected-plan');
    }
    if(names.includes('submit_report')) return tool('submit_report',{report:'Selected PDF verified.',summary:'Selected PDF verified.'},'selected-report');
    if(contextWith(text,'assignment')?.assignment===assignment) {
      if(!sent) {
        sent=true;
        return tool('shell',{command:'set -eu; test ! -e /input/unselected.txt; printf "FROZEN "; sha256sum /input/receipt.pdf'},'frozen-pdf');
      }
      readFrozen=text.includes('FROZEN '+sha(fixture.source));
      compare('F01',readFrozen,'Selected PDF bytes were not frozen');
      return message('Selected PDF verified.');
    }
    return message('Fixture reply.');
  };
  await withWorkspace(fixture,model,async({host,model,workspace})=>{
    let id;
    try {
      await fs.writeFile(path.join(workspace,'unselected.txt'),'Not selected');
      const submitted=await host.post('/chief/task-submit',{project:'alpha',goal:assignment,
        files:[fixture.filename],request:randomUUID()});
      id=submitted.id;
      await fs.writeFile(path.join(workspace,fixture.filename),'New content at the original location');
    } finally {continuePlan();}
    compare('F01',await terminal(host,model,{project:'alpha',id})==='done'&&readFrozen,'Frozen input fixture did not complete');
  });
}

async function verifyChatAttachmentShell() {
  const dispatch='Inspect the attached originals in your Bash and report their SHA-256 values.';
  const assignment='Verify opaque chat attachment bytes';
  const originals=[
    {name:'scan.pdf',mediaType:'application/pdf',bytes:Buffer.from('%PDF-1.7\nopaque scanned content\0\xff','latin1')},
    {name:'table.xlsx',mediaType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
      bytes:storedZip([['fixture.bin',Buffer.from([0,1,2,255])]])}
  ];
  let dispatched=false, issued=false, readBack=false, manifest;
  const quote=value=>"'"+value.replaceAll("'","'\\''")+"'";
  const respond=async(names,text)=>{
    if(names.includes('send_request') && text.includes(dispatch) && !dispatched){
      dispatched=true;
      return tool('send_request',{chief:'alpha',message:dispatch,brief:dispatch},'chat-attachment-dispatch');
    }
    if(names.includes('submit_plan')){
      manifest=contextWith(text,'chatAttachments')?.chatAttachments;
      assert.equal(manifest?.length,originals.length,'AF05: saved chat originals did not reach the Chief');
      assert.deepEqual(manifest.map(file=>file.sha256),originals.map(file=>sha(file.bytes)));
      assert(manifest.every(file=>file.path.startsWith('/input/attachments/') && file.contentRead===false && !('base64' in file) && !('text' in file)));
      assert.equal(contextWith(text,'shellEnvironment')?.shellEnvironment.workspace.writable,true);
      return tool('submit_plan',{nodes:[{title:assignment,task:assignment,deliverables:[{kind:'text',subject:'Attachment byte verification'}]}]},'chat-attachment-plan');
    }
    if(names.includes('submit_report'))return tool('submit_report',{report:'Chat original bytes verified.',summary:'Chat original bytes verified.'},'chat-attachment-report');
    if(contextWith(text,'assignment')?.assignment===assignment){
      if(!issued){
        issued=true;
        const commands=manifest.flatMap(file=>[
          'sha256sum '+quote(file.path),
          'if printf forbidden >> '+quote(file.path)+' 2>/dev/null; then exit 71; fi'
        ]);
        return tool('shell',{command:['set -eu',...commands,
          'printf DERIVED_FROM_RAW_ATTACHMENT > /work/attachment-derived.txt',
          'test -r /workspace/project.txt',
          'printf WORKSPACE_PERMISSION_PRESERVED > /workspace/attachment-workspace.txt',
          'cat /work/attachment-derived.txt','printf "\\nCHAT_ATTACHMENT_BASH_OK\\n"'].join('; ')},'chat-attachment-shell');
      }
      readBack=text.includes('CHAT_ATTACHMENT_BASH_OK') && originals.every(file=>text.includes(sha(file.bytes)));
      assert(readBack,'AF06: production Bash did not read every exact original or enforce input/work permissions');
      return message('Chat original bytes verified.');
    }
    return message('Fixture reply.');
  };
  return withWorkspace({filename:'project.txt',source:Buffer.from('Existing project file')},respond,async({host,model,profile,workspace})=>{
    assert(await host.call('submitPictures',[dispatch,JSON.stringify(originals.map(file=>({name:file.name,mediaType:file.mediaType,base64:file.bytes.toString('base64')})))]));
    const {DatabaseSync}=require('node:sqlite');
    let id;
    const deadline=Date.now()+60000;
    while(Date.now()<deadline){
      model.check();
      const ledger=path.join(profile,'data','workspace-chiefs','tickets.sqlite3');
      const db=new DatabaseSync(ledger,{readOnly:true});
      try{id=db.prepare('SELECT id FROM ticket WHERE project=?').get('alpha')?.id;}finally{db.close();}
      if(id)break;
      await delay(100);
    }
    assert(id,'AF05: conversation did not create an attachment-bound ticket');
    assert.equal(await terminal(host,model,{project:'alpha',id}),'done');
    assert(readBack);
    const saved=ticketRows(profile,id).ticket;
    assert.equal(saved.sources.length,0,'Chat uploads must not masquerade as selected project files');
    assert.equal(saved.chatAttachments.length,originals.length);
    const objectRoot=path.join(profile,'data','workspace-chiefs','source-originals',sha(Buffer.from('alpha')));
    for(const [index,file] of saved.chatAttachments.entries())assert((await fs.readFile(path.join(objectRoot,file.sha256))).equals(originals[index].bytes));
    assert.equal(await fs.readFile(path.join(workspace,'attachment-workspace.txt'),'utf8'),'WORKSPACE_PERMISSION_PRESERVED');
    assert.equal(await fs.readFile(path.join(profile,'data','workspace-chiefs','work',sha(Buffer.from('alpha')).slice(0,20),id,'shell','attachment-derived.txt'),'utf8'),'DERIVED_FROM_RAW_ATTACHMENT');
    return {ticket:id,originalSha256:originals.map(file=>sha(file.bytes)),inputReadOnly:true,workWritable:true,workspaceWritable:true};
  },{writable:true});
}

async function verifyShellRevocation(compare) {
  const project='alpha';
  const fixture={filename:'fixture.txt',source:Buffer.from('Official file for revocation fixture.\n')};
  const assignment='Observe running Shell after revocation';
  const respond=async(names,text)=>{
    if(names.includes('submit_plan')) return tool('submit_plan',{nodes:[{
      title:assignment,task:assignment,deliverables:[{kind:'text',subject:'Scope result'}]
    }]},'revoke-plan');
    if(names.includes('submit_report')) return tool('submit_report',{report:'Revoked.',summary:'Revoked.'},'revoke-report');
    if(contextWith(text,'assignment')?.assignment===assignment && !text.includes('command_failed') && !text.includes('permission'))
      return tool('shell',{command:'printf started > /work/started; sleep 16; printf late > /work/late'},'revoke-shell');
    return message('');
  };
  return withWorkspace(fixture,respond,async({host,model,profile})=>{
    const {id}=await host.post('/assistant/submit',{project,request:randomUUID(),goal:assignment,files:[]});
    const scratch=path.join(profile,'data','workspace-chiefs','work',sha(Buffer.from(project)).slice(0,20),id,'shell');
    const wait=Date.now()+20000;
    while(Date.now()<wait && !await fs.access(path.join(scratch,'started')).then(()=>true,()=>false)){
      model.check();
      await delay(100);
    }
    compare('F08',await fs.readFile(path.join(scratch,'started'),'utf8')==='started','Shell process never reached its write');
    const running=ticketRows(profile,id).calls.filter(call=>call.name==='shell'&&call.status==='started');
    compare('F08',running.length===1,'Expected exactly one running Shell owner before revocation');
    const owner=running[0];
    const scheduledWriteShouldHavePassed=Date.now()+17000;
    const settings=JSON.parse(await host.call('loadSettings',[]));
    settings.agentDirectories=[];
    compare('F08',await saveSettings(host.call.bind(host),settings),'Grant not revoked');
    const deadline=Date.now()+14000;
    while(Date.now()<deadline){
      const current=ticketRows(profile,id);
      if(current.calls.some(call=>call.id===owner.id&&call.status!=='started') &&
        current.ticket._diagnosticExecutionReturns?.[String(owner.epoch)]?.evidence?.localExecutorStopped===true)break;
      await delay(100);
    }
    const observed=ticketRows(profile,id);
    const completed=observed.calls.find(call=>call.id===owner.id);
    const returned=observed.ticket._diagnosticExecutionReturns?.[String(owner.epoch)];
    const details=()=>JSON.stringify({calls:observed.calls,cancellation:observed.ticket.cancellation,returned,
      epoch:observed.ticket.epoch,status:observed.ticket.status,host:host.diagnostics()});
    compare('F08',observed.ticket.status==='cancelled' && observed.ticket.epoch>owner.epoch &&
      observed.ticket.cancellation?.targetEpoch===owner.epoch,'Revocation did not invalidate the original execution: '+details());
    // syncBindings invalidates the epoch before cancelling its process. The old owner then
    // correctly records stale_cancelled/stale_failed; a stale success is never a stop receipt.
    compare('F08',completed?.epoch===owner.epoch && completed.ended>0 &&
      ['failed','cancelled','stale_failed','stale_cancelled'].includes(completed.status) &&
      ['permission','cancelled'].includes(completed.error),'Shell has no rejected/cancelled owner receipt: '+details());
    compare('F08',returned?.evidence?.ownerReturned===true && returned.evidence.cleanupComplete===true &&
      returned.evidence.localExecutorStopped===true && returned.evidence.unclosedCalls.length===0 &&
      returned.evidence.executorReceipts.some(receipt=>receipt.processStopped===true&&Number.isInteger(receipt.exitCode)),
      'Shell executor exit was not observed after revocation: '+details());
    await delay(Math.max(0,scheduledWriteShouldHavePassed-Date.now()));
    await assert.rejects(fs.access(path.join(scratch,'late')),{code:'ENOENT'});
    await assert.rejects(host.post('/chief/detail',{project,id}),/HTTP 4\d\d/);
    return [{event:'F01',state:'Active'},{event:'F08',state:'Revoked',evidence:{
      callId:owner.id,epoch:owner.epoch,status:completed.status,executorReceipts:returned.evidence.executorReceipts,
      lateWriteObserved:false,subsequentReadDenied:true}}];
  });
}

async function readShellContract() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const {machine,location} = await readDocumentedMachine(
    pathToFileURL(path.resolve(__dirname,'../../../../docs/overview/task-originals.md')),
    {section:'工单 Read 和 Shell 状态图',labels:{
      F01:'登记工单和可读范围', F02:'拒绝越界材料', F03:'读取目录和原件',
      F04:'在工单目录保存并回读中间文件', F05:'拒绝越权路径和原件写入', F06:'暂停工单',
      F07:'重启后复用同一工单目录', F08:'撤权后终止 Shell', F09:'核验交付并回传原对话'
    }});
  const fixture = {filename:'fixture.txt',source:Buffer.from('Official file for directory fixture.\n')};
  const project = 'alpha';
  const outputName = 'inventory.txt';
  const dispatch = 'Read and Shell original files fixture。交付一个文件 `'+outputName+'`。';
  const assignment = 'Check approved original files';
  const result = 'READ_SHELL_INVOICE_INVENTORY_VERIFIED';
  const marker = 'READ_SHELL_WORK_FILE';
  const traces = [];
  const compare = (event,test,message) => assert(test,location(event)+' '+message);
  const work = (profile,id) => path.join(profile,'data','workspace-chiefs','work',sha(Buffer.from(project)).slice(0,20),id,'shell');
  const callsFor = (profile,id) => ticketRows(profile,id).calls;
  let stage = 0, afterRestart = false, dispatchSent = false;
  const command = (script,tag) => tool('shell',{command:script},tag);
  const respond = async (names,text) => {
    if (names.includes('send_request') && text.includes(dispatch) && !dispatchSent) {
      dispatchSent = true;
      return tool('send_request',{chief:project,message:dispatch,brief:dispatch},'read-shell-submit');
    }
    if (names.includes('submit_plan')) {
      const rule = contextWith(text,'deliveryContract')?.deliveryContract.requirements.find(item=>item.path===outputName);
      compare('F09',rule,'Expected the frozen file requirement');
      return tool('submit_plan',{nodes:[{
        title:assignment,task:assignment,deliverables:[{kind:'text',subject:'Inventory result'},
          {kind:'file',subject:outputName,requirementId:rule.id}]
      }]},'read-shell-plan');
    }
    if (names.includes('submit_report')) return tool('submit_report',{report:result,summary:result},'read-shell-report');
    if (contextWith(text,'assignment')?.assignment === assignment) {
      compare('F01',names.includes('read') && names.includes('shell'),'Expected both canonical tools');
      compare('F01',!['read_workspace','bash','pdf_read_page'].some(name=>names.includes(name)),'An old file tool is visible');
      if (afterRestart) {
        if (stage++ === 0) return command('cat /work/review.txt && cp /work/review.txt /work/'+outputName+' && printf "\\nRESUMED_WORK\\n"','read-shell-resume');
        compare('F07',text.includes(marker)&&text.includes('RESUMED_WORK'),'Tool response omitted the persisted marker');
        return message(result);
      }
      if (stage++ === 0) return tool('read',{ref:'workspace/source'},'read-shell-directory');
      if (stage === 2) {
        compare('F03',text.includes(fixture.filename),'Read did not return a bound file');
        return command([
          'set -eu',
          'test "$(head -c 5 /input/invoice.pdf)" = "%PDF-"',
          'test "$(unzip -p /input/invoices.zip invoice.txt)" = "ORIGINAL_ZIP_MEMBER"',
          'printf "'+marker+'" > /work/review.txt',
          'printf "BINARY_ORIGINALS_READ"'
        ].join('\n'),'read-shell-archive');
      }
      if (stage === 3) {
        compare('F03',text.includes('BINARY_ORIGINALS_READ'),'Shell did not read both original formats');
        return command([
          'set -eu',
          'test "$(cat /work/review.txt)" = "'+marker+'"',
          'test ! -e /input/.ssh/secret',
          'test ! -e /input/nested/secret',
          'test ! -e /input/../secret',
          'if (printf altered > /input/fixture.txt) 2>/dev/null; then exit 7; fi',
          'printf "ACCESS_DENIED_AND_WORK_REUSED"'
        ].join('\n'),'read-shell-permissions');
      }
      if (stage === 4) {
        compare('F04',text.includes('ACCESS_DENIED_AND_WORK_REUSED'),'Second Shell call did not see the marker');
        compare('F05',text.includes('ACCESS_DENIED_AND_WORK_REUSED'),'Shell accepted access outside its granted paths');
      }
      return message('The work note is ready.');
    }
    return message(text.includes(result)?result:'Fixture reply.');
  };
  await withWorkspace(fixture,respond,async ({host,model,profile,workspace,restart})=>{
    await fs.writeFile(path.join(workspace,'invoice.pdf'),'%PDF-1.4\nFrozen original fixture.\n');
    await fs.writeFile(path.join(workspace,'invoices.zip'),storedZip([['invoice.txt','ORIGINAL_ZIP_MEMBER\n']]));
    for (const folder of ['.ssh','nested']) {
      await fs.mkdir(path.join(workspace,folder));
      await fs.writeFile(path.join(workspace,folder,'secret'),'EXCLUDED');
    }
    await fs.writeFile(path.join(profile,'secret'),'PRIVATE');
    const settings = JSON.parse(await host.call('loadSettings',[]));
    settings.agentDirectories.push({projectId:'nested',path:path.join(workspace,'nested'),writable:false});
    compare('F05',await saveSettings(host.call.bind(host),settings),'Nested root could not be registered');

    const rejected = randomUUID();
    await assert.rejects(host.post('/chief/task-submit',{project,request:rejected,goal:dispatch,files:['../secret']}));
    const {DatabaseSync} = require('node:sqlite');
    const ledger = path.join(profile,'data','workspace-chiefs','tickets.sqlite3');
    function query(sql,...params) {
      const db = new DatabaseSync(ledger,{readOnly:true});
      try { return db.prepare(sql).all(...params); } finally { db.close(); }
    }
    compare('F02',query('SELECT ticket FROM intake WHERE request=?',rejected).length===0,'Rejected request entered the ledger');
    traces.push([{event:'F02',state:'Rejected'}]);
    const trace = [];
    compare('F01',await host.call('submitText',[dispatch]),'Conversation rejected the request');
    const waitFor = async (event,probe) => {
      const until=Date.now()+60000;
      while (Date.now()<until) {
        model.check();
        const answer=await probe();
        if(answer) return answer;
        await delay(100);
      }
      throw Error(location(event)+' No observation before deadline');
    };
    const row = await waitFor('F01',()=>query('SELECT id FROM ticket WHERE project=?',project)[0]);
    const id = row.id;
    trace.push({event:'F01',state:'Active'});
    const ref = {project,id};
    const paused = await terminal(host,model,ref);
    compare('F03',callsFor(profile,id).some(call=>call.name==='read' && call.status==='ok'),'Directory read not audited');
    for (const event of ['F03','F04','F05']) trace.push({event,state:'Active'});
    compare('F04',await fs.readFile(path.join(work(profile,id),'review.txt'),'utf8')===marker,'Host work directory has unexpected bytes');
    compare('F05',(await fs.readFile(path.join(workspace,fixture.filename))).equals(fixture.source),'The authorized original was changed');
    compare('F06',paused==='paused','Expected a retryable pause before restarting');
    trace.push({event:'F06',state:'Paused'});
    afterRestart=true;
    stage=0;
    host = await restart();
    await host.post('/assistant/resume',ref);
    const done = await terminal(host,model,ref);
    compare('F07',stage>=2&&done==='done','Restarted application did not read from the original task directory');
    trace.push({event:'F07',state:'Active'});
    const detail = await host.post('/chief/detail',ref);
    const output = detail.originals?.find(item=>item.kind==='output'&&item.name===outputName);
    compare('F09',output,'The host failed to verify a file written to the private work directory');
    compare('F09',(await readOriginal(host,project,id,output)).toString()===marker,'The delivered original differs from the verified output');
    const subscription = query('SELECT origin_message_id FROM chief_notification_subscription WHERE ticket=?',id);
    compare('F09',subscription.length===1,'Missing original chat subscription');
    await waitFor('F09',async ()=>{
      const history=JSON.parse(await host.call('loadHistory',[]));
      return history.some(item=>item.id===subscription[0].origin_message_id) &&
        history.some(item=>item.role==='assistant' && String(item.content).includes(result));
    });
    trace.push({event:'F09',state:'Done'});
    traces.push(trace);
  });

  traces.push(await verifyShellRevocation(compare));
  await verifyFrozenShellInput(compare);
  const chatAttachments=await verifyChatAttachmentShell();
  for(const trace of traces) machine.verifyTrace(trace);
  const covered=machine.verifyCoverage(traces);
  assert.throws(()=>machine.verifyCoverage(traces.map(trace=>trace.filter(step=>step.event!=='F05'))),{message:/\[F05\]/});
  return {readShellCoverage:covered,traces,chatAttachments};
}

async function synthetic() {
  const fixture = syntheticFixture();
  const modes = ['success','missing','forged','replaced','unauthorized','staff-authority','resume','card','empty-contract'];
  const single = process.argv.find(value => value.startsWith('--case='))?.split('=')[1];
  if (single) assert(modes.includes(single), 'Unknown synthetic delivery case');
  const recorded = [];
  for (const variant of single ? [single] : modes) recorded.push(await deliveryCase(fixture, variant));
  return {recorded};
}

async function legacyRecovery(fixture, archive, library) {
  const counters = {plan:0, staff:0, report:0};
  const old = historicalResponder(fixture, counters, false);
  let legacy = true, amendments = 0, requirement;
  const delivered = 'fixture-delivery.zip';
  const respond = async (names, text, workspace) => {
    if (legacy) return old(names, text);
    if (names.includes('submit_report')) {
      const repair = contextWith(text, 'deliveryPlanError');
      if (repair) {
        assert.equal(repair.existingNodes.length, 5);
        requirement = repair.deliveryContract.requirements.find(row => row.kind === 'zip');
        assert(requirement);
        amendments++;
        return tool('submit_report',{report:'Add the frozen file requirement to the stopped Staff node.',
          omissions:[{node:'n3',kind:'zip',subject:requirement.path || delivered,requirementId:requirement.id}]},
        'fixture-amend-old-node');
      }
      return tool('submit_report',{report:'Completed the historical file obligation.',summary:'Recovered fixture'},'fixture-final');
    }
    const match = text.match(/"assignment"\s*:\s*"Archive replay stage ([1-5])"/);
    if (match) {
      const text = fixture.outputs[Number(match[1]) - 1].toString('utf8');
      if (match[1] !== '3') return message(text);
      await fs.writeFile(path.join(workspace, requirement.path || delivered), archive);
      return message(archiveQuote(text));
    }
    return message('Synthetic notification');
  };
  return withWorkspace(fixture, respond, async ({host, model, profile, restart}) => {
    const project = 'alpha';
    const {id} = await host.post('/assistant/submit', {
      project, goal:'按已归档的附件完整交付', files:[fixture.filename], request:randomUUID()
    });
    const ref = {project,id};
    assert.equal(await terminal(host, model, ref), 'paused');
    const before = ticketRows(profile, id).ticket;
    assert.equal(before.deliveryContract, undefined);
    assert.deepEqual(before.nodes.map(node => node.attempts), [1,1,1,0,0]);
    legacy = false;
    const updated = await restart();
    await updated.post('/assistant/resume', ref);
    assert.equal(await terminal(updated, model, ref), 'done');
    const after = ticketRows(profile, id).ticket;
    assert.equal(amendments, 1);
    assert.deepEqual(after.nodes.map(node => node.attempts), [1,1,2,1,1]);
    assert.deepEqual(after.nodes.slice(0, 2).map(node => node.textDelivery),
      before.nodes.slice(0, 2).map(node => node.textDelivery));
    const zip = after.deliveryProgress.fulfilled.find(row => row.kind === 'zip');
    assert.equal(zip?.receipt?.revision, sha(archive));
    assert.equal(after.deliveryProgress.missing.length, 0);
    return {variant:'legacy-resume', before:'paused', after:'done', amendments,
      attempts:after.nodes.map(node => node.attempts), fixtureArtifactSha256:zip.receipt.revision};
  }, {library,writable:true});
}

async function main() {
  let receipt;
  if (process.argv.includes('--read-shell-revocation')) {
    receipt={focused:'F08',trace:await verifyShellRevocation((event,test,message)=>assert(test,event+' '+message))};
  } else if (process.argv.includes('--read-shell')) {
    receipt = await readShellContract();
  } else if (process.argv.includes('--task-originals')) {
    receipt = await taskOriginals();
  } else if (process.argv.includes('--historical-baseline')) {
    receipt = {recorded:[await historicalBaseline(false), await historicalBaseline(true)]};
  } else if (process.argv.includes('--historical-replay')) {
    const fixture = await readHistorical(process.env.REDUCTION_TEST_001_DIR);
    fixture.requiredBooks = [...fixture.source.toString('utf8').matchAll(/^\s*\|\s*([^|\s]+\.xlsx)\s*\|/gim)]
      .map(match => match[1]);
    assert.equal(fixture.requiredBooks.length, 3, 'The archived original must still name all three workbooks');
    assert(process.env.REDUCTION_TEST_001_ZIP, 'Supply the verified historical ZIP as a fixture');
    const archive = await fs.readFile(process.env.REDUCTION_TEST_001_ZIP);
    const recorded = [await deliveryCase(fixture, 'historical', archive)];
    const withoutSheet = process.env.REDUCTION_TEST_001_WITHOUT_SHEET_ZIP;
    if (withoutSheet) {
      const altered = await fs.readFile(withoutSheet);
      assert.notEqual(sha(altered), sha(archive));
      const rejected = await deliveryCase(fixture, 'one-sheet-missing', altered);
      recorded.push({...rejected, suppliedZipSha256:sha(altered)});
    }
    const oldLibrary = process.env.REDUCTION_TEST_LEGACY_LIBRARY;
    if (oldLibrary) recorded.push(await legacyRecovery(fixture, archive, oldLibrary));
    receipt = {archivedReceiptSha256:fixture.archivedReceiptSha256, archivedNodeSha256:fixture.outputs.map(sha),
      archivedReportSha256:sha(fixture.report), suppliedZipSha256:sha(archive), recorded};
  } else receipt = await synthetic();
  const library = process.env.REDUCTION_TEST_LIBRARY;
  if (library) receipt.desktopJarSha256 = sha(await fs.readFile(path.join(library, 'desktop.jar')));
  if (process.env.REDUCTION_TEST_EVIDENCE_JSON) {
    await fs.writeFile(process.env.REDUCTION_TEST_EVIDENCE_JSON, JSON.stringify(receipt, null, 2) + '\n', {flag:'wx'});
  }
  console.log(JSON.stringify(receipt));
}

module.exports = {withWorkspace, terminal, ticketRows, contextWith, message, tool};

if (require.main === module) main().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
