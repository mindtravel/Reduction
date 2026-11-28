// An isolated Windows loopback proxy. Every model response comes from the real local Dot service.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const dir = process.argv[2];
const events = path.join(dir, 'dot-events.jsonl');
const errorCodes = new Set(['server_error','upstream_error','dot_upstream_error','ECONNRESET','ECONNABORTED','bad_gateway','rate_limit_exceeded','insufficient_quota',
  'request_failed','internal_error','api_error','upstream_connection_error','invalid_request_error','invalid_json_schema','context_length_exceeded','model_not_found','request_timeout','overloaded']);
function record(model, phase, event, status, details={}) {
  fs.appendFileSync(events, JSON.stringify({at:new Date().toISOString(),model,phase,event,status,...details}) + '\n');
}
function phaseOf(body) {
  const latest = (body.input || []).findLast(item => item.role === 'user')?.content?.find(part => typeof part.text === 'string')?.text;
  // Both markers belong to this temporary workspace. The host can wrap its question in a JSON message.
  let text=latest;
  if(latest?.trimStart().startsWith('{')) {
    try {
      const question=JSON.parse(latest).question;
      if(typeof question==='string') text=question;
    } catch {}
  }
  if (text?.includes('采用样本乙')) return 'answer';
  if (text?.includes('隔离验收样本')) return 'question';
  return 'chat';
}
const server = http.createServer(async (request, reply) => {
  if (request.url !== '/v1/responses' || request.method !== 'POST') return reply.writeHead(404).end();
  try {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const content = Buffer.concat(chunks);
    const body = JSON.parse(content);
    if (!['gpt-6.2-astra-dot','gpt-6.2-sol-dot'].includes(body.model)) return reply.writeHead(400).end();
    const phase = phaseOf(body);
    const effort=body.reasoning?.effort;
    const roles=Array.isArray(body.input)?body.input.map(item=>['system','developer','user','assistant'].includes(item.role)?item.role:'other'):undefined;
    record(body.model,phase,'forwarded',undefined,{bytes:content.length,tools:Array.isArray(body.tools)?body.tools.length:0,
      roles,effort:['minimal','low','medium','high','xhigh','max','ultra'].includes(effort)?effort:undefined,
      previous:typeof body.previous_response_id==='string',maxOutput:Number.isInteger(body.max_output_tokens)?body.max_output_tokens:undefined});
    const headers = {...request.headers,host:'127.0.0.1:8788'};
    const upstream = http.request({hostname:'127.0.0.1',port:8788,path:'/v1/responses',method:'POST',headers,agent:false}, response => {
      record(body.model,phase,'upstream',response.statusCode);
      response.on('error', () => reply.destroy());
      const marker = path.join(dir,'hold-first-answer');
      if (phase === 'answer' && response.statusCode === 200 && fs.existsSync(marker)) {
        fs.renameSync(marker, path.join(dir,'answer-cut-claimed'));
        response.once('data', () => {
          response.pause();
          fs.writeFileSync(path.join(dir,'first-answer-held'),'');
        });
        reply.once('close', () => response.destroy());
        return;
      }
      let received=0, tail=Buffer.alloc(0);
      response.on('data', chunk=>{
        received+=chunk.length;
        tail=Buffer.concat([tail,chunk]).subarray(-32768);
      });
      response.once('end',()=>{
        const text=tail.toString('utf8');
        const terminal=['response.completed','response.failed','response.incomplete','error'].find(type=>
          text.includes('"type":"'+type+'"') || text.includes('"type": "'+type+'"'));
        const code=text.match(/"code"\s*:\s*"([a-z0-9_.-]{1,64})"/i)?.[1];
        const reasons=terminal==='response.failed' || response.statusCode>=400 ? Object.entries({
          timeout:/time.?out|timed out|deadline|超时/i,quota:/quota|rate.limit|overload|额度|限流|429/i,
          auth:/unauthori|authenticat|credential|登录|401|403/i,model:/model.not.found|unsupported.model|模型不可用/i,
          gateway:/upstream|bad gateway|service unavailable|502|503/i,
          payload:/invalid.request|unsupported.parameter|reasoning.effort|json.schema|参数/i,
          network:/connection|disconnect|websocket|econnreset|econnaborted|stream.closed|网络|断开|中断/i
        }).filter(([,pattern])=>pattern.test(text)).map(([label])=>label) : undefined;
        record(body.model,phase,'end',response.statusCode,{bytes:received,terminal,code:errorCodes.has(code)?code:undefined,reasons});
      });
      reply.writeHead(response.statusCode,response.headers);
      response.pipe(reply);
    });
    upstream.on('error', () => {
      if (!reply.headersSent) reply.writeHead(502);
      reply.end();
    });
    reply.once('close', () => upstream.destroy());
    upstream.end(content);
  } catch { if (!reply.headersSent) reply.writeHead(400); reply.end(); }
});
server.listen(0,'127.0.0.1',() => {
  fs.writeFileSync(path.join(dir,'dot-port.json'),JSON.stringify({pid:process.pid,port:server.address().port}));
});
