/** Test-only TypeScript loader for the immutable upstream oracle; never loaded by Reduction. */
import {registerHooks} from 'node:module';
import {readFileSync} from 'node:fs';
import ts from '../../../../build/superagent-client/node_modules/typescript/lib/typescript.js';
registerHooks({load(url,context,next){
 if(url.startsWith('file:')&&url.endsWith('.ts'))return {format:'module',shortCircuit:true,
  source:ts.transpileModule(readFileSync(new URL(url),'utf8'),{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.ESNext}}).outputText};
 return next(url,context);
}});
