// Keep the existing entry point; the shared contract now exercises the real assembled page,
// both phone and desktop transports, drafts, source text, polling and concurrent archive receipts.
import('../../plugin/standard/tasks/question-inbox-contract.mjs').catch(error=>{
  console.error(error);
  process.exitCode=1;
});
