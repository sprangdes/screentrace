import { DataAction, behaviorDataAction } from './simulation-data';
import { Payload, ElementRecord, Behavior, Evidence, Rule } from './contracts';
import { permitsRender, requestPaths, screenScopes } from './request-outcomes';
export interface Intent {
  event?: string;
  tag: string;
  href?: string;
  valid?: boolean;
  uncheckedRequired?: boolean;
  /** A required text field or list is still blank, so a browser would not send the form. */
  blankRequired?: boolean;
  dialogIds?: string[];
  componentId?: string;
  /** The page plan already played the element's scripts; only its own action is left (ADR 0192). */
  planned?: boolean;
}
export type SimulationReason =
  | 'NO_GRAPH_COMPONENT'
  | 'AMBIGUOUS_CANDIDATES'
  | 'ANCHOR_MISSING'
  | 'DYNAMIC_OR_UNRESOLVED_SOURCE'
  | 'OTHER'
  | 'NO_KNOWN_BEHAVIOR'
  | 'BEHAVIOR_AMBIGUOUS'
  | 'DESTINATION_UNRESOLVED'
  | 'UNSUPPORTED_SIMULATION';
export interface Effect {
  inputProjection?: Record<string, string>;
  feedback?: Record<string, string>;
  /** Every handler on the way reaches this screen by its unguarded return. */
  mainThrough?: boolean;
  /** What the same request can answer instead: validation and business errors (ADR 0194). */
  alternatives?: Effect[];
  dataAction?: DataAction;
  checks?: {
    kind: 'required' | 'selection';
    selector: string;
    message: string;
    maximumMessage?: string;
    min?: number;
    max?: number;
  }[];
  kind:
    | 'gate'
    | 'navigate'
    | 'form'
    | 'dialog'
    | 'api'
    | 'choices'
    | 'unknown'
    | 'external'
    | 'invalid'
    | 'ui'
    | 'message'
    | 'sequence'
    | 'confirm';
  targetId?: string;
  label?: string;
  expression?: string;
  message?: string;
  method?: string;
  path?: string;
  resolution?: string;
  evidence?: Evidence[];
  choices?: Effect[];
  rules?: Rule[];
  componentId?: string;
  simulatable?: boolean;
  reason?: SimulationReason;
  pattern?: string;
  flags?: string;
  days?: number;
  inputSelector?: string;
  fallbackSelector?: string;
  inputTag?: string;
  property?: string;
  relative?: string;
  when?: { selector: string; value: string };
  condition?: string;
  operation?: string;
  selector?: string;
  value?: string;
  index?: number;
  callback?: string;
  callbackId?: string;
  order?: number;
  format?: string;
}
const compare = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0);
const unknown = (expression?: string, message = '靜態分析無法確認這個操作'): Effect => ({
  kind: 'unknown',
  expression,
  message,
});
/** Read only the candidate list emitted by our graph producers, never arbitrary
 * mentions of IDs, URL similarity, selector text or DOM order. */
function candidates(b: Behavior): string[] {
  const ids = new Set<string>();
  for (const e of b.evidence || [])
    for (const match of (e.detail || '').matchAll(/(?:全部)?候選[：=]\[([^\]]*)\]/g))
      for (const id of match[1]
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean))
        ids.add(id);
  return [...ids].sort();
}
function state(b: Behavior): string {
  const projection = (b.evidence || []).find(
    (e) =>
      ['RouteTemplateInference', 'StrutsDispatchResolution'].includes(e.parser) &&
      ['INFERRED', 'AMBIGUOUS'].includes(e.resolution),
  );
  if (projection) return projection.resolution;
  const url = (b.evidence || []).filter(
    (e) => e.parser === 'UrlResolution' && e.detail?.startsWith('原始 URL='),
  );
  const records = url.length
    ? url
    : (b.evidence || []).filter(
        (e) => !(e.parser === 'UrlResolution' && e.detail?.startsWith('來源=')),
      );
  const states = records.map((e) => e.resolution);
  return states.includes('AMBIGUOUS')
    ? 'AMBIGUOUS'
    : b.targetId && states.includes('CONFIRMED')
      ? 'CONFIRMED'
      : b.targetId && states.includes('INFERRED')
        ? 'INFERRED'
        : 'UNRESOLVED';
}
function screens(payload: Payload, targetId: string, paths: string[]): Effect[] {
  const nodes = new Map(payload.graph.nodes.map((n) => [n.id, n])),
    edges = payload.graph.relationships || [],
    result = new Map<string, Effect>();
  const visit = (
    id: string,
    proof: Evidence[],
    resolution: string,
    seen: Set<string>,
    depth: number,
    through = true,
  ) => {
    if (seen.has(id)) return;
    const node = nodes.get(id);
    if (!node) {
      result.set(id, {
        ...unknown(),
        targetId: id,
        label: id,
        resolution: 'UNRESOLVED',
        evidence: proof,
      });
      return;
    }
    if (depth > 10 || !['CONFIRMED', 'INFERRED', 'AMBIGUOUS'].includes(node.confidence)) {
      result.set(id, {
        ...unknown(),
        targetId: id,
        label: node.name,
        resolution: 'UNRESOLVED',
        evidence: proof,
      });
      return;
    }
    if (node.type === 'HANDLER' && Number(node.attributes?.unresolvedReturnCount) > 0) {
      result.set('unresolved-return:' + id, {
        ...unknown(undefined, '此處另有無法靜態確認的回傳分支'),
        label: '無法確認的回傳分支',
        resolution: 'UNRESOLVED',
        evidence: node.evidence as Evidence[],
      });
    }
    if (node.type === 'SCREEN') {
      const key = JSON.stringify([id, resolution, proof]);
      result.set(key, {
        kind: 'navigate',
        targetId: id,
        label:
          node.name + (node.attributes.jspStateLabel ? `（${node.attributes.jspStateLabel}）` : ''),
        resolution,
        evidence: proof,
        ...(through ? { mainThrough: true } : {}),
      });
      return;
    }
    const next = new Set(seen);
    next.add(id);
    for (const edge of edges.filter(
      (e) =>
        e.from === id &&
        ['HANDLED_BY', 'RENDERS', 'FORWARDS_TO', 'NAVIGATES_TO'].includes(e.type) &&
        permitsRender(e, targetId, paths),
    )) {
      const evidence = (edge.evidence || []).filter(
        (item) =>
          (item.parser !== 'SpringSuccessRedirect' && item.parser !== 'SpringMainPath') ||
          (item.parser === 'SpringMainPath' &&
            depth === 1 &&
            (item.detail || '').startsWith(
              `方法=${node.attributes.class}.${node.attributes.method}；`,
            )) ||
          (depth === 1 &&
            edge.type === 'FORWARDS_TO' &&
            item.source?.file === edge.source?.file &&
            item.source?.line === edge.source?.line),
      );
      if (!['CONFIRMED', 'INFERRED', 'AMBIGUOUS'].includes(edge.confidence)) {
        const target = nodes.get(edge.to);
        result.set(edge.id, {
          ...unknown(),
          targetId: edge.to,
          label: target?.name || edge.to,
          resolution: 'UNRESOLVED',
          evidence: [...proof, ...evidence],
        });
        continue;
      }
      visit(
        edge.to,
        [...proof, ...evidence],
        edge.confidence === 'AMBIGUOUS'
          ? 'AMBIGUOUS'
          : resolution === 'AMBIGUOUS'
            ? resolution
            : edge.confidence === 'INFERRED'
              ? 'INFERRED'
              : resolution,
        next,
        depth + 1,
        through && mainReturns(edge.evidence || []),
      );
    }
  };
  visit(targetId, [], nodes.get(targetId)?.confidence || 'CONFIRMED', new Set(), 0);
  return [...result.values()].sort(
    (a, b) =>
      compare(a.targetId || '', b.targetId || '') || compare(JSON.stringify(a), JSON.stringify(b)),
  );
}
/** Whether every controller return on this edge is its method's unguarded one. */
function mainReturns(evidence: Evidence[]): boolean {
  const methods = (parser: string, pattern: RegExp) =>
    new Set(
      evidence
        .filter((e) => e.parser === parser)
        .map((e) => pattern.exec(e.detail || '')?.[1])
        .filter(Boolean),
    );
  const main = methods('SpringMainPath', /方法=([^；]+)/);
  return [...methods('SpringControllerReturns', /；方法=([^；]+)/)].every((m) => main.has(m));
}
function serverRules(payload: Payload, endpoint: string): Rule[] {
  return (payload.graph.validationRules || []).filter((r) => {
    if (r.layer !== 'SERVER') return false;
    try {
      const ids = JSON.parse(r.parameters?.endpointIds || '[]');
      return Array.isArray(ids) && ids.includes(endpoint);
    } catch {
      return false;
    }
  });
}
/** Where a request to this endpoint leads: one screen, or the possible ones to choose from. */
export function screenOutcomes(payload: Payload, endpoint: string): Effect {
  const node = payload.graph.nodes.find((n) => n.id === endpoint);
  return finalize(
    effect(
      payload,
      {
        id: '',
        type: node?.attributes.httpMethod === 'POST' ? 'SUBMIT_FORM' : 'NAVIGATE',
        evidence: [],
      } as unknown as Behavior,
      endpoint,
      { tag: 'a' },
      'INFERRED',
    ),
  );
}
export function staticAction(b: Behavior): Effect | undefined {
  for (const proof of b.evidence || [])
    if (proof.parser === 'AcornStaticAnalyzer' && proof.detail)
      try {
        const item = JSON.parse(proof.detail);
        if (
          !['CONFIRMED', 'INFERRED'].includes(item.status) ||
          (b.guard &&
            !b.parentId &&
            !(
              b.event === 'change' &&
              item.operation === 'filterVisibility' &&
              item.guardChecked === true
            ))
        )
          continue;
        if (
          item.operation === 'workflowGate' &&
          Array.isArray(item.checks) &&
          item.checks.length > 0 &&
          item.checks.length <= 32 &&
          item.checks.every(
            (c: any) =>
              ['required', 'selection'].includes(c.kind) &&
              typeof c.selector === 'string' &&
              c.selector.length <= 512 &&
              typeof c.message === 'string' &&
              (c.kind !== 'selection' ||
                (c.min === 1 && c.max === 1 && typeof c.maximumMessage === 'string')),
          )
        )
          return { kind: 'gate', checks: item.checks, evidence: b.evidence };
        if (
          item.operation === 'confirm' &&
          item.cancelsDefault === true &&
          typeof item.message === 'string' &&
          !b.parentId
        )
          return { kind: 'confirm', message: item.message, evidence: b.evidence };
        if (item.operation === 'message' && typeof item.message === 'string')
          return {
            kind: 'message',
            message: item.message,
            label: item.message,
            callback: b.parentId ? b.event : undefined,
            callbackId: b.parentId,
            order: item.order,
            evidence: b.evidence,
          };
        if (
          [
            'toggleDisplay',
            'toggleDisclosure',
            'keyFilter',
            'dateMin',
            'classAdd',
            'classRemove',
            'classToggle',
            'show',
            'hide',
            'toggle',
            'setValue',
            'setText',
            'setStyle',
            'filterVisibility',
            'datePicker',
            'reload',
            'print',
            'preventSubmit',
          ].includes(item.operation)
        )
          return {
            kind: 'ui',
            pattern: item.pattern,
            flags: item.flags,
            days: item.days,
            inputSelector: item.inputSelector,
            fallbackSelector: item.fallbackSelector,
            inputTag: item.inputTag,
            condition: b.guard,
            property: item.property,
            relative: item.relative,
            when: item.when,
            operation: item.operation,
            selector: item.selector,
            value: item.value,
            index: item.index,
            format: item.format,
            label: item.title,
            callback: b.parentId ? b.event : undefined,
            callbackId: b.parentId,
            order: item.order,
            evidence: b.evidence,
          };
      } catch {}
  return undefined;
}
interface PageOutcome {
  model?: Record<string, string>;
  fields?: Record<string, string>;
  when?: string;
  main?: boolean;
  to: string[];
}
function pageOutcomes(payload: Payload, endpoint: string): PageOutcome[] {
  const handlers = (payload.graph.relationships || [])
    .filter((e) => e.type === 'HANDLED_BY' && e.from === endpoint)
    .map((e) => e.to);
  return payload.graph.nodes
    .filter((n) => handlers.includes(n.id) && n.attributes.pageOutcomes)
    .flatMap((n) => {
      try {
        const raw = JSON.parse(n.attributes.pageOutcomes);
        return Array.isArray(raw) ? raw.slice(0, 16) : [];
      } catch {
        return [];
      }
    });
}
/** The texts of an outcome; field messages are keyed `#field`. */
function outcomeFeedback(outcome: PageOutcome): Record<string, string> {
  const values: Record<string, string> = Object.create(null);
  for (const [key, value] of Object.entries(outcome.model || {}))
    if (/^[A-Za-z_]\w*$/.test(key) && typeof value === 'string') values[key] = value;
  for (const [key, value] of Object.entries(outcome.fields || {}))
    if (typeof value === 'string') values['#' + key] = value;
  return values;
}
/** The file a request answers with (ADR 0194): "" when its name is not known, undefined when none. */
function downloaded(payload: Payload, endpoint: string): string | undefined {
  const handlers = (payload.graph.relationships || [])
    .filter((e) => e.from === endpoint && e.type === 'HANDLED_BY')
    .map((e) => payload.graph.nodes.find((n) => n.id === e.to)?.attributes.download);
  return handlers.length === 1 ? handlers[0] : undefined;
}
/** Adds what else the request can answer to its result, and the normal result's own message. */
function withOutcomes(payload: Payload, endpoint: string, result: Effect): Effect {
  const known = pageOutcomes(payload, endpoint);
  if (!known.length) return result;
  const titles = new Map(payload.graph.nodes.map((n) => [n.id, n.name]));
  const others = known
    .filter((o) => !o.main)
    .flatMap((o) =>
      // Both modes of a page are weighed together: a new entry that fails stays a new entry.
      continueJourney(
        payload,
        o.to.flatMap((to) => screens(payload, to, [])),
      )
        .filter((s) => s.kind === 'navigate' && s.targetId)
        // An answer that can reach several pages stays on the one the request came from.
        .sort((a, b) => Number(b.targetId === journeyScreen) - Number(a.targetId === journeyScreen))
        .slice(0, 1)
        .map((target): Effect => {
          const feedback = outcomeFeedback(o),
            text = [...new Set(Object.values(feedback))].slice(0, 3).join('；');
          return {
            kind: 'navigate',
            targetId: target.targetId,
            label: `${titles.get(target.targetId!) || target.label}：${text}`,
            message: o.fields ? `輸入檢核未通過：${text}` : text,
            feedback,
            when: undefined,
            expression: o.when,
            resolution: 'INFERRED',
          };
        }),
    );
  const attach = (item: Effect): Effect => {
    if (item.kind !== 'navigate') return item;
    const main = known.find(
      (o) =>
        o.main && o.to.some((to) => to === item.targetId || sameFamily(payload, to, item.targetId)),
    );
    const feedback = main && { ...outcomeFeedback(main), ...item.feedback };
    return {
      ...item,
      ...(feedback
        ? { feedback, message: item.message || Object.values(feedback).join('；') }
        : {}),
      alternatives: others,
    };
  };
  // A box left unchecked stops in the browser; the server's own answers stay available (ADR 0196).
  if (result.kind === 'invalid' && !result.choices?.length)
    return { ...result, alternatives: others };
  return result.kind === 'navigate'
    ? attach(result)
    : ['form', 'choices', 'invalid'].includes(result.kind)
      ? { ...result, choices: result.choices?.map(attach) }
      : result;
}
function sameFamily(payload: Payload, a?: string, b?: string): boolean {
  const base = (id?: string) =>
    payload.graph.nodes.find((n) => n.id === id)?.attributes.stateVariantOf || id;
  return base(a) === base(b);
}
function effect(
  payload: Payload,
  b: Behavior,
  targetId: string,
  intent: Intent,
  resolution: string,
): Effect {
  const result = requestEffect(payload, b, targetId, intent, resolution);
  return ['NAVIGATE', 'SUBMIT_FORM'].includes(b.type)
    ? withOutcomes(payload, targetId, result)
    : result;
}
function requestEffect(
  payload: Payload,
  b: Behavior,
  targetId: string,
  intent: Intent,
  resolution: string,
): Effect {
  const node = payload.graph.nodes.find((n) => n.id === targetId);
  if (!node || !['CONFIRMED', 'INFERRED', 'AMBIGUOUS'].includes(node.confidence))
    return {
      ...unknown(b.expression, b.type === 'OPEN_DIALOG' ? '彈窗內容無法從靜態分析重建' : undefined),
      targetId,
      label: node?.name || targetId,
      evidence: b.evidence,
      resolution: 'UNRESOLVED',
      reason: 'DESTINATION_UNRESOLVED',
    };
  if (b.type === 'CALL_API')
    return node.type === 'ENDPOINT'
      ? {
          kind: 'api',
          targetId,
          label: node.name,
          ...(node.attributes.externalLogin === 'true'
            ? {
                message: `外部登入：${node.name} → ${node.attributes.externalLoginReturns ? `回到 ${node.attributes.externalLoginReturns.split('\u001f').join('、')}` : '導回路徑無法確定'}`,
              }
            : {}),
          method: node.attributes.httpMethod || 'ANY',
          path: node.attributes.path || node.attributes.route || node.name,
          resolution,
          evidence: b.evidence,
        }
      : unknown(b.expression);
  if (b.type === 'OPEN_DIALOG')
    return node.type === 'COMPONENT' &&
      node.attributes.kind === 'MODAL' &&
      intent.dialogIds?.includes(targetId)
      ? { kind: 'dialog', targetId, label: node.name, resolution, evidence: b.evidence }
      : unknown(b.expression, '彈窗內容無法從靜態分析重建');
  if (!['NAVIGATE', 'SUBMIT_FORM'].includes(b.type))
    return unknown(b.expression, '這個操作的結果取決於頁面腳本，靜態分析無法確認');
  const file = downloaded(payload, targetId);
  if (file !== undefined)
    return {
      kind: 'message',
      operation: 'download',
      message: `下載檔案${file ? `：${file}` : ''}（不會真的下載）`,
      resolution,
      evidence: b.evidence,
    };
  const trigger = payload.graph.nodes.find((n) => n.id === b.triggerId);
  const transitions = jspTransitions(payload, b, targetId);
  const transitionNotice = transitions.length ? successNotice(payload, targetId) : undefined;
  const outcomes = continueJourney(
    payload,
    transitions.length
      ? transitions.flatMap((edge) => screens(payload, edge.to, []))
      : screens(payload, targetId, requestPaths(targetId, trigger, b.evidence || [])),
    transitions.length > 0,
  );
  if (!outcomes.length)
    return {
      ...unknown(b.expression),
      targetId,
      label: node.name,
      evidence: b.evidence,
      resolution,
      reason: 'DESTINATION_UNRESOLVED',
    };
  for (const item of outcomes) {
    if (transitionNotice && !item.message) item.message = transitionNotice;
    item.dataAction = behaviorDataAction(payload, b, targetId);
    item.resolution = item.resolution === 'CONFIRMED' ? resolution : item.resolution;
    item.evidence = [...(b.evidence || []), ...(item.evidence || [])];
    for (const proof of item.evidence)
      if (proof.parser === 'ReactAudienceTarget')
        try {
          const target = JSON.parse(proof.detail || 'null');
          if (target?.targetId === item.targetId && typeof target.condition === 'string')
            item.condition = target.condition;
        } catch {}
    for (const proof of item.evidence)
      if (
        proof.parser === 'SpringModelFeedback' &&
        ['CONFIRMED', 'INFERRED'].includes(proof.resolution)
      )
        try {
          const value = JSON.parse(proof.detail || 'null');
          if (
            value?.version === 1 &&
            value.values &&
            Object.entries(value.values).every(
              ([k, v]) =>
                /^[A-Za-z_][\w]*$/.test(k) &&
                !['__proto__', 'constructor', 'prototype'].includes(k) &&
                typeof v === 'string' &&
                v.length <= 4000,
            )
          )
            item.feedback = { ...item.feedback, ...value.values };
        } catch {}
    for (const proof of item.evidence)
      if (proof.parser === 'SpringSubmittedModel' && proof.resolution === 'INFERRED')
        try {
          const value = JSON.parse(proof.detail || 'null');
          if (
            value?.version === 1 &&
            value.scope === 'submitted-binding-demo' &&
            value.fields &&
            Object.keys(value.fields).length <= 64 &&
            Object.entries(value.fields).every(
              ([key, input]) =>
                /^[A-Za-z_][\w]*\.[A-Za-z_][\w]*$/.test(key) &&
                key
                  .split('.')
                  .every((k) => !['__proto__', 'constructor', 'prototype'].includes(k)) &&
                typeof input === 'string' &&
                /^[A-Za-z_][\w]*$/.test(input) &&
                !['__proto__', 'constructor', 'prototype'].includes(input),
            )
          )
            item.inputProjection = value.fields;
        } catch {}
    if (item.feedback) item.label += ' · ' + Object.values(item.feedback).join('；');
  }
  if (outcomes.some((i) => i.dataAction?.conditional)) {
    for (const item of [...outcomes])
      if (item.dataAction?.conditional) {
        outcomes.push({
          ...item,
          dataAction: undefined,
          label: (item.label || '') + ' · 示範例外路徑（不寫入資料）',
        });
        item.label += ' · 示範成功路徑';
      }
  }
  if (b.type === 'SUBMIT_FORM') {
    const distinct = new Map<string, Effect>();
    for (const outcome of outcomes) {
      const { evidence, ...presentation } = outcome;
      const key = JSON.stringify(presentation);
      const previous = distinct.get(key);
      if (previous) previous.evidence = [...(previous.evidence || []), ...(evidence || [])];
      else distinct.set(key, outcome);
    }
    const choices = [...distinct.values()];
    const success = choices.filter(
      (outcome) =>
        outcome.kind === 'navigate' &&
        outcome.resolution !== 'AMBIGUOUS' &&
        !outcome.condition &&
        !outcome.dataAction?.conditional &&
        outcome.evidence?.some((proof) => proof.parser === 'SpringSuccessRedirect'),
    );
    if (node.attributes.httpMethod === 'POST' && success.length === 1) {
      if (intent.uncheckedRequired)
        return { kind: 'invalid', message: '請勾選必填的確認項目後再送出。' };
      return {
        ...success[0],
        message: success[0].evidence?.find((proof) => proof.parser === 'SpringSuccessRedirect')
          ?.detail,
      };
    }
    const main = mainPath(choices);
    if (!success.length && main) {
      if (intent.uncheckedRequired)
        return { kind: 'invalid', message: '請勾選必填的確認項目後再送出。' };
      return main;
    }
    return {
      kind: 'form',
      targetId,
      label: node.name,
      method: node.attributes.httpMethod || 'ANY',
      path: node.attributes.path || node.attributes.route || node.name,
      resolution,
      evidence: b.evidence,
      choices,
      rules: serverRules(payload, targetId),
    };
  }
  if (
    outcomes.length === 1 &&
    (outcomes[0].resolution !== 'AMBIGUOUS' ||
      (resolution === 'AMBIGUOUS' && node.type === 'SCREEN'))
  )
    return outcomes[0];
  const main = mainPath(outcomes);
  if (main) return main;
  // Outcomes split by the handler's own branches say which branch leads where (ADR 0185).
  const branches = outcomes.map((item) => handlerBranch(item.evidence || []));
  const labelled = branches.some(Boolean);
  if (labelled)
    outcomes.forEach((item, i) => {
      item.label = `${item.label || ''}（${branches[i] ? '當 ' + branches[i] : '其他情況'}）`;
    });
  return {
    kind: 'choices',
    choices: outcomes,
    expression: labelled ? undefined : b.expression,
    message: '有多個可能目的，請選擇；系統不會替你決定',
  };
}
/**
 * The browser stops at a blank required field; the result once it is filled stays one click away.
 * Only a single known result stops here: candidates stay listed as before (ADR 0085).
 */
function blankStop(intent: Intent, result: Effect): Effect {
  const only = result.kind === 'form' && result.choices?.length === 1 ? result.choices[0] : result;
  return intent.blankRequired && only.kind === 'navigate' && only.resolution !== 'AMBIGUOUS'
    ? { kind: 'invalid', message: '請填寫必填欄位；瀏覽器會停在本頁。', choices: [result] }
    : result;
}
/**
 * The handler's unguarded return (no if, catch, switch or loop around it) is what the request does
 * normally; guard and error branches are named in the notice (ADR 0186).
 */
function mainPath(outcomes: Effect[]): Effect | undefined {
  const main = outcomes.filter(
    (o) =>
      o.kind === 'navigate' &&
      o.resolution !== 'AMBIGUOUS' &&
      !o.condition &&
      !o.dataAction?.conditional &&
      o.evidence?.some((proof) => proof.parser === 'SpringMainPath'),
  );
  // A redirect to a request with its own guard ends, normally, at that request's own main return.
  if (new Set(main.map((o) => o.targetId)).size > 1) {
    const through = main.filter((o) => o.mainThrough);
    if (through.length) main.splice(0, main.length, ...through);
  }
  if (new Set(main.map((o) => o.targetId)).size !== 1) return undefined;
  const others = [
    ...new Set(
      outcomes
        .filter((o) => o.targetId !== main[0].targetId || o.feedback)
        .filter((o) => !main.includes(o))
        .map((o) => o.label || o.targetId || ''),
    ),
  ].filter(Boolean);
  const success = main[0].evidence?.find((p) => p.parser === 'SpringSuccessRedirect')?.detail;
  return {
    ...main[0],
    message: success
      ? success + (others.length ? `（其他情況可能前往：${others.join('、')}）` : '')
      : others.length
        ? `正常流程；其他情況可能前往：${others.join('、')}`
        : undefined,
  };
}
/** The first controller return condition on the way to an outcome, when the source states one. */
function handlerBranch(evidence: Evidence[]): string | undefined {
  const proof = evidence.find((item) => item.parser === 'SpringControllerReturns');
  const condition = /；條件=(.+)$/.exec(proof?.detail || '')?.[1]?.trim();
  if (!condition || condition.includes('未求值')) return undefined;
  return condition.replace(/^\((.*)\)$/, '$1');
}
/** Same bounded callback-root and event selection used by simulation and explanation. */
function componentBehaviors(payload: Payload, component: string): Behavior[] {
  const byId = new Map((payload.graph.behaviors || []).map((b) => [b.id, b]));
  const root = (b: Behavior) => {
    let cursor = b;
    const seen = new Set<string>();
    for (let depth = 0; !cursor.triggerId && cursor.parentId && depth < 10; depth++) {
      if (seen.has(cursor.id)) return undefined;
      seen.add(cursor.id);
      const parent = byId.get(cursor.parentId);
      if (!parent) return undefined;
      cursor = parent;
    }
    return cursor.triggerId;
  };

  return (payload.graph.behaviors || []).filter((b) => root(b) === component);
}
function jspTransitions(payload: Payload, b: Behavior, endpoint: string) {
  return (payload.graph.relationships || []).filter(
    (edge) =>
      edge.from === b.triggerId &&
      edge.type === 'NAVIGATES_TO' &&
      edge.evidence?.some((e) => e.parser === 'JspStateTransition' && e.detail === endpoint),
  );
}
function applicable(b: Behavior, intent: Intent): boolean {
  if (intent.event && !b.parentId)
    return !b.event || b.event === intent.event || b.event.split('.')[0] === intent.event;
  return (
    !b.event ||
    !!b.parentId ||
    (intent.tag === 'form'
      ? b.event === 'submit' || (b.type === 'SUBMIT_FORM' && b.event === 'click')
      : ['click', 'change'].includes(b.event) ||
        (['button', 'input'].includes(intent.tag) &&
          b.type === 'SUBMIT_FORM' &&
          b.event === 'submit'))
  );
}
function simulateRaw(
  payload: Payload,
  screenId: string,
  record: Partial<ElementRecord> | undefined,
  intent: Intent,
): Effect {
  if (intent.tag === 'a' && /^(https?:)?\/\//i.test((intent.href || '').trim()))
    return { kind: 'external', message: '外部連結（不會開啟）' };
  if (
    intent.tag === 'a' &&
    /^javascript:/i.test((intent.href || '').replace(/[\u0000-\u0020]/g, ''))
  )
    return unknown(intent.href);
  if (intent.tag === 'form' && intent.valid === false)
    return { kind: 'invalid', message: '原生檢核未通過，請完成必填欄位與格式' };
  if (!record || record.componentResolution === 'UNRESOLVED')
    return {
      ...unknown(),
      reason:
        record?.unmappedReason ||
        (record?.componentResolution === 'UNRESOLVED'
          ? 'DYNAMIC_OR_UNRESOLVED_SOURCE'
          : 'NO_GRAPH_COMPONENT'),
    };
  if (record.componentResolution === 'AMBIGUOUS' && !intent.componentId) {
    const choices = (record.graphComponentCandidates || []).map((componentId) => {
      const resolved = simulateRaw(payload, screenId, record, { ...intent, componentId });
      resolved.componentId = componentId;
      return resolved;
    });
    return {
      kind: 'choices',
      message: '元素有多個圖元件候選，請選擇；靜態分析無法確認唯一對應',
      reason: 'AMBIGUOUS_CANDIDATES',
      choices,
    };
  }
  const component = intent.componentId || record.graphComponentId;
  if (!component || (intent.componentId && !record.graphComponentCandidates?.includes(component)))
    return { ...unknown(), reason: 'NO_GRAPH_COMPONENT' };
  if (
    !(payload.graph.relationships || []).some(
      (e) => e.type === 'CONTAINS' && e.from === screenId && e.to === component,
    )
  )
    return { ...unknown(), reason: 'NO_GRAPH_COMPONENT' };
  const all = componentBehaviors(payload, component),
    behaviors = all.filter(
      (b) =>
        applicable(b, intent) &&
        !(intent.planned && b.evidence?.some((e) => e.parser === 'AcornStaticAnalyzer')),
    );
  const effects: Effect[] = [];
  for (const b of behaviors) {
    const action = staticAction(b);
    if (action) {
      effects.push(action);
      continue;
    }
    const resolution = state(b);
    const allowed = screenScopes(payload.graph.relationships || []).get(
      screenId + '\u0000' + component,
    );
    const narrowed = allowed && candidates(b).filter((id) => allowed.has(id));
    if (resolution === 'AMBIGUOUS' && narrowed?.length === 1) {
      // The screen's model facts leave one literal URL alternative (ADR 0185).
      effects.push(effect(payload, b, narrowed[0], intent, 'INFERRED'));
      continue;
    }
    if (resolution === 'AMBIGUOUS') {
      const ids = narrowed?.length ? narrowed : candidates(b);
      const outcomes = ids.map((id) => effect(payload, b, id, intent, 'AMBIGUOUS'));
      const leaves = choiceLeaves(outcomes);
      if (
        b.type === 'NAVIGATE' &&
        !b.guard &&
        !b.condition &&
        ids.length > 1 &&
        leaves.length &&
        leaves.every(
          (leaf) =>
            leaf.kind === 'navigate' &&
            leaf.targetId === leaves[0].targetId &&
            !leaf.condition &&
            !leaf.dataAction &&
            !leaf.feedback &&
            !leaf.inputProjection,
        ) &&
        b.evidence?.some((e) => e.parser === 'JspRequestPath')
      ) {
        effects.push({
          ...leaves[0],
          resolution: 'INFERRED',
          evidence: leaves.flatMap((leaf) => leaf.evidence || []),
        });
        continue;
      }
      const named = alternativeConditions(b, ids);
      if (named)
        outcomes.forEach((outcome, i) => {
          for (const item of outcome.kind === 'choices' ? outcome.choices || [] : [outcome])
            item.label = `${item.label || ''}（${named[i]}）`;
        });
      effects.push({
        kind: 'choices',
        message: '有多個候選，請選擇；系統不會替你決定',
        expression: named ? undefined : b.expression,
        evidence: b.evidence,
        reason: 'BEHAVIOR_AMBIGUOUS',
        choices: outcomes.flatMap((outcome) => {
          return b.type === 'SUBMIT_FORM' &&
            payload.graph.nodes.find((n) => n.id === b.triggerId)?.attributes.requestAlternatives &&
            outcome.kind === 'form' &&
            outcome.choices?.length
            ? outcome.choices.map((choice) => ({
                ...choice,
                label: (choice.label || '') + ' · ' + outcome.method + ' ' + outcome.path,
                rules: outcome.rules,
              }))
            : [outcome];
        }),
      });
    } else if (['CONFIRMED', 'INFERRED'].includes(resolution) && b.targetId) {
      const resolved = effect(payload, b, b.targetId, intent, resolution);
      effects.push(
        (b.guard || b.condition) &&
          !ownGuard(payload, screenId, component, b) &&
          !jspTransitions(payload, b, b.targetId).length
          ? {
              kind: 'choices',
              message: `條件尚未求值，請選擇可能結果：${b.guard || b.condition}`,
              expression: b.expression,
              choices: [resolved],
              evidence: b.evidence,
            }
          : resolved,
      );
    } else
      effects.push({
        ...unknown(
          b.expression,
          b.type === 'OPEN_DIALOG' ? '彈窗內容無法從靜態分析重建' : undefined,
        ),
        reason: 'DESTINATION_UNRESOLVED',
      });
  }
  const callbacks = new Map<string, Effect[]>();
  for (let i = effects.length - 1; i >= 0; i--) {
    const item = effects[i];
    if (item.callback) {
      const key = (item.callbackId || '') + '|' + item.callback + '|' + (item.condition || '');
      callbacks.set(key, [item, ...(callbacks.get(key) || [])]);
      effects.splice(i, 1);
    }
  }
  for (const [, items] of callbacks)
    effects.push({
      kind: 'sequence',
      callback: items[0].callback,
      choices: items.sort((a, b) => (a.order ?? 0) - (b.order ?? 0)),
    });
  const gates = effects.filter((e) => e.kind === 'gate');
  if (gates.length === 1) return { ...gates[0], choices: effects.filter((e) => e !== gates[0]) };
  const confirmations = effects.filter((e) => e.kind === 'confirm');
  if (confirmations.length === 1)
    return { ...confirmations[0], choices: effects.filter((e) => e !== confirmations[0]) };
  if (!effects.length)
    return {
      ...unknown(),
      reason: all.some((b) => state(b) === 'AMBIGUOUS')
        ? 'BEHAVIOR_AMBIGUOUS'
        : all.length
          ? 'UNSUPPORTED_SIMULATION'
          : 'NO_KNOWN_BEHAVIOR',
    };
  return effects.length === 1
    ? effects[0]
    : { kind: 'choices', message: '此元素有多個靜態行為，請選擇要檢視的操作', choices: effects };
}
/** Expose every nested alternative while retaining unknown branches and source conditions. */
export function choiceLeaves(choices: Effect[], depth = 0): Effect[] {
  if (depth > 10) return [{ kind: 'unknown', message: '候選層數超出靜態回放上限' }];
  return choices.flatMap((choice) =>
    choice.kind === 'choices' && !choice.componentId && choice.choices?.length
      ? choiceLeaves(choice.choices, depth + 1).map((leaf) => ({
          ...leaf,
          label: leaf.label + (choice.expression ? ' · 條件尚未求值：' + choice.expression : ''),
        }))
      : [choice],
  );
}
function finalize(effect: Effect): Effect {
  if (effect.choices) effect.choices = effect.choices.map(finalize);
  effect.simulatable =
    ['navigate', 'dialog', 'api', 'ui', 'message', 'confirm', 'gate', 'invalid'].includes(
      effect.kind,
    ) ||
    (['form', 'choices', 'sequence'].includes(effect.kind) &&
      !!effect.choices?.some((choice) => choice.simulatable));
  if (!effect.simulatable && !effect.reason)
    effect.reason = effect.choices?.find((choice) => choice.reason)?.reason;
  return effect;
}
/** The sole simulation entry point returns the action and its coverage result together. */
export function simulate(
  payload: Payload,
  screenId: string,
  record: Partial<ElementRecord> | undefined,
  intent: Intent,
): Effect {
  return finalize(blankStop(intent, finalize(simulateRaw(payload, screenId, record, intent))));
}
/** Compatibility view of the outcome produced by simulate; contains no separate policy. */
export function canSimulate(effect: Effect): boolean {
  return effect.simulatable === true;
}

export type UnmappedReason =
  | 'NO_GRAPH_COMPONENT'
  | 'AMBIGUOUS_CANDIDATES'
  | 'ANCHOR_MISSING'
  | 'DYNAMIC_OR_UNRESOLVED_SOURCE'
  | 'OTHER';
export const simulationReasons: SimulationReason[] = [
  'NO_GRAPH_COMPONENT',
  'AMBIGUOUS_CANDIDATES',
  'ANCHOR_MISSING',
  'DYNAMIC_OR_UNRESOLVED_SOURCE',
  'OTHER',
  'NO_KNOWN_BEHAVIOR',
  'BEHAVIOR_AMBIGUOUS',
  'DESTINATION_UNRESOLVED',
  'UNSUPPORTED_SIMULATION',
];
export function simulationReasonText(reason: SimulationReason): string {
  return {
    NO_GRAPH_COMPONENT: '分析器未建立元件：這個元素沒有可對應的圖元件',
    AMBIGUOUS_CANDIDATES: '元件有多個候選：靜態分析無法確認唯一對應',
    ANCHOR_MISSING: '展開位置不完整：預覽與分析器的標記位置無法對照',
    DYNAMIC_OR_UNRESOLVED_SOURCE: '來源無法靜態確認：這個元素的來源尚未解析',
    OTHER: '配對原因尚未決定：需要分析人員協助',
    NO_KNOWN_BEHAVIOR: '沒有已知的行為：這個元素沒有被分析到會觸發的動作（可能由頁面腳本控制）',
    BEHAVIOR_AMBIGUOUS: '已記錄行為但無法確認結果：行為有歧義，無法證明此元素可模擬的結果',
    DESTINATION_UNRESOLVED:
      '已記錄行為但無法確認結果：行為目的未解析，沒有可證明的目的畫面或操作結果',
    UNSUPPORTED_SIMULATION: '已記錄行為但無法確認結果：行為類型或觸發事件不支援模擬',
  }[reason];
}
/** Classification is a projection of the result returned by the single simulation entry point. */
export function assessSimulation(
  payload: Payload,
  screenId: string,
  record: Partial<ElementRecord> | undefined,
  intent: Intent,
): {
  effect: Effect;
  possible: boolean;
  reason?: SimulationReason;
  pattern?: string;
  flags?: string;
  days?: number;
  inputSelector?: string;
  property?: string;
  relative?: string;
  when?: { selector: string; value: string };
  condition?: string;
  operation?: string;
  selector?: string;
  value?: string;
  index?: number;
  callback?: string;
  callbackId?: string;
  order?: number;
  format?: string;
} {
  const result = simulate(payload, screenId, record, intent);
  return {
    effect: result,
    possible: result.simulatable === true,
    reason: result.simulatable ? undefined : result.reason || 'UNSUPPORTED_SIMULATION',
  };
}
/** A JSP guard around the clicked element held, or the element would not be on the page. */
function ownGuard(payload: Payload, screenId: string, component: string, b: Behavior): boolean {
  if (!b.guard || b.condition) return false;
  const node = payload.graph.nodes.find((n) => n.id === component);
  if (node?.attributes.guard === b.guard) return true;
  return (payload.graph.relationships || []).some(
    (e) =>
      e.type === 'CONTAINS' &&
      e.from === screenId &&
      e.to === component &&
      e.evidence?.some((p) => (p.detail || '').includes('guard=' + b.guard)),
  );
}
/** The JSP condition that selects each candidate endpoint's literal URL, in plain words. */
function alternativeConditions(b: Behavior, ids: string[]): string[] | undefined {
  let alternatives: { path?: string; guard?: string }[] = [];
  try {
    const raw = (b.evidence || []).find((e) => e.parser === 'JspConditionalUrl')?.detail;
    alternatives = raw ? JSON.parse(raw) : [];
  } catch {
    return undefined;
  }
  if (!Array.isArray(alternatives) || !alternatives.length) return undefined;
  const words = (guard: string) =>
    guard === 'otherwise'
      ? '其他情況'
      : '當 ' + guard.replace(/\$\{\s*([^}]*?)\s*}/g, '$1').replace(/^!\((.*)\)$/, 'not $1');
  const names = ids.map((id) => {
    const paths = (b.evidence || [])
      .filter((e) => e.parser === 'JspRequestPath' && e.detail?.startsWith(id + ' '))
      .map((e) => e.detail!.slice(id.length + 1));
    const found = alternatives.filter((a) => a.path && paths.includes(a.path) && a.guard);
    return found.length === 1 ? words(found[0].guard!) : '';
  });
  return names.every(Boolean) ? names : undefined;
}

/** Request modes (ADR 0186) of the latest screens of this simulated journey, e.g. a renewal. */
let journey: Record<string, boolean> = {};
let journeyStates: Record<string, string> = {};
let journeyScreen: string | undefined;
export function setJourney(payload: Payload, screens: string[]) {
  const nodes = new Map(payload.graph.nodes.map((n) => [n.id, n]));
  journey = {};
  journeyStates = {};
  journeyScreen = screens.at(-1);
  for (const id of [...screens].reverse()) {
    const { jspStateField: field, jspStateValue: value } = nodes.get(id)?.attributes || {};
    if (field && value && !(field in journeyStates)) journeyStates[field] = value;
  }
  for (const id of [...screens].reverse()) {
    const mode = requestMode(nodes.get(id));
    if (mode && !(mode.property in journey)) journey[mode.property] = mode.empty;
  }
}
function requestMode(node: { attributes: Record<string, string> } | undefined) {
  const property = node?.attributes.requestProperty;
  if (!property) return undefined;
  try {
    const facts = Object.values(JSON.parse(node.attributes.requestFacts || '{}')) as {
      empty?: unknown;
    }[];
    return typeof facts[0]?.empty === 'boolean'
      ? { property, empty: facts[0].empty as boolean }
      : undefined;
  } catch {
    return undefined;
  }
}
/** Where a request may open either mode of a page, the journey's mode is the one it continues. */
function continueJourney(payload: Payload, outcomes: Effect[], moves = false): Effect[] {
  const nodes = new Map(payload.graph.nodes.map((n) => [n.id, n]));
  const family = (id?: string) => {
    const node = id ? nodes.get(id) : undefined;
    return node?.attributes.requestProperty ? node.attributes.stateVariantOf || node.id : undefined;
  };
  const fits = (id?: string) => {
    const mode = requestMode(id ? nodes.get(id) : undefined);
    return !!mode && mode.property in journey && journey[mode.property] === mode.empty;
  };
  // A page with processing states is shown in the state this journey last saw it in.
  const inState = (id?: string) => {
    const node = id ? nodes.get(id) : undefined,
      field = node?.attributes.jspStateField,
      value = field ? journeyStates[field] : undefined;
    if (!node || !value || node.attributes.jspStateValue === value) return undefined;
    const base = node.attributes.stateVariantOf || node.id;
    return payload.graph.nodes.find(
      (n) =>
        n.type === 'SCREEN' &&
        n.attributes.jspStateField === field &&
        n.attributes.jspStateValue === value &&
        (n.id === base || n.attributes.stateVariantOf === base),
    );
  };
  outcomes = moves
    ? outcomes
    : outcomes.map((outcome) => {
        const state = outcome.kind === 'navigate' ? inState(outcome.targetId) : undefined;
        return state
          ? {
              ...outcome,
              targetId: state.id,
              label: `${state.name}（${state.attributes.jspStateLabel || state.attributes.jspStateValue}）`,
            }
          : outcome;
      });
  return outcomes.filter((outcome) => {
    const home = family(outcome.targetId);
    if (!home || fits(outcome.targetId)) return true;
    return !outcomes.some(
      (other) => other !== outcome && family(other.targetId) === home && fits(other.targetId),
    );
  });
}
/** The success message an endpoint's handler flashes before redirecting back, when unique. */
function successNotice(payload: Payload, endpoint: string): string | undefined {
  const edges = payload.graph.relationships || [];
  const handlers = edges
    .filter((e) => e.type === 'HANDLED_BY' && e.from === endpoint)
    .map((e) => e.to);
  const messages = new Set(
    edges
      .filter((e) => handlers.includes(e.from) && e.type === 'FORWARDS_TO')
      .flatMap((e) => e.evidence || [])
      .filter((p) => p.parser === 'SpringSuccessRedirect' && p.detail)
      .map((p) => p.detail!),
  );
  return messages.size === 1 ? [...messages][0] : undefined;
}
