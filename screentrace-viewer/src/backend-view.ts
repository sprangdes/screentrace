import { endpointMethod, endpointPath } from './endpoint-presentation';
import { Node, Source } from './contracts';
import { element } from './text';
import { copySource } from './api-copy';
import {
  accessLabels,
  Calculation,
  ExternalService,
  MessageField,
  ServiceUsage,
  TableUsage,
  UnfollowedCall,
} from './shared/backend';
import { AccessRule, ServerCheck } from './shared/rules';

/** Where the buttons of these views lead. */
export interface BackendLinks {
  api: (id: string) => void;
  service: (id: string) => void;
  table: (id: string) => void;
  screen: (id: string) => void;
}
export const card = (heading: string) => {
  const box = element('section', undefined, 'api-card api-section');
  box.append(element('h2', heading));
  return box;
};
export const sourceCode = (source?: Source) => {
  if (!source?.file) return element('span');
  const where = `${source.file}:${source.line}`,
    code = element('button', `${source.file.split('/').pop()}:${source.line}`, 'source-copy');
  code.type = 'button';
  code.title = `${where}（點擊複製路徑）`;
  code.onclick = () => copySource(where, code);
  return code;
};
export const accessBadge = (access: string) => {
  const badge = element('span', accessLabels[access] || access, 'access-badge');
  badge.dataset.access = access;
  return badge;
};
/** Anything the analysis could not prove says so in words. */
export const resolutionTag = (resolution: string) => {
  const names: Record<string, string> = {
    INFERRED: '推測',
    AMBIGUOUS: '多種可能',
    UNRESOLVED: '無法確定',
  };
  const tag = element('span', names[resolution] || resolution, 'resolution-tag');
  tag.dataset.resolution = resolution;
  return tag;
};

/** Buttons to the APIs, jobs and pages a usage starts from. */
export const starterLinks = (nodes: Node[], links: BackendLinks) => {
  const box = element('span', undefined, 'state-writer-links');
  for (const node of nodes) {
    const label =
      node.type === 'ENDPOINT'
        ? `${endpointMethod(node)} ${endpointPath(node)}`
        : node.type === 'SCREEN'
          ? `畫面 ${node.name}`
          : node.attributes.trigger
            ? `系統自動作業 ${node.name}`
            : node.name;
    // A handler nothing routes to has no page of its own.
    const reachable =
      node.type === 'ENDPOINT' || node.type === 'SCREEN' || !!node.attributes.trigger;
    if (!reachable) {
      box.append(element('span', label, 'api-job-call'));
      continue;
    }
    const link = element('button', label, 'api-caller');
    link.type = 'button';
    link.dataset.backendGoto = node.id;
    link.onclick = () => (node.type === 'SCREEN' ? links.screen(node.id) : links.api(node.id));
    box.append(link);
  }
  return box;
};

/** One place that uses a table or a service: who starts it, where it stands and the calls between. */
export const usageLine = (
  usage: TableUsage | ServiceUsage,
  startersOf: (ids: string[]) => Node[],
  links: BackendLinks,
) => {
  const box = element('div', undefined, 'usage-line'),
    head = element('div', undefined, 'usage-head'),
    table = 'access' in usage ? usage : undefined;
  box.dataset.usageIn = usage.in;
  for (const access of table?.access || []) head.append(accessBadge(access));
  head.append(element('strong', usage.in, 'usage-in'), sourceCode(usage.source));
  if (table && table.resolution !== 'CONFIRMED') head.append(resolutionTag(table.resolution));
  box.append(head);
  if (usage.via) box.append(element('span', `經由 ${usage.via}`, 'muted'));
  const people = startersOf(usage.from.map((f) => f.id));
  const by = element('div', undefined, 'usage-from');
  by.append(element('span', '由誰使用', 'muted'));
  if (people.length) by.append(starterLinks(people, links));
  else by.append(element('span', '找不到會走到這裡的 API 或畫面', 'usage-none'));
  if (usage.from.some((f) => f.resolution !== 'CONFIRMED'))
    by.append(element('span', '部分路徑為推測', 'muted'));
  box.append(by);
  const paths = [
    ...new Set(
      usage.from.filter((f) => f.path && f.path.length > 1).map((f) => f.path!.join(' → ')),
    ),
  ];
  if (paths.length) {
    const more = element('details', undefined, 'usage-path');
    more.append(element('summary', '呼叫路徑'));
    for (const path of paths.slice(0, 20)) more.append(element('p', path, 'api-job-call'));
    if (paths.length > 20) more.append(element('p', `還有 ${paths.length - 20} 條路徑`, 'muted'));
    box.append(more);
  }
  if (table) {
    const columns = [
      ['讀取', table.read],
      ['寫入', table.written],
      ['條件', table.filtered],
    ].filter((c): c is [string, string[]] => c[1].length > 0);
    for (const [label, names] of columns) {
      const line = element('p', undefined, 'usage-columns');
      line.append(element('span', label, 'muted'), element('code', names.join(', ')));
      box.append(line);
    }
    for (const note of table.notes) box.append(element('p', note, 'usage-note'));
    if (table.sql) {
      const sql = element('details', undefined, 'usage-sql');
      sql.append(element('summary', 'SQL'), element('pre', table.sql, 'api-job-expression'));
      box.append(sql);
    }
  }
  return box;
};

/** A message as an indented table: name, type, how often, and the value or expression sent. */
export const messageTable = (fields: MessageField[], label: string) => {
  const table = element('div', undefined, 'message-table');
  table.setAttribute('role', 'table');
  table.setAttribute('aria-label', label);
  const row = (cells: HTMLElement[]) => {
    const line = element('div', undefined, 'message-row');
    line.setAttribute('role', 'row');
    for (const cell of cells) {
      if (!cell.getAttribute('role')) cell.setAttribute('role', 'cell');
      line.append(cell);
    }
    table.append(line);
    return line;
  };
  const head = row(
    ['欄位', '型別', '必填', '內容'].map((name) => {
      const cell = element('span', name);
      cell.setAttribute('role', 'columnheader');
      return cell;
    }),
  );
  head.classList.add('message-head');
  const add = (list: MessageField[], depth: number) => {
    for (const field of list) {
      const name = element('span', undefined, 'message-name');
      name.style.paddingInlineStart = `${depth * 18}px`;
      name.append(
        element('code', `${field.attribute ? '@' : ''}${field.name}${field.repeated ? '[ ]' : ''}`),
      );
      if (field.in)
        name.append(element('span', field.in === 'query' ? '網址參數' : '表單參數', 'muted'));
      if (field.repeated) name.title = '可重複多筆';
      const content = element('span', undefined, 'message-content');
      if (field.value !== undefined) content.append(element('code', field.value));
      if (field.expression)
        content.append(element('span', '程式帶入', 'muted'), element('code', field.expression));
      if (field.source) content.append(sourceCode(field.source));
      row([
        name,
        element(
          'span',
          field.type || (field.children ? '' : '無法確定'),
          field.type || field.children ? 'is-mono' : 'message-unknown',
        ),
        element('span', field.required === undefined ? '—' : field.required ? '是' : '否'),
        content,
      ]);
      add(field.children || [], depth + 1);
    }
  };
  add(fields, 0);
  return table;
};

/** The whole detail of one operation of another system. */
export const serviceDetail = (
  service: ExternalService,
  startersOf: (ids: string[]) => Node[],
  links: BackendLinks,
) => {
  const inner = element('div', undefined, 'api-detail-inner');
  inner.dataset.apiDetail = service.node.id;
  inner.dataset.serviceDetail = service.node.id;
  const title = element('div', undefined, 'api-detail-title'),
    badge = element('span', service.protocol, 'job-badge service-badge');
  title.append(badge, element('code', service.operation || '無法確定的呼叫', 'api-detail-path'));
  if (service.node.confidence !== 'CONFIRMED') title.append(resolutionTag(service.node.confidence));
  inner.append(title);
  const facts = card('服務');
  facts.dataset.apiSection = 'service';
  const grid = element('dl', undefined, 'backend-facts');
  const fact = (label: string, ...values: (HTMLElement | string)[]) => {
    const value = element('dd');
    value.append(...values);
    grid.append(element('dt', label), value);
  };
  if (service.service) fact('服務', element('code', service.service));
  if (service.method) fact('HTTP 方法', element('code', service.method));
  for (const address of service.addresses)
    fact(
      '位址',
      element('code', address.url),
      ...(address.key ? [element('span', `設定 ${address.key}`, 'muted')] : []),
      ...(address.unresolved ? [resolutionTag('UNRESOLVED')] : []),
      sourceCode(address.source),
    );
  if (!service.addresses.length) fact('位址', element('span', '無法確定', 'message-unknown'));
  if (service.namespace) fact('Namespace', element('code', service.namespace));
  if (service.action) fact('SOAPAction', element('code', service.action));
  if (service.soapVersion)
    fact('SOAP 版本', `${service.soapVersion}${service.style ? `・${service.style}` : ''}`);
  if (service.contentType) fact('Content-Type', element('code', service.contentType));
  if (service.client) fact('呼叫方式', service.client);
  if (service.node.source) fact('定義', sourceCode(service.node.source));
  facts.append(grid);
  for (const note of service.notes) facts.append(element('p', note, 'usage-note'));
  inner.append(facts);
  const message = (
    heading: string,
    key: string,
    fields: MessageField[],
    basis: string,
    empty?: string,
  ) => {
    if (!fields.length && !empty) return;
    const box = card(heading);
    box.dataset.apiSection = key;
    if (basis) box.append(element('p', `格式來源：${basis}`, 'muted'));
    box.append(
      fields.length ? messageTable(fields, heading) : element('p', empty!, 'message-unknown'),
    );
    inner.append(box);
  };
  message('HTTP 標頭', 'service-headers', service.headers, '');
  message('SOAP Header', 'service-soap-header', service.soapHeader, '');
  message(
    '送出的 Request',
    'service-request',
    service.request,
    service.requestBasis,
    service.method === 'GET' ? '沒有參數' : '無法確定格式',
  );
  message(
    '收到的 Response',
    'service-response',
    service.response,
    service.responseBasis,
    '無法確定格式',
  );
  message('錯誤回應（Fault）', 'service-faults', service.faults, '');
  const usages = card(`誰會呼叫 · ${service.usages.length} 處`);
  usages.dataset.apiSection = 'service-usages';
  if (!service.usages.length) usages.append(element('p', '找不到呼叫它的程式。', 'muted'));
  for (const usage of service.usages) usages.append(usageLine(usage, startersOf, links));
  inner.append(usages);
  return inner;
};

const accessNotes: Record<AccessRule['effect'], string> = {
  REQUIRED: '',
  ALTERNATIVE: '符合其中一項就可以，不一定要有角色',
  CHOICE: '只影響處理方式，不是限制',
  UNKNOWN: '看不出這個角色判斷的作用',
};
/** Who may use the API, by the project's own rules (ADR 0202). */
export const accessSection = (rules: AccessRule[]) => {
  const box = card('角色與權限');
  box.dataset.apiSection = 'access';
  for (const rule of rules) {
    const line = element('div', undefined, 'state-writer');
    line.append(
      element('code', rule.rule),
      ...rule.or.flatMap((other) => [element('span', '或', 'muted'), element('code', other)]),
      ...(accessNotes[rule.effect] ? [element('span', accessNotes[rule.effect], 'muted')] : []),
      element(
        'span',
        rule.basis === 'URL'
          ? `網址規則 ${rule.path || ''}`
          : `${rule.basis === 'CODE' ? '程式判斷' : '標註'}在 ${rule.in || ''}`,
        'muted',
      ),
      ...(rule.resolution === 'CONFIRMED' ? [] : [resolutionTag(rule.resolution)]),
      sourceCode(rule.source),
    );
    box.append(line);
  }
  return box;
};

/** What the server refuses, under which condition, and what it says then (ADR 0202). */
export const checksSection = (checks: ServerCheck[]) => {
  const box = card(`伺服器端檢查 · ${checks.length} 個`);
  box.dataset.apiSection = 'server-checks';
  box.append(element('p', '條件成立時，程式不會繼續往下做。', 'muted'));
  for (const check of checks) {
    const line = element('div', undefined, 'usage-line'),
      head = element('div', undefined, 'usage-head');
    head.append(
      element('strong', check.message || check.messageKey || check.type || '拒絕', 'usage-in'),
      ...(check.resolution === 'CONFIRMED' ? [] : [resolutionTag(check.resolution)]),
      sourceCode(check.source),
    );
    line.append(head);
    const row = element('p', undefined, 'usage-columns');
    row.append(
      element('span', '條件', 'muted'),
      element('code', check.when.join(' 且 ') || '無法確定'),
    );
    line.append(row, element('p', `在 ${check.in}`, 'muted'));
    box.append(line);
  }
  return box;
};

/** Calls the analysis could not follow: what is listed above them may be incomplete. */
export const unfollowedSection = (calls: UnfollowedCall[]) => {
  const box = card('追不到的呼叫');
  box.dataset.apiSection = 'unfollowed';
  box.append(
    element('p', '這些呼叫通往專案沒有的程式，後面用到的資料表與外部服務可能沒有列出。', 'muted'),
  );
  for (const call of calls) {
    const line = element('div', undefined, 'state-writer');
    line.append(
      element('code', call.call),
      element('span', `在 ${call.in}`, 'muted'),
      element('span', call.reason, 'muted'),
      sourceCode(call.source),
    );
    box.append(line);
  }
  return box;
};

export const calculationsSection = (list: Calculation[]) => {
  const box = card('計算邏輯的位置');
  box.dataset.apiSection = 'calculations';
  box.append(
    element('p', '列出計算所在的方法、輸入、固定數值與數值來源；公式請看原始碼。', 'muted'),
  );
  for (const item of list) {
    const line = element('div', undefined, 'usage-line'),
      head = element('div', undefined, 'usage-head');
    head.append(element('strong', item.in, 'usage-in'), sourceCode(item.source));
    line.append(head);
    const part = (label: string, values: string[]) => {
      if (!values.length) return;
      const row = element('p', undefined, 'usage-columns');
      row.append(element('span', label, 'muted'), element('code', values.join('、')));
      line.append(row);
    };
    part('輸入', item.inputs);
    part(
      '固定數值',
      item.constants.map((c) => [c.name, c.value ?? '無法確定'].filter(Boolean).join(' = ')),
    );
    part('取用', item.uses);
    part('數值來源', [...new Set(item.calledFrom.flatMap((c) => c.suppliedBy))]);
    box.append(line);
  }
  return box;
};
