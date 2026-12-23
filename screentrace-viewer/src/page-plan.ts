import { Payload } from './contracts';
import { inertDocument } from './inert-document';
import { PageMoment } from './page-moment';

/**
 * Applies page plans (ADR 0192): inert data the analyzer wrote down for one event handler. Every
 * step and value kind is handled by name below; anything else is reported as undetermined. Nothing
 * from the target project is evaluated as code.
 */
export type PlanValue = any;
export interface PlanStep {
  do: string;
  [key: string]: any;
}
export interface PagePlan {
  event: string;
  selector: string;
  /** The inline attribute's source text; its EL parts match whatever sample the preview shows. */
  attr?: string;
  /** A top-level function another window may call through `opener`. */
  name?: string;
  params?: string[];
  steps: PlanStep[];
  complete: boolean;
  source?: { file: string; line: number };
}
export interface ResponseOutcome {
  main?: boolean;
  value: unknown;
  when?: string;
}
/** `host`: the page was left and is shown again there, already at the alternative's moment. */
export type PlanAlternative = (host?: PlanHost) => Promise<void>;
export interface PlanHost {
  doc: Document;
  alert(message: string): Promise<void>;
  confirm(message: string): Promise<boolean>;
  navigate(url: string): void;
  submit(form: HTMLFormElement, action?: string, method?: string): void;
  open(url: string): void;
  close(): void;
  opener(name: string, args: unknown[]): void;
  openerReload(): void;
  reload(): void;
  back(): void;
  print(): void;
  dialog(element: HTMLElement, open: boolean, title?: string): void;
  request(method: string, url: string): ResponseOutcome[] | undefined;
  fragment(url: string): string | undefined;
  /** A part the analysis could not determine, in the source's words. */
  undetermined(text: string): void;
  /** Another result the source allows, from the page as it was at `moment`. */
  alternative(label: string, moment: PageMoment, run: PlanAlternative): void;
  mark(): PageMoment;
  restore(moment: PageMoment): void;
  fire(element: Element, event: string): Promise<void>;
}

class Undetermined extends Error {}
interface Frame {
  vars: Map<string, unknown>;
  held: Map<string, Element[]>;
  self: Element;
  samples: Map<string, string>;
  /** What the handler still does after the current step, outermost first. */
  rest: ((result: Result) => Promise<Result>)[];
}
type Result = { value: unknown } | undefined;
const globals = new WeakMap<Document, Map<string, unknown>>();
const MAX_ITEMS = 100;

const POST = /:(visible|hidden|first|last|eq\((\d+)\))$/;
const rendered = (node: Element) => node.getClientRects().length > 0;
/** jQuery's selector additions in terms of what the browser knows. */
export function planQuery(root: ParentNode, selector: string): Element[] {
  const found = new Set<Element>();
  for (let part of selector.match(/(?:\[[^\]]*\]|\([^)]*\)|[^,[(])+/g) || []) {
    part = part
      .trim()
      .replace(/:selected\b/g, ':checked')
      .replace(/:(text|checkbox|radio|submit|button|password|file)\b(?!\()/g, '[type="$1"]')
      .replace(/:input\b/g, ':is(input,select,textarea,button)')
      .replace(/\[([\w-]+)([*^$~|]?=)([^\]"']+)\]/g, '[$1$2"$3"]');
    const filters: [string, number][] = [];
    for (let m = POST.exec(part); m; m = POST.exec(part)) {
      filters.unshift([m[1].split('(')[0], Number(m[2])]);
      part = part.slice(0, m.index);
    }
    let nodes: Element[];
    try {
      nodes = Array.from(root.querySelectorAll(part || '*'));
    } catch {
      continue;
    }
    for (const [filter, n] of filters)
      nodes =
        filter === 'visible'
          ? nodes.filter(rendered)
          : filter === 'hidden'
            ? nodes.filter((x) => !rendered(x))
            : filter === 'first'
              ? nodes.slice(0, 1)
              : filter === 'last'
                ? nodes.slice(-1)
                : nodes.slice(n, n + 1);
    nodes.forEach((n) => found.add(n));
  }
  return [...found];
}

/** Markup from the plan or a sample response, parsed inertly: no scripts, handlers or fetches. */
export function planMarkup(doc: Document, html: string): Element[] {
  const content = (
    inertDocument('<template>' + html + '</template>').querySelector(
      'template',
    ) as HTMLTemplateElement | null
  )?.content;
  if (!content) return [];
  for (const node of Array.from(content.querySelectorAll('*'))) {
    if (node.matches('script,iframe,frame,object,embed,base,meta,link,style')) {
      node.remove();
      continue;
    }
    for (const attr of Array.from(node.attributes)) {
      if (/^on/i.test(attr.name)) {
        node.removeAttribute(attr.name);
        node.setAttribute('data-st-on-' + attr.name.slice(2).toLowerCase(), attr.value);
      } else if (attr.name.startsWith('data-st-inert-')) {
        node.removeAttribute(attr.name);
        if (
          attr.name.endsWith('-href') &&
          node.localName === 'a' &&
          !/^\s*javascript:/i.test(attr.value)
        )
          node.setAttribute('href', attr.value);
      }
    }
  }
  return Array.from(content.children).map((n) => doc.importNode(n, true));
}

const setHidden = (node: HTMLElement, hide: boolean) => {
  if (hide) {
    node.style.display = 'none';
    return;
  }
  node.hidden = false;
  if (node.style.display === 'none') node.style.removeProperty('display');
  if (node.ownerDocument.defaultView!.getComputedStyle(node).display === 'none')
    node.style.display =
      node.localName === 'tr'
        ? 'table-row'
        : ['span', 'a', 'button', 'input', 'label', 'select'].includes(node.localName)
          ? 'inline-block'
          : 'block';
};

const string = (v: unknown) => (v === null || v === undefined ? '' : String(v));

export class PlanRun {
  constructor(private host: PlanHost) {}

  /** Runs one handler. `false` means the source cancels the element's own action. */
  async run(plan: PagePlan, self: Element, samples: Map<string, string>, args: unknown[] = []) {
    const frame: Frame = { vars: new Map(), held: new Map(), self, samples, rest: [] };
    plan.params?.forEach((name, i) => frame.vars.set(name, args[i] ?? null));
    const result = await this.steps(plan.steps, frame);
    return result?.value !== false;
  }

  private async steps(steps: PlanStep[], f: Frame): Promise<Result> {
    let prevented = false;
    for (const [i, step] of steps.entries()) {
      let result: Result;
      try {
        result = await this.step(
          step,
          after(f, async (r) => r || this.steps(steps.slice(i + 1), f)),
        );
      } catch (error) {
        if (!(error instanceof Undetermined)) throw error;
        this.host.undetermined(error.message);
        // The caller learns that the answer is not known, instead of reading it as "no".
        if (step.do === 'return') return { value: error };
        continue;
      }
      if (step.do === 'prevent') prevented = true;
      if (result) return prevented ? { value: false } : result;
    }
    return prevented ? { value: false } : undefined;
  }

  /**
   * Offers another way the source can go from here (ADR 0197): the page returns to this moment,
   * goes that way, and does what the handler does after it.
   */
  private offer(label: string, f: Frame, way: () => Promise<Result>) {
    const moment = this.host.mark(),
      vars = [...f.vars],
      held = [...f.held],
      known = [...(globals.get(this.host.doc) || [])];
    this.host.alternative(label, moment, async (host) => {
      if (host) this.host = host;
      else this.host.restore(moment);
      f.vars.clear();
      vars.forEach(([name, value]) => f.vars.set(name, value));
      f.held.clear();
      held.forEach(([name, nodes]) => f.held.set(name, nodes));
      globals.set(this.host.doc, new Map(known));
      let result = await way();
      for (const next of [...f.rest].reverse()) result = await next(result);
    });
  }

  private async each(step: PlanStep, items: unknown[], from: number, f: Frame) {
    for (let i = from; i < items.length; i++) {
      f.vars.set(step.i, i);
      if (step.s) f.held.set(step.n, [items[i] as Element]);
      else f.vars.set(step.n, items[i]);
      await this.steps(
        step.b,
        after(f, async () => void (await this.each(step, items, i + 1, f))),
      );
    }
  }

  private async step(step: PlanStep, f: Frame): Promise<Result> {
    const { host } = this;
    switch (step.do) {
      case 'note':
        throw new Undetermined(step.t);
      case 'timer':
      case 'prevent':
        return;
      case 'let': {
        let value: unknown;
        try {
          value = await this.value(step.v, f);
        } catch (error) {
          if (!(error instanceof Undetermined)) throw error;
          value = error;
        }
        f.vars.set(step.n, value);
        return;
      }
      case 'global': {
        const known = globals.get(host.doc) || new Map();
        globals.set(host.doc, known);
        known.set(step.n, await this.value(step.v, f));
        return;
      }
      case 'hold':
        f.held.set(step.n, await this.select(step.s, f));
        return;
      case 'return':
        return { value: await this.value(step.v, f) };
      case 'call': {
        const answer = (result: Result) => {
          if (step.n) f.vars.set(step.n, result?.value ?? null);
        };
        answer(
          await this.steps(
            step.b,
            after(f, async (r) => void answer(r)),
          ),
        );
        return;
      }
      case 'if': {
        let test: unknown;
        try {
          test = await this.value(step.t, f);
        } catch (error) {
          if (!(error instanceof Undetermined)) throw error;
          // Which way the page goes is not known: a check that only stops is passed, and the other
          // result can be chosen.
          const label = (branch: PlanStep[]) => messageOf(branch) || `當 ${error.message}`;
          this.offer(label(step.a), f, () => this.steps(step.a, f));
          if (step.guard) return;
          if (step.b.length)
            this.offer(messageOf(step.b) || `當不符合 ${error.message}`, f, () =>
              this.steps(step.b, f),
            );
          host.undetermined(error.message);
          return;
        }
        return this.steps(test ? step.a : step.b, f);
      }
      case 'each': {
        const list = step.s ? await this.select(step.s, f) : await this.value(step.l, f);
        await this.each(step, Array.isArray(list) ? list.slice(0, MAX_ITEMS) : [], 0, f);
        return;
      }
      case 'alert':
        await host.alert(string(await this.value(step.m, f)));
        return;
      case 'open':
        host.open(string(await this.value(step.u, f)));
        return;
      case 'navigate':
        host.navigate(string(await this.value(step.u, f)));
        return { value: false };
      case 'close':
        host.close();
        return { value: false };
      case 'print':
        host.print();
        return;
      case 'reload':
        host.reload();
        return;
      case 'back':
        host.back();
        return { value: false };
      case 'openerReload':
        host.openerReload();
        return;
      case 'opener': {
        const args = [];
        for (const a of step.a) args.push(await this.value(a, f));
        host.opener(step.f, args);
        return;
      }
      case 'request': {
        const method = string(await this.value(step.m, f)).toUpperCase() || 'GET',
          url = string(await this.value(step.u, f));
        const outcomes = host.request(method, url),
          reply = after(f, async () => undefined);
        const receive = async (outcome: ResponseOutcome) => {
          f.vars.set(step.n, outcome.value);
          await this.steps(step.ok, reply);
          return undefined;
        };
        const main = outcomes?.find((o) => o.main) || outcomes?.[0];
        for (const other of outcomes || [])
          if (other !== main) this.offer(outcomeLabel(other), f, () => receive(other));
        if (step.fail?.length)
          this.offer(
            `連線失敗${messageOf(step.fail) ? '：' + messageOf(step.fail) : ''}`,
            f,
            async () => void (await this.steps(step.fail, reply)),
          );
        if (!main) {
          if (step.ok.length) throw new Undetermined(`${method} ${url} 的回應內容`);
          return;
        }
        await receive(main);
        return;
      }
      case 'load': {
        const url = string(await this.value(step.u, f)).replace(/\s+#.*$/, '');
        const html = host.fragment(url);
        host.request('GET', url);
        if (html === undefined) throw new Undetermined(`GET ${url} 的回應內容`);
        for (const node of await this.select(step.s, f))
          node.replaceChildren(...planMarkup(host.doc, html));
        await this.steps(
          step.ok,
          after(f, async () => undefined),
        );
        return;
      }
    }
    const targets = await this.select(step.s, f);
    switch (step.do) {
      case 'set': {
        const value = await this.value(step.v, f);
        for (const node of targets) this.set(node, step.p, value);
        return;
      }
      case 'class': {
        const names = string(await this.value(step.v, f))
          .split(/\s+/)
          .filter(Boolean);
        const force = step.t ? !!(await this.value(step.t, f)) : undefined;
        for (const node of targets)
          for (const name of names)
            if (step.m === 'add') node.classList.add(name);
            else if (step.m === 'remove') node.classList.remove(name);
            else node.classList.toggle(name, force);
        return;
      }
      case 'show':
      case 'hide':
        for (const node of targets) setHidden(node as HTMLElement, step.do === 'hide');
        return;
      case 'toggle': {
        const force = step.t ? !!(await this.value(step.t, f)) : undefined;
        for (const node of targets) {
          const visible = node.ownerDocument.defaultView!.getComputedStyle(node).display !== 'none';
          setHidden(node as HTMLElement, force === undefined ? visible : !force);
        }
        return;
      }
      case 'insert': {
        const content = step.c
          ? await this.select(step.c, f)
          : planMarkup(host.doc, string(await this.value(step.h, f)));
        const text = !step.c && !content.length ? string(await this.value(step.h, f)) : '';
        const into = targets[0];
        if (!into) return;
        const parts: (Node | string)[] = text ? [text] : content;
        if (step.m === 'append') into.append(...parts);
        else if (step.m === 'prepend') into.prepend(...parts);
        else if (step.m === 'before') into.before(...parts);
        else into.after(...parts);
        return;
      }
      case 'empty':
        for (const node of targets) node.replaceChildren();
        return;
      case 'remove':
        for (const node of targets) node.remove();
        return;
      case 'focus':
      case 'select':
        (targets[0] as HTMLElement | undefined)?.focus?.({ preventScroll: true });
        return;
      case 'reset':
        for (const node of targets) (node as HTMLFormElement).reset?.();
        return;
      case 'dialog':
        for (const node of targets.slice(0, 1))
          host.dialog(
            node as HTMLElement,
            step.o === 'open',
            step.v ? string(await this.value(step.v, f)) : undefined,
          );
        return;
      case 'submit': {
        const form = targets.find((n) => n.localName === 'form') as HTMLFormElement | undefined;
        if (!form) throw new Undetermined('送出表單');
        host.submit(
          form,
          form.getAttribute('data-st-plan-action') ?? undefined,
          form.getAttribute('data-st-plan-method') ?? undefined,
        );
        return;
      }
      case 'fire':
        for (const node of targets) await host.fire(node, step.e);
        return;
    }
    throw new Undetermined(step.do);
  }

  private set(node: Element, property: string, value: unknown) {
    const colon = property.indexOf(':'),
      kind = colon < 0 ? property : property.slice(0, colon),
      name = property.slice(colon + 1);
    const input = node as HTMLInputElement;
    if (kind === 'val') {
      if (node.localName === 'select') {
        const select = node as unknown as HTMLSelectElement;
        if (Array.from(select.options).some((o) => o.value === string(value)))
          select.value = string(value);
        else if (!string(value)) select.selectedIndex = -1;
      } else if (node.localName === 'option') node.setAttribute('value', string(value));
      else if ('value' in node) input.value = string(value);
    } else if (kind === 'text') node.textContent = string(value);
    else if (kind === 'html') {
      const parts = planMarkup(this.host.doc, string(value));
      if (parts.length) node.replaceChildren(...parts);
      else node.textContent = string(value);
    } else if (kind === 'index')
      (node as unknown as HTMLSelectElement).selectedIndex = Number(value);
    else if (kind === 'css') {
      const css = name.replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
      if (/^[a-z-]{1,40}$/.test(css) && !/url\s*\(/i.test(string(value)))
        (node as HTMLElement).style.setProperty(
          css,
          typeof value === 'number' ? value + 'px' : string(value),
        );
    } else if (['action', 'method'].includes(name) && node.localName === 'form')
      node.setAttribute('data-st-plan-' + name, string(value));
    else if (
      ['disabled', 'checked', 'readonly', 'readOnly', 'hidden', 'required', 'selected'].includes(
        name,
      )
    ) {
      const on = kind === 'prop' ? !!value : value !== null && value !== false;
      if (name === 'checked') input.checked = on;
      else node.toggleAttribute(name.toLowerCase(), on);
    } else if (
      /^(?:data-(?!st-)[\w-]+|aria-[\w-]+|title|alt|placeholder|value|min|max|maxlength|id|name|class|colspan|rowspan|type|for)$/.test(
        name,
      )
    ) {
      if (value === null) node.removeAttribute(name);
      else node.setAttribute(name, string(value));
    }
  }

  private async select(s: any, f: Frame): Promise<Element[]> {
    switch (s.k) {
      case 'this':
        return [f.self];
      case 'none':
        return [];
      case 'held':
        return f.held.get(s.n) || [];
      case 'sel':
        return planQuery(this.host.doc, string(await this.value(s.q, f)));
      case 'new':
        return planMarkup(this.host.doc, string(await this.value(s.h, f)));
      case 'form': {
        const at = await this.value(s.at, f);
        const forms = Array.from(this.host.doc.forms);
        const form =
          typeof at === 'number'
            ? forms[at]
            : forms.find((x) => [x.getAttribute('name'), x.id].includes(string(at)));
        return form ? [form] : [];
      }
    }
    const base = await this.select(s.s, f);
    const arg = s.a ? await this.value(s.a, f) : undefined;
    const text = string(arg);
    const matches = (n: Element) =>
      !text || planQuery(n.parentNode || this.host.doc, text).includes(n);
    const result = new Set<Element>();
    const add = (nodes: Iterable<Element | null | undefined>) => {
      for (const n of nodes) if (n) result.add(n);
    };
    switch (s.m) {
      case 'find':
        base.forEach((n) => add(planQuery(n, text)));
        break;
      case 'field':
        base.forEach((n) => add(n.querySelectorAll(`[name="${CSS.escape(text)}"]`)));
        break;
      case 'closest':
        add(base.map((n) => n.closest(text)));
        break;
      case 'parent':
        add(base.map((n) => n.parentElement).filter((n) => n && matches(n)));
        break;
      case 'parents':
        base.forEach((n) => {
          for (let p = n.parentElement; p; p = p.parentElement) if (matches(p)) result.add(p);
        });
        break;
      case 'children':
        base.forEach((n) => add(Array.from(n.children).filter(matches)));
        break;
      case 'siblings':
        base.forEach((n) =>
          add(Array.from(n.parentElement?.children || []).filter((x) => x !== n && matches(x))),
        );
        break;
      case 'next':
        add(base.map((n) => n.nextElementSibling).filter((n) => n && matches(n)));
        break;
      case 'prev':
        add(base.map((n) => n.previousElementSibling).filter((n) => n && matches(n)));
        break;
      case 'filter':
        add(base.filter(matches));
        break;
      case 'not':
        add(base.filter((n) => !matches(n)));
        break;
      case 'first':
        add(base.slice(0, 1));
        break;
      case 'last':
        add(base.slice(-1));
        break;
      case 'eq':
        add([base[Number(arg)]]);
        break;
    }
    return [...result];
  }

  private async value(v: any, f: Frame): Promise<any> {
    switch (v.k) {
      case 'lit':
        return typeof v.v === 'string' && v.v.includes('${')
          ? v.v.replace(/\$\{[^{}]*\}/g, (el: string) => sample(f, el))
          : v.v;
      case 'el':
        return sample(f, v.t);
      case 'unknown':
        throw new Undetermined(v.t);
      case 're':
        return v;
      case 'var': {
        const value = f.vars.get(v.n);
        if (value instanceof Undetermined) throw value;
        return value ?? null;
      }
      case 'global': {
        const known = globals.get(this.host.doc);
        return known?.has(v.n) ? known.get(v.n) : v.v;
      }
      case 'not':
        return !(await this.value(v.e, f));
      case 'if':
        return this.value((await this.value(v.t, f)) ? v.a : v.b, f);
      case 'confirm':
        return this.host.confirm(string(await this.value(v.m, f)));
      case 'path': {
        const object = await this.value(v.o, f),
          key = string(await this.value(v.p, f));
        if (object === null || object === undefined) return null;
        if (typeof object === 'string' || Array.isArray(object))
          return key === 'length' ? object.length : (object[Number(key)] ?? null);
        if (!Object.hasOwn(object, key)) throw new Undetermined(`回應的 ${key}`);
        return object[key];
      }
      case 'is': {
        const nodes = await this.select(v.s, f);
        return nodes.some((n) => planQuery(n.parentNode || this.host.doc, v.q).includes(n));
      }
      case 'get': {
        const nodes = await this.select(v.s, f);
        return this.get(nodes, v.p);
      }
      case 'call': {
        const args = [];
        for (const a of v.a) args.push(await this.value(a, f));
        return pure(v.f, args);
      }
      case 'bin': {
        const l = await this.value(v.l, f);
        if (v.o === '&&') return l ? this.value(v.r, f) : l;
        if (v.o === '||') return l ? l : this.value(v.r, f);
        const r = await this.value(v.r, f);
        return binary(v.o, l, r);
      }
    }
    throw new Undetermined(string(v.k));
  }

  private get(nodes: Element[], property: string): unknown {
    if (property === 'length') return nodes.length;
    const node = nodes[0] as HTMLInputElement | undefined;
    if (property === 'text') return nodes.map((n) => n.textContent || '').join('');
    if (!node) return property === 'val' ? '' : null;
    const colon = property.indexOf(':'),
      kind = colon < 0 ? property : property.slice(0, colon),
      name = property.slice(colon + 1);
    if (kind === 'val') {
      // A locked field only the server fills: blank here means its value is not known (ADR 0196).
      if (!node.value && node.readOnly && node.hasAttribute('data-st-bound'))
        throw new Undetermined(`欄位 ${node.name || node.id} 的內容`);
      return node.value ?? node.getAttribute('value') ?? '';
    }
    if (kind === 'html') return node.innerHTML;
    if (kind === 'index')
      return node.localName === 'select'
        ? (node as unknown as HTMLSelectElement).selectedIndex
        : Array.from(node.parentElement?.children || []).indexOf(node);
    if (kind === 'valid') return (node as unknown as HTMLFormElement).checkValidity?.() ?? true;
    if (kind === 'data') return node.getAttribute('data-' + name);
    if (kind === 'css')
      return node.ownerDocument
        .defaultView!.getComputedStyle(node)
        .getPropertyValue(name.replace(/[A-Z]/g, (c) => '-' + c.toLowerCase()));
    if (kind === 'prop' && name === 'checked') return node.checked;
    if (kind === 'prop' && ['disabled', 'readonly', 'hidden'].includes(name))
      return node.hasAttribute(name);
    if (kind === 'prop' && name === 'tagName') return node.tagName;
    if (name === 'href' && node.hasAttribute('data-st-anchor'))
      return node.getAttribute('data-st-anchor');
    return node.getAttribute('data-st-plan-' + name) ?? node.getAttribute(name);
  }
}

const after = (f: Frame, next: (result: Result) => Promise<Result>): Frame => ({
  ...f,
  rest: [...f.rest, next],
});
const sample = (f: Frame, el: string) => {
  const value = f.samples.get(el.trim());
  return value !== undefined ? value : /contextPath/.test(el) ? '' : '動態內容';
};
function binary(o: string, l: any, r: any): unknown {
  switch (o) {
    case '+':
      return typeof l === 'number' && typeof r === 'number' ? l + r : string(l) + string(r);
    case '-':
      return Number(l) - Number(r);
    case '*':
      return Number(l) * Number(r);
    case '/':
      return Number(l) / Number(r);
    case '%':
      return Number(l) % Number(r);
    case '===':
      return l === r;
    case '!==':
      return l !== r;
    // Loose comparison of page values: text and numbers compare by content.
    case '==':
      return l === r || (l !== null && r !== null && String(l) === String(r));
    case '!=':
      return !binary('==', l, r);
    case '<':
      return l < r;
    case '<=':
      return l <= r;
    case '>':
      return l > r;
    case '>=':
      return l >= r;
  }
  throw new Undetermined(o);
}
function pure(name: string, [a, b, c]: any[]): unknown {
  const text = string(a);
  switch (name) {
    case 'trim':
      return text.trim();
    case 'upper':
      return text.toUpperCase();
    case 'lower':
      return text.toLowerCase();
    case 'string':
      return text;
    case 'number':
      return Number(a);
    case 'int':
      return parseInt(text, 10);
    case 'isNaN':
      return Number.isNaN(Number(a));
    case 'round':
      return Math.round(Number(a));
    case 'floor':
      return Math.floor(Number(a));
    case 'ceil':
      return Math.ceil(Number(a));
    case 'encode':
      return encodeURIComponent(text);
    case 'charAt':
      return text.charAt(Number(b));
    case 'substring':
      return c === undefined ? text.substring(Number(b)) : text.substring(Number(b), Number(c));
    case 'substr':
      return c === undefined ? text.substr(Number(b)) : text.substr(Number(b), Number(c));
    case 'indexOf':
      return text.indexOf(string(b));
    case 'split':
      return text.split(b?.k === 're' ? regex(b) : string(b)).slice(0, MAX_ITEMS);
    case 'join':
      return Array.isArray(a) ? a.join(b === undefined ? ',' : string(b)) : text;
    case 'toFixed':
      return Number(a).toFixed(Math.min(10, Number(b) || 0));
    case 'test':
      return regex(a).test(string(b).slice(0, 2000));
    case 'replace':
      return text.slice(0, 100000).replace(b?.k === 're' ? regex(b) : string(b), () => string(c));
  }
  throw new Undetermined(name);
}
function regex(re: { p: string; f?: string }): RegExp {
  if (re.p.length > 300) throw new Undetermined('正規表示式');
  try {
    return new RegExp(re.p, re.f);
  } catch {
    throw new Undetermined('正規表示式');
  }
}
/** The first message a branch shows, to name the branch in the report. */
function messageOf(steps: PlanStep[]): string {
  for (const s of steps) {
    const v =
      s.do === 'alert' ? s.m : s.do === 'set' && ['text', 'html'].includes(s.p) ? s.v : undefined;
    if (v?.k === 'lit' && string(v.v).trim()) return string(v.v);
  }
  return '';
}
function outcomeLabel(outcome: ResponseOutcome): string {
  const value = outcome.value as Record<string, unknown> | null;
  const message = value && typeof value === 'object' ? value.message : undefined;
  return typeof message === 'string' && message
    ? message
    : outcome.when
      ? `當 ${outcome.when}`
      : '其他回應';
}

const cache = new WeakMap<Payload, Map<string, PagePlan[]>>();
/** The plans recorded on a screen; a state of a screen uses the plans of its base screen. */
export function pagePlans(payload: Payload, id: string): PagePlan[] {
  let known = cache.get(payload);
  if (!known) cache.set(payload, (known = new Map()));
  let plans = known.get(id);
  if (plans) return plans;
  const node = payload.graph.nodes.find((n) => n.id === id);
  const own = node?.attributes.pagePlans;
  if (!own && node?.attributes.stateVariantOf && node.attributes.stateVariantOf !== id)
    plans = pagePlans(payload, node.attributes.stateVariantOf);
  else
    try {
      const parsed = JSON.parse(own || '[]');
      plans = Array.isArray(parsed) ? parsed : [];
    } catch {
      plans = [];
    }
  known.set(id, plans);
  return plans;
}

const EL = /\$\{[^{}]*\}/g;
const escape = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
/** The sample values the preview shows where the source has EL, when the text is this handler's. */
function samplesOf(source: string, shown: string): Map<string, string> | undefined {
  const names = source.match(EL) || [];
  const parts = source.split(EL).map(escape);
  const match = new RegExp('^\\s*' + parts.join('([\\s\\S]*?)') + '\\s*$').exec(shown);
  if (!match) return undefined;
  const samples = new Map<string, string>();
  names.forEach((name, i) => samples.set(name, match[i + 1]));
  return samples;
}
/** Handlers the source attaches to this element for this event, in attribute then script order. */
export function plansFor(
  payload: Payload,
  id: string,
  node: Element,
  event: string,
): { plan: PagePlan; samples: Map<string, string> }[] {
  const result: { plan: PagePlan; samples: Map<string, string> }[] = [];
  const texts = [node.getAttribute('data-st-on-' + event)];
  if (event === 'click') texts.push(node.getAttribute('data-st-on-href'));
  const plans = pagePlans(payload, id);
  for (const text of texts)
    if (text)
      for (const plan of plans) {
        if (plan.attr === undefined || plan.event !== event) continue;
        const samples = samplesOf(plan.attr, text);
        if (samples) {
          result.push({ plan, samples });
          break;
        }
      }
  for (const plan of plans)
    if (plan.attr === undefined && !plan.name && plan.event === event)
      if (planQuery(node.ownerDocument, plan.selector).includes(node))
        result.push({ plan, samples: new Map() });
  return result;
}
