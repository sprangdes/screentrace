import { Index } from './map';
import { element } from './text';
import { splitter } from './splitter';
import { API_SPLIT } from './api-page';
import {
  accessBadge,
  BackendLinks,
  card,
  resolutionTag,
  sourceCode,
  usageLine,
} from './backend-view';
import {
  basisLabels,
  columnType,
  databaseObjects,
  DatabaseObject,
  DataSource,
  dataSources,
  javaTypes,
  kindLabels,
  ObjectKind,
  starters,
  unfollowedCalls,
} from './shared/backend';

export interface SchemaPageOptions {
  selected?: string;
  onSelect?: (id: string) => void;
  links: Omit<BackendLinks, 'table'>;
}
/** What the page keeps while the report is open. */
const memory = { query: '', split: undefined as number | undefined };

const GROUPS: { label: string; kinds: ObjectKind[] }[] = [
  { label: '資料表', kinds: ['TABLE', 'VIEW'] },
  { label: '預存程序與序列', kinds: ['PROCEDURE', 'SEQUENCE'] },
  { label: '無法確定的 SQL', kinds: ['UNRESOLVED_SQL'] },
];
const accesses = (object: DatabaseObject) =>
  ['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'CALL', 'NEXT', 'TRUNCATE'].filter((access) =>
    object.usages.some((u) => u.access.includes(access)),
  );

/** The Schema tab (ADR 0199): connections and tables on the left, the chosen one on the right. */
export function schemaPage(index: Index, options: SchemaPageOptions): HTMLElement {
  const objects = databaseObjects(index.graph),
    sources = dataSources(index.graph),
    startersOf = starters(index.graph),
    byId = new Map(objects.map((o) => [o.node.id, o])),
    sourceById = new Map(sources.map((s) => [s.node.id, s])),
    byName = new Map(objects.map((o) => [o.name.toUpperCase(), o]));
  const searchable = new Map<string, string>();
  for (const o of objects)
    searchable.set(
      o.node.id,
      [
        kindLabels[o.kind],
        o.name,
        o.comment,
        o.entity,
        ...o.columns.flatMap((c) => [c.name, c.comment || '', c.property || '']),
        ...o.usages.map((u) => u.in),
      ]
        .join(' ')
        .toLowerCase(),
    );
  for (const s of sources)
    searchable.set(s.node.id, ['資料庫連線', s.name, s.target].join(' ').toLowerCase());

  const known = (id?: string) => !!id && (byId.has(id) || sourceById.has(id));
  if (known(options.selected)) memory.query = '';
  let selected = known(options.selected) ? options.selected : undefined;

  const root = element('section', undefined, 'api-page schema-page'),
    master = element('div', undefined, 'api-master'),
    detail = element('aside', undefined, 'api-detail'),
    head = element('div', undefined, 'api-heading'),
    label = element('label', '搜尋資料表、欄位或程式', 'api-search'),
    search = element('input'),
    list = element('div', undefined, 'api-list');
  detail.setAttribute('aria-label', 'Schema 詳情');
  search.type = 'search';
  search.placeholder = 'CUSTOMER';
  search.value = memory.query;
  label.append(search);
  head.append(label);
  const tables = objects.filter((o) => o.kind === 'TABLE' || o.kind === 'VIEW');
  const summary = element(
    'p',
    `${tables.length} 張資料表・${tables.reduce((n, t) => n + t.columns.length, 0)} 個欄位`,
    'schema-summary',
  );
  if (objects.length) head.append(summary);
  list.setAttribute('role', 'listbox');
  list.setAttribute('aria-label', 'Schema 清單');
  master.append(head, list);
  root.append(
    master,
    splitter(root, {
      label: 'Schema 清單寬度',
      side: 'start',
      range: API_SPLIT,
      value: memory.split ?? API_SPLIT.initial,
      onChange: (value) => {
        memory.split = value;
      },
    }),
    detail,
  );

  const rowsOf = () => [...list.querySelectorAll<HTMLButtonElement>('.api-row')];
  const select = (id: string, focus = false) => {
    selected = id;
    options.onSelect?.(id);
    for (const row of rowsOf()) {
      const on = row.dataset.schemaRow === id;
      row.setAttribute('aria-selected', String(on));
      row.tabIndex = on ? 0 : -1;
      if (!on) continue;
      if (focus) row.focus({ preventScroll: true });
      const view = list.getBoundingClientRect(),
        box = row.getBoundingClientRect();
      if (box.top < view.top) list.scrollTop -= view.top - box.top;
      else if (box.bottom > view.bottom) list.scrollTop += box.bottom - view.bottom;
    }
    renderDetail();
  };
  const links: BackendLinks = {
    ...options.links,
    table: (id) => {
      memory.query = search.value = '';
      selected = id;
      renderList();
    },
  };

  const group = (name: string, rows: HTMLButtonElement[]) => {
    const box = element('section', undefined, 'api-group'),
      header = element('div', undefined, 'api-group-header'),
      body = element('div', undefined, 'api-group-items');
    box.dataset.schemaGroup = name;
    body.setAttribute('role', 'group');
    body.setAttribute('aria-label', name);
    header.append(
      element('span', name, 'api-group-name'),
      element('span', String(rows.length), 'api-group-count'),
    );
    body.append(...rows);
    box.append(header, body);
    return box;
  };
  const row = (id: string, name: string, sub: string, meta: HTMLElement[]) => {
    const button = element('button', undefined, 'api-row schema-row'),
      text = element('span', undefined, 'api-job-text'),
      right = element('span', undefined, 'api-row-meta');
    button.type = 'button';
    button.setAttribute('role', 'option');
    button.dataset.schemaRow = id;
    button.title = sub ? `${name}：${sub}` : name;
    text.append(element('span', name, 'schema-name'));
    if (sub) text.append(element('span', sub, 'schema-sub'));
    right.append(...meta);
    button.append(text, right);
    button.onclick = () => select(id);
    return button;
  };

  const renderList = () => {
    const query = memory.query.trim().toLowerCase(),
      visible = (id: string) => !query || searchable.get(id)!.includes(query);
    list.replaceChildren();
    if (!objects.length && !sources.length) {
      list.append(element('p', '沒有分析到資料庫', 'empty-list'));
      renderDetail();
      return;
    }
    const connections = sources.filter((s) => visible(s.node.id));
    if (connections.length)
      list.append(
        group(
          '資料庫連線',
          connections.map((s) => row(s.node.id, s.name, s.target || s.kind, [])),
        ),
      );
    for (const { label: name, kinds } of GROUPS) {
      const shown = objects.filter((o) => kinds.includes(o.kind) && visible(o.node.id));
      if (!shown.length) continue;
      list.append(
        group(
          name,
          shown.map((o) =>
            row(o.node.id, o.name, o.comment, [
              ...(o.kind === 'TABLE'
                ? []
                : o.kind === 'UNRESOLVED_SQL'
                  ? []
                  : [element('span', kindLabels[o.kind], 'muted')]),
              ...(o.dynamic ? [resolutionTag('UNRESOLVED')] : accesses(o).map(accessBadge)),
            ]),
          ),
        ),
      );
    }
    const ids = rowsOf().map((r) => r.dataset.schemaRow!);
    if (!ids.length) list.append(element('p', '沒有符合的項目', 'empty-list'));
    if (!selected || !ids.includes(selected)) {
      const first = objects.find((o) => ids.includes(o.node.id));
      selected = first?.node.id || ids[0];
    }
    if (selected) select(selected);
    else renderDetail();
  };

  const columnTable = (object: DatabaseObject) => {
    const table = element('table', undefined, 'schema-columns'),
      top = element('tr'),
      headRow = element('thead'),
      body = element('tbody');
    for (const name of ['欄位', '型別', '說明', '用途', '依據']) {
      const cell = element('th', name);
      cell.scope = 'col';
      top.append(cell);
    }
    headRow.append(top);
    for (const column of object.columns) {
      const line = element('tr'),
        name = element('td'),
        type = element('td'),
        about = element('td'),
        use = element('td'),
        basis = element('td');
      line.dataset.schemaColumn = column.name;
      name.append(element('code', column.name));
      if (column.key) name.append(element('span', '主鍵', 'schema-key'));
      if (column.inferred) name.append(resolutionTag('INFERRED'));
      const declared = columnType(column),
        java = javaTypes(column);
      if (declared) {
        type.append(element('code', declared.type));
        if (column.nullable === false) type.append(element('span', '必填', 'muted'));
      } else if (java.length) {
        type.append(
          element('span', '無法確定', 'message-unknown'),
          element('span', `Java 以 ${java.join('、')} 存取`, 'muted'),
        );
      } else type.append(element('span', '無法確定', 'message-unknown'));
      for (const value of new Set((column.defaults || []).map((d) => d.value)))
        type.append(element('span', `預設 ${value || "''"}`, 'muted'));
      about.append(
        element('span', column.comment || (column.property ? '' : '—')),
        ...(column.property ? [element('code', column.property)] : []),
      );
      const roles: Record<string, string> = {
        READ: '讀',
        WRITE: '寫',
        FILTER: '條件',
        JOIN: '關聯',
      };
      use.append(column.roles.map((r) => roles[r] || r).join('、') || '—');
      basis.append(
        element('span', column.bases.map((b) => basisLabels[b] || b).join('、')),
        ...(column.sources[0] ? [sourceCode(column.sources[0])] : []),
      );
      line.append(name, type, about, use, basis);
      body.append(line);
    }
    table.append(headRow, body);
    return table;
  };

  const renderObject = (object: DatabaseObject) => {
    const inner = element('div', undefined, 'api-detail-inner'),
      title = element('div', undefined, 'api-detail-title');
    inner.dataset.schemaDetail = object.node.id;
    title.append(
      element('span', kindLabels[object.kind], 'job-badge state-badge'),
      element('code', object.name, 'api-detail-path'),
    );
    if (object.node.confidence !== 'CONFIRMED') title.append(resolutionTag(object.node.confidence));
    inner.append(title);
    if (object.comment) inner.append(element('p', object.comment, 'api-reason'));
    const facts = element('dl', undefined, 'backend-facts');
    const fact = (name: string, ...values: HTMLElement[]) => {
      const value = element('dd');
      value.append(...values);
      facts.append(element('dt', name), value);
    };
    if (object.bases.length)
      fact('依據', element('span', object.bases.map((b) => basisLabels[b] || b).join('、')));
    for (const source of object.definitions) fact('定義', sourceCode(source));
    if (object.entity) fact('對應實體', element('code', object.entity));
    if (object.link) fact('資料庫連結', element('code', object.link));
    const connections = [...new Set(object.usages.map((u) => u.dataSource).filter(Boolean))];
    if (connections.length) fact('資料庫連線', element('code', connections.join('、')));
    if (facts.childElementCount) inner.append(facts);
    for (const note of object.notes) inner.append(element('p', note, 'usage-note'));
    if (object.kind === 'TABLE' || object.kind === 'VIEW') {
      const columns = card(`欄位 · ${object.columns.length} 個`);
      columns.dataset.schemaSection = 'columns';
      if (!object.bases.includes('DDL'))
        columns.append(
          element(
            'p',
            '沒有建表檔可以對照，只列出原始碼用到的欄位，實際的表可能還有其他欄位。',
            'muted',
          ),
        );
      if (object.columns.length) {
        const scroll = element('div', undefined, 'schema-scroll');
        scroll.append(columnTable(object));
        columns.append(scroll);
      } else columns.append(element('p', '原始碼沒有寫出欄位。', 'muted'));
      inner.append(columns);
    }
    const reverse = objects.flatMap((o) =>
      o.relations
        .filter((r) => r.table.toUpperCase() === object.name.toUpperCase() && o !== object)
        .map((r) => ({
          columns: r.otherColumns,
          table: o.name,
          otherColumns: r.columns,
          basis: r.basis,
          source: r.source,
        })),
    );
    const relations = [...object.relations, ...reverse];
    if (relations.length) {
      const box = card(`和其他資料表的關聯 · ${relations.length} 筆`);
      box.dataset.schemaSection = 'relations';
      for (const relation of relations) {
        const line = element('div', undefined, 'state-writer'),
          other = byName.get(relation.table.toUpperCase());
        const link = element('button', relation.table, 'api-caller');
        link.type = 'button';
        link.disabled = !other;
        if (other) {
          link.dataset.schemaGoto = other.node.id;
          link.onclick = () => links.table(other.node.id);
        }
        line.append(
          element('code', relation.columns),
          element('span', '對應', 'muted'),
          link,
          element('code', relation.otherColumns),
          element('span', basisLabels[relation.basis] || relation.basis, 'muted'),
          sourceCode(relation.source),
        );
        box.append(line);
      }
      inner.append(box);
    }
    const usages = card(`誰會用到 · ${object.usages.length} 處`);
    usages.dataset.schemaSection = 'usages';
    if (!object.usages.length)
      usages.append(element('p', '找不到使用它的程式，只有定義。', 'muted'));
    for (const usage of object.usages) usages.append(usageLine(usage, startersOf, links));
    inner.append(usages);
    detail.append(inner);
  };
  const renderSource = (source: DataSource) => {
    const inner = element('div', undefined, 'api-detail-inner'),
      title = element('div', undefined, 'api-detail-title'),
      facts = element('dl', undefined, 'backend-facts');
    inner.dataset.schemaDetail = source.node.id;
    title.append(
      element('span', '資料庫連線', 'job-badge'),
      element('code', source.name, 'api-detail-path'),
    );
    const fact = (name: string, value: string) =>
      value && facts.append(element('dt', name), element('dd', value));
    fact('方式', source.kind);
    fact('位址', source.target);
    fact('資料庫', source.product);
    fact('驅動程式', source.driver);
    facts.append(element('dt', '定義'));
    const at = element('dd');
    at.append(sourceCode(source.node.source));
    facts.append(at);
    inner.append(title, facts, element('p', '帳號與密碼不會寫進報告。', 'muted'));
    const used = objects.filter((o) => o.usages.some((u) => u.dataSource === source.name));
    const box = card(`使用這個連線的資料表 · ${used.length} 個`),
      buttons = element('div', undefined, 'state-writer-links');
    for (const object of used) {
      const link = element('button', object.name, 'api-caller');
      link.type = 'button';
      link.dataset.schemaGoto = object.node.id;
      link.onclick = () => links.table(object.node.id);
      buttons.append(link);
    }
    box.append(used.length ? buttons : element('p', '無法確定哪些資料表使用它。', 'muted'));
    inner.append(box);
    detail.append(inner);
  };
  const renderDetail = () => {
    detail.replaceChildren();
    const object = selected ? byId.get(selected) : undefined,
      source = selected ? sourceById.get(selected) : undefined;
    if (object) renderObject(object);
    else if (source) renderSource(source);
    else {
      const lost = index.graph.nodes.some((n) => unfollowedCalls(n).length);
      detail.append(
        element(
          'p',
          objects.length || sources.length
            ? '選一張資料表查看詳情'
            : `原始碼中沒有找到 SQL、實體對應或建表檔。${lost ? '有些呼叫通往專案沒有的程式，資料存取可能在那裡。' : ''}`,
          'empty-list',
        ),
      );
    }
    detail.scrollTop = 0;
  };
  list.addEventListener('keydown', (event) => {
    const all = rowsOf(),
      at = all.findIndex((r) => r.dataset.schemaRow === selected),
      target =
        event.key === 'ArrowDown'
          ? all[Math.min(all.length - 1, at + 1)]
          : event.key === 'ArrowUp'
            ? all[Math.max(0, at - 1)]
            : event.key === 'Home'
              ? all[0]
              : event.key === 'End'
                ? all.at(-1)
                : undefined;
    if (!target) return;
    event.preventDefault();
    select(target.dataset.schemaRow!, true);
  });
  search.oninput = () => {
    memory.query = search.value;
    renderList();
  };
  renderList();
  return root;
}
