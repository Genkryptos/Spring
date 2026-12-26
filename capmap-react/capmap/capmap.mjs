#!/usr/bin/env node
// capmap for React. Run it with: node <this file> <command>
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import * as core from './core.mjs';
import { Reader } from './reader.mjs';

const USAGE = `capmap for React - map what React code does, in TypeScript or JavaScript, and check stories against it

  capmap index              read the code in this folder: flows, rules and exits
  capmap flows              list every flow
  capmap flow <id>          one flow with steps, rules and exits
  capmap search <words>     find code and the flows that use it
  capmap save <file|folder> check capability JSON against the code
  capmap delta <folder>     what changed since the capabilities in this folder were accepted
  capmap baseline <folder>  accept them: record the code as it is now
  capmap story <file>       check a story file and write it in the one structure capmap reads
  capmap report <check file> <story file>  record the verdicts, check their quotes and write the report

  --root <folder>   the repository, if not this folder
  --out <folder>    where the results go, if not capmap-out
  --rules <file>    your own rules.json`;

function main(args) {
  const opt = { root: '.', out: 'capmap-out', rules: fileURLToPath(new URL('rules.json', import.meta.url)) }, rest = [];
  while (args.length) {
    const x = args.shift();
    if (['-h', '--help', 'help'].includes(x)) { console.log(USAGE); return 0; }
    if (!x.startsWith('--')) { rest.push(x); continue; }
    if (!Object.hasOwn(opt, x.slice(2)) || !args.length) throw new core.Problem('Unknown option, or no value for it: ' + x);
    opt[x.slice(2)] = args.shift();
  }
  if (!rest.length) { console.log(USAGE); return 0; }
  const cmd = rest.shift(), need = { index: 0, flows: 0, flow: 1, search: 1, save: 1, delta: 1, baseline: 1, story: 1, report: 2 };
  if (!Object.hasOwn(need, cmd)) throw new core.Problem(`Unknown command: ${cmd}\n\n${USAGE}`);
  if (rest.length < need[cmd]) throw new core.Problem('Missing argument.\n\n' + USAGE);
  const done = ([ok, text]) => { console.log(text); return ok ? 0 : 1; };
  if (cmd === 'story') return done(core.storyCommand(rest[0]));
  const root = path.resolve(cmd === 'index' && rest.length ? rest[0] : opt.root);
  if (!fs.statSync(root, { throwIfNoEntry: false })?.isDirectory()) throw new core.Problem('Not a folder: ' + root);
  let ts; try { ts = createRequire(import.meta.url)('typescript'); } catch { throw new core.Problem(`The TypeScript parser is missing. Run: npm install --prefix "${path.dirname(fileURLToPath(import.meta.url))}"`); }
  const ix = new core.Index(new Reader(ts, root, core.load(opt.rules)).read(), root);
  switch (cmd) {
    case 'index': console.log(core.index(ix, opt.out)); break;
    case 'flows': console.log(core.flows(ix)); break;
    case 'flow': console.log(core.flow(ix, rest[0])); break;
    case 'search': console.log(core.search(ix, rest)); break;
    case 'save': return done(core.save(ix, rest[0]));
    case 'delta': console.log(core.delta(ix, rest[0])); break;
    case 'baseline': console.log(core.baseline(ix, rest[0])); break;
    case 'report': console.log(core.report(ix, rest[0], rest[1], opt.out)); break;
  }
  return 0;
}
process.stdout.on('error', e => { if (e.code === 'EPIPE') process.exit(0); throw e; });
try { process.exitCode = main(process.argv.slice(2)); } catch (e) { if (!(e instanceof core.Problem)) throw e; console.error(e.message); process.exitCode = 2; }
