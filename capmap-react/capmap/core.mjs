// What does not depend on the language: flows, capabilities, what changed, story files and the report.
// The same as capmap-python/capmap/core.py. Change both; tests/shared.sh runs against both.
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

const VERSION = '1', MAX_STEPS = 150;
const VERDICTS = { 'exists': 'Exists', 'extend': 'Extend', 'no evidence found': 'No evidence found', "can't tell": "Can't tell", 'new': 'New' };
const EXAMPLE = '{"title": "...", "criteria": [{"id": "AC1", "text": "..."}]}';

export class Problem extends Error {}
export const sha = s => createHash('sha256').update(s).digest('hex');
export const tight = s => s.replace(/\s+/g, '');
export const oneLine = s => String(s).replace(/\s+/g, ' ').trim();
const cell = s => oneLine(s).replaceAll('|', '\\|');
const slug = s => s.toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '-').replace(/^-|-$/g, '') || 'story';
const dump = o => JSON.stringify(o, null, 2) + '\n';
const count = (n, one, many) => `${n} ${n === 1 ? one : many ?? one + 's'}`;
const isObject = o => o !== null && typeof o === 'object' && !Array.isArray(o);
const isFile = p => fs.statSync(p, { throwIfNoEntry: false })?.isFile() ?? false;
const isFolder = p => fs.statSync(p, { throwIfNoEntry: false })?.isDirectory() ?? false;
const by = (...keys) => (a, b) => { for (const k of keys) { const x = k(a), y = k(b); if (x < y) return -1; if (x > y) return 1; } return 0; };
const stem = p => path.basename(p).replace(/(?<=.)\.[^.]*$/, '');

/** Whole or not at all, so that a stopped run leaves no half file. */
function write(p, text) {
  fs.mkdirSync(path.dirname(path.resolve(p)), { recursive: true });
  const tmp = `${p}.${process.pid}.tmp`; fs.writeFileSync(tmp, text); fs.renameSync(tmp, p);
}
export function load(p) {
  if (!isFile(p)) throw new Problem(`No such file: ${p}`);
  let s; try { s = new TextDecoder('utf-8', { fatal: true }).decode(fs.readFileSync(p)); } catch { throw new Problem(`${p} is not UTF-8 text`); }
  try { return JSON.parse(s); } catch (e) { throw new Problem(`${p} is not valid JSON: ${e.message}`); }
}

export class Unit {
  /** part = a function, component or class, and not a constant or the rest of a file. */
  constructor(id, file, line, end, hash, lines, part = true) { Object.assign(this, { id, file, line, end, hash, lines, part, edges: [], rules: [], exits: [], gaps: [] }); }
}

/** Masks passwords and keys before code is written anywhere. */
class Secrets {
  static NAME = '[\\w.-]*(?:password|passwd|passphrase|secret|token|api_?key|access_?key|private_?key|credential)s?[\\w-]*';
  static ASSIGNED = new RegExp('(' + Secrets.NAME + '["\']?\\]?\\s*(?::\\s*\\w+\\s*)?(?:=|:|,|==|!=|===|!==|\\|\\||\\bor\\b)\\s*[frbu]{0,2})(["\'`])((?:(?!\\2)[^\\\\\\n]|\\\\.)+)\\2', 'gi');
  static KNOWN = /-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$(?![\s\S]))|\b(?:AKIA|ASIA)[A-Z0-9]{16}\b|\bgh[pousr]_\w{30,}|\bgithub_pat_\w{30,}|\bsk[-_][\w-]{20,}|\bxox[abprs]-[\w-]{10,}|\bAIza[\w-]{30,}|\beyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]*|(?<=:\/\/)[^\s:\/@"'{}$]+:[^\s\/@"'{}$]+(?=@)/g;
  static real = v => v.length > 3 && !v.includes(' ') && !/^[\w.\[\]-]*(password|passwd|secret|token|key|credential)[\w.\[\]-]*$|^[.#/?*]|^\$?\{|^%[(s]|^<|^https?:\/\/[^@]*$/i.test(v);
  constructor(texts) {
    this.values = new Set(); this.done = new Map();
    // also mask it where another line uses it, if it is not just a word
    for (const t of texts) for (const m of t.matchAll(Secrets.ASSIGNED)) if (Secrets.real(m[3]) && m[3].length >= 8 && /\d|[^\w\s]/.test(m[3])) this.values.add(m[3]);
    this.anywhere = this.values.size ? new RegExp([...this.values].sort((a, b) => b.length - a.length).map(v => v.replace(/[.*+?^${}()|[\]\\\/-]/g, '\\$&')).join('|'), 'g') : null;
  }
  mask(s) {
    let m = this.done.get(s); if (m === undefined) this.done.set(s, m = this.masked(s)); return m;
  }
  masked(s) {
    s = s.replace(Secrets.KNOWN, '[MASKED]').replace(Secrets.ASSIGNED, (all, a, q, v) => Secrets.real(v) ? a + q + '[MASKED]' + q : all);
    return this.anywhere ? s.replace(this.anywhere, '[MASKED]') : s;
  }
}

/** The code as it is now. Every command reads it again, so nothing can be out of date. */
export class Index {
  constructor(reader, root) {
    this.root = root; this.units = reader.units; this.warnings = reader.warnings; this.calls = reader.calls; this.resolved = reader.resolved;
    this.secrets = new Secrets([...this.units.values()].map(u => u.lines.map(l => l[1]).join('\n')));
    this.inner = new Map();
    for (const u of this.units.values()) for (const [n] of u.lines) { const k = u.file + '\n' + n, old = this.inner.get(k); if (!old || u.lines.length < old.lines.length) this.inner.set(k, u); }
    this.flows = reader.entries.map(e => this.flow(e)).sort(by(f => f.kind, f => f.trigger, f => f.id));
    this.reached = new Set(this.flows.flatMap(f => [...f.units, ...f.left]));
  }
  flow(e) {
    const steps = new Map(), sure = new Map(), starts = new Set(), todo = [[e.unit, 'entry', true]];
    for (let i = 0; i < todo.length; i++) {
      const [id, via, certain] = todo[i];
      if (steps.has(id)) {
        if (certain && !sure.get(id)) { sure.set(id, true); for (const [t, h, s] of this.units.get(id).edges) if (s && h !== 'starts') todo.push([t, h, s]); }
        continue;
      }
      steps.set(id, via); sure.set(id, certain);
      for (const [to, how, s] of this.units.get(id).edges) if (how === 'starts') starts.add(to); else todo.push([to, how, certain && s]);   // starts = a flow of its own, such as what a click does
    }
    let units = [...steps.keys()], left = [];
    if (units.length > MAX_STEPS) { units = [...units.filter(u => sure.get(u)), ...units.filter(u => !sure.get(u))]; left = units.slice(MAX_STEPS); units = units.slice(0, MAX_STEPS); }
    return { id: sha(`${e.kind}|${e.trigger}|${e.unit}`).slice(0, 10), kind: e.kind, trigger: e.trigger, entry: e.unit, units, via: steps, sure, left, starts: [...starts].sort() };
  }
  evidence(u, line, quote) {
    const q = this.secrets.mask(quote), e = { code: u.id, file: u.file, line, hash: u.hash };
    return q.includes('[MASKED]') || tight(q).length < 8 ? e : { ...e, quote: q };
  }
  flowJson(f) {
    const mask = s => this.secrets.mask(s), us = f.units.map(i => this.units.get(i)), possible = u => f.sure.get(u.id) ? {} : { confidence: 'POSSIBLE' };
    const o = { id: f.id, kind: f.kind, trigger: mask(f.trigger), entry: f.entry };
    const item = (u, line, quote, more) => ({ ...more, ...possible(u), evidence: this.evidence(u, line, quote) });
    o.rules = us.flatMap(u => u.rules.map(([l, what, t, q]) => item(u, l, q, { what, text: mask(t) })));
    o.exits = us.flatMap(u => u.exits.map(([l, kind, op, t, q]) => item(u, l, q, { kind, op, target: mask(t) })));
    const gaps = us.flatMap(u => u.gaps.map(([line, t]) => ({ code: u.id, line, text: mask(t) })));
    if (gaps.length) o.gaps = gaps;
    if (f.starts.length) o.triggers_flows = this.flows.filter(x => f.starts.includes(x.entry)).map(x => ({ id: x.id, trigger: mask(x.trigger) }));
    if (f.left.length) o.left_out = f.left;
    o.steps = us.map(u => ({ code: u.id, via: f.via.get(u.id), ...possible(u), file: u.file, line: u.line, hash: u.hash, source: mask(u.lines.map(l => l[1]).join('\n')) }));
    return o;
  }
  exitsOf(f) { return [...new Set(f.units.flatMap(u => this.units.get(u).exits.map(e => `${e[1]} ${e[2]}`)))].sort(); }
  unreached() { return [...this.units.values()].filter(u => u.part && !this.reached.has(u.id) && !/\.__\w+__$/.test(u.id)); }

  // ---- evidence ----
  path(f) {
    let p, r; try { p = fs.realpathSync(path.join(this.root, f)); r = fs.realpathSync(this.root); } catch { return null; }
    return p.startsWith(r + path.sep) && isFile(p) ? p : null;
  }
  /** The line where the quote starts, the nearest one to line. Spacing does not count. */
  find(file, quote, line) {
    const starts = []; let text = '';
    fs.readFileSync(this.path(file), 'utf8').split('\n').forEach((l, n) => { const t = tight(l); for (let i = 0; i < t.length; i++) starts.push(n + 1); text += t; });
    const q = tight(quote), hits = []; for (let i = text.indexOf(q); q && i >= 0; i = text.indexOf(q, i + 1)) hits.push(starts[i]);
    return hits.length ? hits.reduce((a, b) => Math.abs(b - (line || 1)) < Math.abs(a - (line || 1)) ? b : a) : null;
  }
  /** [reason why it does not hold or null, changed, the evidence completed] */
  check(given) {
    const e = isObject(given) ? { ...given } : {}, { quote, code } = e, old = e.hash; let file = e.file;
    if (typeof quote !== 'string' || tight(quote).length < 8) return ['has no quote of at least 8 letters or signs', false, e];
    if (quote.includes('[MASKED]') || this.secrets.mask(quote) !== quote) { e.quote = this.secrets.mask(quote); return ['contains a secret. Quote another line', false, e]; }
    const u = typeof code === 'string' ? this.units.get(code) : undefined;
    if (typeof file !== 'string') file = u?.file;
    if (!file) return [`names ${code || 'no file'}, which is not in the code`, !!old, e];
    file = e.file = file.replaceAll('\\', '/').replace(/^\.\//, '');
    if (!this.path(file)) return [`${file} is not a file in this repository`, !!old, e];
    if (noProof(file)) return [`${file} is documentation, a test, build output or a check file, not proof`, false, e];
    const fileHash = () => createHash('sha256').update(fs.readFileSync(this.path(file), 'latin1').replaceAll('\r\n', '\n'), 'latin1').digest('hex').slice(0, 16);
    const line = this.find(file, quote, Number.isInteger(e.line) ? e.line : u?.line);
    if (!line) return [`the quote is not in ${file}`, !!old && old !== (u ? u.hash : fileHash()), e];
    const comment = /\.(py|pyi|toml|ya?ml|ini|cfg|sh)$/.test(file) ? /^\s*#/ : /\.([cm]?[jt]sx?|java|s?css|less)$/.test(file) ? /^\s*(\/\/|\/?\*|\{\/\*)/ : null;
    if (comment && quote.split('\n').filter(l => l.trim()).every(l => comment.test(l))) return ['quotes a comment. Comments say what code should do', false, e];
    e.line = line; const here = this.inner.get(file + '\n' + line); let now;
    if (here) {
      if (u && u !== here && old === u.hash && u.file === file && u.line <= line && line <= u.end) return [null, false, e];     // it names a larger part around it, which did not change
      e.code = here.id; now = here.hash;
    } else now = fileHash();
    e.hash = old || now;
    return old && old !== now ? ['the code changed after it was judged', true, e] : [null, false, e];
  }
  search(words) {
    const ws = words.flatMap(split).map(w => w.toLowerCase()), hits = [];
    for (const u of this.units.values()) {
      const name = split(u.id).join(' ').toLowerCase(), text = this.secrets.mask(u.lines.map(l => l[1]).join('\n')), low = split(text).join(' ').toLowerCase();
      if (ws.every(w => name.includes(w) || low.includes(w))) hits.push([-(3 * ws.filter(w => name.includes(w)).length + ws.filter(w => low.includes(w)).length), text.length, u]);
    }
    return hits.sort(by(h => h[0], h => h[1], h => h[2].id)).map(h => h[2]);
  }
}
const split = s => s.split(/[^\p{L}\p{N}]+|(?<=[a-z0-9])(?=[A-Z])/u).filter(Boolean);
function noProof(f) {
  const low = f.toLowerCase(), folders = low.split('/').slice(0, -1);
  return /\.(md|rst|adoc|snap|lock|map)$|(^|\/)(test_[^\/]*|[^\/]*_test|conftest)\.py$|\.(test|spec|stories)\.[cm]?[jt]sx?$|(^|\/)(package-lock\.json|(license|licence|changelog)(\.txt)?)$/.test(low)
    || folders.some(x => ['test', 'tests', '__tests__', '__mocks__', 'docs', 'node_modules', 'capmap-out', 'capabilities', 'checks', 'build', 'dist', '.git', '.claude'].includes(x));
}

// ---- index ----
export function index(ix, out) {
  const folder = path.join(out, 'flows'), mask = s => ix.secrets.mask(s); fs.mkdirSync(folder, { recursive: true });
  for (const f of fs.readdirSync(folder)) if (/-[0-9a-f]{10}\.json$/.test(f)) fs.rmSync(path.join(folder, f));
  for (const f of ix.flows) write(path.join(folder, `${slug(f.kind + ' ' + f.trigger).slice(0, 60).replace(/^-+|-+$/g, '')}-${f.id}.json`), dump(ix.flowJson(f)));
  const units = [...ix.units.values()], un = ix.unreached(), kinds = {};
  for (const f of ix.flows) kinds[f.kind] = (kinds[f.kind] ?? 0) + 1;
  const head = [`Files: ${new Set(units.map(u => u.file)).size}`, `Flows: ${ix.flows.length}${ix.flows.length ? ` (${Object.entries(kinds).sort(by(k => k[0])).map(k => k.join(' ')).join(', ')})` : ''}`,
    `Calls: ${ix.calls}, of which ${Math.floor(100 * ix.resolved / Math.max(1, ix.calls))}% are resolved`, `Gaps, where the code decides at run time what to call: ${units.reduce((n, u) => n + u.gaps.length, 0)}`, `Code that no flow reaches: ${count(un.length, 'part')}`];
  const warn = [...ix.warnings.map(w => 'WARNING: ' + w), ...ix.flows.length ? [] : ['WARNING: no flows were found. Stories can still be checked, but look at how this project is started.']];
  const b = ['# What this code does', '', ...head.map(h => '- ' + h), '', ...warn.map(w => `**${w}**\n`), '## Flows', '', '| Id | Kind | Trigger | Starts at | What it touches |', '|---|---|---|---|---|',
    ...ix.flows.map(f => { const u = ix.units.get(f.entry); return `| ${f.id} | ${f.kind} | ${cell(mask(f.trigger))} | ${u.file}:${u.line} | ${ix.exitsOf(f).join(', ') || '-'} |`; }),
    '', '## Code that no flow reaches', '', 'Unused, or started in a way that capmap does not see.', '', ...un.map(u => `- \`${u.id}\` ${u.file}:${u.line}`)];
  write(path.join(out, 'report.md'), b.join('\n') + '\n');
  return [...head, ...warn, '', 'Wrote ' + out].join('\n');
}
export const flows = ix => ix.flows.map(f => `${f.id}  ${f.kind.padEnd(9)} ${ix.secrets.mask(f.trigger).padEnd(50)} ${ix.exitsOf(f).join(', ') || '-'}`).join('\n') || 'No flows.';
export function flow(ix, id) {
  const hit = ix.flows.filter(f => f.id.startsWith(id));
  if (id.length < 4 || !hit.length) throw new Problem(`No flow ${id}. Use the id from capmap flows, at least its first 4 characters.`);
  if (hit.length > 1) throw new Problem('More than one flow starts with ' + id);
  return dump(ix.flowJson(hit[0])).trimEnd();
}
export function search(ix, words) {
  return ix.search(words).slice(0, 30).map(u => {
    const fs = ix.flows.filter(f => f.units.includes(u.id));
    return `${u.id}  ${u.file}:${u.line}\n    ${fs.length ? fs.slice(0, 4).map(f => `${f.id} ${ix.secrets.mask(f.trigger)}`).join('; ') + (fs.length > 4 ? ` and ${fs.length - 4} more` : '') : 'no flow reaches it'}`;
  }).join('\n') || 'Nothing found.';
}

// ---- capabilities ----
/** [state, problems, capability with corrected lines] */
function capability(ix, p) {
  const c = load(p), bad = [], old = [], keys = ['id', 'name', 'description', 'actor', 'flows', 'rules', 'effects'];
  if (!isObject(c)) return ['REJECTED', ['not a JSON object'], {}];
  const missing = keys.filter(k => !(k in c)).sort(), extra = Object.keys(c).filter(k => !keys.includes(k)).sort();
  if (missing.length) bad.push('missing: ' + missing.join(', '));
  if (extra.length) bad.push('unknown: ' + extra.join(', '));
  if (c.id !== path.basename(p).slice(0, -5)) bad.push('id must be the same as the file name');
  for (const k of ['name', 'description', 'actor']) if (k in c && (typeof c[k] !== 'string' || !c[k].trim())) bad.push(k + ' is empty');
  const known = new Set(ix.flows.map(f => f.id)), fs = Array.isArray(c.flows) ? c.flows : [];
  if (!fs.length) bad.push('flows is empty');
  const gone = fs.filter(f => !known.has(f)), items = ['rules', 'effects'].flatMap(k => (Array.isArray(c[k]) ? c[k] : []).map((x, n) => [`${k.slice(0, -1)} ${n + 1}`, x]));
  if (!items.length) bad.push('rules and effects are both empty');
  for (const [at, x] of items) {
    if (!isObject(x) || typeof x.text !== 'string' || !x.text.trim() || !Array.isArray(x.evidence) || !x.evidence.length) { bad.push(at + ' needs a text and evidence'); continue; }
    x.evidence.forEach((e, i) => {
      if (!isObject(e) || !e.code || !e.hash) { bad.push(`${at}: evidence needs code, quote and hash, copied from the flow`); return; }
      const code = e.code; let [why, changed, done] = ix.check(e);
      if (!why && done.code !== code) { why = `the quote is in ${done.code}, not in ${code}`; changed = !ix.units.has(code); }
      if (why) (changed ? old : bad).push(`${at}: ${why} (${code})`); else x.evidence[i] = done;
    });
  }
  if (gone.length && !bad.length) old.push(`its flow ${gone.join(', ')} is gone`);
  return bad.length ? ['REJECTED', bad, c] : old.length ? ['STALE', old, c] : ['OK', [], c];
}
function capabilityFiles(p) {
  if (isFile(p)) return [p];
  if (!isFolder(p)) throw new Problem('No such file or folder: ' + p);
  return fs.readdirSync(p).filter(f => f.endsWith('.json')).sort().map(f => path.join(p, f));
}
const tried = (ix, f) => { try { return capability(ix, f); } catch (e) { if (e instanceof Problem) return ['REJECTED', [e.message], {}]; throw e; } };
export function save(ix, p) {
  const files = capabilityFiles(p), lines = []; let ok = true;
  if (!files.length) throw new Problem('No .json files in ' + p);
  for (const f of files) { const [state, problems] = tried(ix, f); ok &&= state === 'OK'; lines.push(`${state.padEnd(9)} ${f}`, ...problems.map(x => '    ' + x)); }
  return [ok, lines.join('\n')];
}
const digests = ix => new Map(ix.flows.map(f => [f.id, [sha([...f.units].sort().map(u => `${u} ${ix.units.get(u).hash}`).join('\n')).slice(0, 16), f]]));
export function baseline(ix, folder) {
  const [ok, text] = save(ix, folder); if (!ok) throw new Problem('No baseline while a capability is not OK:\n' + text);
  const used = [...new Set(ix.flows.flatMap(f => f.units))].sort();
  const rows = [`# capmap baseline ${VERSION}. Written by capmap baseline, do not edit`, ...[...digests(ix)].sort(by(x => x[0])).map(([i, [h, f]]) => `flow\t${i}\t${h}\t${f.kind}\t${oneLine(ix.secrets.mask(f.trigger))}`), ...used.map(u => `code\t${u}\t${ix.units.get(u).hash}`)];
  const p = path.join(folder, 'capmap-baseline.tsv'); write(p, rows.join('\n') + '\n'); return 'Wrote ' + p;
}
export function delta(ix, folder) {
  const p = path.join(folder, 'capmap-baseline.tsv');
  if (!isFile(p)) throw new Problem(`No baseline in ${folder}. Run capmap baseline ${folder} once its capabilities are reviewed.`);
  const then = new Map(), code = new Map();
  for (const l of fs.readFileSync(p, 'utf8').split(/\r?\n/)) { const c = l.split('\t'); if (c[0] === 'flow' && c.length === 5) then.set(c[1], c.slice(2)); else if (c[0] === 'code' && c.length === 3) code.set(c[1], c[2]); }
  const now = digests(ix), lines = [], covered = new Set(), changed = new Set();
  for (const [id, u] of ix.units) if (code.has(id) ? code.get(id) !== u.hash : ix.reached.has(id)) changed.add(id);
  const users = new Map([...changed].map(u => [u, ix.flows.filter(f => f.units.includes(u)).length])), shared = new Set([...users].filter(x => x[1] > 20).map(x => x[0]));
  for (const f of capabilityFiles(folder)) {
    const [state, problems, c] = tried(ix, f), ids = Array.isArray(c.flows) ? c.flows : []; ids.forEach(i => covered.add(i));
    const mine = [...new Set(ids.filter(i => now.has(i)).flatMap(i => now.get(i)[1].units))].filter(u => changed.has(u) && !shared.has(u)).sort().map(u => '    changed: ' + u);
    if (state !== 'OK') lines.push('REDO     ' + f, ...problems.map(x => '    ' + x), ...mine);
    else if (mine.length || ids.some(i => then.has(i) && now.has(i) && then.get(i)[0] !== now.get(i)[0] && !now.get(i)[1].units.some(u => changed.has(u)))) lines.push('CHECK    ' + f, ...mine.length ? mine : ['    code that it used is gone']);
  }
  for (const u of [...shared].sort()) lines.push(`SHARED   ${u}, used by ${users.get(u)} flows`);
  for (const [i, [h, f]] of [...now].sort(by(x => x[1][1].trigger))) {
    const name = `${i}  ${f.kind} ${ix.secrets.mask(f.trigger)}`, mine = f.units.filter(u => changed.has(u));
    if (!then.has(i)) lines.push('NEW      ' + name);
    else if (then.get(i)[0] !== h && !covered.has(i) && !(mine.length && mine.every(u => shared.has(u)))) lines.push(`CHANGED  ${name}, but not described`);
  }
  for (const [i, c] of [...then].sort(by(x => x[0]))) if (!now.has(i)) lines.push(`GONE     ${i}  ${c[1]} ${c[2]}`);
  return lines.length ? [...ix.warnings.map(w => 'WARNING: ' + w), ...lines].join('\n') : 'Nothing changed since the baseline.';
}

// ---- story ----
/** Brings what a BRD skill wrote into the one structure, or says why not. */
function story(p) {
  const changed = [], problems = [], remarks = [], fail = x => ({ json: null, n: 0, changed: [], problems: [x], remarks: [] }); let m;
  try { m = load(p); } catch (e) { if (!(e instanceof Problem) || !isFile(p)) throw e; return fail(e.message.replace(p + ' is ', '')); }
  if (!isObject(m) || !Array.isArray(m.criteria)) return fail('no list called "criteria" at the top level');
  const rows = m.criteria; if (!rows.length) problems.push('the list "criteria" is empty');
  let title = typeof m.title === 'string' && m.title.trim() ? oneLine(m.title) : null;
  if (!title) { title = slug(stem(p)); changed.push(`title was missing, now "${title}"`); }
  for (const k of Object.keys(m)) if (!['title', 'criteria'].includes(k)) changed.push(`left out the field "${k}"`);
  const ids = rows.map(c => isObject(c) && ['string', 'number'].includes(typeof c.id) ? String(c.id).trim() : ''), used = new Set(), texts = new Map(), out = [];
  rows.forEach((c, i) => {
    const was = ids[i], n = i + 1; let id = was.replace(/[^A-Za-z0-9_.-]+/g, '-').replace(/^-+|-+$/g, '');
    if (!id) { let k = n; while (ids.includes('AC' + k) || used.has('AC' + k)) k++; id = 'AC' + k; changed.push(`criterion ${n} had no usable id, now ${id}`); }
    else if (id !== was) changed.push(`id "${was}" is now ${id}`);
    if (used.has(id)) problems.push('two criteria are called ' + id);
    used.add(id); let text = isObject(c) ? c.text : c;
    if (typeof text !== 'string' || !text.trim()) { problems.push(`${id} has no "text"`); return; }
    if (isObject(c)) for (const k of Object.keys(c)) if (!['id', 'text'].includes(k)) changed.push(`${id}: left out the field "${k}"`);
    text = oneLine(text); const low = text.toLowerCase();
    if (texts.has(low)) remarks.push(`${id} says the same as ${texts.get(low)}`); else texts.set(low, id);
    if (/\b(TBD|TODO|TBC)\b|\?\?/.test(text)) remarks.push(`${id} has an open point: ${text}`);
    out.push({ id, text });
  });
  return { json: problems.length ? null : dump({ title, criteria: out }), n: out.length, changed, problems, remarks };
}
export function storyCommand(p) {
  const { json, n, changed, problems, remarks } = story(p), lines = [...(json ? changed.map(x => '  CHANGED  ' + x) : []), ...remarks.map(x => '  LOOK AT  ' + x), ...problems.map(x => '  PROBLEM  ' + x)];
  if (!json) return [false, [...lines, `NOT READY ${p}: solve the problems and run this again. The file was not changed.`, 'It must look like ' + EXAMPLE].join('\n')];
  if (fs.readFileSync(p, 'utf8') !== json) write(p, json);
  return [true, [...lines, `READY ${p}: ${count(n, 'criterion', 'criteria')}`].join('\n')];
}

// ---- report ----
class Item {
  constructor(id, text) { Object.assign(this, { id, text, judged: false, verdict: null, reason: '', missing: '', limits: [], searched: [], flows: [], proof: [], remarks: [], stale: false, reworded: false, review: null, second: null }); }
  get old() { return this.stale || this.reworded; }
  get unproven() { return ['Exists', 'Extend'].includes(this.verdict) && !this.proof.length && !this.review; }
  get shown() { return this.review && !this.old ? this.review.verdict : !this.judged ? 'Not judged' : this.old ? "Can't tell" : this.verdict + (this.unproven ? ', not proven' : ''); }
  get nearby() { return !this.review && this.shown === 'No evidence found' && this.proof.length > 0; }
  get limited() { return this.limits.length > 0 && this.shown.startsWith('Exists'); }
}
const strings = v => (Array.isArray(v) ? v : [v]).filter(x => typeof x === 'string' && x.trim()).map(oneLine);
const verdict = v => VERDICTS[oneLine(v ?? '').toLowerCase().replaceAll('\u2019', "'")];

/** What a check file says about each criterion, and what of it holds. complete = add keys and hashes to the file. */
function judge(ix, checks, asked, complete) {
  const items = new Map(asked.map(([i, t]) => [i, new Item(i, t)])), general = [], known = new Map(ix.flows.map(f => [f.id, f]));
  if (!Array.isArray(checks.criteria)) return [items, ['no list called "criteria"']];
  for (const r of checks.criteria) {
    const id = isObject(r) ? r.id : null, it = items.get(id);
    if (!it) { general.push(`${id} is not a criterion of this story`); continue; }
    if (it.judged) { general.push(`${id} is there twice. Only the first one counts`); continue; }
    let v = verdict(r.verdict); it.judged = !!v; it.reason = oneLine(r.reason ?? ''); it.missing = oneLine(r.missing ?? ''); it.limits = strings(r.limits); it.searched = strings(r.searched);
    if (!v) { it.remarks.push(`"${oneLine(r.verdict)}" is not a verdict`); continue; }
    if (v === 'New') { v = 'No evidence found'; it.remarks.push('Only a person can say "New", so this counts as "No evidence found"'); }
    it.verdict = v; const key = sha(it.text).slice(0, 8);
    if (typeof r.key === 'string' && r.key !== key) { it.reworded = true; it.remarks.push('The wording of the criterion changed after it was judged. Judge it again and leave out the old key'); } else if (complete) r.key = key;
    (Array.isArray(r.evidence) ? r.evidence : []).forEach((e, n) => {
      const [why, changed, done] = ix.check(e);
      if (why && complete && isObject(e) && 'quote' in e) e.quote = done.quote;         // a secret does not stay in the file
      if (why) { it.stale ||= changed && ['Exists', 'Extend'].includes(v); it.remarks.push(`Evidence ${n + 1}: ${why}`); } else { it.proof.push(done); if (complete) Object.assign(e, done); }
    });
    if (it.unproven && !it.stale) it.remarks.push('Not proven: no quote holds');
    if (v === 'Extend' && !it.missing) it.remarks.push('"missing" does not say what is missing');
    if (v === 'No evidence found' && !it.searched.length) it.remarks.push('"searched" does not say what was searched for');
    for (const f of strings(r.flows)) if (known.has(f)) it.flows.push(known.get(f)); else it.remarks.push('There is no flow ' + f);
    if (isObject(r.review)) {
      const w = r.review, rv = verdict(w.verdict), who = oneLine(w.by ?? '');
      if (rv && who) it.review = { by: who, verdict: rv, conflict: w.conflict === true, note: oneLine(w.note ?? '') }; else it.remarks.push('The review does not count: it needs the name of the person in by, and a verdict');
    } else if (r.review != null) it.remarks.push('The review cannot be read');
  }
  return [items, general];
}
export function report(ix, checkFile, storyFile, out) {
  const checks = load(checkFile); if (!isObject(checks)) throw new Problem(`${checkFile} is not a check file`);
  const { json, problems } = story(storyFile); if (!json) throw new Problem(`${storyFile} cannot be used: ${problems.join('; ')}. Run capmap story ${storyFile}`);
  const s = JSON.parse(json), asked = s.criteria.map(c => [c.id, c.text]), mask = x => ix.secrets.mask(x), before = dump(checks), [items, general] = judge(ix, checks, asked, true);
  if (dump(checks) !== before) write(checkFile, dump(checks));
  const its = [...items.values()], two = checkFile.replace(/\.check\.json$/, '.second.check.json'); let twice = two !== checkFile && isFile(two);
  if (twice) {
    let second = {}; try { const x = load(two); if (isObject(x)) second = x; } catch (e) { if (!(e instanceof Problem)) throw e; general.push(e.message); }
    for (const [i, x] of judge(ix, second, asked, false)[0]) items.get(i).second = x;
    const both = its.filter(a => a.judged && a.second.judged);
    if (both.length && both.every(a => a.reason && a.reason === a.second.reason)) { general.push('The second run has the same words as the first, so it is a copy and does not count'); twice = false; }
  }
  const tally = new Map(); for (const i of its) { const k = !i.judged ? 'not judged' : i.unproven && !i.old ? 'not proven' : i.shown; tally.set(k, (tally.get(k) ?? 0) + 1); }
  const done = its.filter(i => i.review && !i.old).length, b = ['# ' + oneLine(s.title), '', `${count(its.length, 'criterion', 'criteria')}: ${[...tally].map(([k, n]) => `${n} ${k}`).join(', ')}.`, ''];
  const note = [done < its.length ? `**${done} of ${its.length} verdicts confirmed by a person.** The others are proposals.` : '**Every verdict is confirmed by a person.**'];
  const conflicts = its.filter(i => i.review?.conflict).length, limited = its.filter(i => i.limited && !i.review).length, near = its.filter(i => i.nearby).map(i => i.id), remarks = its.reduce((n, i) => n + i.remarks.length, general.length);
  if (conflicts) note.push(`**${conflicts} in conflict with what the code does today.**`);
  if (limited) note.push(`**${limited} ${limited === 1 ? 'exists' : 'exist'} only with limits: is that good enough?**`);
  if (near.length) note.push(`**No evidence found, but nearby code quoted: ${near.join(', ')}. Is it a start?**`);
  if (remarks) note.push(`**capmap has ${count(remarks, 'remark')}, see below.**`);
  b.push(note.join(' ')); if (typeof checks.judged_by === 'string') b.push('', `Proposed by ${oneLine(checks.judged_by)}.`);
  if (twice) {
    const both = its.filter(i => i.judged && i.second.judged), differ = both.filter(i => i.verdict !== i.second.verdict);
    b.push('', `Two runs: they agree on ${both.length - differ.length} of ${its.length}.` + (differ.length ? ` **Look first at ${differ.map(i => i.id).join(', ')}.**` : ''));
  }
  if (general.length) b.push('', 'Remarks on the check file:', '', ...general.map(g => '- ' + mask(g)));
  b.push('', '| | Criterion | Verdict | Status |', '|---|---|---|---|');
  for (const i of its) {
    const st = !i.judged ? 'Open' : i.reworded ? 'Story changed, check again' : i.stale ? 'STALE, check again' : i.review ? 'Confirmed by ' + cell(i.review.by) : 'Proposed' + (!twice ? '' : !i.second.judged ? ', one run only' : i.verdict === i.second.verdict ? ', both runs agree' : ', **runs disagree**: ' + i.second.verdict);
    b.push(`| ${i.id} | ${cell(i.text)} | **${i.shown}**${i.limited ? ', with limits' : i.nearby ? ', nearby code' : ''}${i.review?.conflict ? ', conflict' : ''} | ${st}${i.remarks.length ? ', see remarks' : ''} |`);
  }
  for (const i of its) {
    b.push('', `## ${i.id}: ${i.shown}`, '', '> ' + i.text);
    if (i.review) { b.push('', `${i.review.by}: **${i.review.verdict}**${i.review.note ? '. ' + i.review.note : ''}`); if (i.verdict !== i.review.verdict) b.push('', `The proposal was: ${i.verdict}.`); }
    if (i.reason) b.push('', mask(i.reason));
    if (i.missing) b.push('', '**Missing:** ' + mask(i.missing));
    if (i.limits.length) b.push('', '**Limits**, which the criterion does not mention:', '', ...i.limits.map(x => '- ' + mask(x)));
    if (i.remarks.length) b.push('', '**Remarks by capmap:**', '', ...i.remarks.map(x => '- ' + mask(x)));
    if (i.proof.length && i.verdict === 'No evidence found') b.push('', 'Nearest code, which does not do this, says the proposal:');
    for (const e of i.proof) {
      b.push('', `- \`${e.file}:${e.line}\`${e.code ? ` in \`${e.code}\`` : ''}`, '', '  ~~~~', ...e.quote.split('\n').map(l => '  ' + l), '  ~~~~');
      if (ix.units.has(e.code) && !ix.reached.has(e.code)) b.push('', '  capmap found nothing that runs this code. Check that something does.');
    }
    if (i.flows.length) b.push('', 'Flows:', '', ...i.flows.map(f => `- \`${f.id}\` ${f.kind} ${mask(f.trigger)}`));
    if (i.searched.length) {
      b.push('', 'Searched for:', '');
      for (const w of i.searched.slice(0, 10)) { const h = ix.search([w]); b.push(`- ${mask(w)}: ${!h.length ? 'nothing in the code' : h.slice(0, 3).map(u => `\`${u.id}\` ${u.file}:${u.line}`).join(', ') + (h.length > 3 ? ` and ${h.length - 3} more` : '')}`); }
    }
    if (twice && i.second.judged && i.second.verdict !== i.verdict) b.push('', `**The second run says ${i.second.verdict}:** ${mask(i.second.reason)}`, ...i.second.proof.map(e => `- \`${e.file}:${e.line}\``));
  }
  const p = path.join(out, 'stories', slug(stem(storyFile)) + '.report.md'); write(p, b.join('\n') + '\n');
  const all = [...general, ...its.flatMap(i => i.remarks.map(x => `${i.id}: ${x}`))];
  return b.join('\n').split('\n## ')[0] + (all.length ? `\n\nRecorded with ${count(all.length, 'remark')}:\n` + all.map(x => '  - ' + mask(x)).join('\n') : '') + '\n\nWrote ' + p;
}
