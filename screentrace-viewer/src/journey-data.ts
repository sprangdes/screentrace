import { Payload, Node as GraphNode } from './contracts';

/**
 * Values the person typed during one simulated journey, carried the way the real server carries
 * them (ADR 0187): a submitted form's fields reach the next page, pages that show an existing record
 * (a route with a path variable) show the same record, and fresh pages stay as captured. Field and
 * property names match when equal after ignoring case, `_` and `-` (`ownerName` ↔ `owner_name`).
 * Nothing here alters the graph, the review or browser storage.
 */
export type Snapshot = { name: string; index: number; value: string; checked?: boolean }[];

let record: Record<string, string> = Object.create(null);
/** Whether each single box was ticked when its form was sent. */
let ticked: Record<string, boolean> = Object.create(null);
let submitted = false;
/** Properties the followed link's parameters set on the next page (ADR 0194). */
let requested: string[] = [];

const norm = (name: string) => name.toLowerCase().replace(/[_-]/g, '');
const typed = (field: Element) =>
  field.matches('input,select,textarea') &&
  !field.matches('[type=hidden],[type=password],[type=submit],[type=button],[type=file]');

/** A box that stands for one yes or no, not one of several sharing a name. */
const alone = (field: Element) =>
  Array.from((field as HTMLInputElement).form?.elements || []).filter(
    (other) => other.getAttribute('name') === field.getAttribute('name') && typed(other),
  ).length === 1;

/** A form was submitted: its named values travel with the request, as in the real system. */
export function rememberSubmission(form: HTMLFormElement) {
  for (const field of Array.from(form.elements)) {
    const name = field.getAttribute('name');
    if (!name || name.startsWith('_') || field.matches('[type=password],[disabled]')) continue;
    if (field.matches('[type=checkbox],[type=radio]')) {
      if (field.matches('[type=checkbox]') && alone(field))
        ticked[norm(name)] = (field as HTMLInputElement).checked;
      if ((field as HTMLInputElement).checked)
        record[norm(name)] = (field as HTMLInputElement).value;
      continue;
    }
    if (!typed(field) && !field.matches('[type=hidden]')) continue;
    const value = (field as HTMLInputElement).value;
    // Blank only because the server fills it (a locked, required or hidden field): not an answer.
    if (
      !value &&
      (field.matches('[type=hidden]') ||
        (field.hasAttribute('data-st-bound') && field.matches('[readonly],[required]')))
    )
      continue;
    // A hidden field keeps what it carried before when the preview only has a sample in it.
    if (field.matches('[type=hidden]') && norm(name) in record) continue;
    record[norm(name)] = value.slice(0, 4000);
  }
  submitted = true;
}

/**
 * A link was followed: parameters its handler copies into the page's model travel with it. A value
 * written as an expression is read from the journey, or from what the page shows as captured.
 */
export function rememberRequest(payload: Payload, componentId: string | undefined, link: Element) {
  const endpoints = new Set(
    (payload.graph.relationships || [])
      .filter((e) => e.from === componentId && e.type === 'TRIGGERS')
      .map((e) => e.to),
  );
  const target = payload.graph.nodes.find((n) => n.id === componentId)?.attributes.target || '';
  const handlers = (payload.graph.relationships || [])
    .filter((e) => endpoints.has(e.from) && e.type === 'HANDLED_BY')
    .flatMap((e) => payload.graph.nodes.find((n) => n.id === e.to)?.attributes.requestModel || []);
  requested = [];
  if (handlers.length !== 1) return;
  let copies: { param: string; property: string; equals?: string }[],
    written: Record<string, string>;
  try {
    copies = JSON.parse(handlers[0]);
    written = {
      ...Object.fromEntries(new URLSearchParams(target.split('?')[1] || '')),
      ...JSON.parse(link.getAttribute('data-st-query') || '{}'),
    };
  } catch {
    return;
  }
  for (const { param, property, equals } of copies) {
    const value = queryValue(written[param]);
    if (value === undefined) continue;
    const key = norm(property);
    requested.push(key);
    if (equals === undefined || equals === value) record[key] = value;
    else delete record[key];
  }
}
function queryValue(written: string | undefined): string | undefined {
  if (!written?.startsWith('=')) return /[{}]/.test(written || '{') ? undefined : written;
  const choice = TERNARY.exec('${' + written.slice(1) + '}');
  if (choice) {
    const value = record[norm(choice[1].split('.').pop()!)];
    return value === undefined || (value === choice[3]) === ['eq', '=='].includes(choice[2])
      ? choice[4]
      : choice[5];
  }
  return /^[\w.]+$/.test(written.slice(1))
    ? record[norm(written.slice(1).split('.').pop()!)]
    : undefined;
}

/** Starts over, e.g. when the person leaves the simulation for the map. */
export function resetJourney() {
  record = Object.create(null);
  ticked = Object.create(null);
  submitted = false;
  requested = [];
}

/** What the person entered on a page, so going back shows it again. */
export function snapshotInputs(doc: Document): Snapshot {
  const seen = new Map<string, number>();
  const snapshot: Snapshot = [];
  for (const field of Array.from(doc.querySelectorAll('input[name],select[name],textarea[name]'))) {
    const name = field.getAttribute('name')!;
    const index = seen.get(name) ?? 0;
    seen.set(name, index + 1);
    if (field.matches('[type=hidden],[type=password],[type=submit],[type=button],[type=file]'))
      continue;
    const input = field as HTMLInputElement;
    snapshot.push(
      field.matches('[type=checkbox],[type=radio]')
        ? { name, index, value: input.value, checked: input.checked }
        : { name, index, value: input.value },
    );
  }
  return snapshot;
}

export function restoreInputs(doc: Document, snapshot: Snapshot) {
  const fields = new Map<string, Element[]>();
  for (const field of Array.from(doc.querySelectorAll('input[name],select[name],textarea[name]')))
    fields.set(field.getAttribute('name')!, [
      ...(fields.get(field.getAttribute('name')!) || []),
      field,
    ]);
  for (const item of snapshot) {
    const field = fields.get(item.name)?.[item.index] as HTMLInputElement | undefined;
    if (!field) continue;
    if (item.checked !== undefined) field.checked = item.checked;
    else field.value = item.value;
  }
}

/** Mirrors the capture's sample text for `${model.property}` so it can be replaced in place. */
function sample(expression: string): string {
  const value = expression.replace(/^(?:session|request|application|page)Scope\./, '');
  if (/(?:^|\.)(?:page|pageNo|pageCount|totalPages|count|size)$/.test(value)) return '1';
  if (/\.\w*(?:At|Date|_at|_date)$/.test(value) && !/birthDate$/.test(value)) return '2026/01/01';
  if (
    /(^|[._])(premium|amount|total|price|fee)$/i.test(value) ||
    /[a-z](Premium|Amount|Total|Price|Fee)$/.test(value)
  )
    return '1,000';
  if (/\.id$/.test(value)) return '1';
  if (/\.(firstName|givenName)$/.test(value)) return 'Alex';
  if (/\.lastName$/.test(value)) return 'Johnson';
  if (/\.(address|street)$/.test(value)) return '123 Sample Street';
  if (/\.(city|town)$/.test(value)) return 'Taipei';
  if (/\.(telephone|phone|mobile)$/.test(value)) return '02-5555-0101';
  if (/\.(birthDate|date)$/.test(value)) return '2020-05-12';
  if (/\.(description|message|note)$/.test(value)) return 'Routine check-up';
  if (/\.(name|title)$/.test(value)) return /owner/.test(value) ? 'Alex Johnson' : 'Buddy';
  // A record's value is named by its own property, not by the record: `p.owner_name` → `OwnerName`.
  // No spaces: the same text can be part of an id.
  const path = /^[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+$/.test(value) ? value.split('.') : null;
  if (path) {
    if (path.length > 2 && ['label', 'name', 'code', 'value'].includes(path.at(-1)!)) path.pop();
    return path.at(-1)!.replace(/(?:^|_+)([A-Za-z])/g, (_, c) => c.toUpperCase());
  }
  return value.split(/[.[' ]/)[0].replace(/^./, (c) => c.toUpperCase()) || 'Sample value';
}

function replaceText(element: Element, from: string[], to: string): boolean {
  const walker = element.ownerDocument.createTreeWalker(element, NodeFilter.SHOW_TEXT);
  for (let text = walker.nextNode(); text; text = walker.nextNode())
    for (const candidate of from)
      if (candidate && text.textContent?.includes(candidate)) {
        text.textContent = text.textContent.replace(candidate, to);
        return true;
      }
  return false;
}

const TERNARY =
  /^\$\{\s*([\w.]+)\s+(eq|ne|==|!=)\s+'([^']*)'\s*\?\s*'([^']*)'\s*:\s*'([^']*)'\s*\}$/;

/**
 * Shows the journey's values on a page reached by a simulated request. `route` is the page's
 * primary URL: one with a path variable shows a stored record, so it shows the journey's record.
 */
export function applyJourney(
  payload: Payload,
  screenId: string,
  doc: Document,
  route: string,
  revisit = false,
) {
  const arrivedBySubmit = submitted;
  submitted = false;
  // Going back shows a page as it was shown before, with the journey's values.
  const byLink = requested;
  requested = [];
  if (!Object.keys(record).length && !Object.keys(ticked).length) return;
  const whole = arrivedBySubmit || revisit || route.includes('{');
  if (!whole && !byLink.length) return;
  const values: Record<string, string> = whole
    ? record
    : Object.fromEntries(byLink.filter((k) => k in record).map((k) => [k, record[k]]));
  const nodes = new Map(payload.graph.nodes.map((n) => [n.id, n]));
  const owned = new Set(
    (payload.graph.relationships || [])
      .filter((e) => e.type === 'CONTAINS' && e.from === screenId)
      .map((e) => e.to),
  );
  for (const element of Array.from(doc.querySelectorAll('[data-st-choice]'))) {
    const [property, operator, literal, yes, no] = JSON.parse(
      element.getAttribute('data-st-choice')!,
    );
    const value = values[norm(String(property).split('.').pop()!)];
    if (value !== undefined)
      element.textContent = (value === literal) === ['eq', '=='].includes(operator) ? yes : no;
  }
  // A part shown or hidden by a yes/no field follows the box that was ticked for it.
  if (whole)
    for (const element of Array.from(doc.querySelectorAll('[data-st-follows]'))) {
      const fields: [string, boolean][] = JSON.parse(element.getAttribute('data-st-follows')!);
      if (fields.some(([field, yes]) => ticked[norm(field)] === !yes))
        (element as HTMLElement).style.setProperty('display', 'none', 'important');
    }
  if (whole)
    for (const element of Array.from(doc.querySelectorAll('[data-st-style-choice]'))) {
      const [property, yes, no] = JSON.parse(element.getAttribute('data-st-style-choice')!);
      const answer = ticked[norm(String(property).split('.').pop()!)];
      if (answer !== undefined) element.setAttribute('style', answer ? yes : no);
    }
  if (whole)
    for (const element of Array.from(doc.querySelectorAll('[data-st-text-choice]'))) {
      const [property, yes, no] = JSON.parse(element.getAttribute('data-st-text-choice')!);
      const answer = ticked[norm(String(property).split('.').pop()!)];
      if (answer !== undefined) element.textContent = answer ? yes : no;
    }
  // A search shows its own terms again above what it found.
  if (whole)
    for (const field of Array.from(doc.querySelectorAll('[data-st-search-field]'))) {
      const value = values[norm(field.getAttribute('name') || '')];
      if (value === undefined) continue;
      if (field.localName !== 'select') (field as HTMLInputElement).value = value;
      else if (Array.from((field as HTMLSelectElement).options).some((o) => o.value === value))
        (field as HTMLSelectElement).value = value;
    }
  for (const element of Array.from(doc.querySelectorAll('[data-st-search-text]'))) {
    const [name, blank, filled] = JSON.parse(element.getAttribute('data-st-search-text')!);
    const value = values[norm(String(name))];
    if (value !== undefined) element.textContent = value ? filled : blank;
  }
  for (const element of Array.from(doc.querySelectorAll('[data-st-component-id]'))) {
    const node: GraphNode | undefined = nodes.get(element.getAttribute('data-st-component-id')!);
    if (!node || !owned.has(node.id) || node.attributes.repeated === 'true') continue;
    const a = node.attributes;
    if (a.kind === 'DISPLAY_FIELD' && a.property) {
      const value = values[norm(a.property.split('.').pop()!)];
      if (value === undefined && !/\}[^]*\$\{/.test(a.expression || '')) continue;
      const choice = TERNARY.exec(a.expression || '');
      if (choice && choice[1] === a.property) {
        if (value === undefined) continue;
        const shown =
          (value === choice[3]) === ['eq', '=='].includes(choice[2]) ? choice[4] : choice[5];
        replaceText(element, [choice[4], choice[5]], shown);
      } else if (
        /^(?:[^$]|\$(?!\{))*\$\{[\w.]+\}(?:(?:[^$]|\$(?!\{))*\$\{[\w.]+\})+/.test(
          a.expression || '',
        ) &&
        !element.children.length
      ) {
        // Several `${model.property}` parts in one text, e.g. 「起日 至 迄日」: replace in order.
        let text = element.textContent || '',
          cursor = 0;
        for (const [, part] of (a.expression || '').matchAll(/\$\{([\w.]+)\}/g)) {
          const at = text.indexOf(sample(part), cursor);
          if (at < 0) break;
          const known = values[norm(part.split('.').pop()!)];
          const shown = known ?? sample(part);
          text = text.slice(0, at) + shown + text.slice(at + sample(part).length);
          cursor = at + shown.length;
        }
        element.textContent = text;
      } else if (a.expression === '${' + a.property + '}') {
        if (value === undefined) continue;
        if (!replaceText(element, [sample(a.property)], value) && !element.children.length)
          element.textContent = value;
      }
      continue;
    }
    // Inputs the server fills from its model (Spring form tags) show the journey's values.
    const name = element.getAttribute('name');
    if (!name || !a.model || !typed(element)) continue;
    if (element.matches('[type=checkbox]')) {
      const answer = ticked[norm(name)];
      if (whole && answer !== undefined && alone(element))
        (element as HTMLInputElement).checked = answer;
      continue;
    }
    if (element.matches('[type=radio]')) {
      const answer = values[norm(name)];
      if (answer !== undefined)
        (element as HTMLInputElement).checked = (element as HTMLInputElement).value === answer;
      continue;
    }
    const value = values[norm(name)];
    if (value === undefined) continue;
    if (element.localName === 'select') {
      const select = element as HTMLSelectElement;
      if (Array.from(select.options).some((o) => o.value === value)) select.value = value;
    } else (element as HTMLInputElement).value = value;
  }
}
