// Reads React code in TypeScript or JavaScript without running it: every function, component and constant,
// what it uses, its rules and its exits. The TypeScript compiler finds what a name refers to.
import fs from 'node:fs';
import path from 'node:path';
import { Unit, sha, tight, oneLine } from './core.mjs';

const EXT = ['.tsx', '.ts', '.jsx', '.js', '.mjs', '.cjs', '.mts', '.cts'];
const LIMITS = new Set(['required', 'min', 'max', 'minLength', 'maxLength', 'pattern', 'disabled', 'accept']);
const CHECKS = new Set(['min', 'max', 'email', 'regex', 'matches', 'required', 'length', 'refine', 'superRefine', 'url', 'uuid', 'nonempty', 'positive', 'oneOf', 'enum', 'gt', 'gte', 'lt', 'lte', 'int']);
const BUILT_IN = new Set([Array, String, Object, Map, Set, Promise, Number, RegExp, Date, Function].flatMap(t => [...Object.getOwnPropertyNames(t.prototype), ...Object.getOwnPropertyNames(t)]).concat(['preventDefault', 'stopPropagation', 'focus', 'log', 'warn', 'error', 'json', 'stringify', 'parse']));

export class Reader {
  constructor(ts, root, rules) {
    Object.assign(this, { ts, root: fs.realpathSync(root), rules, units: new Map(), entries: [], warnings: [], calls: 0, resolved: 0, byNode: new Map(), nodes: new Map(), attrs: new Map(), asked: [], cases: new Map(), configs: new Map(), events: [], passed: [], found: new Map(), lost: new Set() });
    this.exits = rules.exits.map(r => [new RegExp(r.name), r.kind, r.op]);
  }

  // ---- files ----
  files() {
    const skip = new Set([...this.rules.skip_folders, ...this.rules.test_folders, 'node_modules', 'capmap-out', 'capabilities', 'checks']), out = []; this.packages = new Map(); this.manifests = new Map(); const uses = new Set();
    const walk = d => {
      for (const e of fs.readdirSync(path.join(this.root, d), { withFileTypes: true }).sort((a, b) => a.name < b.name ? -1 : 1)) {
        const f = d ? d + '/' + e.name : e.name;
        if (e.isDirectory()) { if (!e.name.startsWith('.') && !skip.has(e.name)) walk(f); continue; }
        if (!e.isFile()) continue;
        if (e.name === 'package.json') try {
          const p = JSON.parse(fs.readFileSync(path.join(this.root, f), 'utf8')); if (p.name) this.packages.set(p.name, d); this.manifests.set(this.abs(d), p);
          for (const k of ['dependencies', 'devDependencies', 'peerDependencies']) for (const x of Object.keys(p[k] ?? {})) uses.add(x);
        } catch { this.warnings.push(`${f} is not valid JSON`); }
        if (EXT.includes(path.extname(f)) && !/\.d\.[cm]?ts$|\.(test|spec|stories|min|config)\.[cm]?[jt]sx?$|(^|\/)(setupTests|reportWebVitals|serviceWorker|vite-env)\.[jt]sx?$/.test(f)) out.push(f);
      }
    };
    walk('');
    for (const [k, label] of Object.entries(this.rules.not_covered)) if (uses.has(k)) this.warnings.push(`${label} is used. This version knows the routes of React Router only, so the pages of ${label} are not listed as flows.`);
    return out;
  }
  abs(f) { return path.join(this.root, f); }

  /** The nearest tsconfig.json or jsconfig.json, for short names of folders such as @/components. */
  config(dir) {
    if (this.configs.has(dir)) return this.configs.get(dir);
    let c = null;
    const read = (f, seen = 0) => {
      const { config } = this.ts.readConfigFile(f, x => fs.readFileSync(x, 'utf8')), o = config?.compilerOptions ?? {}, here = path.dirname(f);
      let r = {};
      if (seen < 5) for (const e of [config?.extends ?? []].flat()) { const p = path.resolve(here, e), g = [p, p + '.json'].find(x => fs.statSync(x, { throwIfNoEntry: false })?.isFile()); if (e.startsWith('.') && g && this.within(g)) r = { ...r, ...read(g, seen + 1) }; }
      if (o.baseUrl) r.base = path.resolve(here, o.baseUrl);
      if (o.paths) { r.paths = o.paths; r.from = o.baseUrl ? path.resolve(here, o.baseUrl) : here; }
      if (seen < 5 && !r.paths) for (const e of config?.references ?? []) { const p = path.resolve(here, e.path ?? ''), g = fs.statSync(p, { throwIfNoEntry: false })?.isDirectory() ? path.join(p, 'tsconfig.json') : p; if (this.within(g) && fs.existsSync(g)) r = { ...read(g, seen + 1), ...r }; }
      return r;
    };
    for (const n of ['tsconfig.json', 'jsconfig.json']) if (!c && fs.existsSync(path.join(dir, n))) try { c = read(path.join(dir, n)); } catch { this.warnings.push(`${path.relative(this.root, path.join(dir, n))} cannot be read`); }
    const up = dir !== this.root && this.within(path.dirname(dir) + path.sep) ? this.config(path.dirname(dir)) : null;
    if (!c?.paths && !c?.base) c = up ?? c; this.configs.set(dir, c); return c;
  }
  within(p) { return (p + path.sep).startsWith(this.root + path.sep); }
  hit(p) {
    if (this.known.has(p)) return p;
    for (const e of EXT) if (this.known.has(p + e)) return p + e;
    const other = p.replace(/\.([cm]?)jsx?$/, ''); if (other !== p) for (const e of EXT) if (this.known.has(other + e)) return other + e;      // TypeScript code imports ./x.js and means ./x.ts
    for (const e of EXT) if (this.known.has(path.join(p, 'index' + e))) return path.join(p, 'index' + e);
    return null;
  }
  /** The table "imports" or "exports" in package.json, which gives files short names. */
  mapped(folder, table, key) {
    if (typeof table === 'string') table = { '.': table }; if (!table || typeof table !== 'object') return null;
    const files = v => typeof v === 'string' ? [v] : Array.isArray(v) ? v.flatMap(files) : v ? [...files(v.default), ...Object.entries(v).filter(e => e[0] !== 'default').flatMap(e => files(e[1]))] : [];
    for (const [k, v] of Object.entries(table).sort((a, b) => b[0].length - a[0].length)) {
      const [a, z] = k.split('*'); if (z === undefined ? k !== key : !(key.startsWith(a) && key.endsWith(z) && key.length >= a.length + z.length)) continue;
      for (const f of files(v)) { const p = path.join(folder, z === undefined ? f : f.replaceAll('*', key.slice(a.length, key.length - z.length))); const h = this.hit(p) ?? this.hit(p.replace(/([\/\\])(dist|build|lib)([\/\\])/, '$1src$3')); if (h) return h; }
    }
    return null;
  }
  module(spec, from) {
    const k = path.dirname(from) + '\n' + spec; if (!this.found.has(k)) this.found.set(k, this.locate(spec.split('?')[0], path.dirname(from))); return this.found.get(k);
  }
  locate(spec, dir) {
    if (spec.startsWith('.')) {
      const p = path.resolve(dir, spec), h = this.hit(p);
      if (!h && !['', '.d.ts', '/index.d.ts', ...EXT, ...EXT.map(e => '/index' + e)].some(e => fs.existsSync(p + e)) && !fs.existsSync(p.replace(/\.[cm]?js$/, '.d.ts'))) this.lost.add(spec);
      return h;
    }
    if (spec.startsWith('#')) for (let d = dir; this.within(d); d = path.dirname(d)) if (this.manifests.has(d)) { const h = this.mapped(d, this.manifests.get(d).imports, spec); if (h) return h; break; }
    const c = this.config(dir);
    for (const [k, to] of Object.entries(c?.paths ?? {}).sort((a, b) => b[0].length - a[0].length)) {
      const [a, z] = k.split('*'); if (z === undefined ? spec !== k : !(spec.startsWith(a) && spec.endsWith(z) && spec.length >= a.length + z.length)) continue;
      for (const t of to) { const h = this.hit(path.resolve(c.from, z === undefined ? t : t.replace('*', spec.slice(a.length, spec.length - z.length)))); if (h) return h; }
    }
    if (c?.base) { const h = this.hit(path.resolve(c.base, spec)); if (h) return h; }
    for (const [name, d] of this.packages) if (spec === name || spec.startsWith(name + '/')) { const e = this.mapped(this.abs(d), this.manifests.get(this.abs(d)).exports, '.' + spec.slice(name.length)); if (e) return e; for (const s of ['', 'src']) { const h = this.hit(path.join(this.abs(d), s, spec.slice(name.length + 1))); if (h) return h; } }
    const short = spec.match(/^[@~]\/(.+)/);                       // set in the bundler and not in a tsconfig
    if (short) for (let d = dir; this.within(d); d = path.dirname(d)) { const h = this.hit(path.join(d, 'src', short[1])) ?? this.hit(path.join(d, short[1])); if (h) return h; }
    if (/^([@~]\/|#)/.test(spec) && !spec.split(/[\/#]/).some(x => this.rules.test_folders.includes(x)) && !/\.(css|scss|sass|less|svg|png|jpe?g|gif|webp|avif|ico|json|woff2?|mp[34]|md|mdx|html|wasm|txt)$/.test(spec)) this.lost.add(spec);
    return null;
  }

  read() {
    const { ts } = this, list = this.files(); this.known = new Set(list.map(f => this.abs(f)));
    const options = { allowJs: true, checkJs: false, noLib: true, types: [], jsx: ts.JsxEmit.Preserve, target: ts.ScriptTarget.Latest, module: ts.ModuleKind.ESNext, moduleResolution: ts.ModuleResolutionKind.Bundler, noEmit: true, skipLibCheck: true, allowImportingTsExtensions: true };
    const host = ts.createCompilerHost(options, true), get = host.getSourceFile.bind(host);
    host.getSourceFile = (f, v) => {
      if (!this.known.has(f)) return undefined;
      // plain JavaScript files often hold JSX, and sometimes Flow types; TypeScript reads both best as .jsx or .tsx
      return /\.[cm]?js$/.test(f) ? ts.createSourceFile(f, fs.readFileSync(f, 'utf8'), v, true, ts.ScriptKind.JSX) : get(f, v);
    };
    host.fileExists = f => this.known.has(f);
    host.resolveModuleNameLiterals = (names, from) => names.map(n => { const f = this.module(n.text, from); return { resolvedModule: f ? { resolvedFileName: f, extension: path.extname(f), isExternalLibraryImport: false } : undefined }; });
    const program = ts.createProgram([...this.known], options, host); this.checker = program.getTypeChecker();
    this.sources = list.map(f => program.getSourceFile(this.abs(f))).filter(Boolean);
    const broken = this.sources.filter(s => s.parseDiagnostics?.length).map(s => this.name(s));
    if (broken.length) this.warnings.push(`${broken.length} file(s) have code that could not be read completely: ${broken.slice(0, 5).join(', ')}`);
    for (const s of this.sources) this.declare(s);
    for (const s of this.sources) this.walk(s, s);
    this.connect(); this.start();
    if (this.lost.size) this.warnings.push(`${this.lost.size} import(s) of the project's own files were not found, so what they lead to is missing from the flows: ${[...this.lost].sort().slice(0, 5).join(', ')}`);
    return this;
  }
  name(s) { return path.relative(this.root, s.fileName).replaceAll(path.sep, '/'); }

  // ---- units ----
  unit(node, s, name, part = true) {
    const base = `${this.name(s)}#${name}`; let id = base; for (let i = 2; this.units.has(id); i++) id = `${base}~${i}`;
    const from = node === s ? 0 : node.getStart(s), a = s.getLineAndCharacterOfPosition(from).line + 1, b = s.getLineAndCharacterOfPosition(node.getEnd()).line + 1;
    this.units.set(id, new Unit(id, this.name(s), a, b, '', [], part)); this.byNode.set(node, id); this.nodes.set(id, node); return id;
  }
  func(n) { const { ts } = this; return !!n && (ts.isArrowFunction(n) || ts.isFunctionExpression(n) || ts.isMethodDeclaration(n) || ts.isFunctionDeclaration(n)); }
  /** A function, also inside a wrapper such as useCallback(() => ...), memo(...) or forwardRef(...). */
  holds(n) {
    const { ts } = this; while (n && (ts.isParenthesizedExpression(n) || ts.isAsExpression(n) || ts.isSatisfiesExpression?.(n))) n = n.expression;
    return this.func(n) || !!n && ts.isCallExpression(n) && n.arguments.some(a => this.holds(a));
  }
  /** this.save = () => ... in a constructor. */
  own(n) { const { ts } = this; return ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isPropertyAccessExpression(n.left) && n.left.expression.kind === ts.SyntaxKind.ThisKeyword && this.holds(n.right); }
  declare(s) {
    const { ts } = this; this.unit(s, s, '(file)', false);
    const word = n => n && (ts.isIdentifier(n) || ts.isStringLiteral(n) || ts.isPrivateIdentifier(n) || ts.isNumericLiteral(n)) ? n.text : null;
    const visit = (n, prefix, top) => {
      let name = null, node = n, part = true;
      if ((ts.isFunctionDeclaration(n) || ts.isMethodDeclaration(n)) && !n.body) return;           // only a signature
      if (ts.isFunctionDeclaration(n)) name = n.name?.text ?? 'default';
      else if (ts.isClassDeclaration(n)) name = n.name?.text ?? 'default';
      else if (ts.isExportAssignment(n)) { if (!ts.isIdentifier(n.expression)) name = 'default'; part = this.holds(n.expression); }
      else if (ts.isVariableDeclaration(n) && n.initializer && ts.isIdentifier(n.name)) { part = this.holds(n.initializer) || ts.isClassExpression(n.initializer); if (top || part) name = n.name.text; }
      else if (ts.isVariableDeclaration(n) && top && n.initializer) {           // const { useUser, useLogin } = configureAuth(...) is one part with several names
        const es = n.name.elements.filter(e => ts.isBindingElement(e) && ts.isIdentifier(e.name));
        if (es.length) { const id = this.unit(n, s, prefix + es.slice(0, 4).map(e => e.name.text).join(','), false); for (const e of es) this.byNode.set(e, id); }
      }
      else if (this.own(n)) { name = n.left.name.text; prefix = prefix.replace(/constructor\.$/, ''); }
      if ((ts.isMethodDeclaration(n) || ts.isGetAccessor(n) || ts.isSetAccessor(n) || ts.isPropertyDeclaration(n) && this.holds(n.initializer) || ts.isPropertyAssignment(n) && this.holds(n.initializer)) && word(n.name)) name = word(n.name);
      if (this.isRoute(n)) { name = 'Route'; part = false; }
      if (ts.isJsxAttribute(n) && /^on[A-Z]/.test(n.name.getText(s)) && n.initializer && ts.isJsxExpression(n.initializer) && n.initializer.expression && this.logic(n.initializer.expression)) { name = `<${n.parent.parent.tagName.getText(s)}>.${n.name.getText(s)}`; part = false; }
      if (name !== null) { const id = this.unit(node, s, prefix + name, part); if (this.own(n)) this.byNode.set(n.left, id); prefix += name + '.'; }
      else if (ts.isPropertyAssignment(n) && ts.isObjectLiteralExpression(n.initializer) && word(n.name)) prefix += word(n.name) + '.';
      const outside = ts.isSourceFile(n) || ts.isVariableStatement(n) || ts.isVariableDeclarationList(n) || ts.isExportAssignment(n) && name === null;
      ts.forEachChild(n, c => visit(c, prefix, top && outside));
    };
    visit(s, '', true);
  }
  /** Code in an event handler itself, and not only the name of a function that is somewhere else. */
  logic(e) { const { ts } = this; while (ts.isParenthesizedExpression(e)) e = e.expression; return this.func(e) || ts.isCallExpression(e) || ts.isConditionalExpression(e) || ts.isBinaryExpression(e); }
  /** <Route path="/a" /> or all of <Route path="/a">...</Route> */
  tag(n) { const { ts } = this; return ts.isJsxElement(n) ? n.openingElement : ts.isJsxSelfClosingElement(n) ? n : null; }
  isRoute(n) {
    const { ts } = this;
    const tag = this.tag(n);
    if (tag) return /(^|\.)\w*Route$/.test(tag.tagName.getText()) && tag.attributes.properties.some(p => ts.isJsxAttribute(p) && ['path', 'index', 'element', 'component'].includes(p.name.getText()));
    if (!ts.isObjectLiteralExpression(n)) return false;
    const has = k => n.properties.some(p => p.name && p.name.getText() === k);
    return (has('path') || has('index')) && ['element', 'Component', 'component', 'lazy', 'loader'].some(has);
  }
  owner(n) { for (; n; n = n.parent) { const u = this.byNode.get(n); if (u) return u; } }

  // ---- what a name refers to ----
  symbol(n) {
    const { ts, checker } = this; let s;
    try {
      s = ts.isShorthandPropertyAssignment(n.parent) && n.parent.name === n ? checker.getShorthandAssignmentValueSymbol(n.parent) : checker.getSymbolAtLocation(n);
      if (s && s.flags & ts.SymbolFlags.Alias) { const a = checker.getAliasedSymbol(s); if (a.declarations?.length) s = a; }
    } catch { return undefined; }
    return s;
  }
  /** The unit that a name stands for. */
  target(n) {
    const { ts } = this; let s = this.symbol(n);
    again: for (let i = 0; s && i < 6; i++) {
      for (const d of s.declarations ?? []) {
        if (this.byNode.has(d)) return this.byNode.get(d);
        if (ts.isShorthandPropertyAssignment(d)) { const v = this.checker.getShorthandAssignmentValueSymbol(d); if (v && v !== s) { s = v.flags & ts.SymbolFlags.Alias ? this.checker.getAliasedSymbol(v) : v; continue again; } }
        if (ts.isPropertyAssignment(d) && ts.isIdentifier(d.initializer)) return this.target(d.initializer);
        if (ts.isExportAssignment(d) && ts.isIdentifier(d.expression)) return this.target(d.expression);
      }
      return null;
    }
    return null;
  }
  /** The name of something from outside this repository: its package or browser object, then the path. null = not from outside, or unknown. */
  outside(e, depth = 0) {
    const { ts } = this; if (depth > 8 || !e) return null;
    while (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isNonNullExpression(e) || ts.isAwaitExpression(e)) e = e.expression;
    if (ts.isPropertyAccessExpression(e)) {
      const b = this.outside(e.expression, depth + 1); if (b === null) return null;
      return ['window', 'globalThis', 'self'].includes(b) ? e.name.text : b + '.' + e.name.text;
    }
    if (ts.isCallExpression(e)) { const b = this.outside(e.expression, depth + 1); return b === null ? null : b + '()'; }
    if (ts.isNewExpression(e)) return this.outside(e.expression, depth + 1);
    if (!ts.isIdentifier(e)) return null;
    let s; try { s = this.checker.getSymbolAtLocation(e); } catch { return null; }
    if (!s?.declarations?.length) return e.text;
    let d = s.declarations[0];
    if (ts.isImportSpecifier(d) || ts.isImportClause(d) || ts.isNamespaceImport(d) || ts.isExportSpecifier(d)) {
      let i = d; while (i && !ts.isImportDeclaration(i) && !ts.isExportDeclaration(i)) i = i.parent;
      const from = i?.moduleSpecifier?.text;
      if (from && !this.module(from, e.getSourceFile().fileName)) return ts.isImportSpecifier(d) && (d.propertyName ?? d.name).text !== 'default' ? `${from}.${(d.propertyName ?? d.name).text}` : from;
      const a = this.checker.getAliasedSymbol(s); d = a.declarations?.[0]; if (!d) return null;
      if (ts.isExportAssignment(d)) return this.outside(d.expression, depth + 1);
    }
    if (ts.isVariableDeclaration(d) && d.initializer && ts.isIdentifier(d.name) && !this.func(d.initializer)) return this.outside(d.initializer, depth + 1);
    if (ts.isBindingElement(d)) {
      let v = d.parent; while (v && !ts.isVariableDeclaration(v) && !ts.isParameter(v)) v = v.parent;
      if (v && ts.isVariableDeclaration(v) && v.initializer) { const b = this.outside(v.initializer, depth + 1); if (b !== null) return ts.isObjectBindingPattern(d.parent) ? b + '.' + (d.propertyName ?? d.name).getText() : b; }
    }
    return e.text === 'dispatch' && ts.isParameter(d) ? 'dispatch' : null;
  }
  /** The value of a constant text, also through names such as paths.home.path. */
  value(e, depth = 0) {
    const { ts } = this; if (!e || depth > 6) return null;
    while (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isSatisfiesExpression?.(e) || ts.isJsxExpression(e)) e = e.expression;
    if (!e) return null;
    if (ts.isStringLiteralLike(e)) return e.text;
    if (ts.isTemplateExpression(e)) return e.head.text + e.templateSpans.map(x => (this.value(x.expression, depth + 1) ?? '${' + oneLine(x.expression.getText()) + '}') + x.literal.text).join('');
    if (ts.isBinaryExpression(e) && e.operatorToken.kind === ts.SyntaxKind.PlusToken) { const [a, b] = [e.left, e.right].map(x => this.value(x, depth + 1) ?? '${' + oneLine(x.getText()) + '}'); return a + b; }
    const d = this.symbol(ts.isPropertyAccessExpression(e) ? e.name : e)?.declarations?.[0];
    return d && (ts.isVariableDeclaration(d) || ts.isPropertyAssignment(d) || ts.isEnumMember(d)) ? this.value(d.initializer, depth + 1) : null;
  }

  // ---- one pass over the code ----
  edge(from, to, how, sure) {
    if (!to || from === to) return; const u = this.units.get(from), old = u.edges.find(e => e[0] === to && (e[1] === 'starts') === (how === 'starts'));
    if (!old) u.edges.push([to, how, sure]); else if (sure && !old[2]) { old[1] = how; old[2] = true; }
  }
  line(n) { return n.getSourceFile().getLineAndCharacterOfPosition(n.getStart()).line + 1; }
  quote(n) { return n.getText().split('\n').map(l => l.trim()).find(Boolean) ?? ''; }
  /** The whole first line, so that a short piece of code can still be quoted. */
  wide(n) { const s = n.getSourceFile(), t = s.text, a = n.getStart(); return t.slice(t.lastIndexOf('\n', a - 1) + 1, (t.indexOf('\n', a) + 1 || t.length + 1) - 1).trim(); }
  rule(n, what, text) { const u = this.units.get(this.owner(n)), l = this.line(n), t = oneLine(text).slice(0, 200); if (!u.rules.some(r => r[0] === l && r[1] === what && r[2] === t)) u.rules.push([l, what, t, this.wide(n)]); }
  gap(n, text) { const u = this.units.get(this.owner(n)), l = this.line(n); if (!u.gaps.some(g => g[0] === l && g[1] === text)) u.gaps.push([l, text]); }

  walk(s, n) {
    const { ts } = this;
    const id = this.byNode.get(n);
    if (id && n !== s) {
      // a part of something larger: a function that is passed on or returned belongs to it. One with a name is used by that name
      const up = this.owner(n.parent);
      if (this.isRoute(n)) this.edge(up, id, 'starts', true);
      else if (ts.isJsxAttribute(n)) this.edge(up, id, 'starts', true);
      else if (ts.isPropertyAssignment(n) || ts.isMethodDeclaration(n) && ts.isObjectLiteralExpression(n.parent)) this.edge(up, id, 'holds', !this.units.get(up).id.endsWith('#(file)') && !this.constant(up));
      else if (ts.isClassDeclaration(n.parent) || ts.isClassExpression(n.parent)) this.edge(up, id, ts.isPropertyDeclaration(n) || !this.lifecycle(n) ? 'holds' : 'called by React', this.lifecycle(n));
    }
    if (ts.isImportDeclaration(n) || ts.isTypeNode(n) || ts.isInterfaceDeclaration(n) || ts.isTypeAliasDeclaration(n)) return;
    if (ts.isIdentifier(n)) this.use(n);
    else if (ts.isCallExpression(n)) this.call(n);
    else if (ts.isNewExpression(n)) { const x = this.outside(n.expression); if (x) this.touch(n, x); }
    else if (ts.isJsxAttribute(n)) this.attribute(n);
    else if (ts.isIfStatement(n)) { if ([n.thenStatement, n.elseStatement].some(b => this.stops(b))) this.rule(n, 'decides', `if (${n.expression.getText()})`); }
    else if (ts.isThrowStatement(n)) this.rule(n, 'refuses', n.getText());
    else if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.AmpersandAmpersandToken && this.jsx(n.right)) this.rule(n, 'shows only if', n.left.getText());
    else if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.EqualsToken && /^(window\.)?(location(\.href)?|document\.(cookie|title))$/.test(n.left.getText())) this.exit(n, n.left.getText().includes('location') ? 'NAVIGATION' : 'BROWSER STORAGE', n.left.getText().includes('location') ? 'go' : 'write', n.right);
    else if (ts.isConditionalExpression(n) && (this.jsx(n.whenTrue) || this.jsx(n.whenFalse))) this.rule(n, 'shows by', n.condition.getText());
    else if (ts.isCaseClause(n)) { const k = this.key(n.expression); if (k) { if (!this.cases.has(k)) this.cases.set(k, new Set()); this.cases.get(k).add(this.owner(n)); } }
    ts.forEachChild(n, c => this.walk(s, c));
  }
  constant(id) { const { ts } = this, n = this.nodes.get(id); return ts.isVariableDeclaration(n) && !this.holds(n.initializer) || ts.isExportAssignment(n) || ts.isPropertyAssignment(n) && !this.func(n.initializer); }
  lifecycle(n) { return /^(render|constructor|component\w+|shouldComponentUpdate|UNSAFE_\w+|getDerivedStateFrom\w+|getSnapshotBeforeUpdate)$/.test(n.name?.getText() ?? ''); }
  jsx(n) { const { ts } = this; while (n && ts.isParenthesizedExpression(n)) n = n.expression; return !!n && (ts.isJsxElement(n) || ts.isJsxSelfClosingElement(n) || ts.isJsxFragment(n)); }
  stops(b) {
    const { ts } = this; if (!b) return false;
    return (ts.isBlock(b) ? b.statements : [b]).some(x => ts.isReturnStatement(x) || ts.isThrowStatement(x) || ts.isContinueStatement(x) || ts.isBreakStatement(x) || ts.isExpressionStatement(x) && ts.isCallExpression(x.expression) && /(^|\.)(set\w*Error\w*|reject|redirect|navigate)$/.test(x.expression.expression.getText()));
  }
  key(e) { const { ts } = this; return ts.isStringLiteralLike(e) ? 'text ' + e.text : this.target(ts.isPropertyAccessExpression(e) ? e.name : e); }

  use(n) {
    const { ts } = this, p = n.parent;
    if (ts.isCaseClause(p) || p.name === n && !ts.isPropertyAccessExpression(p) && !ts.isShorthandPropertyAssignment(p) || ts.isBindingElement(p) && p.propertyName === n || ts.isLabeledStatement(p) || ts.isExportSpecifier(p) || ts.isJsxAttribute(p) || ts.isJsxClosingElement(p)) return;
    const to = this.target(n); if (!to) { this.through(n); return; }
    // agent.Auth.login: the last name says it all, so the whole of agent is not used here
    for (let e = ts.isPropertyAccessExpression(p) && p.name === n ? p : n; ts.isPropertyAccessExpression(e.parent) && e.parent.expression === e; e = e.parent) if (this.target(e.parent.name)) return;
    const handler = this.handler(n);
    this.edge(this.owner(n), to, handler && this.func2(to) ? 'starts' : ts.isJsxOpeningLikeElement(p) ? 'shows' : ts.isCallExpression(p) && p.expression === n || ts.isPropertyAccessExpression(p) && ts.isCallExpression(p.parent) && p.parent.expression === p ? 'calls' : 'uses', true);
  }
  /** login.mutate() in a handler, where the component says const login = useLogin(): the handler uses useLogin. */
  through(n) {
    const { ts } = this; if (ts.isPropertyAccessExpression(n.parent) && n.parent.name === n) return;
    let d = this.symbol(n)?.declarations?.[0]; while (d && (ts.isBindingElement(d) || ts.isObjectBindingPattern(d) || ts.isArrayBindingPattern(d))) d = d.parent;
    if (!d || !ts.isVariableDeclaration(d) || !d.initializer || this.byNode.has(d)) return;
    const from = this.owner(n); if (from === this.owner(d)) return;
    let c = n; while (ts.isPropertyAccessExpression(c.parent)) c = c.parent; if (!ts.isCallExpression(c.parent) || c.parent.expression !== c) return;
    let e = d.initializer; while (ts.isAwaitExpression(e) || ts.isCallExpression(e)) e = e.expression;
    this.edge(from, this.target(ts.isPropertyAccessExpression(e) ? e.name : e), 'uses the result of', true);
  }
  func2(id) { const n = this.nodes.get(id); return this.func(n) || this.holds(n.initializer ?? n.right); }
  /** The attribute if this name is all of an event handler, such as onClick={save} or onClick={this.save}. */
  handler(n) {
    const { ts } = this; let e = n; if (ts.isPropertyAccessExpression(e.parent) && e.parent.name === e) e = e.parent;
    return ts.isJsxExpression(e.parent) && ts.isJsxAttribute(e.parent.parent) && /^on[A-Z]/.test(e.parent.parent.name.getText()) ? e.parent.parent : null;
  }
  attribute(n) {
    const { ts } = this, el = n.parent.parent, tag = el.tagName, name = n.name.getText(), lower = ts.isIdentifier(tag) && /^[a-z]/.test(tag.text);
    if (LIMITS.has(name) && !(name === 'pattern' && !lower)) this.rule(n, name === 'disabled' ? 'disabled if' : 'input must fit', `${name}${n.initializer ? '=' + n.initializer.getText() : ''}`);
    if (!n.initializer || !ts.isJsxExpression(n.initializer) || !n.initializer.expression) return;
    const e = n.initializer.expression, to = this.byNode.get(n) ?? this.target(ts.isPropertyAccessExpression(e) ? e.name : e), child = lower ? null : this.target(ts.isPropertyAccessExpression(tag) ? tag.name : tag);
    const prop = to ? null : this.prop(e), give = to ?? (this.func(e) ? this.owner(n) : prop);
    if (child && give) { const k = child + ' ' + name; if (!this.attrs.has(k)) this.attrs.set(k, []); this.attrs.get(k).push(give); }
    if (prop && lower && /^on[A-Z]/.test(name)) this.passed.push([this.owner(n), ...prop, [this.component(n), `${name} <${tag.getText()}>${this.label(el)}`]]);
    if (/^on[A-Z]/.test(name) && to && (this.byNode.has(n) || this.func2(to))) this.events.push([this.component(n), `${name} <${tag.getText()}>${this.label(el)}`, to]);
  }
  /** What a user reads on it, so that a person recognises the button. */
  label(el) {
    const { ts } = this, given = k => { const a = el.attributes.properties.find(p => ts.isJsxAttribute(p) && p.name.getText() === k); return a?.initializer ? this.value(a.initializer) : null; };
    const text = ts.isJsxOpeningElement(el) && !/^(form|Form|div|section|ul|main)$/.test(el.tagName.getText()) ? el.parent.children.filter(ts.isJsxText).map(c => c.text).join(' ') : '';
    const l = oneLine(text.replace(/&nbsp;/g, ' ')) || given('aria-label') || given('label') || given('title') || given('placeholder') || given('name') || given('id'); return l ? ` "${l.slice(0, 40)}"` : '';
  }
  /** The outermost named thing around it. */
  component(n) { let last = null; for (let p = n.parent; p; p = p.parent) { const u = this.byNode.get(p); if (u && !this.nodes.get(u).fileName) last = u; } return last ? last.split('#')[1] : path.basename(this.name(n.getSourceFile())); }

  call(n) {
    const { ts } = this, f = n.expression, u = this.owner(n);
    if (f.kind === ts.SyntaxKind.ImportKeyword) { this.imported(n, u); return; }
    if (f.kind === ts.SyntaxKind.SuperKeyword) return;
    this.calls++; const to = this.target(ts.isPropertyAccessExpression(f) ? f.name : f), x = this.outside(f), last = ts.isPropertyAccessExpression(f) ? f.name.text : ts.isIdentifier(f) ? f.text : null;
    if (CHECKS.has(last) && ts.isPropertyAccessExpression(f) && /^(zod|yup|joi|valibot|superstruct)\b/i.test(this.outside(f) ?? '')) this.rule(f.name, 'input must fit', f.name.getText() + '(' + n.arguments.map(a => a.getText()).join(', ') + ')');
    if (x !== null) { this.resolved++; this.touch(n, x); }
    if (to) { if (x === null) this.resolved++; if (this.nodes.get(to) && ts.isParameter(this.nodes.get(to))) return; return; }
    if (x !== null) return;
    const prop = this.prop(f); if (prop) { this.resolved++; this.asked.push([u, ...prop, n]); return; }
    if (last && BUILT_IN.has(last) || ts.isFunctionExpression(f) || ts.isParenthesizedExpression(f)) { this.resolved++; return; }
    if (ts.isElementAccessExpression(f)) this.gap(n, `${oneLine(f.getText()).slice(0, 80)}() is chosen at run time`);
    else if (ts.isIdentifier(f) && this.local(f)) this.resolved++;                 // setOpen from useState, or a function that was passed in
  }
  local(f) { let s; try { s = this.checker.getSymbolAtLocation(f); } catch { return false; } const d = s?.declarations?.[0]; return !!d && (this.ts.isBindingElement(d) || this.ts.isParameter(d)); }
  /** [component, name] if this is something a parent passes in: props.onSave, this.props.onSave, or onSave from ({ onSave }). */
  prop(f) {
    const { ts } = this, of = n => { for (let p = n; p; p = p.parent) { const u = this.byNode.get(p); if (u && (ts.isClassDeclaration(p) || !this.byNode.get(this.top(p)) || p === this.top(p))) return u; } };
    if (ts.isPropertyAccessExpression(f) && /^(this\.)?props$/.test(f.expression.getText())) return [of(f), f.name.text];
    if (!ts.isIdentifier(f)) return null;
    let s; try { s = this.checker.getSymbolAtLocation(f); } catch { return null; }
    const d = s?.declarations?.[0]; if (!d || !ts.isBindingElement(d)) return null;
    let v = d.parent; while (v && !ts.isParameter(v) && !ts.isVariableDeclaration(v)) v = v.parent;
    if (v && ts.isParameter(v) && v.parent.parameters[0] === v && this.whole(v.parent) || v && ts.isVariableDeclaration(v) && /^(this\.)?props$/.test(v.initializer?.getText() ?? '')) return [of(v), (d.propertyName ?? d.name).getText()];
    return null;
  }
  /** This function is all of a named part, also inside memo(...). A function between two tags is not. */
  whole(f) { const { ts } = this; for (let p = f; p; p = p.parent) { if (this.byNode.has(p)) return !ts.isJsxAttribute(p); if (p !== f && !ts.isCallExpression(p) && !ts.isParenthesizedExpression(p) && !ts.isAsExpression(p)) return false; } return false; }
  top(n) { let last = n; for (let p = n; p && !this.ts.isSourceFile(p); p = p.parent) if (this.byNode.has(p)) last = p; return last; }

  imported(n, u) {
    const { ts } = this, spec = n.arguments[0]; if (!spec || !ts.isStringLiteralLike(spec)) { this.gap(n, 'import() of a file that is chosen at run time'); return; }
    const f = this.module(spec.text, n.getSourceFile().fileName); if (!f) return;
    const s = this.sources.find(x => x.fileName === f), m = s && this.checker.getSymbolAtLocation(s); if (!m) return;
    const all = this.checker.getExportsOfModule(m), use = all.filter(e => /^(default|loader|action|clientLoader|clientAction|Component|ErrorBoundary)$/.test(e.name));
    for (let e of use.length ? use : all) { if (e.flags & ts.SymbolFlags.Alias) e = this.checker.getAliasedSymbol(e); for (const d of e.declarations ?? []) this.edge(u, this.byNode.get(d) ?? (ts.isExportAssignment(d) ? this.target(d.expression) : null), 'loads', true); }
  }

  touch(n, x) {
    if (x === 'fetch' || this.exits.some(r => r[2] === 'method' && r[0].test(x))) {
      const o = n.arguments?.find(a => this.ts.isObjectLiteralExpression(a)), of = k => { const p = o?.properties.find(p => p.name?.getText() === k); return p && this.ts.isPropertyAssignment(p) ? p.initializer : p ? p.name : null; };
      const m = of('method'), v = m ? this.value(m) : 'GET', first = n.arguments?.[0];
      this.exit(n, 'HTTP CALL', v === null ? 'call' : /^(get|head|options)$/i.test(v) ? 'read' : 'write', first === o ? of('url') : first, v && v !== 'GET' ? v.toUpperCase() + ' ' : ''); return;
    }
    for (const [re, kind, op] of this.exits) if (re.test(x)) { if (/\(\)$/.test(x) || !/\.(useNavigate|useHistory|useRouter)$/.test(x)) this.exit(n, kind, op, n.arguments?.[0]); break; }
    if (/(^|\.)dispatch$|useDispatch\(\)$/.test(x) && n.arguments?.[0] && this.ts.isObjectLiteralExpression(n.arguments[0])) {
      const t = n.arguments[0].properties.find(p => p.name?.getText() === 'type'); if (t?.initializer) this.sent = [...this.sent ?? [], [this.owner(n), this.key(t.initializer)]];
    }
  }
  exit(n, kind, op, arg, before = '') {
    const text = arg ? this.value(arg) ?? oneLine(arg.getText()) : ''; const u = this.units.get(this.owner(n));
    u.exits.push([this.line(n), kind, op, (before + text).slice(0, 120), this.wide(n)]);
  }

  /** What only shows when all the code was read: what parents pass in, and which reducer handles an action. */
  connect() {
    const same = new Map();                                          // functions by the last part of their name, in one file: mapDispatchToProps.onLoad
    for (const [id] of this.units) { const [f, name] = id.split('#'), k = f + ' ' + name.split('.').pop(); if (name.includes('.')) { if (!same.has(k)) same.set(k, []); same.get(k).push(id); } }
    const given = (u, component, name, seen = new Set()) => {
      const k = component + ' ' + name; if (seen.has(k)) return []; seen.add(k);
      const direct = (this.attrs.get(k) ?? []).flatMap(g => typeof g === 'string' ? [g] : given(g[0], ...g, seen));
      return [...new Set([...direct, ...(same.get(u.split('#')[0] + ' ' + name) ?? []).filter(x => /^map\w*Dispatch\w*\.|^mapActions/i.test(x.split('#')[1]))])];
    };
    for (const [u, component, name, n] of this.asked) {
      const g = name === 'children' ? null : given(u, component, name); if (!g) continue;          // children() runs code of the component around it
      if (g.length > 5) this.gap(n, `${name}() is passed in, and ${g.length} places pass something different`); else for (const x of g) this.edge(u, x, 'calls what is passed in', g.length === 1);
      if (!g.length) this.gap(n, `${name}() is passed in, and capmap does not see from where`);
    }
    const told = new Set(this.events.map(e => e[2]));                 // <Button onPress={save}> is an event already, so onClick={onPress} in Button is not another one
    for (const [u, component, name, e] of this.passed) for (const x of given(u, component, name)) if (!told.has(x)) { this.edge(u, x, 'starts', true); this.events.push([...e, x]); }
    for (const [u, k] of this.sent ?? []) for (const c of this.cases.get(k) ?? []) this.edge(u, c, 'handled by', false);
    for (const [id, u] of this.units) {
      const n = this.nodes.get(id), s = n.getSourceFile(), own = [];
      if (!n.fileName) for (const c of this.children(n)) own.push([c.getStart(s), c.getEnd()]);
      let text = n.getText(s), from = n.getStart(s);
      if (n.fileName) { const parts = [...n.statements].filter(x => !this.ts.isImportDeclaration(x) && !this.inside(x)); text = parts.map(x => x.getText(s)).join('\n'); const nos = new Set(parts.flatMap(x => { const a = this.line(x), b = s.getLineAndCharacterOfPosition(x.getEnd()).line + 1; return Array.from({ length: b - a + 1 }, (_, i) => a + i); })); u.lines = s.text.split(/\r?\n/).map((l, i) => [i + 1, l]).filter(([i]) => nos.has(i)); }
      else if (own.length) {                                          // a class without its methods, or a route without the routes inside it
        let t = '', at = from; const all = s.text; for (const [a, b] of own) { t += all.slice(at, a); at = b; } text = t + all.slice(at, n.getEnd());
        const gone = new Set(own.flatMap(([a, b]) => { const x = s.getLineAndCharacterOfPosition(a).line + 1, y = s.getLineAndCharacterOfPosition(b).line + 1; return Array.from({ length: y - x + 1 }, (_, i) => x + i); }));
        u.lines = s.text.split(/\r?\n/).map((l, i) => [i + 1, l]).filter(([i]) => i >= u.line && i <= u.end && !gone.has(i));
      } else u.lines = s.text.split(/\r?\n/).slice(u.line - 1, u.end).map((l, i) => [u.line + i, l]);
      u.hash = sha(tight(text)).slice(0, 16);
    }
  }
  children(n) {
    const { ts } = this;
    if (ts.isClassDeclaration(n)) return n.members.filter(m => this.byNode.has(m));
    if (ts.isJsxElement(n)) { const out = [], visit = x => { if (x !== n && this.isRoute(x)) out.push(x); else ts.forEachChild(x, visit); }; visit(n); return out; }
    if (!ts.isObjectLiteralExpression(n)) return [];
    return n.properties.filter(p => p.name?.getText() === 'children' && this.isRoute(n));
  }
  inside(x) { const { ts } = this; if (this.byNode.has(x)) return true; return ts.isVariableStatement(x) && x.declarationList.declarations.some(d => this.byNode.has(d)); }

  // ---- where a flow starts ----
  start() {
    const { ts } = this, seen = new Set(), add = (kind, trigger, unit) => { const k = kind + trigger + unit; if (!seen.has(k)) { seen.add(k); this.entries.push({ kind, trigger, unit }); } };
    const join = (a, b) => b.startsWith('/') ? b : (a.replace(/\/?\*?$/, '') + '/' + b).replace(/\/+/g, '/').replace(/(?<=.)\/$/, '');
    for (const [n, id] of this.byNode) {
      const s = n.getSourceFile();
      if (!n.fileName && this.isRoute(n)) {
        const own = x => { const a = ts.isObjectLiteralExpression(x) ? x.properties.find(p => p.name?.getText() === 'path') : this.tag(x).attributes.properties.find(p => ts.isJsxAttribute(p) && p.name.getText() === 'path'); return a?.initializer ? this.value(a.initializer) ?? '${' + oneLine(a.initializer.getText().replace(/^\{|\}$/g, '')) + '}' : ''; };
        let full = own(n);
        for (let p = n.parent; p && !full.startsWith('/') && !this.func(p); p = p.parent) if (this.isRoute(p)) full = join(own(p), full);
        add('ROUTE', full.startsWith('/') || full.startsWith('$') ? full : '/' + full, id);
      }
      if (n.fileName && n.statements.some(x => /\b(createRoot|hydrateRoot)\s*(<[^>]*>)?\(|\bReactDOM\s*\.\s*(render|hydrate)\(|\bAppRegistry\.registerComponent\(|^\s*(render|hydrate)\(\s*</.test(ts.isImportDeclaration(x) ? '' : this.byNode.has(x) ? '' : x.getText(s)))) add('START', this.name(s), id);
    }
    for (const [c, what, to] of this.events) {
      const u = this.units.get(to);
      // setOpen(true) alone is not worth a flow. What it says can still be found and quoted
      const real = u.edges.some(e => !this.units.get(e[0]).id.endsWith('#(file)')) || u.exits.length || u.rules.length || u.gaps.length;
      if (real) add('EVENT', `${c}: ${what}`, to); else this.weak = [...this.weak ?? [], to];
    }
    // export const paste = register({ ... }): runs when the file is loaded, and often nothing uses its name
    for (const e of this.entries) if (e.kind === 'START') {
      const files = new Set(), todo = [this.nodes.get(e.unit)];
      while (todo.length) { const f = todo.pop(); if (!f || files.has(f)) continue; files.add(f); for (const x of this.imports(f)) todo.push(x); }
      for (const [n, id] of this.byNode) if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && ts.isVariableStatement(n.parent.parent) && ts.isSourceFile(n.parent.parent.parent) && files.has(n.getSourceFile()) && ts.isCallExpression(n.initializer)
        && this.target(ts.isPropertyAccessExpression(n.initializer.expression) ? n.initializer.expression.name : n.initializer.expression) && n.initializer.arguments.some(a => this.func(a) || ts.isObjectLiteralExpression(a) && a.properties.some(p => this.byNode.has(p)))) this.edge(e.unit, id, 'set up when its file is loaded', false);
    }
    const started = new Set(this.entries.map(e => e.unit)); for (const u of this.units.values()) for (const e of u.edges) if (e[1] === 'starts' && !started.has(e[0])) e[1] = 'uses';
    if (!this.entries.some(e => e.kind === 'ROUTE' || e.kind === 'START')) for (const d of new Set(this.packages.values())) for (const x of ['src/index', 'index', 'src/main', 'lib/index']) {
      const f = this.hit(path.join(this.abs(d), x)), s = f && this.sources.find(y => y.fileName === f), m = s && this.checker.getSymbolAtLocation(s); if (!m) continue;
      for (let e of this.checker.getExportsOfModule(m)) { const name = e.name; if (e.flags & ts.SymbolFlags.Alias) e = this.checker.getAliasedSymbol(e); const u = (e.declarations ?? []).map(y => this.byNode.get(y)).find(Boolean); if (u && this.units.get(u).part) add('PUBLIC', name, u); }
      break;
    }
  }
  imports(f) {
    const { ts } = this, out = [], add = x => { const p = x && ts.isStringLiteralLike(x) && this.module(x.text, f.fileName); if (p) out.push(this.byName.get(p)); };
    this.byName ??= new Map(this.sources.map(s => [s.fileName, s]));
    const visit = n => { if (ts.isImportDeclaration(n) || ts.isExportDeclaration(n)) add(n.moduleSpecifier); else if (ts.isCallExpression(n) && n.expression.kind === ts.SyntaxKind.ImportKeyword) add(n.arguments[0]); ts.forEachChild(n, visit); };
    visit(f); return out;
  }
}
