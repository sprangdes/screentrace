import { Payload } from './contracts';
import { element } from './text';
import { inertDocument } from './inert-document';
import { Effect, screenOutcomes } from './simulation';
import { PageMoment, pageMoment } from './page-moment';
import {
  PlanAlternative,
  PlanHost,
  PlanRun,
  ResponseOutcome,
  pagePlans,
  planQuery,
  plansFor,
} from './page-plan';

interface OpenDialog {
  open: boolean;
  close: () => void;
  place: (top: number) => void;
}
/** The dialog open at a moment opens again with it, also in another frame. */
const dialogs = new WeakMap<PageMoment, OpenDialog | undefined>();
interface Alternative {
  label: string;
  moment: PageMoment;
  run: PlanAlternative;
}
/** A result chosen after its page was left: the page is shown again as it was, then goes that way. */
export interface Revival {
  moment: PageMoment;
  chosen: Alternative;
  offered: Alternative[];
}
/** What a page plan needs from the report around the preview (ADR 0192). */
export interface PlanSurroundings {
  payload: Payload;
  id: string;
  frame: HTMLIFrameElement;
  viewer: HTMLElement;
  /** Shows a request's destination or its possible destinations. */
  render: (effect: Effect, node: Element) => void;
  submitForm: (form: HTMLFormElement) => void;
  say: (parts: (string | HTMLElement)[]) => void;
  /** The preview markup of another screen. */
  html: (id: string) => string;
  openWindow: (id: string, url: string) => void;
  closeWindow?: () => void;
  opener?: (name: string, args: unknown[]) => Promise<void>;
  openerReload?: () => void;
  reload: () => void;
  back: () => void;
}

/** The server endpoint a request address reaches; the most literal route wins, a tie is unknown. */
export function endpointFor(payload: Payload, method: string, url: string) {
  const path = url
    .replace(/^[a-z][a-z0-9+.-]*:\/\/[^/]*/i, '')
    .replace(/[?#;].*$/, '')
    .replace(/(.)\/$/, '$1');
  if (!path.startsWith('/')) return undefined;
  const parts = path.split('/');
  let best: { id: string; score: number; tie: boolean } | undefined;
  for (const node of payload.graph.nodes) {
    if (node.type !== 'ENDPOINT' || node.attributes.origin === 'javascript-request') continue;
    const verb = node.attributes.httpMethod || 'ANY';
    if (verb !== 'ANY' && verb !== method) continue;
    const route = (node.attributes.path || node.attributes.route || '').replace(/(.)\/$/, '$1');
    const segments = route.split('/');
    if (segments.length !== parts.length) continue;
    let score = 0;
    if (
      !segments.every((s, i) => {
        if (s === parts[i]) return (score += 2) > 0;
        return /\{[^}]*\}/.test(s) && parts[i] !== '';
      })
    )
      continue;
    if (!best || score > best.score) best = { id: node.id, score, tie: false };
    else if (score === best.score) best.tie = true;
  }
  return best && !best.tie ? payload.graph.nodes.find((n) => n.id === best!.id) : undefined;
}

/** The replies the endpoint's handler can return, as its source writes them (ADR 0193). */
function responses(payload: Payload, endpoint: string): ResponseOutcome[] | undefined {
  const handlers = (payload.graph.relationships || [])
    .filter((e) => e.type === 'HANDLED_BY' && e.from === endpoint)
    .map((e) => payload.graph.nodes.find((n) => n.id === e.to));
  for (const handler of handlers)
    try {
      const value = JSON.parse(handler?.attributes.responseOutcomes || 'null');
      if (Array.isArray(value) && value.length) return value;
    } catch {}
  return undefined;
}

/** Shows request values the reply repeats, e.g. `{username}`, as the simulated request sent them. */
function requested(value: unknown, endpoint: { attributes: Record<string, string> }, url: string) {
  const names = (endpoint.attributes.path || '').split('/'),
    parts = url
      .replace(/^[a-z][a-z0-9+.-]*:\/\/[^/]*/i, '')
      .replace(/[?#].*$/, '')
      .split('/');
  const known = new Map<string, string>();
  names.forEach((name, i) => {
    const key = /^\{([^}:]+)/.exec(name)?.[1];
    if (key && parts[i])
      known.set(key, decodeURIComponent(parts[i].replace(/%(?![0-9a-f]{2})/gi, '%25')));
  });
  const fill = (v: unknown): unknown =>
    typeof v === 'string'
      ? v.replace(/\{(\w+)\}/g, (_all, key: string) => known.get(key) ?? '示例')
      : Array.isArray(v)
        ? v.map(fill)
        : v && typeof v === 'object'
          ? Object.fromEntries(Object.entries(v).map(([k, x]) => [k, fill(x)]))
          : v;
  return fill(value);
}
export function planRunner(around: PlanSurroundings) {
  const { payload, id, frame, viewer } = around,
    doc = frame.contentDocument!;
  let calls: string[] = [],
    unclear: string[] = [],
    alternatives: Alternative[] = [],
    carried: Alternative[] = [],
    left = false,
    opened: OpenDialog | undefined;

  const visibleBox = () => {
    const scale = Number(viewer.dataset.scale || '1'),
      scroll = viewer.querySelector('.prototype-scroll'),
      rect = frame.getBoundingClientRect();
    return {
      top: Math.max(0, (scroll?.getBoundingClientRect().top || 0) - rect.top) / scale,
      height: (scroll?.clientHeight || rect.height) / scale,
    };
  };
  const layer = (z: number) => {
    const box = visibleBox(),
      backdrop = doc.createElement('div');
    backdrop.style.cssText = `position:absolute;left:0;top:${box.top}px;width:100%;height:${box.height}px;background:#0006;z-index:${z};display:flex;align-items:center;justify-content:center;`;
    return backdrop;
  };
  /** The browser's own message box: the page waits for the answer, as in the real system. */
  const browserMessage = (text: string, confirm: boolean) =>
    new Promise<boolean>((resolve) => {
      const backdrop = layer(2147483647),
        modal = doc.createElement('section'),
        body = doc.createElement('p'),
        buttons = doc.createElement('div');
      backdrop.className = 'simulation-backdrop';
      backdrop.dataset.stSimulationUi = 'true';
      modal.className = 'simulation-modal';
      modal.dataset.stMessage = confirm ? 'confirm' : 'alert';
      modal.setAttribute('role', 'alertdialog');
      modal.setAttribute('aria-label', '瀏覽器訊息');
      modal.style.cssText =
        'background:#fff;color:#111;padding:20px 24px;max-width:min(80%,420px);border-radius:8px;box-shadow:0 8px 30px #0004;font:15px/1.6 system-ui,sans-serif';
      body.textContent = text;
      body.style.cssText = 'margin:0 0 16px;white-space:pre-wrap;color:#111';
      buttons.style.cssText = 'display:flex;gap:8px;justify-content:flex-end';
      const add = (label: string, answer: boolean, name: string) => {
        const button = doc.createElement('button');
        button.type = 'button';
        button.textContent = label;
        button.className = name;
        button.onclick = () => {
          backdrop.remove();
          resolve(answer);
        };
        buttons.append(button);
        return button;
      };
      if (confirm) add('取消', false, 'simulation-confirm-cancel');
      const accept = add(
        '確定',
        true,
        confirm ? 'simulation-confirm-accept' : 'simulation-alert-close',
      );
      modal.append(body, buttons);
      backdrop.append(modal);
      doc.body.append(backdrop);
      accept.focus({ preventScroll: true });
    });
  /** A widget dialog: the page's own element, lifted over the page until it is closed. */
  const dialog = (node: HTMLElement, open: boolean, title?: string) => {
    if (opened?.open) opened.close();
    if (!open) return;
    const backdrop = layer(2147483000),
      box = doc.createElement('section'),
      bar = doc.createElement('header'),
      heading = doc.createElement('strong'),
      close = doc.createElement('button'),
      slot = doc.createComment('plan-dialog');
    box.className = 'st-plan-dialog';
    box.setAttribute('role', 'dialog');
    box.style.cssText =
      'background:#fff;color:#1b1e22;border-radius:8px;box-shadow:0 8px 30px #0004;max-width:min(90%,640px);min-width:340px;max-height:90%;overflow:auto';
    bar.style.cssText =
      'display:flex;justify-content:space-between;align-items:center;gap:16px;padding:12px 16px;border-bottom:1px solid #ddd';
    heading.textContent = title || '';
    close.type = 'button';
    close.textContent = '關閉';
    close.dataset.stSimulationUi = 'true';
    bar.append(heading, close);
    const style = node.getAttribute('style'),
      hidden = node.hidden;
    node.before(slot);
    node.hidden = false;
    node.style.display = 'block';
    node.style.padding = '16px';
    box.append(bar, node);
    backdrop.append(box);
    doc.body.append(backdrop);
    const shown = {
      open: true,
      place: (top: number) => void (backdrop.style.top = `${top}px`),
      close: () => {
        shown.open = false;
        slot.replaceWith(node);
        if (style === null) node.removeAttribute('style');
        else node.setAttribute('style', style);
        node.hidden = hidden;
        if (!hidden && style === null) node.style.display = 'none';
        backdrop.remove();
      },
    };
    opened = shown;
    close.onclick = () => shown.close();
  };
  const go = (method: string, url: string, node: Element) => {
    if (/^(?:https?:)?\/\//i.test(url)) {
      around.render({ kind: 'external' }, node);
      return;
    }
    const endpoint = endpointFor(payload, method, url);
    if (!endpoint) {
      unclear.push(`前往 ${url}`);
      return;
    }
    const outcome = screenOutcomes(payload, endpoint.id);
    if (outcome.kind === 'unknown') {
      calls.push(`${method} ${endpoint.attributes.path || url}（不是畫面，例如下載檔案）`);
      return;
    }
    left = true;
    around.render(outcome, node);
  };
  const host: PlanHost = {
    doc,
    alert: async (text) => void (await browserMessage(text, false)),
    confirm: (text) => browserMessage(text, true),
    navigate: (url) => go('GET', url, doc.body),
    submit: (form, action, method) => {
      if (action) go((method || form.getAttribute('method') || 'GET').toUpperCase(), action, form);
      else {
        left = true;
        around.submitForm(form);
      }
    },
    open: (url) => {
      const endpoint = endpointFor(payload, 'GET', url);
      const outcome = endpoint && screenOutcomes(payload, endpoint.id);
      if (outcome?.targetId) around.openWindow(outcome.targetId, url);
      else unclear.push(`開啟視窗 ${url}`);
    },
    close: () => around.closeWindow?.(),
    opener: (name, args) => void around.opener?.(name, args),
    openerReload: () => around.openerReload?.(),
    reload: () => {
      left = true;
      around.reload();
    },
    back: () => {
      left = true;
      around.back();
    },
    print: () => calls.push('開啟瀏覽器的列印視窗'),
    dialog,
    request: (method, url) => {
      const endpoint = endpointFor(payload, method, url);
      calls.push(`呼叫 API：${method} ${endpoint?.attributes.path || url}`);
      const replies = endpoint && responses(payload, endpoint.id);
      return replies?.map((r) => ({ ...r, value: requested(r.value, endpoint!, url) }));
    },
    fragment: (url) => {
      const endpoint = endpointFor(payload, 'GET', url);
      const target = endpoint && screenOutcomes(payload, endpoint.id).targetId;
      return target ? inertDocument(around.html(target)).body.innerHTML : undefined;
    },
    undetermined: (text) => unclear.push(text),
    alternative: (label, moment, run) => alternatives.push({ label, moment, run }),
    mark: () => {
      const moment = pageMoment(doc);
      dialogs.set(moment, opened?.open ? opened : undefined);
      return moment;
    },
    restore: (moment) => {
      moment.restore();
      reopen(moment);
    },
    fire: async (node, event) => {
      if (event === 'click') (node as HTMLElement).click?.();
      else
        for (const { plan, samples } of plansFor(payload, id, node, event))
          await run.run(plan, node, samples);
    },
  };
  const reopen = (moment: PageMoment) => {
    if (opened) opened.open = false;
    opened = dialogs.get(moment);
    if (opened) opened.open = true;
  };
  const run = new PlanRun(host);
  /** The results not taken stay available. */
  const remaining = () => {
    const labels = new Set<string>();
    return [...alternatives, ...carried].filter(
      (a) => !labels.has(a.label) && !!labels.add(a.label),
    );
  };
  const take = (chosen: Alternative, offered: Alternative[], elsewhere?: PlanHost) =>
    begin(async () => {
      carried = offered.filter((o) => o !== chosen);
      await chosen.run(elsewhere);
      return true;
    });
  const report = () => {
    if (left) return;
    const parts: (string | HTMLElement)[] = [];
    const list = (items: string[]) => [...new Set(items)].slice(0, 3).join('、');
    if (calls.length) parts.push(`${list(calls)}（不會真的送出）`);
    if (unclear.length) parts.push(`靜態分析無法確定：${list(unclear)}`);
    const offered = remaining();
    for (const other of offered.slice(0, 6)) {
      const button = element('button', `改看：${other.label}`, 'link-row inline');
      button.type = 'button';
      button.dataset.outcome = 'plan';
      button.onclick = () => void take(other, offered);
      parts.push(button);
    }
    around.say(parts);
  };
  let depth = 0;
  const begin = async (work: () => Promise<boolean>) => {
    if (!depth++) {
      calls = [];
      unclear = [];
      alternatives = [];
      carried = [];
      left = false;
    }
    try {
      return await work();
    } finally {
      if (!--depth) report();
    }
  };
  return {
    /** Runs the element's handlers. `cancelled`: the source stops the element's own action. */
    async handle(node: Element, event: string): Promise<{ planned: boolean; cancelled: boolean }> {
      const found = plansFor(payload, id, node, event);
      if (!found.length) return { planned: false, cancelled: false };
      const go = await begin(async () => {
        let proceed = true;
        for (const { plan, samples } of found)
          proceed = (await run.run(plan, node, samples)) && proceed;
        return proceed;
      });
      return { planned: true, cancelled: !go || left };
    },
    /** A function of this page called by the window it opened. */
    async call(name: string, args: unknown[]) {
      const plan = pagePlans(payload, id).find((p) => p.name === name);
      if (!plan) return around.say([`靜態分析無法確定：${name}`]);
      await begin(() => run.run(plan, doc.body, new Map(), args));
    },
    /** The other results of the request this page is being left for (ADR 0197). */
    leaving(): { label: string; revival: Revival }[] {
      if (!depth || !left) return [];
      const offered = remaining();
      return offered.map((chosen) => ({
        label: chosen.label,
        revival: { moment: chosen.moment, chosen, offered },
      }));
    },
    /** Goes the chosen way on this page, which already shows the moment it starts from. */
    async revive({ moment, chosen, offered }: Revival) {
      reopen(moment);
      opened?.place(visibleBox().top);
      await take(chosen, offered, host);
    },
    closeDialog: () => {
      if (!opened?.open) return false;
      opened.close();
      return true;
    },
  };
}
export { planQuery };
