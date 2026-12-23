import { Payload } from './contracts';

/** Roles named by the application's own access rules (ADR 0195), with the names its pages use. */
export function previewRoles(payload: Payload): Map<string, string> {
  const roles = new Map<string, string>();
  for (const node of payload.graph.nodes)
    if (node.type === 'SCREEN' && node.attributes.securityRoles)
      try {
        const named = JSON.parse(node.attributes.securityRoles);
        for (const [role, name] of Object.entries(named))
          if (/^ROLE_[A-Z][A-Z0-9_]{0,60}$/.test(role) && typeof name === 'string')
            roles.set(role, name);
      } catch {
        // Unreadable rules name no role.
      }
  return new Map([...roles].sort(([a], [b]) => (a < b ? -1 : 1)));
}

/** Someone who has not signed in yet, as on the application's own sign-in page. */
export const VISITOR = '';

/**
 * Whether an access expression holds for one signed-in role, or for a visitor. Only role checks, `and`, `or` and
 * `not` are read; anything else is not known and answers undefined.
 */
export function roleAllows(expression: string, role: string): boolean | undefined {
  const text = expression.trim().replace(/^\$\{([^]*)\}$/, '$1');
  const either = text.split(/\s+or\s+|\s*\|\|\s*/);
  if (either.length > 1) {
    const values = either.map((part) => roleAllows(part, role));
    return values.includes(true) ? true : values.includes(undefined) ? undefined : false;
  }
  const both = text.split(/\s+and\s+|\s*&&\s*/);
  if (both.length > 1) {
    const values = both.map((part) => roleAllows(part, role));
    return values.includes(false) ? false : values.includes(undefined) ? undefined : true;
  }
  const negated = /^(?:!|not\s+)\s*([^]+)$/.exec(text);
  if (negated) {
    const value = roleAllows(negated[1], role);
    return value === undefined ? undefined : !value;
  }
  if (text === 'permitAll') return true;
  if (text === 'denyAll') return false;
  if (/^is(?:Fully)?Authenticated\(\)$/.test(text)) return role !== VISITOR;
  if (text === 'isAnonymous()') return role === VISITOR;
  const check = /^has(?:Any)?(?:Role|Authority)\(([^()]*)\)$/.exec(text);
  const names = check
    ? [...check[1].matchAll(/['"]([\w-]+)['"]/g)].map((m) => m[1])
    : /^ROLE_\w+(?:\s*,\s*ROLE_\w+)*$/.test(text)
      ? text.split(/\s*,\s*/)
      : [];
  if (!names.length) return undefined;
  return names.some((name) => name === role || 'ROLE_' + name === role);
}

/** Shows the page as one role sees it; without a role every part is visible. */
export function applyRole(doc: Document, role: string | undefined) {
  for (const node of doc.querySelectorAll<HTMLElement>('[data-st-role-access]')) {
    let rules: unknown = [];
    try {
      rules = JSON.parse(node.dataset.stRoleAccess!);
    } catch {
      continue;
    }
    const hide =
      role !== undefined &&
      Array.isArray(rules) &&
      rules.some((rule) => typeof rule === 'string' && roleAllows(rule, role) === false);
    node.toggleAttribute('data-st-role-hidden', hide);
  }
}

/** Whether the role can open the screen at all, by the rules of every URL that shows it. */
export function roleOpens(payload: Payload, id: string, role: string): boolean {
  const node = payload.graph.nodes.find((n) => n.id === id);
  try {
    const rules = JSON.parse(node?.attributes.securityAccess || '[]');
    return !rules.length || rules.some((rule: string) => roleAllows(rule, role) !== false);
  } catch {
    return true;
  }
}
