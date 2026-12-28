import { parseExpressionAt } from 'acorn';
import { Behavior, Evidence, Payload, Source } from '../contracts';

export const order = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0);
const invisible =
  /[\u200b-\u200f\u2060-\u2064\ufeff\ufe00-\ufe0f\u{e0100}-\u{e01ef}\u{e0000}-\u{e007f}]/u;
export const visible = (s: string) =>
  s.replace(
    /[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069\u2028\u2029\u200b-\u200f\u2060-\u2064\ufeff\ufe00-\ufe0f\u{e0100}-\u{e01ef}\u{e0000}-\u{e007f}]/gu,
    (c) =>
      invisible.test(c)
        ? '\\u{' + c.codePointAt(0)!.toString(16) + '}'
        : '\\u' + c.charCodeAt(0).toString(16).padStart(4, '0'),
  );
/** All project-derived display cells use this one isolation boundary. */
export function projectText(value: unknown, source?: Source, reference?: string): string {
  if (value === undefined || value === null || value === '') return '—';
  let raw = visible(String(value));
  if (/data:[^\s)]*;base64,/i.test(raw)) raw = '（已省略內嵌資源）';
  const chars = Array.from(raw);
  if (chars.length > 300)
    raw =
      chars.slice(0, 300).join('') +
      `…(已截斷,完整內容見 ${reference === undefined ? visible(source?.file || '—') + ':' + (source?.line || '—') : visible(reference)})`;
  raw = raw.replaceAll('|', '\\|');
  const runs = raw.match(/`+/g) || [],
    fence = '`'.repeat(Math.max(0, ...runs.map((s) => s.length)) + 1),
    // CommonMark drops one space at both ends, so one is only needed where the text could touch the fence.
    space = /^[ `]|[ `]$/.test(raw) ? ' ' : '';
  return fence + space + raw + space + fence;
}
export function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return '[' + value.map(canonicalJson).join(',') + ']';
  if (value && typeof value === 'object')
    return (
      '{' +
      Object.keys(value)
        .sort(order)
        .map((k) => JSON.stringify(k) + ':' + canonicalJson((value as Record<string, unknown>)[k]))
        .join(',') +
      '}'
    );
  return JSON.stringify(value);
}
export function machineJson(value: unknown): string {
  return canonicalJson(value).replace(
    /\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4})|[`<>&\x7f-\x9f\u202a-\u202e\u2066-\u2069\u2028\u2029\u200b-\u200f\u2060-\u2064\ufeff\ufe00-\ufe0f\u{e0100}-\u{e01ef}\u{e0000}-\u{e007f}]/gu,
    (c) => {
      if (c.startsWith('\\'))
        return (
          (
            {
              '\\n': '\\u000a',
              '\\r': '\\u000d',
              '\\t': '\\u0009',
              '\\b': '\\u0008',
              '\\f': '\\u000c',
            } as Record<string, string>
          )[c] || c
        );
      return Array.from(
        { length: c.length },
        (_, i) => '\\u' + c.charCodeAt(i).toString(16).padStart(4, '0'),
      ).join('');
    },
  );
}
export async function sha256(value: string): Promise<string> {
  const bytes = new TextEncoder().encode(value);
  const hash = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  return [...new Uint8Array(hash)].map((b) => b.toString(16).padStart(2, '0')).join('');
}
export const table = (headers: string[], rows: string[][]) =>
  [
    '| ' + headers.join(' | ') + ' |',
    '| ' + headers.map(() => '---').join(' | ') + ' |',
    ...rows.map((r) => '| ' + r.join(' | ') + ' |'),
  ].join('\n');
export const resolution = (b: Behavior) =>
  [...new Set(b.evidence?.map((e) => e.resolution) || [])].sort(order).join(' / ');
/** Free-form detail is never copied. Only exact, bounded structured keys are admitted. */
export function evidenceFields(e: Evidence): [string, string][] {
  const result: [string, string][] = [['解析器名稱', e.parser]];
  const d = e.detail;
  if (!d) return result;
  try {
    const obj = JSON.parse(d);
    if (obj && typeof obj === 'object' && !Array.isArray(obj))
      for (const key of ['框架來源標籤', '設定鍵', '候選值', '採用值'])
        if (Object.hasOwn(obj, key) && typeof obj[key] === 'string') result.push([key, obj[key]]);
  } catch {
    if (
      /^(?:設定鍵=[^；]*；候選值=[^；]*；採用值=[^；]*|來源=未設定；候選值=\[\]；採用值=未設定)$/.test(
        d,
      )
    )
      for (const part of d.split('；')) {
        const [key, ...value] = part.split('=');
        if (['設定鍵', '候選值', '採用值'].includes(key)) result.push([key, value.join('=')]);
      }
  }
  return result;
}
export function contextPaths(payload: Payload): { value: string; source: string }[] {
  const all: Evidence[] = [];
  for (const n of payload.graph.nodes) all.push(...((n.evidence || []) as Evidence[]));
  for (const e of payload.graph.relationships || [])
    all.push(...((e as unknown as { evidence?: Evidence[] }).evidence || []));
  for (const b of payload.graph.behaviors || []) all.push(...(b.evidence || []));
  const rows = new Map<string, { value: string; source: string }>();
  for (const e of all)
    if (e.parser === 'UrlResolution') {
      const fields = new Map(evidenceFields(e)),
        value = fields.get('採用值');
      if (value) {
        const source =
          value === '未設定'
            ? '未設定'
            : e.source?.file.startsWith('workspace:')
              ? 'workspace 設定'
              : 'server.servlet.context-path';
        const row = { value, source };
        rows.set(canonicalJson(row), row);
      }
    }
  return [...rows.values()].sort((a, b) => order(a.source, b.source) || order(a.value, b.value));
}
export function unresolvedSelector(b: Behavior): string | undefined {
  for (const e of b.evidence || [])
    if (
      e.parser === 'AcornStaticAnalyzer' &&
      ['UNRESOLVED', 'AMBIGUOUS'].includes(e.resolution) &&
      e.detail
    ) {
      try {
        const data = JSON.parse(e.detail);
        if (data && typeof data.selector === 'string') return data.selector;
      } catch {}
    }
  return undefined;
}
/** Export redaction only: inspect lexical boundaries outside literal data, never execute code. */
function forbiddenFragment(value: string): boolean {
  const el = value.trim().startsWith('${') && value.trim().endsWith('}');
  const expression = el ? value.trim().slice(2, -1) : value;
  try {
    const ast = parseExpressionAt(expression, 0, { ecmaVersion: 'latest' });
    const tail = expression
      .slice(ast.end)
      .replace(/\/\*[\s\S]*?\*\/|\/\/[^\n\r]*/g, '')
      .trim();
    // `not empty rows`, `status eq 'A'`: not JavaScript, but still one condition. A second line or
    // a semicolon starts another statement.
    if (tail && /[;\r\n]/.test(expression.slice(ast.end))) return true;
    if (tail) throw new SyntaxError('not a JavaScript expression');
    const pending: unknown[] = [ast];
    while (pending.length) {
      const item = pending.pop();
      if (!item || typeof item !== 'object') continue;
      const node = item as Record<string, unknown>;
      if (
        typeof node.type === 'string' &&
        (node.type.endsWith('Statement') || node.type.endsWith('Declaration'))
      )
        return true;
      for (const value of Object.values(node))
        if (Array.isArray(value)) pending.push(...value);
        else if (value && typeof value === 'object') pending.push(value);
    }
    return false;
  } catch {
    /* Non-JS template guards retain their literal data, with lexical redaction as a fallback. */
  }
  if (
    /^(?:if|return|throw|var|let|const|class|import|export|for|while|switch|try|do|debugger)\b/.test(
      expression.trim(),
    )
  )
    return true;
  let operand = true;
  for (let i = 0; i < value.length;) {
    const c = value[i];
    if (/\s/.test(c)) {
      i++;
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      const quote = c;
      i++;
      while (i < value.length) {
        if (value[i] === '\\') {
          i += 2;
          continue;
        }
        if (value[i++] === quote) break;
      }
      operand = false;
      continue;
    }
    if (c === '/' && value[i + 1] === '/') {
      i += 2;
      while (i < value.length && !/[\r\n]/.test(value[i])) i++;
      continue;
    }
    if (c === '/' && value[i + 1] === '*') {
      const end = value.indexOf('*/', i + 2);
      i = end < 0 ? value.length : end + 2;
      continue;
    }
    if (c === '/' && operand) {
      i++;
      let bracket = false;
      while (i < value.length) {
        if (value[i] === '\\') {
          i += 2;
          continue;
        }
        if (value[i] === '[') bracket = true;
        if (value[i] === ']') bracket = false;
        if (value[i++] === '/' && !bracket) break;
      }
      while (/[a-z]/i.test(value[i] || '') && i < value.length) i++;
      operand = false;
      continue;
    }
    if (c === ';') return true;
    if (value.slice(i, i + 2) === '=>') {
      let next = i + 2;
      while (/\s/.test(value[next] || '') && next < value.length) next++;
      if (value[next] === '{') return true;
      i += 2;
      operand = true;
      continue;
    }
    if (/[A-Za-z_$]/.test(c)) {
      let end = i + 1;
      while (/[\w$]/.test(value[end] || '') && end < value.length) end++;
      const word = value.slice(i, end);
      if (word === 'function' && /^(?:\s*\*?\s*[\w$]*)?\s*\(/.test(value.slice(end))) return true;
      i = end;
      operand = false;
      continue;
    }
    operand = /[([{=,:!&|?+*%<>-]/.test(c);
    i++;
  }
  return false;
}
export function fragment(value: string | undefined, source?: Source): string {
  if (value && forbiddenFragment(value)) return '（完整敘述式／函式本體已省略，見來源）';
  return projectText(value, source);
}
