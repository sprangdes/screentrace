import { Node, Source } from '../contracts';

/** A condition under which server code refuses to go on, with what it says (ADR 0202). */
export interface ServerCheck {
  kind: 'THROW' | 'REJECT' | 'RETURN';
  when: string[];
  type?: string;
  field?: string;
  message?: string;
  messageKey?: string;
  in: string;
  source?: Source;
  resolution: string;
}
/** Who may use an API: from the URL rules, an annotation, or a role check in the code. */
export interface AccessRule {
  basis: 'URL' | 'METHOD' | 'CODE';
  /**
   * What a role test in the code decides (ADR 0206): the role is needed, it is one way in beside
   * the conditions in `or`, or it only changes what is done.
   */
  effect: 'REQUIRED' | 'ALTERNATIVE' | 'CHOICE' | 'UNKNOWN';
  rule: string;
  or: string[];
  path?: string;
  in?: string;
  source?: Source;
  resolution: string;
}

type Row = Record<string, unknown>;
const rows = (raw: string | undefined): Row[] => {
  if (!raw) return [];
  try {
    const value = JSON.parse(raw);
    return Array.isArray(value)
      ? value.filter((r) => !!r && typeof r === 'object' && !Array.isArray(r))
      : [];
  } catch {
    return [];
  }
};
const optional = (value: unknown) => (typeof value === 'string' && value ? value : undefined);
const place = (value: unknown): Source | undefined => {
  const source = value as Partial<Source> | undefined;
  return source && typeof source.file === 'string' && Number.isInteger(source.line)
    ? { file: source.file, line: source.line! }
    : undefined;
};

/** Checks in the code below a handler; anything malformed is left out, never guessed at. */
export const serverChecks = (handler: Node): ServerCheck[] =>
  rows(handler.attributes.serverChecks)
    .filter(
      (r) => ['THROW', 'REJECT', 'RETURN'].includes(r.kind as string) && typeof r.in === 'string',
    )
    .map((r) => ({
      kind: r.kind as ServerCheck['kind'],
      when: Array.isArray(r.when) ? r.when.filter((w) => typeof w === 'string') : [],
      type: optional(r.type),
      field: optional(r.field),
      message: optional(r.message),
      messageKey: optional(r.messageKey),
      in: r.in as string,
      source: place(r.source),
      resolution: optional(r.resolution) || 'UNRESOLVED',
    }));

/** The rules on an endpoint (by URL) or on a handler (its code and annotations). */
export const accessRules = (node: Node): AccessRule[] =>
  rows(node.attributes.accessRules)
    .filter(
      (r) => ['URL', 'METHOD', 'CODE'].includes(r.basis as string) && typeof r.rule === 'string',
    )
    .map((r) => ({
      basis: r.basis as AccessRule['basis'],
      effect: ['ALTERNATIVE', 'CHOICE', 'UNKNOWN'].includes(r.effect as string)
        ? (r.effect as AccessRule['effect'])
        : 'REQUIRED',
      rule: r.rule as string,
      or: Array.isArray(r.or) ? r.or.filter((o) => typeof o === 'string') : [],
      path: optional(r.path),
      in: optional(r.in),
      source: place(r.source),
      resolution: optional(r.resolution) || 'CONFIRMED',
    }));
