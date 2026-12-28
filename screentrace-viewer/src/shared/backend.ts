import { Graph, Node, Source } from '../contracts';

/*
 * What the analysis found behind the handlers: other systems' operations (INTEGRATION nodes, ADR
 * 0198) and the database (DATABASE_OBJECT and DATA_SOURCE nodes, ADR 0199). The structured parts
 * are JSON in the nodes' attributes; anything malformed is left out, never guessed at.
 */

/** A way from a handler or a page to the place that uses a table or a service. */
export interface UsageFrom {
  id: string;
  path?: string[];
  resolution: string;
}
export interface MessageField {
  name: string;
  type?: string;
  repeated?: boolean;
  attribute?: boolean;
  /** Where outside the body it is sent. */
  in?: 'query' | 'form';
  required?: boolean;
  /** A value the program always sends, or the values a definition allows. */
  value?: string;
  /** What the program puts there, as written. */
  expression?: string;
  source?: Source;
  children?: MessageField[];
}
export interface ServiceAddress {
  url: string;
  key?: string;
  unresolved?: boolean;
  source?: Source;
}
export interface ServiceUsage {
  in: string;
  via?: string;
  source?: Source;
  from: UsageFrom[];
}
export interface ExternalService {
  node: Node;
  protocol: string;
  service: string;
  /** Empty when the program does not say which operation it calls. */
  operation: string;
  client: string;
  method: string;
  namespace: string;
  action: string;
  soapVersion: string;
  style: string;
  contentType: string;
  addresses: ServiceAddress[];
  headers: MessageField[];
  soapHeader: MessageField[];
  request: MessageField[];
  requestBasis: string;
  response: MessageField[];
  responseBasis: string;
  faults: MessageField[];
  notes: string[];
  usages: ServiceUsage[];
}

export type ObjectKind = 'TABLE' | 'VIEW' | 'PROCEDURE' | 'SEQUENCE' | 'UNRESOLVED_SQL';
export interface ColumnType {
  type: string;
  basis: string;
  source?: Source;
}
export interface TableColumn {
  name: string;
  key?: boolean;
  nullable?: boolean;
  /** What a row gets when an INSERT leaves the column out. */
  defaults?: { value: string; source?: Source }[];
  comment?: string;
  property?: string;
  types: ColumnType[];
  roles: string[];
  bases: string[];
  /** Which of several tables owns the column is a conclusion, not written in the SQL. */
  inferred?: boolean;
  sources: Source[];
}
export interface TableRelation {
  columns: string;
  table: string;
  otherColumns: string;
  basis: string;
  source?: Source;
}
export interface TableUsage {
  access: string[];
  in: string;
  via?: string;
  source?: Source;
  resolution: string;
  sql?: string;
  read: string[];
  written: string[];
  filtered: string[];
  notes: string[];
  dataSource?: string;
  from: UsageFrom[];
}
export interface DatabaseObject {
  node: Node;
  kind: ObjectKind;
  name: string;
  schema: string;
  comment: string;
  entity: string;
  link: string;
  dynamic: boolean;
  bases: string[];
  notes: string[];
  definitions: Source[];
  columns: TableColumn[];
  relations: TableRelation[];
  usages: TableUsage[];
  /** States the project's SQL files set in this table. */
  stateScripts: { column: string; value?: string; copied?: string; how: string; source?: Source }[];
}
export interface DataSource {
  node: Node;
  name: string;
  kind: string;
  target: string;
  product: string;
  driver: string;
}
export interface UnfollowedCall {
  in: string;
  call: string;
  reason: string;
  source?: Source;
}
export interface Calculation {
  in: string;
  returns: string;
  source?: Source;
  endLine?: number;
  inputs: string[];
  constants: { name?: string; value?: string; source?: Source }[];
  uses: string[];
  calledFrom: { in: string; source?: Source; suppliedBy: string[] }[];
}

const order = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0);
type Row = Record<string, unknown>;
const rows = (raw: string | undefined): Row[] => {
  if (!raw) return [];
  try {
    const value: unknown = JSON.parse(raw);
    return Array.isArray(value)
      ? value.filter((v): v is Row => !!v && typeof v === 'object' && !Array.isArray(v))
      : [];
  } catch {
    return [];
  }
};
const text = (value: unknown): string => (typeof value === 'string' ? value : '');
const optional = (value: unknown): string | undefined =>
  typeof value === 'string' && value ? value : undefined;
const strings = (value: unknown): string[] =>
  Array.isArray(value) ? value.filter((v): v is string => typeof v === 'string') : [];
const list = (value: unknown): Row[] =>
  Array.isArray(value)
    ? value.filter((v): v is Row => !!v && typeof v === 'object' && !Array.isArray(v))
    : [];
const place = (value: unknown): Source | undefined => {
  const source = value as Source | undefined;
  return source && typeof source.file === 'string' && Number.isInteger(source.line)
    ? { file: source.file, line: source.line }
    : undefined;
};
const words = (raw: string | undefined): string[] => {
  if (!raw) return [];
  try {
    return strings(JSON.parse(raw));
  } catch {
    return [];
  }
};
const from = (value: unknown): UsageFrom[] =>
  list(value)
    .filter((f) => typeof f.id === 'string')
    .map((f) => ({
      id: text(f.id),
      path: Array.isArray(f.path) ? strings(f.path) : undefined,
      resolution: text(f.resolution) || 'UNRESOLVED',
    }));

function fields(value: Row[], depth = 0): MessageField[] {
  if (depth > 40) return [];
  return value
    .filter((f) => typeof f.name === 'string')
    .map((f) => {
      const children = fields(list(f.children), depth + 1);
      return {
        name: text(f.name),
        type: optional(f.type),
        repeated: f.repeated === true || undefined,
        attribute: f.attribute === true || undefined,
        in: f.in === 'query' || f.in === 'form' ? f.in : undefined,
        required: typeof f.required === 'boolean' ? f.required : undefined,
        value: typeof f.value === 'string' ? f.value : undefined,
        expression: optional(f.expression),
        source: place(f.source),
        children: children.length ? children : undefined,
      };
    });
}

/** Every operation of another system the application calls, by service, operation and ID. */
export function externalServices(graph: Graph): ExternalService[] {
  return graph.nodes
    .filter((n) => n.type === 'INTEGRATION' && !!n.attributes.protocol)
    .map((node) => {
      const a = node.attributes;
      return {
        node,
        protocol: a.protocol,
        service: a.service || '',
        operation: a.operation || '',
        client: a.client || '',
        method: a.httpMethod || '',
        namespace: a.namespace || '',
        action: a.soapAction || '',
        soapVersion: a.soapVersion || '',
        style: a.style || '',
        contentType: a.contentType || '',
        addresses: rows(a.addresses)
          .filter((x) => typeof x.url === 'string')
          .map((x) => ({
            url: text(x.url),
            key: optional(x.key),
            unresolved: x.unresolved === true || undefined,
            source: place(x.source),
          })),
        headers: fields(rows(a.headers)),
        soapHeader: fields(rows(a.soapHeader)),
        request: fields(rows(a.request)),
        requestBasis: a.requestBasis || '',
        response: fields(rows(a.response)),
        responseBasis: a.responseBasis || '',
        faults: fields(rows(a.faults)),
        notes: words(a.notes),
        usages: rows(a.usages)
          .filter((u) => typeof u.in === 'string')
          .map((u) => ({
            in: text(u.in),
            via: optional(u.via),
            source: place(u.source),
            from: from(u.from),
          })),
      };
    })
    .sort(
      (a, b) =>
        order(a.service, b.service) ||
        order(a.operation, b.operation) ||
        order(a.node.id, b.node.id),
    );
}

const KINDS: ObjectKind[] = ['TABLE', 'VIEW', 'PROCEDURE', 'SEQUENCE', 'UNRESOLVED_SQL'];

/** Tables, views, procedures and sequences, then SQL whose table is unknown; each by name. */
export function databaseObjects(graph: Graph): DatabaseObject[] {
  return graph.nodes
    .filter((n) => n.type === 'DATABASE_OBJECT' && KINDS.includes(n.attributes.kind as ObjectKind))
    .map((node) => {
      const a = node.attributes;
      return {
        node,
        kind: a.kind as ObjectKind,
        name: node.name,
        schema: a.schema || '',
        comment: a.comment || '',
        entity: a.entity || '',
        link: a.link || '',
        dynamic: a.dynamic === 'true',
        bases: (a.bases || '').split(',').filter(Boolean),
        notes: words(a.notes),
        definitions: rows(a.definitions)
          .map(place)
          .filter((s): s is Source => !!s),
        columns: rows(a.columns)
          .filter((c) => typeof c.name === 'string')
          .map((c) => ({
            name: text(c.name),
            key: c.key === true || undefined,
            nullable: typeof c.nullable === 'boolean' ? c.nullable : undefined,
            defaults: list(c.defaults)
              .filter((d) => typeof d.value === 'string')
              .map((d) => ({ value: text(d.value), source: place(d.source) })),
            comment: optional(c.comment),
            property: optional(c.property),
            types: list(c.types)
              .filter((t) => typeof t.type === 'string')
              .map((t) => ({ type: text(t.type), basis: text(t.basis), source: place(t.source) })),
            roles: strings(c.roles),
            bases: strings(c.bases),
            inferred: c.inferred === true || undefined,
            sources: list(c.sources)
              .map(place)
              .filter((s): s is Source => !!s),
          })),
        stateScripts: rows(a.stateScripts)
          .filter((s) => typeof s.column === 'string')
          .map((s) => ({
            column: text(s.column),
            value: optional(s.value),
            copied: optional(s.copied),
            how: text(s.how),
            source: place(s.source),
          })),
        relations: rows(a.relations)
          .filter((r) => typeof r.table === 'string')
          .map((r) => ({
            columns: text(r.columns),
            table: text(r.table),
            otherColumns: text(r.otherColumns),
            basis: text(r.basis),
            source: place(r.source),
          })),
        usages: rows(a.usages)
          .filter((u) => typeof u.in === 'string')
          .map((u) => ({
            access: strings(u.access),
            in: text(u.in),
            via: optional(u.via),
            source: place(u.source),
            resolution: text(u.resolution) || 'UNRESOLVED',
            sql: optional(u.sql),
            read: strings(u.read),
            written: strings(u.written),
            filtered: strings(u.filtered),
            notes: strings(u.notes),
            dataSource: optional(u.dataSource),
            from: from(u.from),
          })),
      };
    })
    .sort(
      (a, b) =>
        KINDS.indexOf(a.kind) - KINDS.indexOf(b.kind) ||
        order(a.name.toUpperCase(), b.name.toUpperCase()) ||
        order(a.node.id, b.node.id),
    );
}

export function dataSources(graph: Graph): DataSource[] {
  return graph.nodes
    .filter((n) => n.type === 'DATA_SOURCE')
    .map((node) => ({
      node,
      name: node.name,
      kind: node.attributes.kind || '',
      target: node.attributes.target || '',
      product: node.attributes.product || '',
      driver: node.attributes.driver || '',
    }))
    .sort((a, b) => order(a.name, b.name) || order(a.node.id, b.node.id));
}

/** Calls below a handler or a page that lead out of sight, so its tables and services may be incomplete. */
export const unfollowedCalls = (node: Node): UnfollowedCall[] =>
  rows(node.attributes.unfollowedCalls)
    .filter((c) => typeof c.in === 'string' && typeof c.call === 'string')
    .map((c) => ({
      in: text(c.in),
      call: text(c.call),
      reason: text(c.reason),
      source: place(c.source),
    }));

/** The methods a handler runs that compute an amount (ADR 0201). */
export const calculations = (node: Node): Calculation[] =>
  rows(node.attributes.calculations)
    .filter((c) => typeof c.in === 'string')
    .map((c) => ({
      in: text(c.in),
      returns: text(c.returns),
      source: place(c.source),
      endLine: Number.isInteger(c.endLine) ? (c.endLine as number) : undefined,
      inputs: strings(c.inputs),
      constants: list(c.constants).map((k) => ({
        name: optional(k.name),
        value: optional(k.value),
        source: place(k.source),
      })),
      uses: strings(c.uses),
      calledFrom: list(c.calledFrom).map((k) => ({
        in: text(k.in),
        source: place(k.source),
        suppliedBy: strings(k.suppliedBy),
      })),
    }));

export const accessLabels: Record<string, string> = {
  SELECT: '讀取',
  INSERT: '新增',
  UPDATE: '更新',
  DELETE: '刪除',
  CALL: '呼叫',
  NEXT: '取號',
  TRUNCATE: '清空',
};
export const basisLabels: Record<string, string> = {
  DDL: '建表檔',
  ORM: '實體對應',
  MAPPER: 'Mapper 設定',
  SQL: 'SQL',
  JDBC: 'Java 程式',
};
export const kindLabels: Record<ObjectKind, string> = {
  TABLE: '資料表',
  VIEW: '檢視表',
  PROCEDURE: '預存程序',
  SEQUENCE: '序列',
  UNRESOLVED_SQL: '無法確定的 SQL',
};
/** The column's type when a definition says it; what only Java shows is a Java type, not the column's. */
export const columnType = (column: TableColumn): ColumnType | undefined =>
  column.types.find((t) => t.basis !== 'JDBC');
export const javaTypes = (column: TableColumn): string[] => [
  ...new Set(column.types.filter((t) => t.basis === 'JDBC').map((t) => t.type)),
];

/** Every field of a message with its path, parents before children. */
export function flatten(
  message: MessageField[],
  depth = 0,
  parent = '',
): { field: MessageField; depth: number; path: string }[] {
  return message.flatMap((field) => {
    const path = `${parent}${parent ? '/' : ''}${field.attribute ? '@' : ''}${field.name}`;
    return [{ field, depth, path }, ...flatten(field.children || [], depth + 1, path)];
  });
}

/** Who starts what a usage does: endpoints and jobs by handler, and pages with their own code. */
export function starters(graph: Graph): (ids: string[]) => Node[] {
  const nodes = new Map(graph.nodes.map((n) => [n.id, n])),
    endpoints = new Map<string, Node[]>();
  for (const edge of graph.relationships || [])
    if (edge.type === 'HANDLED_BY') {
      const endpoint = nodes.get(edge.from);
      if (endpoint) endpoints.set(edge.to, [...(endpoints.get(edge.to) || []), endpoint]);
    }
  return (ids) => {
    const found = new Map<string, Node>();
    for (const id of ids)
      for (const node of endpoints.get(id) || (nodes.get(id) ? [nodes.get(id)!] : []))
        found.set(node.id, node);
    return [...found.values()].sort((a, b) => order(a.name, b.name) || order(a.id, b.id));
  };
}
