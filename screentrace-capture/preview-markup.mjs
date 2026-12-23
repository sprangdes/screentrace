import { openingAnchorPositions } from './expansion-anchor.mjs';
import { createHash } from 'node:crypto';
import { elPageState, strutsLogicPageState, thymeleafPageState } from './el-page-states.mjs';
function nestedTagEnd(source, start) {
  if (source.startsWith('<%', start)) {
    const e = source.indexOf('%>', start + 2);
    return e < 0 ? -1 : e + 1;
  }
  if (!/[A-Za-z]/.test(source[start + 1] || '')) return -1;
  let q = null;
  for (let i = start + 1; i < source.length; i++) {
    const c = source[i];
    if (q) {
      if (c === q) q = null;
    } else if (c === '"' || c === "'") q = c;
    else if (c === '>') return i;
  }
  return -1;
}
// Lexical markup scanner: quoted attributes, raw-text elements and JSP/comment regions are atomic.
export function markupTokens(source) {
  const result = [];
  let cursor = 0,
    line = 1;
  while (cursor < source.length) {
    const start = source.indexOf('<', cursor);
    if (start < 0) {
      result.push({ text: source.slice(cursor) });
      break;
    }
    if (start > cursor) {
      const text = source.slice(cursor, start);
      result.push({ text });
      line += text.split('\n').length - 1;
    }
    let end;
    // An unclosed comment or scriptlet runs to the end of the file; indexOf's -1 used to give a
    // two-character token and re-enter the comment (RV-520).
    const closeAt = (marker, from) => {
      const at = source.indexOf(marker, from);
      return at < 0 ? source.length : at + marker.length;
    };
    if (source.startsWith('<!--', start)) end = closeAt('-->', start + 4);
    else if (source.startsWith('<%--', start)) end = closeAt('--%>', start + 4);
    else if (source.startsWith('<%', start)) end = closeAt('%>', start + 2);
    else {
      let quote = null,
        index = start + 1;
      for (; index < source.length; index++) {
        const char = source[index];
        if (quote) {
          if (char === '<') {
            const nested = nestedTagEnd(source, index);
            if (nested >= 0) {
              index = nested;
              continue;
            }
          }
          if (char === quote) quote = null;
        } else if (char === '"' || char === "'") quote = char;
        else if (char === '>') break;
      }
      end = Math.min(index + 1, source.length);
    }
    if (end <= start) end = source.length;
    let text = source.slice(start, end),
      match = /^<\s*(\/?)\s*([A-Za-z][\w:.-]*)(?=[\s/>])/.exec(text);
    if (match && !match[1] && ['script', 'style'].includes(match[2].toLowerCase())) {
      const close = new RegExp(`</${match[2]}\\s*>`, 'ig');
      close.lastIndex = end;
      const last = close.exec(source);
      if (last) end = close.lastIndex;
      text = source.slice(start, end);
      match = null;
    }
    result.push({
      text,
      start,
      line,
      name: match?.[2]?.toLowerCase(),
      originalName: match?.[2],
      closing: !!match?.[1],
      selfClosing: /\/\s*>$/.test(text),
    });
    line += text.split('\n').length - 1;
    cursor = end;
  }
  return result;
}
const escape = (value) =>
  String(value)
    .replaceAll('&', '&amp;')
    .replaceAll('"', '&quot;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('$', '&#36;');
function attributes(text) {
  const values = {};
  let index = /^<\s*[^\s/>]+/.exec(text)?.[0].length || 0;
  while (index < text.length) {
    while (/\s/.test(text[index] || '') && index < text.length) index++;
    if (!text[index] || text[index] === '/' || text[index] === '>') break;
    const start = index;
    while (index < text.length && !/[\s=/>]/.test(text[index])) index++;
    const name = text.slice(start, index).toLowerCase();
    if (!name) {
      index++;
      continue;
    }
    while (/\s/.test(text[index] || '') && index < text.length) index++;
    let value = '';
    if (text[index] === '=') {
      index++;
      while (/\s/.test(text[index] || '') && index < text.length) index++;
      const quote = text[index];
      if (quote === '"' || quote === "'") {
        index++;
        const begin = index;
        while (index < text.length && text[index] !== quote) {
          if (text[index] === '<') {
            const nested = nestedTagEnd(text, index);
            if (nested >= 0) {
              index = nested + 1;
              continue;
            }
          }
          index++;
        }
        value = text.slice(begin, index);
        index++;
      } else {
        const begin = index;
        while (index < text.length && !/[\s>]/.test(text[index])) index++;
        value = text.slice(begin, index).replace(/\/$/, '');
      }
    }
    values[name] = value;
  }
  return values;
}
function componentId(file, kind, identity, occurrence) {
  const fields = [
    file.replaceAll('\\', '/').replace(/^\.\//, ''),
    kind,
    ...Object.keys(identity)
      .sort()
      .flatMap((key) => [key, identity[key]]),
    String(occurrence),
  ];
  const bytes = createHash('md5')
    .update(fields.map((value) => `${value.length}:${value}`).join(''))
    .digest();
  bytes[6] = (bytes[6] & 15) | 48;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = bytes.toString('hex');
  return (
    'component:' +
    `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
  );
}

function removeReserved(text, names) {
  return stripMarkupAttributes(text, (name) => names.includes(name));
}
function add(text, attrs) {
  return text.replace(
    /\s*(\/?)>$/,
    (_, slash) =>
      Object.entries(attrs)
        .map(([k, v]) => ` ${k}="${escape(v)}"`)
        .join('') +
      (slash ? '/' : '') +
      '>',
  );
}
export function annotateSource(source, file, nodes = [], parentAnchor = '') {
  const positions = openingAnchorPositions(source, file),
    occurrences = new Map();
  return markupTokens(source)
    .map((t) => {
      if (!t.name || t.closing) return t.text;
      const identity = { ...attributes(t.text), tag: t.name },
        kinds = [
          ...new Set(
            nodes
              .filter(
                (n) =>
                  n.type === 'COMPONENT' &&
                  n.source?.file === file &&
                  n.attributes?.tag?.toLowerCase() === t.name,
              )
              .map((n) => n.attributes.kind)
              .filter(Boolean),
          ),
        ];
      let ids = [];
      for (const kind of kinds) {
        const key = JSON.stringify([
            kind,
            Object.entries(identity).sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)),
          ]),
          occurrence = occurrences.get(key) || 0;
        occurrences.set(key, occurrence + 1);
        const id = componentId(file, kind, identity, occurrence);
        if (nodes.some((n) => n.id === id)) ids.push(id);
      }
      const metadata = { 'data-st-source-file': file, 'data-st-source-line': t.line };
      const position = positions.get(t.start);
      if (position)
        metadata['data-st-expansion-anchor'] = parentAnchor
          ? parentAnchor + ' > ' + position
          : position;
      if (ids.length === 1) metadata['data-st-component-id'] = ids[0];
      return add(
        removeReserved(t.text, [
          'data-st-source-file',
          'data-st-source-line',
          'data-st-component-id',
          'data-st-expansion-anchor',
        ]),
        metadata,
      );
    })
    .join('');
}

/** Each `c:choose` with one `c:when` and a `c:otherwise`, by the position of its opening tag. */
function pairedChoices(tokens) {
  const open = [],
    paired = new Set();
  for (const token of tokens) {
    if (token.name === 'c:choose' && !token.selfClosing) {
      if (!token.closing) open.push({ token, when: 0, otherwise: 0 });
      else {
        const choose = open.pop();
        if (choose?.when === 1 && choose.otherwise === 1) paired.add(choose.token);
      }
    } else if (open.length && !token.closing && ['c:when', 'c:otherwise'].includes(token.name))
      open.at(-1)[token.name.slice(2)]++;
  }
  return paired;
}
export function annotateConditions(
  source,
  truth = () => undefined,
  unsure = () => false,
  exclusive = () => false,
) {
  const stack = [],
    tokens = markupTokens(source),
    paired = pairedChoices(tokens);
  let rows = 0;
  return tokens
    .map((token) => {
      if (token.name === 'c:foreach' && !token.selfClosing) rows += token.closing ? -1 : 1;
      const kind = token.name?.replace(/^c:/, '');
      if (token.name?.startsWith('c:') && ['if', 'choose', 'when', 'otherwise'].includes(kind)) {
        if (token.closing) {
          const index = stack.findLastIndex((s) => s.kind === kind);
          if (index >= 0) stack.splice(index);
          return '';
        }
        const test = attributes(token.text).test || '(未知條件)';
        if (kind === 'choose')
          stack.push({ kind, seen: [], decisions: [], paired: !rows && paired.has(token) });
        else if (kind === 'if')
          stack.push(
            truth(test) === false && unsure(test)
              ? { kind, other: test.replace(/^\$\{(.*)}$/, '$1').trim() }
              : { kind, condition: test, decision: truth(test) },
          );
        else {
          const choose = stack.findLast((s) => s.kind === 'choose');
          const condition =
            kind === 'when'
              ? test
              : `otherwise（前述條件皆不成立：${choose?.seen.join(' | ') || '未知條件'}）`;
          // `not empty X` assumed false only because X is unknown: its content stays in the page as the
          // other thing this place can show (ADR 0194).
          const other =
            kind === 'when' && truth(test) === false && unsure(test)
              ? test.replace(/^\$\{(.*)}$/, '$1').trim()
              : undefined;
          if (other && choose) choose.pending ??= other;
          const current = kind === 'when' ? truth(test) : true,
            previous = choose?.decisions || [],
            decision =
              current === false || previous.includes(true)
                ? false
                : current === true && previous.every((value) => value === false)
                  ? true
                  : undefined;
          // One place that shows either of two things never shows both (ADR 0196).
          if (
            choose?.paired &&
            kind === 'when' &&
            current === undefined &&
            exclusive(test) &&
            !elPageState([test])
          )
            choose.either = test.replace(/^\$\{(.*)}$/, '$1').trim();
          if (kind === 'when') {
            choose?.seen.push(test);
            choose?.decisions.push(current);
          }
          stack.push(
            other && choose?.pending === other && !previous.includes(true)
              ? { kind, other }
              : {
                  kind,
                  condition,
                  decision,
                  instead:
                    (decision === true && choose?.pending) || (kind === 'when' && choose?.either),
                  other: kind === 'otherwise' ? choose?.either : undefined,
                },
          );
        }
        if (token.selfClosing) stack.pop();
        return '';
      }
      // Spring Security's authorize tag: its content belongs to the roles it names (ADR 0195).
      if (/^(?:sec|security):authorize$/.test(token.name || '')) {
        if (token.closing) {
          const index = stack.findLastIndex((s) => s.kind === 'authorize');
          if (index >= 0) stack.splice(index);
        } else if (!token.selfClosing) {
          const a = attributes(token.text),
            any = a.ifanygranted ?? a.ifAnyGranted,
            none = a.ifnotgranted ?? a.ifNotGranted,
            every = a.ifallgranted ?? a.ifAllGranted;
          const access =
            a.access ??
            any ??
            (none ? `!hasAnyRole('${none.split(/\s*,\s*/).join("','")}')` : undefined) ??
            every
              ?.split(/\s*,\s*/)
              .map((r) => `hasRole('${r}')`)
              .join(' and ');
          stack.push({ kind: 'authorize', access });
        }
        return '';
      }
      // Struts logic tags stay as written; they only tell their content's page state (ADR 0181).
      if (token.name?.startsWith('logic:')) {
        const tag = token.name.slice(6);
        if (token.closing) {
          const index = stack.findLastIndex((s) => s.logic === tag);
          if (index >= 0) stack.splice(index, 1);
        } else if (!token.selfClosing)
          stack.push({ logic: tag, state: strutsLogicPageState(tag, attributes(token.text)) });
        return stack.some((s) => s.decision === false) ? '' : token.text;
      }
      if (stack.some((s) => s.decision === false)) return '';
      if (!token.name || token.closing) return token.text;
      const access = stack.filter((s) => s.access).map((s) => s.access);
      const plain = removeReserved(token.text, [
        'data-st-conditional',
        'data-st-condition',
        'data-st-follows',
        'data-st-state',
        'data-st-role-access',
        'data-st-alternative',
        'data-st-alternative-off',
      ]);
      const other = stack.find((s) => s.other)?.other,
        instead = stack.find((s) => s.instead)?.instead;
      const text = add(plain, {
        ...(access.length ? { 'data-st-role-access': JSON.stringify(access) } : {}),
        ...(other || instead ? { 'data-st-alternative': other || instead } : {}),
        ...(other ? { 'data-st-alternative-off': '' } : {}),
      });
      const conditions = stack
        .filter((s) => s.condition && s.decision === undefined)
        .map((s) => s.condition);
      // Empty-list and error blocks are marked so the preview shows the data state first (ADR 0174).
      const logic = ['loading', 'error', 'empty'].find((state) =>
          stack.some((s) => s.logic && s.state === state),
        ),
        own = attributes(text),
        // A th:if / th:unless on the element itself; a block the preview already hides for model
        // feedback keeps that behavior.
        thymeleaf =
          own['data-st-model-if'] === undefined
            ? thymeleafPageState(own['th:if'], own['th:unless'])
            : null,
        state = elPageState(conditions) ?? thymeleaf ?? logic ?? null;
      if (!conditions.length) return state ? add(text, { 'data-st-state': state }) : text;
      // Yes/no fields these conditions read, so the content can follow the box ticked for them (ADR 0196).
      const follows = conditions
        .map((c) => /^\$\{\s*(not\s+|!\s*)?[A-Za-z_]\w*\.([A-Za-z_]\w*)\s*}$/.exec(c))
        .filter(Boolean)
        .map(([, not, field]) => [field, !not]);
      return add(text, {
        ...(follows.length ? { 'data-st-follows': JSON.stringify(follows) } : {}),
        'data-st-conditional': 'true',
        'data-st-condition': JSON.stringify(conditions),
        ...(state ? { 'data-st-state': state } : {}),
      });
    })
    .join('');
}
function dynamicTokens(source) {
  const tokens = [];
  for (let index = 0; index < source.length; index++) {
    if (source.startsWith('<%--', index)) {
      const end = source.indexOf('--%>', index + 4);
      if (end < 0) break;
      index = end + 3;
      continue;
    }
    if (source.startsWith('<%@', index)) {
      const end = source.indexOf('%>', index + 3);
      if (end < 0) break;
      index = end + 1;
      continue;
    }
    if (source.startsWith('<%', index)) {
      const end = source.indexOf('%>', index + 2);
      if (end < 0) break;
      tokens.push({
        start: index,
        end: end + 2,
        expression: source.slice(index, end + 2),
        scriptlet: true,
      });
      index = end + 1;
      continue;
    }
    if (!source.startsWith('${', index) && !source.startsWith('#{', index)) continue;
    let depth = 1,
      quote = null,
      end = index + 2;
    for (; end < source.length; end++) {
      const char = source[end];
      if (quote) {
        if (char === '\\') end++;
        else if (char === quote) quote = null;
      } else if (char === '"' || char === "'") quote = char;
      else if (char === '{') depth++;
      else if (char === '}' && --depth === 0) break;
    }
    if (depth !== 0) continue;
    tokens.push({ start: index, end: end + 1, expression: source.slice(index, end + 1) });
    index = end;
  }
  return tokens;
}
export function expressionList(source) {
  return [...new Set(dynamicTokens(source).map((token) => token.expression))];
}
export function replaceDynamicExpressions(source, resolver) {
  let result = '',
    cursor = 0;
  for (const token of dynamicTokens(source)) {
    result +=
      source.slice(cursor, token.start) +
      (token.scriptlet ? '示例值' : escape(resolver(token.expression.slice(2, -1))));
    cursor = token.end;
  }
  return result + source.slice(cursor);
}

export function convertControls(source) {
  const controls = {
    form: 'form',
    input: 'input',
    text: 'input',
    password: 'input',
    hidden: 'input',
    textarea: 'textarea',
    select: 'select',
    option: 'option',
    options: 'option',
    checkbox: 'input',
    radio: 'input',
    submit: 'input',
    reset: 'input',
    button: 'button',
    link: 'a',
    img: 'img',
  };
  return markupTokens(source)
    .map((t) => {
      // Only a host tag whose attribute value nests <bean:write> is rewritten; the bean:write tag itself is left alone.
      if (
        t.name &&
        !t.closing &&
        Object.values(attributes(t.text)).some((value) => value.includes('<bean:write'))
      ) {
        const a = attributes(t.text);
        let opening = '<' + t.originalName;
        for (const [key, raw] of Object.entries(a)) {
          const value = markupTokens(raw)
            .map((n) => {
              if (n.name === 'bean:write') {
                const b = attributes(n.text);
                if (
                  /^[A-Za-z_][\w]*$/.test(b.name || '') &&
                  /^[A-Za-z_][\w]*$/.test(b.property || '')
                )
                  return '${' + b.name + '.' + b.property + '}';
                return '示例值';
              }
              return n.text;
            })
            .join('');
          // Raw attribute text is already entity-encoded; re-encoding & would turn &quot; into &amp;quot;.
          opening +=
            ' ' +
            key +
            '="' +
            value.replaceAll('"', '&quot;').replaceAll('<', '&lt;').replaceAll('>', '&gt;') +
            '"';
        }
        return opening + (t.selfClosing ? '/' : '') + '>';
      }
      if (t.name && !t.closing) {
        const a = attributes(t.text),
          classes = (a.class || '').split(/\s+/);
        if (
          classes.some((c) => ['modal', 'offcanvas'].includes(c)) &&
          !classes.includes('show') &&
          !classes.includes('in')
        )
          return add(t.text, { hidden: '' });
      }
      if (!t.name || !['html', 'form'].includes(t.name.split(':')[0])) return t.text;
      const name = t.name.split(':')[1],
        tag = controls[name];
      if (t.name === 'form:errors' && !t.closing) {
        // Where a rejected field's message goes; the report fills it for that outcome (ADR 0194).
        const a = attributes(t.text);
        const slot = add('<span>', {
          'data-st-error-for': a.path || '*',
          ...(a.cssclass || a.cssClass ? { class: a.cssclass || a.cssClass } : {}),
          ...(a.id ? { id: a.id } : {}),
          hidden: '',
        });
        return t.selfClosing ? slot + '</span>' : slot;
      }
      if (t.name === 'form:errors') return '</span>';
      if (!tag) return t.text;
      if (t.name === 'form:options' && !t.closing) {
        // The list is only known at run time: distinct sample choices, so a choice has a value.
        return (
          [1, 2, 3].map((n) => `<option value="示例 ${n}">示例 ${n}</option>`).join('') +
          (t.selfClosing ? '' : '<option hidden>')
        );
      }
      if (t.closing) return ['input', 'img'].includes(tag) ? '' : `</${tag}>`;
      let text = t.text
        .replace(new RegExp(`^<\\s*${t.name}`), `<${tag}`)
        .replace(/\b(?:path|property)\s*=/g, 'name=')
        .replace(/\b(?:styleClass|cssClass)\s*=/gi, 'class=')
        .replace(/\bcssStyle\s*=/gi, 'style=')
        .replace(/\bstyleId\s*=/gi, 'id=');
      const a = attributes(t.text);
      if (name === 'form' && !('method' in a)) text = add(text, { method: 'post' });
      const types = {
        button: 'button',
        text: 'text',
        password: 'password',
        hidden: 'hidden',
        checkbox: 'checkbox',
        radio: 'radio',
        submit: 'submit',
        reset: 'reset',
      };
      if (types[name]) text = add(text, { type: types[name] });
      // The server may fill a bound field, so an empty one here does not mean it starts blank.
      if (t.name.startsWith('form:') && ['input', 'textarea', 'select'].includes(tag))
        text = add(text, { 'data-st-bound': '' });
      if (t.selfClosing && !['input', 'img'].includes(tag))
        text = text.replace(
          /\/\s*>$/,
          `>${name === 'button' ? escape(a.value ?? '') : name === 'option' ? escape(a.label ?? a.value ?? '').replaceAll('&#36;', '$') : ''}</${tag}>`,
        );
      return text;
    })
    .join('');
}

/**
 * Marks what a page says about an outcome (ADR 0194): the printed value of a message attribute, and
 * the content shown only when that attribute is set.
 */
export function annotateMessages(source, keys) {
  if (!keys.size) return source;
  const closed = new Set(['title', 'option', 'textarea', 'script', 'style']);
  let inside = null;
  const slot = (key, text) => `<span data-st-model-key="${key}">${text}</span>`;
  return markupTokens(source)
    .map((t) => {
      if (!t.name)
        return inside
          ? t.text
          : t.text.replace(/\$\{\s*([A-Za-z_]\w*)\s*}/g, (raw, key) =>
              keys.has(key) ? slot(key, raw) : raw,
            );
      if (closed.has(t.name) && !t.selfClosing) inside = t.closing ? null : t.name;
      if (inside || t.closing) return t.text;
      const a = attributes(t.text);
      const printed =
        t.name === 'c:out' && t.selfClosing
          ? /^\$\{\s*([A-Za-z_]\w*)\s*}$/.exec(a.value || '')?.[1]
          : null;
      if (printed && keys.has(printed)) return slot(printed, t.text);
      if (!a['data-st-condition']) return t.text;
      let conditions;
      try {
        conditions = JSON.parse(
          a['data-st-condition']
            .replaceAll('&quot;', '"')
            .replaceAll('&#39;', "'")
            .replaceAll('&#36;', '$')
            .replaceAll('&lt;', '<')
            .replaceAll('&gt;', '>')
            .replaceAll('&amp;', '&'),
        );
      } catch {
        return t.text;
      }
      const key = conditions
        .map((c) => /^\$\{\s*(?:not\s+|!\s*)empty\s+([A-Za-z_]\w*)\s*}$/.exec(c)?.[1])
        .find((k) => keys.has(k));
      return key ? add(t.text, { 'data-st-message-if': key }) : t.text;
    })
    .join('');
}

export { attributes as markupAttributes, add as addMarkupAttributes };
function attributeSpans(text) {
  const spans = [];
  let i = /^<\s*[^\s/>]+/.exec(text)?.[0].length || 0;
  while (i < text.length) {
    const start = i;
    while (/\s/.test(text[i] || '') && i < text.length) i++;
    if (!text[i] || '/>'.includes(text[i])) break;
    const nameStart = i;
    while (i < text.length && !/[\s=/>]/.test(text[i])) i++;
    const name = text.slice(nameStart, i).toLowerCase();
    if (!name) {
      i++;
      continue;
    }
    const nameEnd = i;
    while (/\s/.test(text[i] || '') && i < text.length) i++;
    if (text[i] !== '=') {
      i = nameEnd;
      spans.push({ start, end: i, name });
      continue;
    }
    i++;
    while (/\s/.test(text[i] || '') && i < text.length) i++;
    const quote = ['"', "'"].includes(text[i]) ? text[i++] : null,
      valueStart = i;
    while (i < text.length && (quote ? text[i] !== quote : !/[\s>]/.test(text[i]))) {
      if (text[i] === '<') {
        const nested = nestedTagEnd(text, i);
        if (nested >= 0) {
          i = nested + 1;
          continue;
        }
      }
      i++;
    }
    const valueEnd = i;
    if (quote && text[i] === quote) i++;
    spans.push({ start, end: i, name, valueStart, valueEnd, quote });
  }
  return spans;
}
/** Source cannot supply viewer-owned metadata, including through unquoted attributes. */
export function stripMarkupAttributes(text, predicate) {
  for (const a of attributeSpans(text).reverse())
    if (predicate(a.name)) text = text.slice(0, a.start) + text.slice(a.end);
  return text;
}
/** Replace a parsed value; quoted text in other attributes stays atomic. */
export function replaceMarkupAttribute(text, key, value) {
  const a = attributeSpans(text).find((a) => a.name === key.toLowerCase());
  if (!a || a.valueStart === undefined) return text;
  return (
    text.slice(0, a.valueStart) +
    (a.quote ? escape(value).replaceAll("'", '&#39;') : '"' + escape(value) + '"') +
    text.slice(a.valueEnd)
  );
}
