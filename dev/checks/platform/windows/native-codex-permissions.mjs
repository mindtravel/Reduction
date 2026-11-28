import assert from "node:assert/strict";
import {readFile} from "node:fs/promises";
import {readDocumentedMachine} from "../../support/model/documented-machine.mjs";

const contract = await readDocumentedMachine(new URL("../../../../docs/plugin/harness/model-harness-protocol.md", import.meta.url), {
  section: "Codex 宿主工具权限状态机",
  labels: {
    NC01: "传递分层指令和权限范围", NC02: "返回已声明的宿主写入请求", NC03: "拒绝未声明的工具请求",
    NC04: "回传写入成功与文件证据", NC05: "回传宿主拒绝且无文件写入", NC06: "使用关联回执完成答复",
  },
});

function textForRole(payload, role) {
  return payload.input.filter(row => row.role === role).flatMap(row => row.content ?? []).map(part => part.text ?? "").join("\n");
}

function conversation(payload) {
  for (const row of payload.input.filter(row => row.role === "user")) {
    for (const part of row.content ?? []) {
      let parsed;
      try { parsed = JSON.parse(part.text); } catch { continue; }
      if (Array.isArray(parsed?.input)) return {part, data: parsed};
    }
  }
  assert.fail("sample prompt has no Reduction conversation data");
}

function verifyScope(payload, sample, choice) {
  // The current app-server serializes baseInstructions and developerInstructions as
  // distinct, ordered developer messages. additional_tools is metadata, not message text.
  const trusted = payload.input.filter(row => row.role === "developer" && row.type !== "additional_tools")
    .map(row => row.content.map(part => part.text ?? "").join("\n"));
  const systemIndex = trusted.findIndex(text => text.includes(sample.system));
  const developerIndex = trusted.findIndex(text => text.includes(sample.developer));
  assert.ok(systemIndex >= 0, "Reduction base instruction is missing from trusted model input");
  assert.ok(developerIndex > systemIndex, "Reduction base and developer instruction order was lost");
  assert.ok(!trusted[systemIndex].includes(sample.developer), "developer instruction was merged into the base instruction");
  const developer = textForRole(payload, "developer");
  assert.ok(developer.includes(sample.developer), "Reduction developer instruction lost its role");
  assert.ok(developer.includes("separate permission scopes"), "host/native permission boundary missing");
  assert.ok(developer.includes("Reduction source-context system instructions have precedence over its developer instructions"), "source instruction precedence was lost at the CLI boundary");
  assert.ok(developer.includes("They do not restrict Reduction host tools"), "local restrictions were not scoped to native tools");
  assert.ok(developer.includes("validates each request"), "host authorization check missing");
  assert.match(developer, /sandbox_mode/, "native sandbox declaration missing");
  assert.match(developer, /read-only/, "native sandbox was expanded");
  assert.match(developer, /approval[^\n]*never/i, "native approval policy was changed");
  const declarations = developer.split("\n").flatMap(line => {
    try { const item = JSON.parse(line); return item.tools ? [item] : []; } catch { return []; }
  });
  assert.equal(declarations.length, 1, "host tool catalog was not passed as a developer instruction");
  assert.equal(declarations[0].tool_choice, choice);
  assert.deepEqual(declarations[0].tools.map(tool => tool.name), ["write_artifact"]);
  assert.deepEqual(declarations[0].tools[0].parameters.required, ["path", "text"]);
  const user = textForRole(payload, "user");
  for (const trusted of [sample.system, sample.developer, "separate permission scopes"]) {
    assert.ok(!user.includes(trusted), "trusted instruction was duplicated as user content");
  }
  for (const untrusted of ["USER_DATA_29", "TOOL_DATA_29"]) {
    assert.ok(!developer.includes(untrusted), "conversation data was promoted to an instruction");
  }
  const {data} = conversation(payload);
  assert.deepEqual(Object.keys(data), ["input"], "tool declarations or instructions remained in the user envelope");
  assert.ok(data.input.every(row => !["system", "developer"].includes(row.role)), "trusted roles remained inside sample data");
  assert.equal(data.input.find(row => row.role === "user").content[0].text, sample.question);
  return data.input;
}

function verifyScenario(sample) {
  const trace = [];
  function step(event, observe) {
    try { trace.push({event, state: observe()}); }
    catch (cause) { throw new Error(contract.location(event) + " — " + cause.message, {cause}); }
    contract.machine.verifyTrace(trace);
  }
  step("NC01", () => { verifyScope(sample.first, sample, "required"); return "Scoped"; });
  if (sample.failure) {
    step("NC03", () => { assert.match(sample.failure, /未声明/); return "Rejected"; });
    return trace;
  }
  step("NC02", () => {
    assert.equal(sample.call.type, "function_call");
    assert.equal(sample.call.name, "write_artifact");
    assert.ok(sample.call.call_id);
    assert.deepEqual(JSON.parse(sample.call.arguments), {path: "artifact.txt", text: "HOST_FILE_BYTES_29"});
    return "Requested";
  });
  step(sample.granted ? "NC04" : "NC05", () => {
    assert.equal(sample.fileExists, sample.granted);
    assert.equal(sample.fileText, sample.granted ? "HOST_FILE_BYTES_29" : null);
    assert.equal(sample.receipt.status, sample.granted ? "success" : "denied");
    const rows = verifyScope(sample.next, sample, "auto");
    const calls = rows.filter(row => row.type === "function_call");
    const receipts = rows.filter(row => row.type === "function_call_output");
    assert.deepEqual(calls, [sample.call], "next sample changed the preceding host request");
    assert.equal(receipts.length, 1, "next sample lost or duplicated the host receipt");
    assert.equal(receipts[0].call_id, sample.call.call_id);
    assert.deepEqual(JSON.parse(receipts[0].output), sample.receipt);
    return "Continued";
  });
  step("NC06", () => { assert.equal(sample.answer, sample.receipt.message); return "Answered"; });
  return trace;
}

const samples = JSON.parse(await readFile(process.argv[2], "utf8"));
assert.equal(samples.length, 3);
assert.ok(samples.some(sample => sample.granted === true) && samples.some(sample => sample.granted === false) && samples.some(sample => sample.failure));
contract.machine.verifyCoverage(samples.map(verifyScenario));

const demoted = structuredClone(samples.find(sample => sample.granted));
demoted.first.input.find(row => row.role === "developer" && row.type !== "additional_tools" && JSON.stringify(row.content).includes(demoted.developer)).role = "user";
assert.throws(() => verifyScenario(demoted), error => error.message.startsWith(contract.location("NC01")));
const demotedBase = structuredClone(samples.find(sample => sample.granted));
demotedBase.first.input.find(row => row.role === "developer" && row.type !== "additional_tools" && JSON.stringify(row.content).includes(demotedBase.system)).role = "user";
assert.throws(() => verifyScenario(demotedBase), error => error.message.startsWith(contract.location("NC01")));
const lostReceipt = structuredClone(samples.find(sample => sample.granted === false));
const received = conversation(lostReceipt.next);
received.data.input = received.data.input.filter(row => row.type !== "function_call_output");
received.part.text = JSON.stringify(received.data);
assert.throws(() => verifyScenario(lostReceipt), error => error.message.startsWith(contract.location("NC05")));
console.log("PASS native Codex permission edges NC01-NC06; demoted instructions and missing denial are rejected");
