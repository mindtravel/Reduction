'use strict';

// A local assistant turn ends only through the host-enforced submit_reply tool.
// Workspace/orchestrator turns (recipient != null) still answer in plain content.
function argumentsFor(summary, full, spoken) {
  const value = {summary, spoken: spoken === undefined ? summary : spoken};
  if (full !== undefined && full !== summary) value.full_reply = full;
  return value;
}

function call(id, summary, full = summary, spoken) {
  return {index: 0, id, type: 'function',
    function: {name: 'submit_reply', arguments: JSON.stringify(argumentsFor(summary, full, spoken))}};
}

function delta(id, summary, full = summary, spoken) {
  return {tool_calls: [call(id, summary, full, spoken)]};
}

function packet(id, summary, full = summary, spoken) {
  return {choices: [{index: 0, delta: delta(id, summary, full, spoken), finish_reason: 'tool_calls'}]};
}

function frame(id, summary, full = summary, spoken) {
  return 'data: ' + JSON.stringify(packet(id, summary, full, spoken)) + '\n\ndata: [DONE]\n\n';
}

module.exports = {call, delta, packet, frame};
