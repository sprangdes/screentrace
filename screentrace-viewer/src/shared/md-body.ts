import { Behavior, Evidence, Graph, Node, Payload, Rule, Source } from '../contracts';
import { Index, indexGraph } from '../map';
import { graphPersonas } from '../personas';
import { previewRoles } from '../preview-roles';
import { jsfLimitation } from '../unsupported-framework';
import { callSources, rootTrigger, screenBehaviors } from '../usage';
import {
  accessLabels,
  basisLabels,
  calculations,
  columnType,
  databaseObjects,
  DatabaseObject,
  TableUsage,
  dataSources,
  externalServices,
  ExternalService,
  flatten,
  javaTypes,
  kindLabels,
  MessageField,
  unfollowedCalls,
} from './backend';
import { features, Feature, ruleLabels } from './features';
import { BackgroundJob, backgroundJobs, jobTriggerLabels } from './jobs';
import {
  evidenceFields,
  fragment,
  order,
  projectText as code,
  resolution,
  table,
  unresolvedSelector,
  visible,
} from './md-text';
import {
  apiConflicts,
  apiDecision,
  buttonComponents,
  componentDecision,
  conflicts,
  DecisionNote,
  deriveApiUsage,
  effectiveComponent,
  effectiveScreen,
  exportableNotes,
  featureDecision,
  fieldComponents,
  reasonLabels,
  ReviewState,
  screenInherited,
} from './review';
import { AccessRule, accessRules, serverChecks } from './rules';
import {
  priorText,
  StateChange,
  StateScript,
  stateChanges,
  stateName,
  stateTypes,
  StateWriter,
} from './states';

/** The deepest backend call the analysis follows from a handler (ADR 0156). */
export const BACKEND_CALL_DEPTH = 4;
interface BackendCall {
  depth: number;
  from: string;
  to: string;
  layer: string;
  layerBasis?: string;
  resolution: string;
  reason?: string;
  source?: Source;
}
/** Backend calls the Java analysis attached to a handler; anything malformed is left out, never guessed at. */
export function backendCalls(handler: Node): BackendCall[] {
  const raw = handler.attributes.backendCalls;
  if (!raw) return [];
  try {
    const value = JSON.parse(raw);
    if (!Array.isArray(value)) return [];
    return value.filter(
      (c): c is BackendCall =>
        c &&
        typeof c === 'object' &&
        Number.isInteger(c.depth) &&
        typeof c.from === 'string' &&
        typeof c.to === 'string' &&
        typeof c.layer === 'string' &&
        typeof c.resolution === 'string',
    );
  } catch {
    return [];
  }
}

/** One place in the document: what is described there, and its text. */
export interface Block {
  /** The IDs whose description this is; everywhere else only their short form appears. */
  ids: string[];
  render(): string;
}

const LETTERS: Record<string, string> = {
  screen: 'S',
  component: 'C',
  endpoint: 'A',
  handler: 'H',
  integration: 'X',
  database_object: 'T',
  data_source: 'D',
  form_model: 'F',
  validation: 'V',
  behavior: 'B',
  entry_point: 'E',
  view: 'W',
  template_fragment: 'P',
};
const ID =
  /^([a-z_]+):(?:([0-9a-f]{8})-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|js:([0-9a-f]{8})[0-9a-f]{16})$/;

/**
 * IDs shortened to a letter and the first characters of their UUID. They stay recognizable in the
 * appendix and the graph file, and stay the same between analyses, without a table of numbers.
 */
function shortIds(graph: Graph): Map<string, string> {
  const ids = [
      ...graph.nodes.map((n) => n.id),
      ...(graph.behaviors || []).map((b) => b.id),
      ...(graph.validationRules || []).map((r) => r.id),
    ],
    result = new Map<string, string>(),
    taken = new Map<string, string[]>();
  for (const id of ids) {
    const match = ID.exec(id);
    if (!match || !LETTERS[match[1]]) continue;
    const short = `${LETTERS[match[1]]}-${match[2] || match[3]}`;
    taken.set(short, [...(taken.get(short) || []), id]);
    result.set(id, short);
  }
  for (const [short, same] of taken)
    if (same.length > 1)
      for (const id of same) result.set(id, `${short}-${id.split('-').slice(1).join('-')}`);
  return result;
}

/** Each source file's shortest name no other file of the project ends with. */
function fileNames(graph: Graph): Map<string, string> {
  const files = new Set<string>(),
    text = JSON.stringify(graph).replaceAll('\\"', '"');
  for (const match of text.matchAll(/"file":"([^"\\]+)"/g)) files.add(match[1]);
  const byTail = new Map<string, string[]>();
  for (const file of files) {
    const name = file.split('/').pop()!;
    byTail.set(name, [...(byTail.get(name) || []), file]);
  }
  const result = new Map<string, string>();
  for (const same of byTail.values())
    for (const file of same) {
      const parts = file.split('/');
      let take = 1;
      while (
        take < parts.length &&
        same.some((o) => o !== file && ('/' + o).endsWith('/' + parts.slice(-take).join('/')))
      )
        take++;
      result.set(file, parts.slice(-take).join('/'));
    }
  return result;
}

const unique = <T>(list: T[]) => [...new Set(list)];
const joined = (list: string[], separator = '、') => unique(list.filter(Boolean)).join(separator);
/** A table without the columns no row has anything in. */
const compact = (headers: string[], rows: string[][], keep = 1) => {
  const shown = headers.map((_, i) => i < keep || rows.some((r) => r[i] && r[i] !== '—'));
  return table(
    headers.filter((_, i) => shown[i]),
    rows.map((r) => r.filter((_, i) => shown[i]).map((c) => c || '—')),
  );
};
const isOpen = (status: string) => status === 'UNRESOLVED' || status === 'AMBIGUOUS';

/** Parameters that say how the rule is wired up, not what it demands. */
const WIRING = new Set([
  'endpointIds',
  'componentIds',
  'screenIds',
  'definitionSource',
  'classname',
  'method',
  'methodParams',
  'jsFunction',
  'jsFunctionName',
  'msg',
  'name',
  'form',
  'message',
  'messageKey',
  'messageCode',
  'messageText',
  'constraint',
  'depends',
  'groups',
  '0',
  '1',
  '2',
  '3',
]);

const STRUTS_LIMITS: Record<string, string[]> = {
  required: [],
  minlength: ['minlength'],
  maxlength: ['maxlength'],
  mask: ['mask'],
  intRange: ['min', 'max'],
  longRange: ['min', 'max'],
  floatRange: ['min', 'max'],
  doubleRange: ['min', 'max'],
  date: ['datePattern', 'datePatternStrict'],
  integer: [],
  long: [],
  float: [],
  double: [],
  creditCard: [],
  email: [],
};

/**
 * The body of the review document: every screen, API, table and so on is described once, in its own
 * block, and named by its short ID elsewhere (ADR 0203). The single md and the delivery folder are
 * the same blocks in a different order.
 */
export class MdBody {
  readonly index: Index;
  readonly nodes: Map<string, Node>;
  readonly features: Feature[];
  readonly featureOf = new Map<string, Feature>();
  readonly screens: Node[];
  readonly endpoints: Node[];
  readonly jobs: BackgroundJob[];
  readonly services: ExternalService[];
  readonly objects: DatabaseObject[];
  readonly usage: ReturnType<typeof deriveApiUsage>;
  readonly notes: ReturnType<typeof exportableNotes>;
  /** What several screens hold alike: components, and what their shared scripts do on load. */
  readonly groups: {
    name: string;
    screens: string[];
    components: Node[];
    behaviors: Behavior[];
  }[] = [];
  private readonly groupsOf = new Map<string, string[]>();
  private readonly grouped = new Set<string>();
  private readonly loading = new Map<string, Behavior[]>();
  private readonly short: Map<string, string>;
  private readonly names: Map<string, string>;
  private readonly usedFiles = new Set<string>();
  private readonly handlersOf = new Map<string, Node[]>();
  private readonly endpointsOf = new Map<string, Node[]>();
  private readonly componentsOf = new Map<string, Node[]>();
  private readonly fieldIds: Set<string>;
  private readonly ruleHome = new Map<string, string>();
  private readonly callers: ReturnType<typeof callSources>;
  private readonly calculated = new Map<string, string>();
  /** The file each ID is described in, once the delivery has decided; empty in the single md. */
  files = new Map<string, string>();
  current = '';
  private readonly linked = new Set<string>();

  constructor(
    readonly payload: Payload,
    readonly graph: Graph,
    readonly state: ReviewState,
  ) {
    this.index = indexGraph(graph);
    this.nodes = this.index.nodes;
    this.features = features(this.index);
    for (const feature of this.features)
      for (const id of feature.screens) this.featureOf.set(id, feature);
    this.notes = exportableNotes(state);
    this.usage = deriveApiUsage(graph, state);
    this.callers = callSources(graph);
    this.jobs = backgroundJobs(graph);
    this.services = externalServices(graph);
    this.objects = databaseObjects(graph);
    this.short = shortIds(graph);
    this.names = fileNames(graph);
    const byId = (a: Node, b: Node) => order(a.id, b.id);
    this.screens = [...this.index.screens].sort(
      (a, b) => order(this.route(a.id), this.route(b.id)) || byId(a, b),
    );
    this.endpoints = graph.nodes
      .filter((n) => n.type === 'ENDPOINT')
      .sort((a, b) => order(this.path(a), this.path(b)) || byId(a, b));
    for (const edge of graph.relationships || [])
      if (edge.type === 'HANDLED_BY') {
        const handler = this.nodes.get(edge.to)!,
          endpoint = this.nodes.get(edge.from)!;
        this.handlersOf.set(edge.from, [...(this.handlersOf.get(edge.from) || []), handler]);
        this.endpointsOf.set(edge.to, [...(this.endpointsOf.get(edge.to) || []), endpoint]);
      }
    for (const list of this.handlersOf.values()) list.sort(byId);
    for (const list of this.endpointsOf.values())
      list.sort((a, b) => this.endpoints.indexOf(a) - this.endpoints.indexOf(b));
    this.fieldIds = new Set(fieldComponents(graph).map((k) => k.componentId));
    this.group();
    this.homes();
  }

  // ---- names and places

  private route(id: string) {
    return this.index.routes.get(id)?.[0] || '';
  }
  private path(n: Node) {
    return n.attributes.path || n.attributes.route || n.name;
  }
  endpointLabel(n: Node) {
    return `${n.attributes.httpMethod || n.attributes.method || ''} ${this.path(n)}`.trim();
  }
  shortId(id: string) {
    return this.short.get(id) || id;
  }
  /** An ID in its short form; in the delivery folder a link to the file that describes it. */
  ref(id: string): string {
    const text = code(this.shortId(id)),
      file = this.files.get(id);
    if (!file || file === this.current || this.linked.has(id)) return text;
    this.linked.add(id);
    return `[${text}](${relative(this.current, file)})`;
  }
  /** Writes one part of the document; the first mention of an ID in it is a link, the others are not. */
  part(render: () => string): string {
    this.linked.clear();
    return render();
  }
  /** The short form with what people call it. */
  named(id: string): string {
    const node = this.nodes.get(id);
    if (!node) return this.ref(id);
    const label = node.type === 'ENDPOINT' ? this.endpointLabel(node) : node.name;
    return label ? `${this.ref(id)} ${code(label, node.source)}` : this.ref(id);
  }
  /** `File.java:12`, or `:12` for the file the block is about. */
  at(source?: Source, base?: string): string {
    if (!source) return '';
    if (source.file === base) return code(`:${source.line}`);
    this.usedFiles.add(source.file);
    return code(`${this.names.get(source.file) || source.file}:${source.line}`);
  }
  private evidence(list: Evidence[] | undefined, base?: string) {
    return joined(
      [...(list || [])]
        .filter((e) => e.source)
        .sort((a, b) => order(a.source!.file, b.source!.file) || a.source!.line - b.source!.line)
        .map((e) => this.at(e.source, base)),
      ' ',
    );
  }
  /** Where a behavior is written; the target's own place and the settings used stand in their entries. */
  private proof(b: Behavior, base?: string) {
    const target = b.targetId ? this.nodes.get(b.targetId)?.source : undefined,
      own = (b.evidence || []).filter(
        (e) =>
          e.source &&
          !e.source.file.startsWith('workspace:') &&
          e.source.file !== '.' &&
          !(target && e.source.file === target.file && e.source.line === target.line),
      );
    return this.evidence(own.length ? own : b.evidence, base);
  }
  /** Where each short file name of the document stands, by folder. */
  sourceIndex(): string {
    const folders = new Map<string, string[]>();
    for (const file of [...this.usedFiles].sort(order)) {
      const name = this.names.get(file) || file,
        folder = file.slice(0, file.length - name.length);
      folders.set(folder, [...(folders.get(folder) || []), name]);
    }
    return folders.size
      ? table(
          ['資料夾', '檔案'],
          [...folders].map(([folder, list]) => [
            code(folder || './'),
            list.map((f) => code(f)).join(' '),
          ]),
        )
      : '沒有引用來源檔。';
  }

  // ---- decisions

  private screenDecision(id: string) {
    return effectiveScreen(this.graph, this.state, id);
  }
  screenTag(id: string) {
    return `[${this.screenDecision(id)}]${screenInherited(this.graph, this.state, id) ? '(隨功能)' : ''}`;
  }
  /** A feature without a mark of its own is as decided as its screens are. */
  featureTag(feature: Feature): string {
    const own = featureDecision(this.state, feature.key);
    if (own !== 'UNDECIDED' || !feature.screens.length) return own;
    const decisions = feature.screens.map((id) => this.screenDecision(id)),
      open = decisions.filter((d) => d === 'UNDECIDED').length;
    if (open === decisions.length) return own;
    if (open) return `UNDECIDED,${open} 個畫面未決定`;
    const [first, second] = [...new Set(decisions)];
    return second ? '依各畫面,有保留也有移除' : `依畫面 ${first}`;
  }
  /** A component without a mark of its own follows its screen, as the report shows it (ADR 0204). */
  private componentTag(screen: string, id: string) {
    const own = componentDecision(this.state, screen, id);
    if (own !== 'UNDECIDED') return own;
    const from = this.screenDecision(screen);
    return from === 'UNDECIDED' ? 'UNDECIDED' : `沿用 ${from}`;
  }
  private note(values: Record<string, DecisionNote> | undefined, id: string) {
    return values && Object.hasOwn(values, id) ? values[id] : undefined;
  }
  /** 原因 and 備註: the reason as its label with the fixed code, the note as isolated reviewer text. */
  private noteCells(note: DecisionNote | undefined, decision: string, reference: string): string[] {
    return [
      note?.reason
        ? code(
            `${reasonLabels[decision as 'KEEP' | 'REMOVE']?.[note.reason] || '—'}（${note.reason}）`,
          )
        : '—',
      code(note?.note, undefined, `附錄 A: ${reference}.note`),
    ];
  }
  private noteLines(note: DecisionNote | undefined, decision: string, reference: string): string[] {
    if (!note) return [];
    const [reason, text] = this.noteCells(note, decision, reference);
    return [
      `- ${[reason !== '—' ? `原因:${reason}` : '', text !== '—' ? `備註:${text}` : ''].filter(Boolean).join(';')}`,
    ];
  }

  // ---- shared parts

  private group() {
    const sets = new Map<
        string,
        { screens: string[]; components: Node[]; behaviors: Behavior[] }
      >(),
      setOf = (screens: string[]) => {
        const key = screens.join('\n'),
          set = sets.get(key) || { screens, components: [], behaviors: [] };
        sets.set(key, set);
        return set;
      };
    for (const [id, owners] of this.index.owners) {
      const component = this.nodes.get(id);
      if (!component) continue;
      const screens = this.screens
        .filter((s) => owners.includes(s.id) && this.screenDecision(s.id) !== 'REMOVE')
        .map((s) => s.id);
      for (const screen of screens)
        this.componentsOf.set(screen, [...(this.componentsOf.get(screen) || []), component]);
      if (screens.length < 2) continue;
      setOf(screens).components.push(component);
    }
    // A script every page includes does the same on each: one behavior per screen, said once.
    const same = new Map<string, Map<string, Behavior>>();
    for (const b of [...(this.graph.behaviors || [])].sort((a, b) => order(a.id, b.id))) {
      const screen = rootTrigger(this.index, b);
      if (this.nodes.get(screen || '')?.type !== 'SCREEN') continue;
      if (this.screenDecision(screen!) === 'REMOVE') continue;
      const key = JSON.stringify([
          b.event,
          b.type,
          b.targetId,
          b.expression,
          b.guard || b.condition,
          (b.evidence || [])
            .map((e) => `${e.resolution} ${e.source?.file}:${e.source?.line}`)
            .sort(order),
        ]),
        by = same.get(key) || new Map<string, Behavior>();
      if (!by.has(screen!)) by.set(screen!, b);
      same.set(key, by);
    }
    for (const by of same.values()) {
      const screens = this.screens.filter((s) => by.has(s.id)).map((s) => s.id);
      if (screens.length > 1) setOf(screens).behaviors.push(by.get(screens[0])!);
      else
        this.loading.set(screens[0], [
          ...(this.loading.get(screens[0]) || []),
          by.get(screens[0])!,
        ]);
    }
    for (const list of this.componentsOf.values()) list.sort((a, b) => this.byPlace(a, b));
    for (const [, set] of [...sets].sort(
      ([a, x], [b, y]) => y.screens.length - x.screens.length || order(a, b),
    )) {
      const name = `G${this.groups.length + 1}`;
      set.components.sort((a, b) => this.byPlace(a, b));
      this.groups.push({ name, ...set });
      for (const screen of set.screens)
        this.groupsOf.set(screen, [...(this.groupsOf.get(screen) || []), name]);
      for (const component of set.components) this.grouped.add(component.id);
    }
  }
  private byPlace(a: Node, b: Node) {
    return (
      order(a.source?.file || '', b.source?.file || '') ||
      (a.source?.line || 0) - (b.source?.line || 0) ||
      order(a.id, b.id)
    );
  }
  /** Each rule is written out in one place: its first API, else the first screen it belongs to. */
  private homes() {
    for (const endpoint of this.endpoints)
      for (const rule of this.endpointRules(endpoint))
        if (!this.ruleHome.has(rule.id)) this.ruleHome.set(rule.id, endpoint.id);
    for (const screen of this.screens)
      if (this.screenDecision(screen.id) !== 'REMOVE')
        for (const rule of this.screenRules(screen.id))
          if (!this.ruleHome.has(rule.id)) this.ruleHome.set(rule.id, screen.id);
    for (const endpoint of this.endpoints)
      for (const handler of this.handlersOf.get(endpoint.id) || [])
        for (const item of calculations(handler))
          if (!this.calculated.has(item.in)) this.calculated.set(item.in, endpoint.id);
  }
  private endpointRules(n: Node): Rule[] {
    return (this.graph.validationRules || []).filter(
      (r) =>
        r.parameters.endpointIds?.includes(n.id) || n.attributes.validationRuleIds?.includes(r.id),
    );
  }
  private screenRules(id: string): Rule[] {
    const components = this.componentsOf.get(id) || [],
      ids = new Set([id, ...components.map((c) => c.id)]),
      behaviors = screenBehaviors(this.index, id);
    return (this.graph.validationRules || []).filter(
      (r) =>
        r.fields.some((f) => ids.has(f)) ||
        components.some(
          (c) =>
            c.attributes.field &&
            r.fields.includes(c.attributes.field) &&
            r.evidence.some((e) => e.source?.file === c.source?.file),
        ) ||
        behaviors.some((b) => b.type === 'VALIDATE' && b.targetId === r.id),
    );
  }
  private ruleFields(rule: Rule) {
    const names = rule.fields.filter((f) => !this.nodes.has(f));
    return names.length
      ? names.map((f) => code(f, rule.evidence[0]?.source)).join('、')
      : joined(
          rule.fields.map((f) => {
            const c = this.nodes.get(f)!,
              name = c.attributes.field || c.attributes.name;
            return name ? code(name, c.source) : this.ref(f);
          }),
        );
  }
  private rules(list: Rule[], base?: string): string {
    return compact(
      ['檢核', '欄位', '規定', '訊息', '層', '來源', '解析'],
      [...list]
        .sort((a, b) => order(a.fields.join(), b.fields.join()) || order(a.id, b.id))
        .map((r) => {
          const source = r.evidence[0]?.source,
            name = r.parameters.constraint || r.kind,
            // A Struts field lists the variables of all its checks; each check uses its own.
            uses = r.parameters.form ? STRUTS_LIMITS[r.kind] : undefined,
            limits = Object.entries(r.parameters)
              .filter(([k, v]) => !WIRING.has(k) && v !== '' && (!uses || uses.includes(k)))
              .sort(([a], [b]) => order(a, b))
              .map(([k, v]) => (k === 'value' || k === name ? v : `${k}=${v}`)),
            text = r.parameters.messageText || r.message,
            key = r.parameters.messageKey || r.parameters.messageCode || r.parameters.msg,
            open = r.evidence.map((e) => e.resolution).filter(isOpen);
          return [
            this.ref(r.id),
            this.ruleFields(r),
            fragment(limits.length ? `${name}(${limits.join(', ')})` : name, source),
            text ? code(text, source) : key ? `${code(key, source)}(訊息代碼)` : '—',
            code(r.layer),
            this.evidence(r.evidence, base),
            joined(open),
          ];
        }),
      6,
    );
  }

  /** The rows for components: what they do, and what the fields hold. */
  private components(
    list: Node[],
    base: string | undefined,
    screen: string | undefined,
    load: Behavior[],
  ): string[] {
    const out: string[] = [],
      notes =
        screen && Object.hasOwn(this.notes.components, screen)
          ? this.notes.components[screen]
          : undefined,
      behaviors = new Map<string, Behavior[]>();
    for (const b of this.graph.behaviors || []) {
      const trigger = rootTrigger(this.index, b);
      if (trigger) behaviors.set(trigger, [...(behaviors.get(trigger) || []), b]);
    }
    const last = (n: Node) =>
      screen
        ? [
            this.componentTag(screen, n.id),
            ...this.noteCells(
              this.note(notes, n.id),
              componentDecision(this.state, screen, n.id),
              `decision_notes.components.${screen}.${n.id}`,
            ),
          ]
        : ['—', '—', '—'];
    const rows: string[][] = [];
    for (const n of list) {
      const own = (behaviors.get(n.id) || []).sort((a, b) => order(a.id, b.id));
      if (!own.length && this.fieldIds.has(n.id)) continue;
      const seen = new Set<string>();
      for (const b of own.length ? own : [undefined]) {
        const cells = [
          ...this.behavior(b, n.source),
          b ? this.proof(b, base) : this.at(n.source, base),
        ];
        // The same effect proven twice is one effect.
        if (seen.has(cells.join('|'))) continue;
        const first = !seen.size;
        seen.add(cells.join('|'));
        rows.push([
          this.ref(n.id),
          first ? code(n.attributes.kind) : '〃',
          first ? code(n.name, n.source) : '〃',
          ...cells,
          ...(first ? last(n) : ['〃', '—', '—']),
        ]);
      }
    }
    for (const b of load)
      rows.push([
        this.ref(b.id),
        '—',
        '載入時／未解析來源',
        ...this.behavior(b),
        this.proof(b, base),
        '—',
        '—',
        '—',
      ]);
    if (rows.length)
      out.push(
        compact(
          [
            '元件',
            '種類',
            '標籤',
            '事件',
            '行為',
            '結果指向',
            '條件',
            '來源',
            '決定',
            '原因',
            '備註',
          ],
          rows,
          3,
        ),
      );
    const fields = list.filter((n) => this.fieldIds.has(n.id));
    if (fields.length)
      out.push(
        compact(
          [
            '欄位元件',
            '種類',
            '標籤',
            '欄位名稱',
            '表單模型',
            '送往 API',
            '檢核',
            '來源',
            '決定',
            '原因',
            '備註',
          ],
          fields.map((n) => [
            this.ref(n.id),
            code(n.attributes.kind),
            code(n.name, n.source),
            ...this.field(n),
            this.at(n.source, base),
            ...last(n),
          ]),
          4,
        ),
      );
    return out;
  }
  private behavior(b: Behavior | undefined, at?: Source): string[] {
    if (!b) return ['—', '—', '—', '—'];
    const source = b.evidence?.[0]?.source || at,
      open = resolution(b).includes('UNRESOLVED');
    return [
      code(b.event, source),
      code(b.type, source),
      b.targetId ? this.named(b.targetId) : open ? `未解析 ${fragment(b.expression, source)}` : '—',
      fragment(b.guard || b.condition, source),
    ];
  }
  /** A field's name, the model behind it, where it is sent and which rules check it. */
  private field(n: Node): string[] {
    const edges = this.graph.relationships || [],
      binds = (id: string) =>
        edges
          .filter(
            (e) =>
              e.type === 'BINDS_TO' && e.from === id && this.nodes.get(e.to)?.type === 'FORM_MODEL',
          )
          .map((e) => this.nodes.get(e.to)!),
      // An input's field name, or the property a display field prints (ADR 0157).
      name = n.attributes.field || n.attributes.name || n.attributes.property || '',
      form = n.attributes.formId,
      // A display field reads `model.property`: the form model of that name, when the graph has one.
      printed =
        n.attributes.kind === 'DISPLAY_FIELD' && name.includes('.')
          ? this.graph.nodes.filter(
              (m) =>
                m.type === 'FORM_MODEL' &&
                (m.name === name.split('.')[0] || m.attributes.name === name.split('.')[0]),
            )
          : [],
      models = unique([...binds(n.id), ...(form ? binds(form) : []), ...printed]),
      base = printed.length ? name.split('.')[1].split(/[.[]/)[0] : name.split(/[.[]/)[0],
      apis = unique(
        (this.graph.behaviors || [])
          .filter(
            (b) =>
              ['SUBMIT_FORM', 'CALL_API'].includes(b.type) &&
              b.targetId &&
              this.nodes.get(b.targetId)?.type === 'ENDPOINT' &&
              (b.triggerId === n.id || (!!form && b.triggerId === form)),
          )
          .map((b) => b.targetId!),
      ).sort(order),
      sent = apis.map((api) => {
        const found = this.requestFields(api).filter(
          (f) => !!name && (f.name === name || f.name === base),
        );
        return (
          this.ref(api) +
          (found.length ? `(${joined(found.map((f) => code(`${f.name}: ${f.type || '—'}`)))})` : '')
        );
      }),
      rules = (this.graph.validationRules || []).filter(
        (r) =>
          r.fields.includes(n.id) ||
          (!!name &&
            r.fields.includes(name) &&
            (apis.some((api) => r.parameters.endpointIds?.includes(api)) ||
              r.evidence.some((e) => e.source?.file === n.source?.file))),
      );
    return [
      name && name !== n.name ? code(name, n.source) : name ? '同標籤' : '—',
      joined(
        models.map((m) =>
          code(
            `${m.name}${m.attributes[`field.${base}.type`] ? ': ' + m.attributes[`field.${base}.type`] : ''}`,
            m.source,
          ),
        ),
      ),
      joined(sent),
      joined(rules.map((r) => this.ref(r.id)).sort(order)),
    ];
  }
  private requestFields(api: string) {
    return (this.graph.apiContracts || [])
      .filter((c) => c.endpointId === api)
      .flatMap(
        (c) =>
          ((c.request || {}) as { fields?: ContractField[] }).fields || ([] as ContractField[]),
      );
  }

  // ---- blocks

  groupBlock(group: MdBody['groups'][number]): Block {
    return {
      ids: [group.name, ...group.components.map((c) => c.id)],
      render: () => {
        const base = mostUsed(
            group.components.length
              ? group.components.map((c) => c.source?.file)
              : group.behaviors.flatMap((b) => (b.evidence || []).map((e) => e.source?.file)),
          ),
          ids = new Set(group.components.map((c) => c.id)),
          next = unique(
            this.index.relations
              .filter((r) => r.from === group.screens[0] && r.triggers.some((t) => ids.has(t)))
              .map((r) => r.to),
          );
        return [
          `### 共用元件 ${group.name}`,
          [
            `- 出現在 ${group.screens.length} 個畫面:${group.screens.map((id) => this.ref(id)).join('、')}`,
            base ? `- 來源:${code(this.fileName(base))}` : '',
            next.length ? `- 前往:${next.map((id) => this.named(id)).join('、')}` : '',
            '- 決定沿用各畫面;有個別標記的列在該畫面。',
          ]
            .filter(Boolean)
            .join('\n'),
          ...this.components(group.components, base, undefined, group.behaviors),
        ].join('\n\n');
      },
    };
  }
  private fileName(file: string) {
    this.usedFiles.add(file);
    return this.names.get(file) || file;
  }

  screenBlock(screen: Node): Block {
    return {
      ids: [
        screen.id,
        ...(this.componentsOf.get(screen.id) || [])
          .filter((c) => !this.grouped.has(c.id))
          .map((c) => c.id),
        ...(this.graph.validationRules || [])
          .filter((r) => this.ruleHome.get(r.id) === screen.id)
          .map((r) => r.id),
      ],
      render: () => this.screen(screen),
    };
  }
  private screen(screen: Node): string {
    const { graph, state, index } = this,
      decision = this.screenDecision(screen.id),
      own = (this.componentsOf.get(screen.id) || []).filter((c) => !this.grouped.has(c.id)),
      // A Tiles definition is not where the page is written; its components are.
      base = mostUsed(own.map((c) => c.source?.file)) || screen.source?.file,
      routes = joined((index.routes.get(screen.id) || []).map((r) => code(r, screen.source)));
    const facts = [
      `- 名稱:${decision === 'REMOVE' ? '移除' : code(screen.name, screen.source)}${routes ? `;路由:${routes}` : ''}${screen.source ? `;來源:${this.at(screen.source)}` : ''}${base && base !== screen.source?.file && decision !== 'REMOVE' ? `;以下 \`:行號\` 的檔案:${code(this.fileName(base))}` : ''}`,
    ];
    if (screenInherited(graph, state, screen.id))
      facts.push(
        `- 未個別標記,隨所屬功能 ${code(this.featureOf.get(screen.id)?.key)} 的決定 \`${decision}\`。`,
      );
    facts.push(
      ...this.noteLines(
        this.note(this.notes.screens, screen.id),
        decision,
        `decision_notes.screens.${screen.id}`,
      ),
    );
    const out = [`### ${this.shortId(screen.id)} ${this.screenTag(screen.id)}`, facts.join('\n')];
    if (decision === 'REMOVE') {
      // The removed screen's components are not listed, but notes written on them still reach the reader.
      const removed = Object.hasOwn(this.notes.components, screen.id)
          ? this.notes.components[screen.id]
          : {},
        ids = Object.keys(removed).sort(order);
      if (ids.length)
        out.push(
          table(
            ['元件', '決定', '原因', '備註'],
            ids.map((id) => {
              const value = componentDecision(state, screen.id, id);
              return [
                code(this.shortId(id)),
                value,
                ...this.noteCells(
                  removed[id],
                  value,
                  `decision_notes.components.${screen.id}.${id}`,
                ),
              ];
            }),
          ),
        );
      return out.join('\n\n');
    }
    const handlers = (graph.relationships || [])
      .filter((e) => e.type === 'RENDERS' && e.to === screen.id)
      .map((e) => this.nodes.get(e.from)!)
      .sort((a, b) => order(a.id, b.id));
    if (handlers.length)
      facts.push(
        `- 顯示它的程式:${joined(
          handlers.map((h) => {
            const api = this.endpointsOf.get(h.id)?.[0];
            return api
              ? this.named(api.id)
              : `${code(h.name, h.source)} ${this.at(h.source, base)}`;
          }),
        )}`,
      );
    const access = this.screenAccess(screen);
    if (access) facts.push(`- 可開啟的規則:${access}`);
    const reached = this.reached(screen.id);
    if (reached) facts.push(`- 角色:${reached}`);
    const next = new Map<string, string[]>();
    for (const r of index.relations) {
      if (r.from !== screen.id) continue;
      // Where the shared components lead is said with them.
      const by = r.triggers.length
        ? r.triggers.filter((id) => !this.grouped.has(id))
        : r.behaviorIds;
      if (r.triggers.length && !by.length) continue;
      next.set(r.to, [...(next.get(r.to) || []), ...by]);
    }
    if (next.size)
      facts.push(
        `- 前往:${[...next]
          .sort(([a], [b]) => order(a, b))
          .map(
            ([to, by]) =>
              this.named(to) + (by.length ? `(${joined(by.map((id) => this.ref(id)))})` : ''),
          )
          .join('、')}`,
      );
    const groups = this.groupsOf.get(screen.id);
    if (groups) facts.push(`- 另有共用元件:${groups.map((g) => this.ref(g)).join('、')}`);
    out[1] = facts.join('\n');
    out.push(...this.components(own, base, screen.id, this.loading.get(screen.id) || []));
    const marked = (this.componentsOf.get(screen.id) || []).filter(
      (c) =>
        this.grouped.has(c.id) &&
        (componentDecision(state, screen.id, c.id) !== 'UNDECIDED' ||
          this.note(this.notes.components[screen.id], c.id)),
    );
    if (marked.length)
      out.push(
        '共用元件中在本畫面個別標記的:',
        compact(
          ['元件', '標籤', '決定', '原因', '備註'],
          marked.map((c) => {
            const value = componentDecision(state, screen.id, c.id);
            return [
              this.ref(c.id),
              code(c.name, c.source),
              value,
              ...this.noteCells(
                this.note(this.notes.components[screen.id], c.id),
                value,
                `decision_notes.components.${screen.id}.${c.id}`,
              ),
            ];
          }),
          3,
        ),
      );
    const rules = (graph.validationRules || []).filter(
      (r) => this.ruleHome.get(r.id) === screen.id,
    );
    if (rules.length) out.push(this.rules(rules, base));
    out.push(...this.resources([screen], base));
    return out.join('\n\n');
  }
  private screenAccess(screen: Node) {
    try {
      const rules = JSON.parse(screen.attributes.securityAccess || '[]');
      return Array.isArray(rules)
        ? joined(rules.filter((r) => typeof r === 'string').map((r) => code(r)))
        : '';
    } catch {
      return '';
    }
  }
  private reached(id: string) {
    return graphPersonas(this.graph)
      .map((p) => {
        const found = p.flow?.reached?.find((r) => r.screenId === id);
        return found
          ? `${code(p.name)} ${found.reach === 'REACHABLE' ? '會走到' : '可能走到'}`
          : '';
      })
      .filter(Boolean)
      .join('、');
  }

  apiBlock(endpoint: Node): Block {
    return {
      ids: [
        endpoint.id,
        ...(this.graph.validationRules || [])
          .filter((r) => this.ruleHome.get(r.id) === endpoint.id)
          .map((r) => r.id),
      ],
      render: () => this.api(endpoint),
    };
  }
  /** APIs no screen is known to call, while some calls lead to an unknown API. */
  private openCalls() {
    return (this.graph.behaviors || []).filter(
      (b) => b.type === 'CALL_API' && !b.targetId && b.evidence?.some((e) => isOpen(e.resolution)),
    ).length;
  }
  private api(n: Node): string {
    const { graph, state } = this,
      usage = this.usage.get(n.id)!,
      direct = apiDecision(state, n.id),
      base = n.source?.file,
      handlers = this.handlersOf.get(n.id) || [];
    const facts = [
      `- ${code(this.endpointLabel(n), n.source)}${n.source ? `,來源 ${this.at(n.source)}` : ''}${handlers.length ? `,處理程式 ${joined(handlers.map((h) => `${code(h.name, h.source)}${h.source?.file === base && h.source?.line === n.source?.line ? '' : ' ' + this.at(h.source, base)}`))}` : ''}`,
    ];
    if (direct !== 'UNDECIDED')
      facts.push(`- 人類直接標注 \`${direct}\`;推導狀態 \`${usage.status}\``);
    facts.push(
      ...this.noteLines(this.note(this.notes.apis, n.id), direct, `decision_notes.apis.${n.id}`),
    );
    const access = this.access(n, base);
    if (access) facts.push(`- 權限:${access}`);
    if (usage.status === 'UNREFERENCED') {
      const open = this.openCalls();
      facts.push(
        `- 沒有偵測到呼叫來源;外部系統、反射或動態路徑呼叫無法靜態偵測${open ? `,另有 ${open} 個未解析呼叫可能指向此 API` : ''}。`,
      );
    } else facts.push(`- 呼叫來源:${this.callerList(n.id)}`);
    const out = [`### ${this.shortId(n.id)} [${direct === 'UNDECIDED' ? usage.status : direct}]`];
    out.push(facts.join('\n'));
    const rules = this.endpointRules(n),
      contracts = (graph.apiContracts || []).filter((c) => c.endpointId === n.id);
    for (const contract of contracts) {
      const request = (contract.request || {}) as ContractBody,
        all = request.fields || [],
        // The form object itself says nothing once its own fields are listed.
        fields = all.filter((f) => all.length === 1 || !f.type || f.type !== request.bodyType),
        about = [request.bodyType, request.contentType].filter(Boolean).map((v) => code(v));
      if (fields.length)
        out.push(
          `Request${about.length ? ` ${about.join(' ')}` : ''}:`,
          compact(
            ['欄位', '位置', '型別', '必填', '檢核', '來源', '解析'],
            [...fields]
              .sort((a, b) => order(a.location || '', b.location || '') || order(a.name, b.name))
              .map((f) => [
                code(f.name, f.source),
                // Spring's request parameters come from the address or from a posted form alike.
                f.location === 'QUERY' && !/^GET\b/.test(this.endpointLabel(n))
                  ? '網址或表單'
                  : code(f.location),
                code(f.type, f.source),
                f.required ? '是' : '否',
                joined(rules.filter((r) => r.fields.includes(f.name)).map((r) => this.ref(r.id))),
                this.at(f.source, base),
                isOpen(f.confidence || '') ? code(f.confidence) : '',
              ]),
            4,
          ),
        );
      else if (about.length) out.push(`Request ${about.join(' ')},沒有偵測到欄位。`);
      for (const response of (contract.responses || []) as ContractBody[]) {
        const type = [response.contentType, response.bodyType].filter(Boolean).map((v) => code(v));
        out.push(
          `回應 ${code(response.status)}${type.length ? ' ' + type.join(' ') : ''}${response.fields?.length ? ':' : ''}`,
        );
        if (response.fields?.length)
          out.push(
            compact(
              ['欄位', '型別', '來源'],
              [...response.fields]
                .sort((a, b) => order(a.name, b.name))
                .map((f) => [
                  code(f.name, f.source),
                  code(f.type, f.source),
                  this.at(f.source, base),
                ]),
            ),
          );
      }
    }
    const outcomes = handlers.flatMap(pageOutcomes);
    if (outcomes.length)
      out.push(
        '不同情況的結果:',
        compact(
          ['情況', '訊息', '顯示'],
          outcomes.map((o) => [
            this.situation(o, handlers),
            joined(o.texts.map((text) => code(text))),
            joined(o.to.map((id) => this.named(id))),
          ]),
          2,
        ),
      );
    const own = rules.filter((r) => this.ruleHome.get(r.id) === n.id);
    if (own.length) out.push('欄位檢核:', this.rules(own, base));
    for (const handler of handlers) {
      const first = this.endpointsOf.get(handler.id)?.[0];
      if (first && first.id !== n.id)
        out.push(`處理程式 ${code(handler.name)} 做的事同 ${this.ref(first.id)}。`);
      else out.push(...this.handler(handler, base, n.id));
    }
    return out.join('\n\n');
  }
  private callerList(id: string) {
    const byScreen = new Map<string, string[]>();
    for (const c of this.usage.get(id)!.callers)
      byScreen.set(c.screenId, [
        ...(byScreen.get(c.screenId) || []),
        c.componentId ? this.ref(c.componentId) : '載入時或未解析來源',
      ]);
    // The same components on many screens (a menu) are said once.
    const same = new Map<string, string[]>();
    for (const [screen, by] of byScreen)
      same.set(joined(by), [...(same.get(joined(by)) || []), screen]);
    return [...same]
      .map(([by, screens]) => `${screens.map((s) => this.ref(s)).join('、')}(${by})`)
      .join(';');
  }
  private access(n: Node, base?: string) {
    const rules: AccessRule[] = [
      ...accessRules(n),
      ...(this.handlersOf.get(n.id) || []).flatMap(accessRules),
    ];
    return joined(
      rules.map(
        (r) =>
          `${this.accessText(r)}(${r.basis === 'URL' ? `網址規則 ${code(r.path)}` : r.basis === 'CODE' ? `程式判斷,${code(r.in)}` : `標註在 ${code(r.in)}`} ${this.at(r.source, base)}${isOpen(r.resolution) ? ` ${r.resolution}` : ''})`,
      ),
      ';',
    );
  }

  /** When a page outcome happens; one that follows an exception says which check throws it. */
  private situation(o: PageOutcome, handlers: Node[]) {
    if (!o.when) return '其他情況';
    const thrown = o.when.match(/^發生 ([\w.$]+)$/);
    if (!thrown) return fragment(o.when);
    // A message with a run-time part ends in an ellipsis here and names the part there.
    const plain = (text: string) => text.replace(/\{[^{}]*\}|…/g, '…'),
      said = new Set(o.texts.map(plain)),
      checks = handlers
        .flatMap(serverChecks)
        .filter((c) => c.kind === 'THROW' && c.message && said.has(plain(c.message)));
    return checks.length
      ? `伺服器端檢查 ${joined(unique(checks.map((c) => this.at(c.source))))} 不通過`
      : `發生 ${code(thrown[1])}`;
  }

  /** The rule with what it is for: a role that is needed reads differently from one way in. */
  private accessText(r: AccessRule) {
    const rule = code(r.rule, r.source);
    if (r.effect === 'ALTERNATIVE')
      return `${rule} 或 ${joined(
        r.or.map((o) => code(o, r.source)),
        ' 或 ',
      )},符合其一即可,不一定要有角色`;
    if (r.effect === 'CHOICE') return `不是限制:依 ${rule} 有不同處理`;
    if (r.effect === 'UNKNOWN') return `看不出 ${rule} 的作用`;
    return rule;
  }

  /** What a handler does behind the page: calls, checks, states, tables, services, amounts. */
  private handler(handler: Node, base: string | undefined, home: string): string[] {
    const out: string[] = [],
      calls = backendCalls(handler)
        .slice()
        // Calls of one method stand in the order it makes them.
        .sort(
          (a, b) =>
            a.depth - b.depth ||
            order(a.from, b.from) ||
            order(a.source?.file || '', b.source?.file || '') ||
            (a.source?.line || 0) - (b.source?.line || 0) ||
            order(a.to, b.to),
        );
    const checks = serverChecks(handler);
    if (checks.length)
      out.push(
        '伺服器端檢查(條件成立時不繼續):',
        compact(
          ['條件', '結果', '訊息', '在哪個方法', '來源', '解析'],
          checks.map((c) => [
            c.when.length ? c.when.map((w) => fragment(w, c.source)).join(' 且 ') : '無法確定',
            c.kind === 'THROW'
              ? `拋出 ${code(c.type)}`
              : c.kind === 'REJECT'
                ? `退回${c.field ? ` ${code(c.field)}` : ''}`
                : '回傳訊息',
            c.message
              ? code(c.message, c.source)
              : c.messageKey
                ? `${code(c.messageKey)}(訊息代碼)`
                : '—',
            code(c.in),
            this.at(c.source, base),
            isOpen(c.resolution) ? code(c.resolution) : '',
          ]),
          5,
        ),
      );
    if (calls.length)
      out.push(
        `後端呼叫(最多 ${BACKEND_CALL_DEPTH} 層):`,
        compact(
          ['層', '呼叫者', '被呼叫', '類別', '來源', '解析'],
          calls.map((c) => [
            String(c.depth),
            code(c.from, c.source),
            code(c.to, c.source),
            code(c.layer),
            this.at(c.source, base),
            c.resolution === 'CONFIRMED'
              ? ''
              : code(c.resolution) + (c.reason ? ` ${code(c.reason)}` : ''),
          ]),
          5,
        ),
      );
    const states = stateChanges(handler);
    if (states.length)
      out.push(
        '資料狀態變更:',
        compact(
          ['狀態', '原狀態(推測)', '設為', '在哪個方法', '來源', '解析'],
          states.map((s) => this.stateRow(s, base)),
          3,
        ),
      );
    out.push(...this.resources([handler], base));
    const amounts = calculations(handler),
      own = amounts.filter((c) => (this.calculated.get(c.in) || home) === home),
      other = amounts.filter((c) => !own.includes(c));
    if (own.length)
      out.push(
        '計算(公式請看所列行號的原始碼):',
        compact(
          ['方法', '回傳', '輸入', '固定數值', '取用', '輸入值的來源', '來源'],
          own.map((c) => [
            code(c.in, c.source),
            code(c.returns, c.source),
            joined(c.inputs.map((v) => code(v, c.source))),
            joined(
              c.constants.map((k) =>
                code([k.name, k.value ?? '無法確定'].filter(Boolean).join(' = '), k.source),
              ),
            ),
            joined(c.uses.map((v) => code(v))),
            joined(c.calledFrom.flatMap((f) => f.suppliedBy).map((v) => code(v))),
            this.at(c.source, base) + (c.endLine ? `～${c.endLine}` : ''),
          ]),
          2,
        ),
      );
    if (other.length)
      out.push(
        `另外執行的計算:${joined(other.map((c) => `${code(c.in)}(見 ${this.ref(this.calculated.get(c.in)!)})`))}`,
      );
    return out;
  }
  private stateRow(s: StateChange, base?: string): string[] {
    return [
      code(stateName(s.enum, s.field)),
      code(priorText(s)),
      s.value ? code(s.label ? `${s.value} ${s.label}` : s.value) : '—',
      code(s.in, s.source),
      this.at(s.source, base),
      s.resolution === 'CONFIRMED'
        ? ''
        : code(s.resolution) + (s.reason ? ` ${code(s.reason)}` : ''),
    ];
  }
  private readColumns(usage: TableUsage) {
    if (usage.read.length) return joined(usage.read.map((c) => code(c)));
    return usage.notes.some((n) => n.includes('SELECT *')) ? '全部(`SELECT *`)' : '';
  }
  /** Tables and services some code uses, and the calls that could not be followed. */
  private resources(starts: Node[], base?: string): string[] {
    const out: string[] = [],
      ids = new Set(starts.map((n) => n.id)),
      rows: string[][] = [];
    for (const object of this.objects)
      for (const usage of object.usages) {
        const from = usage.from.find((f) => ids.has(f.id));
        if (!from) continue;
        rows.push([
          this.named(object.node.id),
          joined(usage.access.map((a) => accessLabels[a] || code(a))),
          this.readColumns(usage),
          joined(usage.written.map((c) => code(c))),
          joined(usage.filtered.map((c) => code(c))),
          code(usage.in),
          this.at(usage.source, base),
          joined(
            [from.resolution, usage.resolution]
              .filter((r) => r !== 'CONFIRMED')
              .map((r) => code(r)),
          ),
        ]);
      }
    if (rows.length)
      out.push(
        '資料表:',
        compact(
          ['資料表', '操作', '讀取欄位', '寫入欄位', '條件欄位', '在哪裡', '來源', '解析'],
          rows,
          2,
        ),
      );
    const services: string[][] = [];
    for (const service of this.services)
      for (const usage of service.usages) {
        const from = usage.from.find((f) => ids.has(f.id));
        if (!from) continue;
        services.push([
          this.named(service.node.id),
          code(service.protocol),
          code(service.service),
          code(usage.in),
          this.at(usage.source, base),
          from.resolution === 'CONFIRMED' ? '' : code(from.resolution),
        ]);
      }
    if (services.length)
      out.push(
        '外部服務:',
        compact(['呼叫', '方式', '服務', '在哪裡', '來源', '解析'], services, 2),
      );
    const lost = starts.flatMap(unfollowedCalls);
    if (lost.length)
      out.push(
        '追不到的呼叫(`UNRESOLVED`,後面用到的資料表與外部服務可能沒有列出):',
        compact(
          ['呼叫', '在哪個方法', '原因', '來源'],
          lost.map((c) => [
            code(c.call, c.source),
            code(c.in),
            code(c.reason),
            this.at(c.source, base),
          ]),
        ),
      );
    return out;
  }

  featureBlock(feature: Feature): Block {
    return {
      ids: [feature.key],
      render: () => {
        const decision = featureDecision(this.state, feature.key);
        return [
          `### 功能 [${this.featureTag(feature)}]`,
          [
            `- 名稱:${code(feature.label)};key:${code(feature.key)}`,
            `- 分組依據:${ruleLabels[feature.rule]} ${code(feature.value)}${feature.sources.length ? ` ${joined(feature.sources.map((s) => this.at(s)))}` : ''}`,
            ...this.noteLines(
              this.note(this.notes.features, feature.key),
              decision,
              `decision_notes.features.${feature.key}`,
            ),
          ].join('\n'),
          compact(
            ['流程', '順序', '畫面', '名稱', '路由', '決定', '用途摘要'],
            feature.flows.flatMap((flow, f) =>
              flow.screens.map((id, step) => {
                const screen = this.nodes.get(id);
                return [
                  String(f + 1),
                  String(step + 1),
                  this.ref(id),
                  code(screen?.name, screen?.source),
                  code(this.route(id), screen?.source),
                  this.screenTag(id).replace(/[[\]]/g, ''),
                  this.purpose(id),
                ];
              }),
            ),
            5,
          ),
        ].join('\n\n');
      },
    };
  }
  /** What a screen is for, from facts only: what it holds, which APIs it calls and where it leads. */
  private purpose(id: string) {
    const count = (list: { screenId: string }[]) => list.filter((k) => k.screenId === id).length,
      apis = this.endpoints
        .filter((n) => this.callers.get(n.id)?.some((c) => c.screenId === id))
        .map((n) => code(this.endpointLabel(n))),
      next = unique(
        this.index.relations.filter((r) => r.from === id && r.to !== id).map((r) => r.to),
      )
        .map((to) => this.nodes.get(to)?.name || to)
        .sort(order)
        .map((name) => code(name));
    return [
      `按鈕 ${count(this.buttons())}、欄位 ${count(this.fields())}`,
      apis.length ? `呼叫 ${joined(apis)}` : '',
      next.length ? `前往 ${joined(next)}` : '',
    ]
      .filter(Boolean)
      .join(';');
  }
  private buttonList?: ReturnType<typeof buttonComponents>;
  private fieldList?: ReturnType<typeof fieldComponents>;
  private buttons() {
    return (this.buttonList ||= buttonComponents(this.graph));
  }
  private fields() {
    return (this.fieldList ||= fieldComponents(this.graph));
  }

  statistics(): string {
    const count = (
      keys: { screenId: string; componentId: string }[],
    ): [number, number, number, number, number] => {
      let keep = 0,
        follow = 0,
        remove = 0,
        gone = 0,
        open = 0;
      for (const key of keys) {
        const own = componentDecision(this.state, key.screenId, key.componentId),
          screen = this.screenDecision(key.screenId);
        if (screen === 'REMOVE') gone++;
        else if (own === 'KEEP') keep++;
        else if (own === 'REMOVE') remove++;
        else if (screen === 'KEEP') follow++;
        else open++;
      }
      return [keep, follow, remove, gone, open];
    };
    const row = (name: string, [keep, follow, remove, gone, open]: number[]) => [
      name,
      String(keep + follow),
      String(follow),
      String(remove + gone),
      String(gone),
      String(open),
    ];
    const screens = [0, 0, 0, 0, 0];
    for (const screen of this.screens) {
      const inherited = screenInherited(this.graph, this.state, screen.id),
        decision = this.screenDecision(screen.id);
      if (decision === 'KEEP') screens[inherited ? 1 : 0]++;
      else if (decision === 'REMOVE') screens[inherited ? 3 : 2]++;
      else screens[4]++;
    }
    const apis = [0, 0, 0, 0, 0];
    for (const api of this.endpoints) {
      const decision = apiDecision(this.state, api.id);
      apis[decision === 'KEEP' ? 0 : decision === 'REMOVE' ? 2 : 4]++;
    }
    return table(
      ['類別', 'KEEP', '其中沿用', 'REMOVE', '其中隨上層移除', 'UNDECIDED'],
      [
        row('畫面(沿用功能)', screens),
        row('元件(沿用畫面)', count(this.buttons())),
        // Rows for what became markable later appear only when there is something to count.
        ...(this.fields().length ? [row('欄位(沿用畫面)', count(this.fields()))] : []),
        ...(apis[0] || apis[2] ? [row('API(直接標注)', apis)] : []),
      ],
    );
  }
  /** What a person still has to decide or confirm. */
  open(): string {
    const undecided = this.screens.filter((s) => this.screenDecision(s.id) === 'UNDECIDED'),
      unused = this.endpoints.filter(
        (n) =>
          apiDecision(this.state, n.id) === 'UNDECIDED' &&
          this.usage.get(n.id)!.status === 'UNREFERENCED',
      );
    return [
      undecided.length
        ? `- 尚未決定的畫面(其元件也還沒決定):${undecided.map((s) => this.named(s.id)).join('、')}`
        : '- 每個畫面都已決定;沒有個別標記的元件與欄位沿用其畫面。',
      unused.length
        ? `- 找不到呼叫來源、移除前須確認的 API:${unused.map((n) => this.named(n.id)).join('、')}`
        : '',
    ]
      .filter(Boolean)
      .join('\n');
  }

  roles(): string[] {
    const out: string[] = [],
      named = previewRoles(this.payload),
      rules = new Map<string, { rule: AccessRule; apis: string[] }>(),
      roles = new Map<string, Record<AccessRule['effect'], Set<string>>>();
    const entry = (role: string) => {
      const found = roles.get(role) || {
        REQUIRED: new Set(),
        ALTERNATIVE: new Set(),
        CHOICE: new Set(),
        UNKNOWN: new Set(),
      };
      roles.set(role, found);
      return found;
    };
    const mention = (text: string, id: string, effect: AccessRule['effect'] = 'REQUIRED') => {
      for (const role of rolesIn(text)) entry(role)[effect].add(id);
    };
    for (const n of this.endpoints) {
      for (const r of accessRules(n)) {
        const key = `${r.path}|${r.rule}|${r.source?.line}`,
          found = rules.get(key) || { rule: r, apis: [] };
        found.apis.push(n.id);
        rules.set(key, found);
        mention(r.rule, n.id);
      }
      for (const h of this.handlersOf.get(n.id) || [])
        for (const r of accessRules(h)) mention(r.rule, n.id, r.effect);
    }
    for (const s of this.screens)
      for (const rule of [s.attributes.securityAccess || '']) mention(rule, s.id);
    for (const role of named.keys()) entry(role);
    const personas = graphPersonas(this.graph).filter((p) => p.flow?.reached?.length);
    if (personas.length)
      out.push(
        table(
          ['角色(依存取規則推導)', '判定條件', '會走到', '可能走到'],
          personas.map((p) => {
            const of = (reach: string) =>
              joined(
                p
                  .flow!.reached.filter((r) => r.reach === reach && this.nodes.has(r.screenId))
                  .map((r) => this.ref(r.screenId)),
              ) || '—';
            return [
              code(p.name),
              joined(p.facts.map((f) => code(`${f.truth ? '' : '!'}${f.text}`))) || '—',
              of('REACHABLE'),
              of('POSSIBLE'),
            ];
          }),
        ),
      );
    if (roles.size)
      out.push(
        compact(
          [
            '角色代碼',
            '名稱',
            '需要這個角色(或同一條規則列出的其他角色)',
            '有這個角色或符合其他條件都可以',
            '只是處理方式不同,不是限制',
            '作用無法確定',
          ],
          [...roles]
            .sort(([a], [b]) => order(a, b))
            .map(([role, by]) => [
              code(role),
              named.get(role) && named.get(role) !== role ? code(named.get(role)) : '',
              ...[
                by.REQUIRED,
                // An API that needs the role needs no second mention.
                ...[by.ALTERNATIVE, by.CHOICE, by.UNKNOWN].map(
                  (ids) => new Set([...ids].filter((id) => !by.REQUIRED.has(id))),
                ),
              ].map((ids) => joined([...ids].map((id) => this.ref(id)))),
            ]),
        ),
      );
    if (rules.size)
      out.push(
        '網址規則(由上而下,第一個符合的生效;套用到的 API 依此推導):',
        table(
          ['網址', '規則', '套用到', '來源'],
          [...rules.values()]
            .sort(
              (a, b) =>
                order(a.rule.source?.file || '', b.rule.source?.file || '') ||
                (a.rule.source?.line || 0) - (b.rule.source?.line || 0),
            )
            .map(({ rule, apis }) => [
              code(rule.path),
              code(rule.rule, rule.source),
              `${apis.length} 個 API`,
              this.at(rule.source),
            ]),
        ),
      );
    if (!out.length)
      out.push(
        '未偵測到角色或權限設定(網址規則、方法標註、程式中的角色判斷);權限可能由外部系統控制。',
      );
    return out;
  }

  jobBlock(job: BackgroundJob): Block {
    return {
      ids: [job.node.id],
      render: () =>
        [
          `### ${this.shortId(job.node.id)}`,
          [
            `- ${code(job.node.name, job.node.source)} ${this.at(job.node.source)}`,
            `- 觸發:${jobTriggerLabels[job.trigger]},${code(job.text)}${isOpen(job.node.confidence) || job.node.confidence === 'INFERRED' ? ` ${code(job.node.confidence)}` : ''}`,
            job.expression ? `- 原始設定:${code(job.expression.replaceAll('\n', ' / '))}` : '',
            job.note ? `- 備註:${code(job.note)}` : '',
            job.eventType
              ? `- 事件:${code(job.eventType)};${job.publishers.length ? `發布來源 ${joined(job.publishers.map((p) => `${code(p.from)} ${this.at(p.source)}`.trim()))}` : '找不到發布來源'}`
              : '',
          ]
            .filter(Boolean)
            .join('\n'),
          ...this.handler(job.node, job.node.source?.file, job.node.id),
        ].join('\n\n'),
    };
  }
  /** Handlers that are neither an API's nor a job, such as error pages and filters, when they do something. */
  otherHandlers(): Block[] {
    const jobs = new Set(this.jobs.map((j) => j.node.id));
    return this.graph.nodes
      .filter((n) => n.type === 'HANDLER' && !jobs.has(n.id) && !this.endpointsOf.has(n.id))
      .sort((a, b) => order(a.id, b.id))
      .filter(
        (n) =>
          backendCalls(n).length ||
          serverChecks(n).length ||
          stateChanges(n).length ||
          unfollowedCalls(n).length ||
          this.objects.some((o) => o.usages.some((u) => u.from.some((f) => f.id === n.id))) ||
          this.services.some((s) => s.usages.some((u) => u.from.some((f) => f.id === n.id))),
      )
      .map((n) => ({
        ids: [n.id],
        render: () =>
          [
            `### ${this.shortId(n.id)}`,
            `- ${code(n.name, n.source)} ${this.at(n.source)}`,
            ...this.handler(n, n.source?.file, n.id),
          ].join('\n\n'),
      }));
  }

  states(): string {
    const types = stateTypes(this.graph);
    if (!types.length) return '未偵測到狀態的寫入。';
    const who = (w: StateWriter) =>
      joined([
        ...w.endpoints.map((e) => this.ref(e.id)),
        ...(w.endpoints.length ? [] : [this.ref(w.handler.id)]),
      ]);
    const script = (s: StateScript) => `SQL 檔 ${code(s.how, s.source)} ${this.at(s.source)}`;
    return table(
      ['狀態', '值', '由誰設定'],
      types.flatMap((type) => {
        const name = code(stateName(type.name, type.fields.join('、')));
        return [
          ...type.values.map((v) => [
            name,
            code(v.label ? `${v.value} ${v.label}` : v.value),
            joined([
              ...v.writers.map(who),
              ...type.scripts.filter((s) => s.value === v.value).map(script),
              ...(v.writers.length
                ? []
                : type.defaults
                    .filter((d) => d.value === v.value)
                    .map((d) => `資料表預設值 ${this.at(d.source)}`)),
            ]) || '原始碼中找不到設成這個值的地方',
          ]),
          ...type.scripts
            .filter((s) => s.copied)
            .map((s) => [name, `複製自 ${code(s.copied)}`, script(s)]),
          ...(type.unresolved.length
            ? [[name, '`UNRESOLVED`(值由變數決定)', joined(type.unresolved.map(who))]]
            : []),
        ];
      }),
    );
  }

  serviceBlock(service: ExternalService): Block {
    return { ids: [service.node.id], render: () => this.service(service) };
  }
  private service(s: ExternalService): string {
    const base = s.node.source?.file,
      facts = [
        `- ${code(s.operation || '無法確定的呼叫')}${s.service ? `,服務 ${code(s.service)}` : ''}${s.method ? `,${code(s.method)}` : ''}${s.node.source ? `,定義 ${this.at(s.node.source)}` : ''}${s.node.confidence === 'CONFIRMED' ? '' : ` ${code(s.node.confidence)}`}`,
        `- 位址:${
          joined(
            s.addresses.map((a) =>
              `${code(a.url)}${a.key ? `(設定 ${code(a.key)})` : ''}${a.unresolved ? ' `UNRESOLVED`' : ''} ${this.at(a.source, base)}`.trim(),
            ),
          ) || '`UNRESOLVED`'
        }`,
      ];
    const wire = [
      s.namespace ? `namespace ${code(s.namespace)}` : '',
      s.action ? `SOAPAction ${code(s.action)}` : '',
      s.soapVersion ? `SOAP ${code([s.soapVersion, s.style].filter(Boolean).join(' '))}` : '',
      s.contentType ? `Content-Type ${code(s.contentType)}` : '',
      s.client ? `以 ${code(s.client)} 呼叫` : '',
    ].filter(Boolean);
    if (wire.length) facts.push(`- ${wire.join(';')}`);
    for (const note of s.notes) facts.push(`- ${code(note)}`);
    const out = [
      `### ${this.shortId(s.node.id)} ${s.protocol.replace(/[^\w ./-]/g, '')}`,
      facts.join('\n'),
    ];
    const message = (title: string, fields: MessageField[], basis: string, always = false) => {
      if (fields.length)
        out.push(
          `${title}${basis ? `(格式來源:${code(basis)})` : ''}:`,
          this.message(fields, base),
        );
      else if (always) out.push(`${title}:\`UNRESOLVED\`,無法確定格式。`);
    };
    message('HTTP 標頭', s.headers, '');
    message('SOAP Header', s.soapHeader, '');
    if (!s.request.length && s.method === 'GET') out.push('Request:沒有參數。');
    else message('Request', s.request, s.requestBasis, true);
    message('Response', s.response, s.responseBasis, true);
    message('Fault', s.faults, '');
    out.push(
      s.usages.length
        ? compact(
            ['在哪裡呼叫', '來源', '由誰觸發'],
            s.usages.map((u) => [
              code(u.in),
              this.at(u.source, base),
              this.startedBy(u.from.map((f) => f.id)),
            ]),
          )
        : '找不到呼叫它的程式。',
    );
    return out.join('\n\n');
  }
  private message(fields: MessageField[], base?: string) {
    return compact(
      ['欄位', '位置', '型別', '必填', '可重複', '值', '來源'],
      flatten(fields).map(({ field, path }) => [
        code(path, field.source),
        field.in === 'query' ? '網址參數' : field.in === 'form' ? '表單' : '',
        code(field.type, field.source),
        field.required === undefined ? '—' : field.required ? '是' : '否',
        field.repeated ? '是' : '',
        field.value !== undefined
          ? `${field.value.includes(' | ') ? '可能值' : '固定'} ${code(field.value, field.source)}`
          : field.expression
            ? fragment(field.expression, field.source)
            : '',
        this.at(field.source, base),
      ]),
    );
  }
  /** The APIs, jobs or pages that lead to a place, by their IDs. */
  private startedBy(ids: string[]) {
    return (
      joined(
        ids.flatMap((id) =>
          (this.endpointsOf.get(id) || []).length
            ? this.endpointsOf.get(id)!.map((e) => this.ref(e.id))
            : [this.ref(id)],
        ),
      ) || '找不到'
    );
  }

  databaseBlocks(): Block[] {
    const sources = dataSources(this.graph),
      out: Block[] = [];
    if (sources.length)
      out.push({
        ids: sources.map((s) => s.node.id),
        render: () =>
          [
            '### 連線',
            compact(
              ['名稱', '種類', '位址', '資料庫', '驅動程式', '來源'],
              sources.map((s) => [
                code(s.name),
                code(s.kind),
                code(s.target),
                code(s.product),
                code(s.driver),
                this.at(s.node.source),
              ]),
            ),
          ].join('\n\n'),
      });
    for (const object of this.objects)
      if (object.kind !== 'UNRESOLVED_SQL')
        out.push({ ids: [object.node.id], render: () => this.object(object) });
    const open = this.objects.filter((o) => o.kind === 'UNRESOLVED_SQL');
    if (open.length)
      out.push({
        ids: open.map((o) => o.node.id),
        render: () =>
          [
            '### 無法確定資料表的 SQL(`UNRESOLVED`)',
            compact(
              ['代號', '在哪裡', '操作', '原因', '由誰觸發', '來源'],
              open.flatMap((o) =>
                o.usages.map((u) => [
                  this.ref(o.node.id),
                  code(u.in),
                  joined(u.access.map((a) => accessLabels[a] || code(a))),
                  joined(u.notes.map((n) => code(n))),
                  this.startedBy(u.from.map((f) => f.id)),
                  this.at(u.source),
                ]),
              ),
            ),
          ].join('\n\n'),
      });
    return out;
  }
  private object(o: DatabaseObject): string {
    const base = o.definitions[0]?.file,
      facts = [
        `- ${kindLabels[o.kind]} ${code(o.name)}${o.comment ? `:${code(o.comment)}` : ''}${o.dynamic ? ' `UNRESOLVED`(名稱由程式組成)' : ''}`,
        `- 依據:${joined(o.bases.map((b) => basisLabels[b] || code(b)))}${o.definitions.length ? ` ${joined(o.definitions.map((d) => this.at(d)))}` : ''}`,
      ];
    if (o.entity) facts.push(`- 對應的 Java 類別:${code(o.entity)}`);
    if (o.link) facts.push(`- 透過 DB link:${code(o.link)}`);
    for (const note of o.notes) facts.push(`- ${code(note)}`);
    for (const r of o.relations)
      facts.push(
        `- 關聯:${code(r.columns)} → ${code(`${r.table}(${r.otherColumns})`)}(${basisLabels[r.basis] || code(r.basis)}) ${this.at(r.source, base)}`.trim(),
      );
    const out = [`### ${this.shortId(o.node.id)}`, facts.join('\n')];
    if (o.columns.length)
      out.push(
        compact(
          ['欄位', '型別', '鍵', '可空', '預設值', '說明', 'Java 屬性', '依據', '來源'],
          o.columns.map((c) => {
            const type = columnType(c),
              java = javaTypes(c);
            return [
              code(c.name),
              type
                ? code(type.type)
                : java.length
                  ? `${joined(java.map((t) => code(t)))}(Java)`
                  : '—',
              c.key ? '主鍵' : '',
              c.nullable === undefined ? '' : c.nullable ? '是' : '否',
              joined(
                [...new Set((c.defaults || []).map((d) => d.value))].map((v) => code(v || "''")),
              ),
              c.comment ? code(c.comment) : '',
              c.property ? code(c.property) : '',
              joined(c.bases.map((b) => basisLabels[b] || code(b))) + (c.inferred ? '(推論)' : ''),
              joined(
                c.sources.slice(0, 3).map((s) => this.at(s, base)),
                ' ',
              ),
            ];
          }),
          2,
        ),
      );
    if (o.usages.length)
      out.push(
        compact(
          ['操作', '在哪裡', '讀取欄位', '寫入欄位', '條件欄位', '由誰觸發', '來源', '備註'],
          o.usages.map((u) => [
            joined(u.access.map((a) => accessLabels[a] || code(a))),
            code(u.in),
            this.readColumns(u),
            joined(u.written.map((c) => code(c))),
            joined(u.filtered.map((c) => code(c))),
            this.startedBy(u.from.map((f) => f.id)),
            this.at(u.source, base),
            joined([
              ...(u.resolution === 'CONFIRMED' ? [] : [code(u.resolution)]),
              ...u.notes.map((n) => code(n)),
            ]),
          ]),
          2,
        ),
      );
    return out.join('\n\n');
  }

  /** Rules that belong to no listed screen or API. */
  otherRules(): Block | undefined {
    const rest = (this.graph.validationRules || []).filter((r) => !this.ruleHome.has(r.id));
    return rest.length
      ? {
          ids: rest.map((r) => r.id),
          render: () => ['### 沒有對應到畫面或 API 的檢核', this.rules(rest)].join('\n\n'),
        }
      : undefined;
  }

  conflicts(): string[] {
    const { graph, state } = this,
      out: string[] = [],
      screens = conflicts(graph, state),
      apis = apiConflicts(graph, state);
    if (screens.length)
      out.push(
        table(
          ['保留的元件', '所在畫面', '指向的移除畫面'],
          screens.map((c) => [
            this.named(c.componentId),
            this.named(c.screenId),
            this.named(c.targetScreenId),
          ]),
        ),
      );
    if (apis.length)
      out.push(
        table(
          ['API', '直接標注', '推導狀態'],
          apis.map((c) => [this.named(c.apiId), c.decision, c.derived]),
        ),
      );
    if (!out.length) out.push('沒有互相衝突的標記。');
    return out;
  }
  impact(): string {
    const { graph, state, index, nodes, callers, usage } = this,
      edges = graph.relationships || [],
      value = (id: string) => this.screenDecision(id),
      rows: string[][] = [];
    for (const screen of this.screens.filter((s) => value(s.id) === 'REMOVE')) {
      const item = this.ref(screen.id);
      for (const r of index.relations.filter(
        (r) => r.to === screen.id && r.from !== screen.id && value(r.from) !== 'REMOVE',
      ))
        rows.push([
          item,
          '仍保留的畫面會連到此畫面',
          this.named(r.from),
          r.triggers.map((t) => this.ref(t)).join('、') || '—',
        ]);
      for (const [api, list] of callers) {
        if (!list.some((c) => c.screenId === screen.id)) continue;
        const status = usage.get(api)?.status;
        rows.push([
          item,
          status === 'REMOVABLE' ? 'API 的呼叫來源都已移除' : 'API 仍有其他呼叫來源',
          this.named(api),
          status || '—',
        ]);
      }
      for (const e of edges.filter((e) => e.type === 'INCLUDES' && e.from === screen.id)) {
        const users = edges
          .filter((x) => x.type === 'INCLUDES' && x.to === e.to && x.from !== screen.id)
          .map((x) => x.from)
          .filter((id) => nodes.get(id)?.type === 'SCREEN' && value(id) !== 'REMOVE');
        rows.push([
          item,
          users.length ? '共用樣板仍被保留的畫面使用,不可一併刪除' : '樣板只被已移除的畫面使用',
          this.named(e.to),
          users.length ? `${users.length} 個畫面` : '—',
        ]);
      }
    }
    for (const [screenId, values] of Object.entries(state.componentDecisions).sort(([a], [b]) =>
      order(a, b),
    ))
      for (const componentId of Object.keys(values).sort(order)) {
        if (values[componentId] !== 'REMOVE' || value(screenId) === 'REMOVE') continue;
        if (!index.owners.get(componentId)?.includes(screenId)) continue;
        const item = `${this.ref(componentId)}(在 ${this.ref(screenId)})`;
        for (const r of index.relations.filter(
          (r) => r.from === screenId && r.triggers.includes(componentId),
        ))
          rows.push([item, '移除後無法再由此元件前往', this.named(r.to), '—']);
        for (const [api, list] of callers)
          if (list.some((c) => c.screenId === screenId && c.componentId === componentId))
            rows.push([
              item,
              '移除後此元件不再呼叫 API',
              this.named(api),
              usage.get(api)?.status || '—',
            ]);
      }
    for (const api of Object.keys(state.apiDecisions || {}).sort(order)) {
      if (state.apiDecisions![api] !== 'REMOVE' || nodes.get(api)?.type !== 'ENDPOINT') continue;
      const item = this.ref(api);
      for (const c of usage.get(api)?.callers || [])
        if (
          value(c.screenId) !== 'REMOVE' &&
          effectiveComponent(state, c.screenId, c.componentId || '', graph) !== 'REMOVE'
        )
          rows.push([
            item,
            '仍保留的呼叫來源會失去此 API',
            `${this.ref(c.screenId)}${c.componentId ? ` ${this.ref(c.componentId)}` : ''}`,
            '—',
          ]);
      for (const handler of this.handlersOf.get(api) || []) {
        const others = (this.endpointsOf.get(handler.id) || []).filter((e) => e.id !== api);
        rows.push([
          item,
          others.length ? '處理程式還處理其他 API,不可整個刪除' : '處理程式只服務此 API',
          code(handler.name, handler.source),
          others.length ? `${others.length} 個 API` : '—',
        ]);
      }
    }
    return rows.length ? table(['移除項目', '影響', '對象', '說明'], rows) : '沒有標記移除的項目。';
  }

  /** Everything the analysis could not prove, each with its place; the same gap is said once. */
  limitations(): string[] {
    const { graph } = this,
      out: string[] = [],
      jsf = this.screens.filter((s) => s.attributes.unsupportedComponentFramework === 'JSF');
    if (jsf.length)
      out.push(
        jsfLimitation(jsf.length),
        table(
          ['畫面', '來源'],
          jsf.map((s) => [this.named(s.id), this.at(s.source)]),
        ),
      );
    const rows = new Map<string, { who: string[]; cells: string[] }>();
    const add = (who: string, ...cells: string[]) => {
      const key = cells.join('|'),
        row = rows.get(key) || { who: [], cells };
      if (!row.who.includes(who)) row.who.push(who);
      rows.set(key, row);
    };
    const open = (list: string[]) =>
      joined(list.filter(isOpen).sort(order)).replaceAll('、', ' / ');
    // Steps on the way to a found target may have been open; the target itself is what counts.
    const settled = new Set(
      (graph.relationships || [])
        .filter((e) => !isOpen(e.confidence))
        .map((e) => `${e.from}>${e.to}`),
    );
    const found = (b: Behavior) => {
      const trigger = rootTrigger(this.index, b);
      return (
        !!b.targetId &&
        !!trigger &&
        this.nodes.get(trigger)?.type === 'COMPONENT' &&
        settled.has(`${trigger}>${b.targetId}`)
      );
    };
    // A script several pages share: where one page has the element it waits for, the same handler
    // on a page without that element is not an open question.
    const handler = (b: Behavior) =>
      [
        b.expression,
        ...(b.evidence || [])
          .filter((e) => /\.m?js$/.test(e.source?.file || ''))
          .map((e) => `${e.source!.file}:${e.source!.line}`)
          .sort(order),
      ].join('|');
    const bound = new Set((graph.behaviors || []).filter(found).map(handler));
    const openBehavior = (b: Behavior) =>
      (b.evidence || []).some((e) => isOpen(e.resolution)) &&
      !found(b) &&
      !(unresolvedSelector(b) && bound.has(handler(b)));
    const settledTriggers = new Set(
      (graph.behaviors || []).filter(found).map((b) => rootTrigger(this.index, b)),
    );
    const foundAt = new Set(
      (graph.behaviors || []).filter(found).map((b) => {
        const source = this.nodes.get(rootTrigger(this.index, b)!)?.source;
        return `${source?.file}:${source?.line}`;
      }),
    );
    const said = new Set(
      (graph.behaviors || []).filter(openBehavior).map((b) => rootTrigger(this.index, b)),
    );
    for (const n of graph.nodes) {
      const what = n.attributes.bindingSelector || n.attributes.targetExpression;
      // What a component does not say itself, the row of its behavior says.
      if (!what && (said.has(n.id) || settledTriggers.has(n.id))) continue;
      const status = open([
        n.confidence,
        ...((n.evidence || []) as Evidence[]).map((e) => e.resolution),
      ]);
      if (status && n.type !== 'DATABASE_OBJECT' && n.type !== 'INTEGRATION')
        add(this.named(n.id), code(n.type), status, code(what, n.source), this.at(n.source));
    }
    for (const b of graph.behaviors || []) {
      if (!openBehavior(b)) continue;
      const status = open((b.evidence || []).map((e) => e.resolution));
      const source = b.evidence![0]?.source,
        trigger = rootTrigger(this.index, b);
      add(
        trigger && this.nodes.has(trigger) ? this.ref(trigger) : this.ref(b.id),
        code(b.type),
        status,
        joined(
          [fragment(b.expression, source), fragment(unresolvedSelector(b), source)].filter(
            (v) => v !== '—',
          ),
          ' / ',
        ) || '—',
        this.proof(b),
      );
    }
    for (const e of graph.relationships || [])
      if (isOpen(e.confidence))
        add(
          `${this.ref(e.from)} → ${this.ref(e.to)}`,
          code(e.type),
          e.confidence,
          '—',
          this.at(e.source),
        );
    for (const r of graph.validationRules || []) {
      const status = open(r.evidence.map((e) => e.resolution));
      if (status) add(this.ref(r.id), code(r.kind), status, '—', this.evidence(r.evidence));
    }
    const notes = new Map<string, string[]>();
    let contextless = false;
    for (const d of graph.diagnostics || []) {
      const diagnostic = d as { code?: string; source?: Source; confidence?: string } | null;
      if (!diagnostic || typeof diagnostic !== 'object' || !diagnostic.code) continue;
      const source = diagnostic.source;
      // The page's own reading could not follow a target that the whole analysis then found.
      if (diagnostic.code === 'JSP_UNRESOLVED' && foundAt.has(`${source?.file}:${source?.line}`))
        continue;
      // One missing setting, not one open point for every address.
      if (diagnostic.code === 'CONTEXT_PATH_UNSPECIFIED') {
        contextless = true;
        continue;
      }
      const key = `${code(diagnostic.code)}|${diagnostic.confidence || '—'}`;
      notes.set(key, [...(notes.get(key) || []), this.at(diagnostic.source)]);
    }
    out.push(
      rows.size
        ? compact(
            ['項目', '類型', '狀態', '未解析的內容', '來源'],
            [...rows.values()]
              .map((r) => [r.who.join('、'), ...r.cells])
              .sort((a, b) => order(a[1], b[1]) || order(a.join(), b.join())),
            3,
          )
        : '沒有未解析的項目。',
    );
    if (contextless)
      out.push(
        '沒有設定部署的 context path;這份文件的網址都從應用程式根目錄寫起,不影響 API 的對應。',
      );
    if (notes.size)
      out.push(
        '分析診斷:',
        compact(
          ['診斷', '狀態', '來源'],
          [...notes]
            .sort(([a], [b]) => order(a, b))
            .map(([key, places]) => [...key.split('|'), joined([...places].sort(order), ' ')]),
          2,
        ),
      );
    const lost = [...this.endpoints, ...this.jobs.map((j) => j.node), ...this.screens].filter(
      (n) =>
        unfollowedCalls(n).length ||
        (this.handlersOf.get(n.id) || []).some((h) => unfollowedCalls(h).length),
    );
    if (lost.length)
      out.push(
        `有追不到的後端呼叫(內容寫在各自的位置):${lost.map((n) => this.ref(n.id)).join('、')}`,
      );
    const gaps = [
      ...this.objects
        .filter((o) => o.kind === 'UNRESOLVED_SQL' || o.dynamic)
        .map((o) => this.ref(o.node.id)),
      ...this.services
        .filter((s) => s.node.confidence !== 'CONFIRMED' || !s.response.length)
        .map((s) => this.ref(s.node.id)),
    ];
    if (gaps.length) out.push(`資料表或外部服務有沒能確定的部分:${joined(gaps)}`);
    const settings = new Map<string, { cells: string[]; count: number }>();
    for (const item of [...graph.nodes, ...(graph.behaviors || [])])
      for (const e of (item.evidence || []) as Evidence[]) {
        // Which parser read a line says nothing about the application.
        const fields = evidenceFields(e).filter(([key]) => key !== '解析器名稱');
        if (!fields.length) continue;
        const cells = [
            fields.map(([key, value]) => `${key} ${code(value, e.source)}`).join(';'),
            this.at(e.source) || '—',
          ],
          key = cells.join('|'),
          row = settings.get(key) || { cells, count: 0 };
        row.count++;
        settings.set(key, row);
      }
    if (settings.size)
      out.push(
        '採用的設定值:',
        table(
          ['設定', '來源', '用到的項目數'],
          [...settings.values()]
            .map((r) => [...r.cells, String(r.count)])
            .sort((a, b) => order(a.join(), b.join())),
        ),
      );
    return out;
  }
  /** An API for whoever needs only its name and place, in the overview's index. */
  apiRow(n: Node): string[] {
    const direct = apiDecision(this.state, n.id);
    return [
      this.ref(n.id),
      code(this.endpointLabel(n), n.source),
      direct === 'UNDECIDED' ? this.usage.get(n.id)!.status : direct,
      joined(
        [...accessRules(n), ...(this.handlersOf.get(n.id) || []).flatMap(accessRules)]
          .filter((r) => r.effect !== 'CHOICE')
          .map((r) => code(r.rule) + (r.effect === 'ALTERNATIVE' ? ' 或其他條件' : '')),
      ),
    ];
  }
  screenRow(n: Node): string[] {
    return [
      this.ref(n.id),
      code(n.name, n.source),
      code(this.route(n.id)),
      this.screenTag(n.id).replace(/[[\]]/g, ''),
    ];
  }
  /** The feature an API belongs to: its callers', else that of the pages it shows, else its class's. */
  apiFeature(n: Node): Feature | undefined {
    const of = (ids: string[]) =>
        unique(ids.map((id) => this.featureOf.get(id)).filter((f) => !!f)),
      called = of(this.usage.get(n.id)!.callers.map((c) => c.screenId));
    if (called.length === 1) return called[0];
    const handlers = this.handlersOf.get(n.id) || [],
      shown = of(
        (this.graph.relationships || [])
          .filter(
            (e) =>
              ['RENDERS', 'FORWARDS_TO'].includes(e.type) && handlers.some((h) => h.id === e.from),
          )
          .map((e) => e.to),
      );
    if (shown.length === 1) return shown[0];
    if (called.length) return undefined;
    const classes = new Set(handlers.map((h) => h.source?.file)),
      near = of(
        (this.graph.relationships || [])
          .filter((e) => e.type === 'RENDERS' && classes.has(this.nodes.get(e.from)?.source?.file))
          .map((e) => e.to),
      );
    return near.length === 1 ? near[0] : undefined;
  }
}

interface PageOutcome {
  when: string;
  texts: string[];
  to: string[];
}
/** What a request can answer besides its normal page (ADR 0194); malformed entries are left out. */
function pageOutcomes(handler: Node): PageOutcome[] {
  const words = (value: unknown, name: boolean) =>
    Object.entries(value && typeof value === 'object' ? value : {})
      .filter((e): e is [string, string] => typeof e[1] === 'string')
      .map(([key, text]) => (name ? `${key}: ${text}` : text));
  try {
    const list = JSON.parse(handler.attributes.pageOutcomes || '[]');
    if (!Array.isArray(list)) return [];
    return list
      .filter((o) => !!o && typeof o === 'object')
      .map((o) => ({
        when: typeof o.when === 'string' ? o.when : '',
        texts: [...words(o.model, false), ...words(o.fields, true)],
        to: Array.isArray(o.to) ? o.to.filter((id: unknown) => typeof id === 'string') : [],
      }));
  } catch {
    return [];
  }
}

interface ContractField {
  name: string;
  type?: string;
  location?: string;
  required?: boolean;
  source?: Source;
  confidence?: string;
}
interface ContractBody {
  status?: string;
  contentType?: string;
  bodyType?: string;
  fields?: ContractField[];
}

function mostUsed(files: (string | undefined)[]): string | undefined {
  const counts = new Map<string, number>();
  for (const file of files) if (file) counts.set(file, (counts.get(file) || 0) + 1);
  return [...counts].sort(([a, x], [b, y]) => y - x || order(a, b))[0]?.[0];
}

/** The role names an access expression mentions. */
export function rolesIn(expression: string): string[] {
  const found = new Set<string>();
  for (const call of expression.matchAll(
    /has(?:Any)?(?:Role|Authority|Roles)\s*\(([^()]*)\)|isUserInRole\s*\(([^()]*)\)/g,
  ))
    for (const name of (call[1] || call[2] || '').split(','))
      if (/^\s*["'\\]*[\w.-]+["'\\]*\s*$/.test(name)) found.add(name.replace(/["'\\\s]/g, ''));
  for (const role of expression.matchAll(/\bROLE_\w+/g)) found.add(role[0]);
  return [...found];
}

/** A path from one file of the delivery folder to another. */
export function relative(from: string, to: string): string {
  const a = from.split('/').slice(0, -1),
    b = to.split('/');
  let same = 0;
  while (same < a.length && same < b.length - 1 && a[same] === b[same]) same++;
  return [...a.slice(same).map(() => '..'), ...b.slice(same)].join('/');
}
export { visible };
