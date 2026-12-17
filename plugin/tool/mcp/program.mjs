import vm from 'node:vm';

/**
 * Runs short programs a model writes against the tools it may already call. One environment is
 * kept per owner, so what a program leaves in `memo` is there for the next one. A program reaches
 * a tool as `await tools.name(arguments)`; every such call is handed to `call`, which is where the
 * host applies the same checks as for a tool called on its own. Only what the program passes to
 * `show` goes back to the model.
 */
export function programs({limit = 60000, shownLimit = 12000} = {}) {
  const kept = new Map();
  function environment(owner) {
    let context = kept.get(owner);
    if (!context) { context = vm.createContext({memo: {}, setTimeout, clearTimeout}); kept.set(owner, context); }
    return context;
  }
  function plain(value) {
    if (typeof value === 'string') return value;
    try { return JSON.stringify(value, null, 1) ?? String(value); } catch { return String(value); }
  }
  async function run(owner, code, call, {timeout = limit} = {}) {
    const context = environment(owner), shown = [], calls = [];
    let size = 0, over = false, ended = false;
    context.show = (...values) => {
      for (const value of values) {
        const text = plain(value);
        if (size + text.length > shownLimit) { over = true; shown.push(text.slice(0, Math.max(0, shownLimit - size))); size = shownLimit; return; }
        shown.push(text); size += text.length;
      }
    };
    context.wait = milliseconds => new Promise(resolve => setTimeout(resolve, Math.min(10000, Math.max(0, Number(milliseconds) || 0))));
    context.tools = new Proxy({}, {get: (_, name) => async (given = {}) => {
      if (ended) throw Error('the program has ended');
      if (typeof name !== 'string') return undefined;
      calls.push(name);
      const answer = await call(name, given && typeof given === 'object' ? given : {});
      if (answer?.error) throw Error(String(answer.error));
      return answer?.result;
    }});
    let failure, timer;
    try {
      const script = new vm.Script('(async () => {\n' + code + '\n})()', {filename: 'program.js'});
      const finished = script.runInContext(context, {timeout: 5000});
      await Promise.race([finished, new Promise((_, reject) => { timer = setTimeout(() => reject(Error('the program ran past its time')), timeout); })]);
    } catch (error) {
      failure = error?.message ? String(error.message) : String(error);
    } finally { ended = true; clearTimeout(timer); }
    return {shown, calls, ...(over ? {cut: true} : {}), ...(failure ? {error: failure} : {})};
  }
  return {run, drop: owner => kept.delete(owner)};
}
