'use strict';

// A local assistant turn ends only through the host-enforced submit_reply tool.
// Workspace/orchestrator turns (recipient != null) still answer in plain content.
function call(id, speech, full = speech) {
  return {index: 0, id, type: 'function',
    function: {name: 'submit_reply', arguments: JSON.stringify({speech_summary: speech, full_reply: full})}};
}

function delta(id, speech, full = speech) {
  return {tool_calls: [call(id, speech, full)]};
}

function packet(id, speech, full = speech) {
  return {choices: [{index: 0, delta: delta(id, speech, full), finish_reason: 'tool_calls'}]};
}

function frame(id, speech, full = speech) {
  return 'data: ' + JSON.stringify(packet(id, speech, full)) + '\n\ndata: [DONE]\n\n';
}

module.exports = {call, delta, packet, frame};
