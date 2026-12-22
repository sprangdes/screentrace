/**
 * Page plans (ADR 0192): the recognizable DOM, jQuery and request statements of one event handler,
 * written down as inert data. No target code is evaluated here or in the report: a statement form
 * that is not in the closed list below becomes a `note` with its source text, an expression becomes
 * `unknown`, and the report says that part could not be determined. There are no general loops,
 * recursion, property writes on arbitrary objects or calls to unknown functions.
 */
const FUNCTIONS = new Set(['FunctionDeclaration', 'FunctionExpression', 'ArrowFunctionExpression']);
const TRAVERSE = new Set([
  'find',
  'closest',
  'parent',
  'parents',
  'children',
  'siblings',
  'next',
  'prev',
  'filter',
  'not',
  'first',
  'last',
  'eq',
]);
const ELEMENT_VALUES = {
  value: 'val',
  checked: 'prop:checked',
  disabled: 'prop:disabled',
  readOnly: 'prop:readonly',
  hidden: 'prop:hidden',
  innerHTML: 'html',
  textContent: 'text',
  innerText: 'text',
  className: 'attr:class',
  src: 'attr:src',
  action: 'attr:action',
  method: 'attr:method',
  target: 'attr:target',
  href: 'attr:href',
  length: 'length',
  selectedIndex: 'index',
};
const JQUERY = new Set(['$', 'jQuery', 'window.$', 'window.jQuery']);
const STRING_CALLS = {
  toUpperCase: 'upper',
  toLowerCase: 'lower',
  trim: 'trim',
  replace: 'replace',
  charAt: 'charAt',
  substring: 'substring',
  substr: 'substr',
  indexOf: 'indexOf',
  split: 'split',
  join: 'join',
  toFixed: 'toFixed',
  toString: 'string',
};
const PURE_CALLS = {
  String: 'string',
  Number: 'number',
  parseInt: 'int',
  parseFloat: 'number',
  isNaN: 'isNaN',
  encodeURIComponent: 'encode',
  encodeURI: 'string',
  '$.trim': 'trim',
  'jQuery.trim': 'trim',
  'Math.round': 'round',
  'Math.floor': 'floor',
  'Math.ceil': 'ceil',
};
const OPERATORS = new Set([
  '+',
  '-',
  '*',
  '/',
  '%',
  '==',
  '===',
  '!=',
  '!==',
  '<',
  '<=',
  '>',
  '>=',
]);
const MAX_DEPTH = 14,
  MAX_NODES = 1500;

const lit = (v) => ({ k: 'lit', v });
const dotted = (node) => {
  if (node?.type === 'Identifier') return node.name;
  if (node?.type === 'ThisExpression') return 'this';
  if (node?.type === 'MemberExpression' && !node.computed) {
    const left = dotted(node.object);
    return left ? left + '.' + node.property.name : null;
  }
  return null;
};

/**
 * @param handler function or Program node
 * @param options.functions (name) => {node, code} | null: the screen's unique top-level function
 * @param options.global (name) => string | number | boolean | null | undefined: literal initial value
 * @param options.code source text the handler's positions refer to
 */
export function pagePlan(handler, { functions, global, code, params }) {
  let nodes = 0,
    names = 0,
    operations = 0,
    unknowns = 0;
  const cut = (text) => (text.length > 160 ? text.slice(0, 157) + '…' : text);
  const scope = (parent, source) => ({
    parent,
    source: source ?? parent?.source,
    names: new Map(),
  });
  const find = (env, name) => {
    for (let at = env; at; at = at.parent) if (at.names.has(name)) return at.names.get(name);
    return undefined;
  };
  const sourceOf = (node, env) =>
    cut((env.source ?? code).slice(node.start, node.end).replace(/\s+/g, ' '));
  const unknown = (node, env) => {
    unknowns++;
    return { k: 'unknown', t: sourceOf(node, env) };
  };
  const note = (node, env) => {
    unknowns++;
    return { do: 'note', t: sourceOf(node, env) };
  };
  const op = (step) => {
    operations++;
    return step;
  };
  const declare = (env, name) => {
    const unique = name + '#' + ++names;
    env.names.set(name, { v: unique });
    return unique;
  };
  const functionOf = (node, env) => {
    if (FUNCTIONS.has(node?.type)) return { node, env };
    if (node?.type !== 'Identifier') return null;
    const local = find(env, node.name);
    if (local) return local.fn ?? null;
    const known = functions(node.name);
    return known ? { node: known.node, env: scope(null, known.code), key: node.name } : null;
  };

  /** Selections: `$(…)`, `document.getElementById(…)`, `this`, and traversals of a selection. */
  function selection(node, env, out) {
    if (!node) return null;
    if (node.type === 'ThisExpression') return find(env, 'this')?.sel ?? { k: 'this' };
    if (node.type === 'Identifier') return find(env, node.name)?.sel ?? null;
    if (node.type === 'MemberExpression') {
      const name = dotted(node);
      if (name === 'document.body') return { k: 'sel', q: lit('body') };
      if (node.computed) {
        if (dotted(node.object) === 'document.forms') {
          const at = expression(node.property, env, out);
          return { k: 'form', at };
        }
        const base = selection(node.object, env, out);
        if (!base) return null;
        const at = expression(node.property, env, out);
        return {
          k: 'step',
          s: base,
          m: at.k === 'lit' && typeof at.v === 'string' ? 'field' : 'eq',
          a: at,
        };
      }
      if (
        node.object.type === 'Identifier' &&
        node.object.name === 'document' &&
        !find(env, 'document')
      )
        return ['cookie', 'title', 'location', 'forms', 'URL', 'referrer'].includes(
          node.property.name,
        )
          ? null
          : { k: 'form', at: lit(node.property.name) };
      if (dotted(node.object) === 'document.forms')
        return { k: 'form', at: lit(node.property.name) };
      const base = selection(node.object, env, out);
      if (!base) return null;
      if (node.property.name === 'parentNode' || node.property.name === 'parentElement')
        return { k: 'step', s: base, m: 'parent' };
      if (node.property.name === 'form')
        return { k: 'step', s: base, m: 'closest', a: lit('form') };
      if (node.property.name === 'elements') return base;
      if (
        node.property.name in ELEMENT_VALUES ||
        ['style', 'classList', 'options'].includes(node.property.name)
      )
        return null;
      return base.k === 'form' || base.form
        ? { k: 'step', s: base, m: 'field', a: lit(node.property.name) }
        : null;
    }
    if (node.type !== 'CallExpression') return null;
    const name = dotted(node.callee),
      args = node.arguments;
    if (JQUERY.has(name) && !find(env, name)) {
      if (args.length === 0) return null;
      const inner = selection(args[0], env, out);
      if (inner) return inner;
      if (FUNCTIONS.has(args[0].type)) return null;
      const q = expression(args[0], env, out);
      if (q.k === 'unknown') return null;
      const html = markup(q);
      // One created element, however many chained calls prepare it.
      if (html) return held({ k: 'new', h: q }, 'new', out);
      return args[1]
        ? {
            k: 'step',
            s: selection(args[1], env, out) ?? { k: 'sel', q: lit('body') },
            m: 'find',
            a: q,
          }
        : { k: 'sel', q };
    }
    if (name === 'document.getElementById')
      return { k: 'sel', q: concat(lit('#'), expression(args[0], env, out)) };
    if (name === 'document.getElementsByName')
      return {
        k: 'sel',
        q: concat(concat(lit('[name="'), expression(args[0], env, out)), lit('"]')),
      };
    if (['document.querySelector', 'document.querySelectorAll'].includes(name)) {
      const all = { k: 'sel', q: expression(args[0], env, out) };
      return name.endsWith('All') ? all : { k: 'step', s: all, m: 'first' };
    }
    if (node.callee.type === 'MemberExpression' && !node.callee.computed) {
      const method = node.callee.property.name;
      if (['querySelector', 'querySelectorAll'].includes(method)) {
        const base = selection(node.callee.object, env, out);
        return base ? { k: 'step', s: base, m: 'find', a: expression(args[0], env, out) } : null;
      }
      if (TRAVERSE.has(method)) {
        const base = selection(node.callee.object, env, out);
        if (!base || FUNCTIONS.has(args[0]?.type)) return null;
        return {
          k: 'step',
          s: base,
          m: method,
          ...(args[0] ? { a: expression(args[0], env, out) } : {}),
        };
      }
      // A chained action keeps its selection: $('#a').empty().append(…).
      const at = operations,
        base = chainAction(node, env, out);
      if (base) return base;
      operations = at;
    }
    return null;
  }
  const markup = (q) => {
    if (q.k === 'lit') return typeof q.v === 'string' && /^\s*</.test(q.v);
    if (q.k === 'bin' && q.o === '+') return markup(q.l);
    if (q.k === 'call' && q.f === 'replace') return markup(q.a[0]);
    return q.k === 'get' && q.p === 'html';
  };
  const concat = (l, r) =>
    l.k === 'lit' && r.k === 'lit' ? lit(String(l.v) + String(r.v)) : { k: 'bin', o: '+', l, r };

  function expression(node, env, out) {
    if (++nodes > MAX_NODES) return { k: 'unknown', t: '超出靜態計畫上限' };
    if (!node) return lit(null);
    switch (node.type) {
      case 'Literal':
        return node.regex
          ? { k: 're', p: node.regex.pattern, f: node.regex.flags }
          : lit(node.value);
      case 'TemplateLiteral':
        return node.quasis.reduce((left, part, i) => {
          const text = concat(left, lit(part.value.cooked));
          return node.expressions[i]
            ? concat(text, expression(node.expressions[i], env, out))
            : text;
        }, lit(''));
      case 'Identifier': {
        if (node.jspExpression) {
          const text = env.source ?? code;
          return { k: 'el', t: text.slice(node.start, text.indexOf('}', node.start) + 1) };
        }
        if (node.name === 'undefined') return lit(null);
        const local = find(env, node.name);
        if (local) {
          if (local.v) return { k: 'var', n: local.v };
          if (local.fn) return lit(true);
          if (local.sel) return { k: 'get', s: local.sel, p: 'length' };
          return local.expr ?? unknown(node, env);
        }
        const value = global(node.name);
        return value === undefined ? unknown(node, env) : { k: 'global', n: node.name, v: value };
      }
      case 'LogicalExpression':
        return {
          k: 'bin',
          o: node.operator,
          l: expression(node.left, env, out),
          r: expression(node.right, env, out),
        };
      case 'BinaryExpression': {
        if (!OPERATORS.has(node.operator)) return unknown(node, env);
        const l = expression(node.left, env, out),
          r = expression(node.right, env, out);
        return node.operator === '+' ? concat(l, r) : { k: 'bin', o: node.operator, l, r };
      }
      case 'UnaryExpression':
        if (node.operator === '!') return { k: 'not', e: expression(node.argument, env, out) };
        if (node.operator === '-')
          return { k: 'bin', o: '-', l: lit(0), r: expression(node.argument, env, out) };
        return unknown(node, env);
      case 'ConditionalExpression':
        return {
          k: 'if',
          t: expression(node.test, env, out),
          a: expression(node.consequent, env, out),
          b: expression(node.alternate, env, out),
        };
      case 'MemberExpression': {
        const property = !node.computed && node.property.name;
        const own = selection(node, env, out);
        if (own) return { k: 'get', s: own, p: 'length' };
        if (property) {
          const base = selection(node.object, env, out);
          if (base && property in ELEMENT_VALUES)
            return { k: 'get', s: base, p: ELEMENT_VALUES[property] };
          if (base) return unknown(node, env);
          if (node.object.type === 'MemberExpression' && node.object.property?.name === 'style') {
            const styled = selection(node.object.object, env, out);
            if (styled) return { k: 'get', s: styled, p: 'css:' + property };
          }
          const name = dotted(node);
          // A page opened as a window has its opener for as long as the report shows it.
          if (/^(?:window\.)?opener(?:\.closed)?$/.test(name ?? '') && !find(env, 'opener'))
            return lit(!name.endsWith('.closed'));
          if (
            name &&
            /^(window|document|location|navigator|event|e)\b/.test(name) &&
            !find(env, name.split('.')[0])
          )
            return unknown(node, env);
        }
        const object = expression(node.object, env, out);
        return object.k === 'unknown'
          ? object
          : {
              k: 'path',
              o: object,
              p: property ? lit(property) : expression(node.property, env, out),
            };
      }
      case 'CallExpression':
        return call(node, env, out);
      default:
        return unknown(node, env);
    }
  }

  function call(node, env, out) {
    const name = dotted(node.callee),
      args = node.arguments;
    const head = name?.split('.')[0];
    const free = head && !find(env, head) && !functions(name);
    if (free && ['confirm', 'window.confirm'].includes(name)) {
      operations++;
      return { k: 'confirm', m: expression(args[0], env, out) };
    }
    if (free && PURE_CALLS[name])
      return {
        k: 'call',
        f: PURE_CALLS[name],
        a: args.slice(0, 1).map((a) => expression(a, env, out)),
      };
    if (free && ['$.param', 'jQuery.param'].includes(name)) return lit('');
    if (node.callee.type === 'MemberExpression' && !node.callee.computed) {
      const method = node.callee.property.name;
      const base = selection(node.callee.object, env, out);
      if (base) {
        const first = args[0]?.type === 'Literal' ? String(args[0].value) : null;
        if (['val', 'text', 'html'].includes(method) && !args.length)
          return { k: 'get', s: base, p: method };
        if (['attr', 'data', 'prop', 'css'].includes(method) && args.length === 1 && first)
          return { k: 'get', s: base, p: method + ':' + first };
        if (method === 'getAttribute' && first) return { k: 'get', s: base, p: 'attr:' + first };
        if (['size', 'index'].includes(method) && !args.length)
          return { k: 'get', s: base, p: method === 'size' ? 'length' : 'index' };
        if (method === 'is' && first) return { k: 'is', s: base, q: first };
        if (['hasClass', 'contains'].includes(method) && first)
          return { k: 'is', s: base, q: '.' + first };
        if (method === 'serialize') return lit('');
        if (method === 'checkValidity') return { k: 'get', s: base, p: 'valid' };
      }
      if (method === 'test' && args.length === 1) {
        const re = expression(node.callee.object, env, out);
        return re.k === 're'
          ? { k: 'call', f: 'test', a: [re, expression(args[0], env, out)] }
          : unknown(node, env);
      }
      if (method === 'match' && args.length === 1) {
        const re = expression(args[0], env, out);
        return re.k === 're'
          ? { k: 'call', f: 'test', a: [re, expression(node.callee.object, env, out)] }
          : unknown(node, env);
      }
      if (method in STRING_CALLS && !JQUERY.has(dotted(node.callee.object))) {
        const value = expression(node.callee.object, env, out);
        if (value.k !== 'unknown')
          return {
            k: 'call',
            f: STRING_CALLS[method],
            a: [value, ...args.slice(0, 2).map((a) => expression(a, env, out))],
          };
      }
    }
    // A user function whose body is a single return is its returned expression.
    const target = functionOf(node.callee, env);
    if (target) {
      const inlined = inline(target, args, env, out);
      if (inlined) {
        const only =
          inlined.body.length === 1 && inlined.body[0].do === 'return' ? inlined.body[0] : null;
        out.push(...inlined.lets);
        if (only) return only.v;
        const result = 'result#' + ++names;
        out.push({ do: 'call', b: inlined.body, n: result });
        return { k: 'var', n: result };
      }
    }
    return unknown(node, env);
  }

  const stack = [];
  function inline(target, args, env, out, extra) {
    if (stack.includes(target.node) || stack.length >= MAX_DEPTH) return null;
    const inner = scope(target.env, target.env?.source),
      lets = [];
    if (extra?.this) inner.names.set('this', { sel: extra.this });
    target.node.params.forEach((param, i) => {
      if (param.type !== 'Identifier') return;
      const bound = extra?.params?.[i];
      if (bound) {
        inner.names.set(param.name, bound);
        return;
      }
      const arg = args[i];
      if (!arg) {
        inner.names.set(param.name, { expr: lit(null) });
        return;
      }
      const fn = functionOf(arg, env);
      if (fn) {
        inner.names.set(param.name, { fn });
        return;
      }
      if (arg.type === 'ObjectExpression') {
        inner.names.set(param.name, { object: arg, env, expr: lit('') });
        return;
      }
      const sel =
        arg.type === 'ThisExpression' || arg.type === 'CallExpression'
          ? selection(arg, env, out)
          : null;
      if (sel) {
        inner.names.set(param.name, { sel: held(sel, param.name, lets) });
        return;
      }
      const value = expression(arg, env, out);
      const unique = declare(inner, param.name);
      lets.push({ do: 'let', n: unique, v: value });
    });
    if (!inner.names.has('this') && !target.lexical)
      inner.names.set('this', { sel: { k: 'none' } });
    if (target.node.type === 'ArrowFunctionExpression' && !extra?.this) inner.names.delete('this');
    stack.push(target.node);
    const body =
      target.node.body.type === 'BlockStatement'
        ? block(target.node.body.body, inner)
        : (() => {
            const steps = [];
            const v = expression(target.node.body, inner, steps);
            return [...steps, { do: 'return', v }];
          })();
    stack.pop();
    return { lets, body };
  }
  /** A selection kept in a variable is looked up once, where the source looks it up. */
  function held(sel, name, out) {
    if (['this', 'held', 'none'].includes(sel.k)) return sel;
    const n = name + '#' + ++names;
    out.push({ do: 'hold', n, s: sel });
    return { k: 'held', n, ...(sel.k === 'form' ? { form: true } : {}) };
  }

  function block(statements, env) {
    const out = [];
    // Function declarations are visible in the whole block.
    for (const s of statements)
      if (s.type === 'FunctionDeclaration') env.names.set(s.id.name, { fn: { node: s, env } });
    for (const s of statements) statement(s, env, out);
    return out;
  }

  function statement(node, env, out) {
    if (++nodes > MAX_NODES) return;
    switch (node.type) {
      case 'FunctionDeclaration':
      case 'EmptyStatement':
        return;
      case 'BlockStatement':
        out.push(...block(node.body, scope(env)));
        return;
      case 'VariableDeclaration':
        for (const d of node.declarations) {
          if (d.id.type !== 'Identifier') {
            out.push(note(d, env));
            continue;
          }
          assign(d.id.name, d.init, env, out, true);
        }
        return;
      case 'ReturnStatement': {
        const v = node.argument ? expression(node.argument, env, out) : lit(null);
        out.push({ do: 'return', v });
        return;
      }
      case 'IfStatement': {
        const t = expression(node.test, env, out);
        const branch = (s) =>
          s ? block(s.type === 'BlockStatement' ? s.body : [s], scope(env)) : [];
        if (t.k === 'lit') {
          out.push(...branch(t.v ? node.consequent : node.alternate));
          return;
        }
        const a = branch(node.consequent),
          b = branch(node.alternate);
        const step = { do: 'if', t, a, b };
        // A check that only reports a problem and stops: unknown conditions take the other way.
        if (!b.length && a.at(-1)?.do === 'return') step.guard = true;
        out.push(step);
        return;
      }
      case 'SwitchStatement': {
        const value = 'case#' + ++names;
        out.push({ do: 'let', n: value, v: expression(node.discriminant, env, out) });
        let chain = [];
        for (const branch of [...node.cases].reverse()) {
          const last = branch.consequent.at(-1);
          const ends = !last || ['BreakStatement', 'ReturnStatement'].includes(last.type);
          if (!ends && branch !== node.cases.at(-1)) {
            out.push(note(node, env));
            return;
          }
          const body = block(
            branch.consequent.filter((s) => s.type !== 'BreakStatement'),
            scope(env),
          );
          chain = branch.test
            ? [
                {
                  do: 'if',
                  t: {
                    k: 'bin',
                    o: '===',
                    l: { k: 'var', n: value },
                    r: expression(branch.test, env, out),
                  },
                  a: body,
                  b: chain,
                },
              ]
            : body;
        }
        out.push(...chain);
        return;
      }
      case 'ExpressionStatement':
        effect(node.expression, env, out);
        return;
      case 'TryStatement':
        out.push(...block(node.block.body, scope(env)));
        return;
      default:
        out.push(note(node, env));
    }
  }

  function assign(name, init, env, out, declared) {
    if (init && dotted(init.callee) === 'window.open') {
      open(init, env, out);
      env.names.set(name, { win: true, expr: lit(true) });
      return;
    }
    const fn = declared && init && FUNCTIONS.has(init.type) ? { node: init, env } : null;
    if (fn) {
      env.names.set(name, { fn });
      return;
    }
    if (declared && init) {
      const sel = selection(init, env, out);
      if (sel) {
        env.names.set(name, { sel: held(sel, name, out) });
        return;
      }
      if (init.type === 'ObjectExpression') {
        env.names.set(name, { object: init, env, expr: lit('') });
        return;
      }
    }
    if (declared) {
      const v = init ? expression(init, env, out) : lit(null);
      out.push({ do: 'let', n: declare(env, name), v });
      return;
    }
    const local = find(env, name);
    const v = expression(init, env, out);
    if (local?.v) out.push({ do: 'let', n: local.v, v });
    else if (local) out.push(note(init, env));
    else if (global(name) !== undefined) out.push({ do: 'global', n: name, v });
    else out.push(note(init, env));
  }
  const open = (node, env, out) =>
    out.push(op({ do: 'open', u: expression(node.arguments[0], env, out) }));
  const location = (name) =>
    name && /^(?:(?:window|self|top|parent|document)\.)*location(?:\.href)?$/.test(name);

  function effect(node, env, out) {
    if (++nodes > MAX_NODES) return;
    if (node.type === 'SequenceExpression') {
      for (const e of node.expressions) effect(e, env, out);
      return;
    }
    if (node.type === 'LogicalExpression' || node.type === 'ConditionalExpression') {
      const t = expression(node.type === 'LogicalExpression' ? node.left : node.test, env, out);
      const a = [],
        b = [];
      if (node.type === 'LogicalExpression')
        effect(node.right, env, node.operator === '&&' ? a : b);
      else {
        effect(node.consequent, env, a);
        effect(node.alternate, env, b);
      }
      out.push({ do: 'if', t, a, b });
      return;
    }
    if (node.type === 'UpdateExpression' && node.argument.type === 'Identifier') {
      const name = node.argument.name,
        o = node.operator[0];
      const local = find(env, name),
        value = global(name);
      const v = (l) => ({ k: 'bin', o, l, r: lit(1) });
      if (local?.v) out.push({ do: 'let', n: local.v, v: v({ k: 'var', n: local.v }) });
      else if (!local && value !== undefined)
        out.push({ do: 'global', n: name, v: v({ k: 'global', n: name, v: value }) });
      else out.push(note(node, env));
      return;
    }
    if (node.type === 'AssignmentExpression') {
      const name = dotted(node.left);
      if (location(name) && !find(env, name.split('.')[0])) {
        out.push(op({ do: 'navigate', u: expression(node.right, env, out) }));
        return;
      }
      if (node.left.type === 'Identifier') {
        if (node.operator === '=') assign(name, node.right, env, out, false);
        else if (node.operator === '+=') {
          const local = find(env, name);
          if (local?.v)
            out.push({
              do: 'let',
              n: local.v,
              v: concat({ k: 'var', n: local.v }, expression(node.right, env, out)),
            });
          else out.push(note(node, env));
        } else out.push(note(node, env));
        return;
      }
      if (node.left.type === 'MemberExpression' && !node.left.computed && node.operator === '=') {
        const property = node.left.property.name;
        if (
          node.left.object.type === 'MemberExpression' &&
          node.left.object.property?.name === 'style'
        ) {
          const styled = selection(node.left.object.object, env, out);
          if (styled) {
            out.push(
              op({
                do: 'set',
                s: styled,
                p: 'css:' + property,
                v: expression(node.right, env, out),
              }),
            );
            return;
          }
        }
        const base = selection(node.left.object, env, out);
        if (base && property in ELEMENT_VALUES && !['length', 'selectedIndex'].includes(property)) {
          out.push(
            op({
              do: 'set',
              s: base,
              p: ELEMENT_VALUES[property],
              v: expression(node.right, env, out),
            }),
          );
          return;
        }
        if (base && property === 'selectedIndex') {
          out.push(op({ do: 'set', s: base, p: 'index', v: expression(node.right, env, out) }));
          return;
        }
      }
      out.push(note(node, env));
      return;
    }
    if (node.type !== 'CallExpression') {
      if (node.type === 'Literal' || node.type === 'Identifier') return;
      out.push(note(node, env));
      return;
    }
    const name = dotted(node.callee),
      args = node.arguments,
      free = name && !find(env, name.split('.')[0]) && !functions(name);
    if (free) {
      if (['alert', 'window.alert'].includes(name)) {
        out.push(op({ do: 'alert', m: expression(args[0], env, out) }));
        return;
      }
      if (['confirm', 'window.confirm'].includes(name)) {
        out.push({ do: 'let', n: 'unused#' + ++names, v: call(node, env, out) });
        return;
      }
      if (name === 'window.open') return void open(node, env, out);
      if (['window.close', 'self.close', 'close'].includes(name))
        return void out.push(op({ do: 'close' }));
      if (['window.print', 'print'].includes(name)) return void out.push(op({ do: 'print' }));
      if (
        /^(?:window\.)?history\.back$/.test(name) ||
        (/^(?:window\.)?history\.go$/.test(name) && args[0]?.argument)
      )
        return void out.push(op({ do: 'back' }));
      if (/^(?:window\.|document\.)?location\.reload$/.test(name))
        return void out.push(op({ do: 'reload' }));
      if (/^(?:window\.|document\.)?location\.(assign|replace)$/.test(name))
        return void out.push(op({ do: 'navigate', u: expression(args[0], env, out) }));
      const opener = /^(?:window\.)?opener\.([A-Za-z_$][\w$]*)$/.exec(name);
      if (opener)
        return void out.push(
          op({ do: 'opener', f: opener[1], a: args.map((a) => expression(a, env, out)) }),
        );
      if (/^(?:window\.)?opener\.location\.reload$/.test(name))
        return void out.push(op({ do: 'openerReload' }));
      if (['clearInterval', 'clearTimeout', 'window.clearInterval', 'console.log'].includes(name))
        return;
      if (['setInterval', 'window.setInterval'].includes(name))
        return void out.push({ do: 'timer' });
      if (['setTimeout', 'window.setTimeout'].includes(name)) {
        const fn = functionOf(args[0], env);
        const later = fn && inline(fn, [], env, out);
        return void out.push(
          ...(later ? [...later.lets, { do: 'call', b: later.body }] : [note(node, env)]),
        );
      }
      if (/^(event|e|evt)\.(preventDefault|stopPropagation)$/.test(name))
        return void (name.endsWith('preventDefault') && out.push({ do: 'prevent' }));
      if (request(node, name, env, out)) return;
      if (/^(?:\$|jQuery)\.each$/.test(name) && FUNCTIONS.has(args[1]?.type))
        return void each(node, args[0], args[1], env, out);
    }
    if (node.callee.type === 'MemberExpression' && find(env, dotted(node.callee.object))?.win)
      return;
    if (
      node.callee.type === 'MemberExpression' &&
      ['preventDefault', 'stopPropagation'].includes(node.callee.property.name)
    ) {
      if (node.callee.property.name === 'preventDefault') out.push({ do: 'prevent' });
      return;
    }
    if (
      name === 'Array.prototype.forEach.call' ||
      (node.callee.type === 'MemberExpression' &&
        ['each', 'forEach'].includes(node.callee.property.name) &&
        FUNCTIONS.has(args[0]?.type))
    ) {
      const list = name === 'Array.prototype.forEach.call' ? args[0] : node.callee.object,
        fn = name === 'Array.prototype.forEach.call' ? args[1] : args[0];
      return void each(node, list, fn, env, out, node.callee.property.name === 'each');
    }
    const at = operations;
    if (node.callee.type === 'MemberExpression' && chainAction(node, env, out)) return;
    operations = at;
    const target = functionOf(node.callee, env);
    if (target) {
      const inlined = inline(target, args, env, out);
      if (inlined) return void out.push(...inlined.lets, { do: 'call', b: inlined.body });
    }
    out.push(note(node, env));
  }

  /** `$.each(list, fn)` over response rows, or a selection's `.each(fn)`: a repeated template. */
  function each(node, list, fn, env, out, jquery = true) {
    const over = selection(list, env, out);
    const index = 'i#' + ++names,
      item = 'item#' + ++names;
    const params = over
      ? jquery
        ? [{ v: index }, { sel: { k: 'held', n: item } }]
        : [{ sel: { k: 'held', n: item } }, { v: index }]
      : /each$/.test(dotted(node.callee) ?? '') && jquery
        ? [{ v: index }, { v: item }]
        : [{ v: item }, { v: index }];
    const source = over ? null : expression(list, env, out);
    if (source?.k === 'unknown') return void out.push(note(node, env));
    const body = inline({ node: fn, env }, [], env, out, {
      params,
      ...(over ? { this: { k: 'held', n: item } } : {}),
    });
    if (!body) return void out.push(note(node, env));
    out.push({
      do: 'each',
      ...(over ? { s: over } : { l: source }),
      i: index,
      n: item,
      b: body.body,
    });
  }

  const property = (object, name) =>
    object?.type === 'ObjectExpression'
      ? object.properties.find((p) => p.type === 'Property' && (p.key.name ?? p.key.value) === name)
          ?.value
      : undefined;

  /** $.ajax, $.get, $.post, $.getJSON: one request with its two known callbacks. */
  function request(node, name, env, out) {
    const kind = /^(?:\$|jQuery)\.(ajax|get|post|getJSON)$/.exec(name)?.[1];
    if (!kind) return false;
    const args = node.arguments;
    let url, method, ok, fail;
    if (kind === 'ajax') {
      const settings = args[0]?.type === 'Identifier' ? find(env, args[0].name)?.object : args[0];
      if (settings?.type !== 'ObjectExpression') return false;
      url = property(settings, 'url');
      const verb = property(settings, 'type') ?? property(settings, 'method');
      method = verb ? expression(verb, env, out) : lit('GET');
      ok = property(settings, 'success');
      fail = property(settings, 'error');
    } else {
      url = args[0];
      method = lit(kind === 'post' ? 'POST' : 'GET');
      ok = args
        .slice(1)
        .find((a) => FUNCTIONS.has(a.type) || (a.type === 'Identifier' && functionOf(a, env)));
    }
    if (!url) return false;
    const response = 'response#' + ++names;
    const callback = (fnNode, params) => {
      const fn = fnNode && functionOf(fnNode, env);
      if (!fn) return [];
      const body = inline(fn, [], env, out, { params });
      return body ? body.body : [note(fnNode, env)];
    };
    out.push(
      op({
        do: 'request',
        m: method,
        u: expression(url, env, out),
        n: response,
        ok: callback(ok, [{ v: response }]),
        fail: callback(fail, []),
      }),
    );
    return true;
  }

  /** jQuery and DOM methods that change the page: the selection acted on, false for other methods. */
  function chainAction(node, env, out) {
    const method = node.callee.property?.name,
      args = node.arguments;
    if (node.callee.computed) return false;
    if (
      node.callee.object.type === 'MemberExpression' &&
      node.callee.object.property?.name === 'classList'
    ) {
      const base = selection(node.callee.object.object, env, out);
      if (!base || !['add', 'remove', 'toggle'].includes(method)) return false;
      out.push(op({ do: 'class', s: base, m: method, v: expression(args[0], env, out) }));
      return true;
    }
    const known = [
      'val',
      'text',
      'html',
      'append',
      'prepend',
      'appendTo',
      'before',
      'after',
      'empty',
      'remove',
      'attr',
      'prop',
      'removeAttr',
      'removeProp',
      'css',
      'addClass',
      'removeClass',
      'toggleClass',
      'show',
      'hide',
      'toggle',
      'fadeIn',
      'fadeOut',
      'slideDown',
      'slideUp',
      'slideToggle',
      'focus',
      'select',
      'blur',
      'submit',
      'click',
      'change',
      'trigger',
      'dialog',
      'load',
      'setAttribute',
      'removeAttribute',
      'reset',
      'modal',
      'datepicker',
    ];
    if (!known.includes(method)) return false;
    const before = out.length;
    const base = selection(node.callee.object, env, out);
    if (!base) {
      out.length = before;
      return false;
    }
    const value = (i) => expression(args[i], env, out);
    const push = (step) => (out.push(op(step)), base);
    switch (method) {
      case 'val':
      case 'text':
      case 'html':
        return args.length ? push({ do: 'set', s: base, p: method, v: value(0) }) : false;
      case 'append':
      case 'prepend':
      case 'before':
      case 'after': {
        const content = args[0] && selection(args[0], env, out);
        return push({
          do: 'insert',
          s: base,
          m: method,
          ...(content ? { c: content } : { h: value(0) }),
        });
      }
      case 'appendTo': {
        const into = selection(args[0], env, out) ?? { k: 'sel', q: value(0) };
        return push({ do: 'insert', s: into, m: 'append', c: base });
      }
      case 'empty':
      case 'remove':
      case 'focus':
      case 'select':
      case 'reset':
        return push({ do: method, s: base });
      case 'blur':
        return base;
      case 'attr':
      case 'prop':
      case 'css':
      case 'setAttribute': {
        const kind = method === 'setAttribute' ? 'attr' : method;
        if (args[0]?.type === 'ObjectExpression') {
          for (const p of args[0].properties)
            if (p.type === 'Property' && !p.computed)
              push({
                do: 'set',
                s: base,
                p: kind + ':' + (p.key.name ?? p.key.value),
                v: expression(p.value, env, out),
              });
          return base;
        }
        return args.length === 2 && typeof args[0]?.value === 'string'
          ? push({ do: 'set', s: base, p: kind + ':' + args[0].value, v: value(1) })
          : false;
      }
      case 'removeAttr':
      case 'removeAttribute':
      case 'removeProp':
        return typeof args[0]?.value === 'string'
          ? push({ do: 'set', s: base, p: 'attr:' + args[0].value, v: lit(null) })
          : false;
      case 'addClass':
      case 'removeClass':
      case 'toggleClass':
        return push({
          do: 'class',
          s: base,
          m: method === 'addClass' ? 'add' : method === 'removeClass' ? 'remove' : 'toggle',
          v: value(0),
          ...(args[1] ? { t: value(1) } : {}),
        });
      case 'show':
      case 'fadeIn':
      case 'slideDown':
        return push({ do: 'show', s: base });
      case 'hide':
      case 'fadeOut':
      case 'slideUp':
        return push({ do: 'hide', s: base });
      case 'toggle':
      case 'slideToggle':
        return push({
          do: 'toggle',
          s: base,
          ...(args[0] && method === 'toggle' ? { t: value(0) } : {}),
        });
      case 'submit':
        return args.length ? false : push({ do: 'submit', s: base });
      case 'click':
      case 'change':
        return args.length ? false : push({ do: 'fire', s: base, e: method });
      case 'trigger':
        return typeof args[0]?.value === 'string'
          ? push(
              args[0].value === 'submit'
                ? { do: 'submit', s: base }
                : { do: 'fire', s: base, e: args[0].value },
            )
          : false;
      case 'dialog':
      case 'modal': {
        const action = typeof args[0]?.value === 'string' ? args[0].value : null;
        if (action && !['open', 'close', 'show', 'hide'].includes(action)) return false;
        const title = property(args[0], 'title'),
          auto = property(args[0], 'autoOpen');
        if (auto?.value === false) return base;
        return push({
          do: 'dialog',
          s: base,
          o: ['close', 'hide'].includes(action) ? 'close' : 'open',
          ...(title ? { v: expression(title, env, out) } : {}),
        });
      }
      case 'load': {
        if (!args.length || FUNCTIONS.has(args[0].type)) return false;
        const u = value(0);
        const fn = args.map((a) => functionOf(a, env)).find(Boolean);
        const body =
          fn && inline(fn, [], env, out, { params: [{ expr: lit('') }, { expr: lit('success') }] });
        return push({ do: 'load', s: base, u, ok: body ? body.body : [] });
      }
      default:
        return base;
    }
  }

  const env = scope(null, code);
  const compiled =
    handler.type === 'Program'
      ? block(handler.body, env)
      : (() => {
          const fn = functionOf(handler, env);
          if (!fn) return null;
          const event = { expr: { k: 'unknown', t: 'event' } };
          const body = inline(fn, [], env, [], {
            this: { k: 'this' },
            params: params ? params.map((name) => ({ v: name })) : [event],
          });
          return body && [...body.lets, ...body.body];
        })();
  if (!compiled) return null;
  const returns = compiled.some((s) => s.do === 'return' || s.do === 'prevent');
  if (!operations && !(returns && compiled.length === 1)) return null;
  if (nodes > MAX_NODES) return null;
  return { steps: compiled, complete: unknowns === 0 };
}
