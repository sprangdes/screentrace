import path from 'node:path';
import { readUtf8Limited, resolveExistingFileWithin } from './safe-files.mjs';

const attrs = (source) =>
  Object.fromEntries(
    [...source.matchAll(/([\w:-]+)\s*=\s*(["'])([\s\S]*?)\2/g)].map((match) => [
      match[1],
      match[3],
    ]),
  );
const decode = (value) =>
  value
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>');
/** Java .properties escapes: \\uXXXX (native2ascii bundles), \\n, \\t and escaped separators (RV-502). */
const unescape = (value) =>
  value
    .replace(/\\u([0-9a-fA-F]{4})/g, (_, hex) => String.fromCharCode(parseInt(hex, 16)))
    .replace(/\\n/g, '\n')
    .replace(/\\t/g, '\t')
    .replace(/\\(.)/g, '$1');
export function propertyMap(source) {
  const result = new Map();
  // A line ending in an odd number of backslashes continues on the next line (RV-502).
  const lines = [];
  let pending = null;
  for (const raw of source.split(/\r?\n/)) {
    const line = pending === null ? raw : pending + raw.replace(/^\s+/, '');
    const trailing = line.match(/\\+$/)?.[0].length ?? 0;
    if (trailing % 2 === 1) pending = line.slice(0, -1);
    else {
      lines.push(line);
      pending = null;
    }
  }
  if (pending !== null) lines.push(pending);
  for (const line of lines) {
    if (!line.trim() || /^\s*[#!]/.test(line)) continue;
    const match = line.match(/^\s*((?:\\.|[^:=\s])+)\s*[:=\s]\s*(.*)$/);
    if (match) result.set(unescape(match[1]), unescape(match[2]));
  }
  return result;
}

/** The project root, and for a Maven web root <module>/src/main/webapp also <module>, whose src/main/resources is the classpath. */
function moduleRoots(projectRoot, webRoot) {
  const roots = [projectRoot];
  const relative = path.relative(projectRoot, webRoot).split(path.sep).join('/');
  if (relative.endsWith('src/main/webapp') && relative !== 'src/main/webapp')
    roots.unshift(path.join(projectRoot, relative.slice(0, -'src/main/webapp'.length)));
  return roots;
}

/** Spring's and JSTL's default bundle, `messages.properties` on the classpath (ADR 0193). */
export async function loadSpringMessageCatalog(projectRoot, webRoot) {
  for (const root of moduleRoots(projectRoot, webRoot))
    try {
      return propertyMap(
        await readUtf8Limited(
          projectRoot,
          await resolveExistingFileWithin(
            projectRoot,
            path.join(root, 'src/main/resources/messages.properties'),
          ),
          4 * 1024 * 1024,
        ),
      );
    } catch {
      // Not in this module.
    }
  return new Map();
}
/** `<spring:message code>` and `<fmt:message key>` print their text; an unknown code stays named. */
export function renderSpringMessages(source, catalog) {
  return source.replace(
    /<(spring:message|fmt:message)\b((?:[^>"']|"[^"]*"|'[^']*')*?)(?:\/>|>\s*<\/\1\s*>)/gi,
    (raw, _, text) => {
      const item = attrs(text),
        code = item.code ?? item.key;
      if (item.var || !code || code.includes('${')) return raw;
      const message = catalog.get(code) ?? item.text ?? code;
      return message.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
    },
  );
}

export async function loadStrutsMessageCatalog(projectRoot, webRoot) {
  const resources = [];
  let webXml = '';
  try {
    webXml = await readUtf8Limited(
      projectRoot,
      path.join(webRoot, 'WEB-INF/web.xml'),
      4 * 1024 * 1024,
    );
  } catch {
    // No readable web.xml: only the default struts-config.xml is read.
  }
  const configs = new Set([path.join(webRoot, 'WEB-INF/struts-config.xml')]);
  for (const match of webXml.matchAll(
    /<param-name>\s*config(?:\/[^<]*)?\s*<\/param-name>\s*<param-value>\s*([^<]+)\s*<\/param-value>/gi,
  )) {
    // The init-param may list several struts-config files separated by commas (RV-503).
    for (const part of decode(match[1]).split(',')) {
      const value = part.trim();
      if (value.startsWith('/') && !value.includes('..')) configs.add(path.join(webRoot, value));
    }
  }
  for (const file of [...configs].sort())
    try {
      const source = await readUtf8Limited(
        projectRoot,
        await resolveExistingFileWithin(projectRoot, file),
        4 * 1024 * 1024,
      );
      for (const match of source.matchAll(/<message-resources\b([^>]*?)\/?\s*>/gi)) {
        const item = attrs(match[1]),
          parameter = (item.parameter || '').replaceAll('.', '/');
        if (parameter) resources.push({ key: item.key || '', parameter });
      }
    } catch {
      // A missing or unreadable config declares no message resources.
    }
  const bundles = new Map();
  for (const resource of resources) {
    if (bundles.has(resource.parameter)) continue;
    const candidates = [
      path.join(webRoot, 'WEB-INF/classes', `${resource.parameter}.properties`),
      ...moduleRoots(projectRoot, webRoot).flatMap((root) =>
        ['src/main/resources', 'src/main/java'].map((dir) =>
          path.join(root, dir, `${resource.parameter}.properties`),
        ),
      ),
      path.join(projectRoot, 'src/main/webapp/WEB-INF/classes', `${resource.parameter}.properties`),
    ];
    let values = new Map();
    for (const candidate of candidates)
      try {
        values = propertyMap(
          await readUtf8Limited(
            projectRoot,
            await resolveExistingFileWithin(projectRoot, candidate),
            4 * 1024 * 1024,
          ),
        );
        break;
      } catch {
        // Try the next location of the bundle; none found leaves it empty.
      }
    bundles.set(resource.parameter, values);
  }
  return {
    resources,
    bundles,
    defaultBundle: resources.find((resource) => !resource.key)?.parameter || null,
  };
}

export function renderStrutsMessages(source, catalog) {
  return source.replace(
    /<(bean|s):message\b([^>]*?)(?:\/>|>(?:\s*<\/\1:message\s*>)?)/gi,
    (_tag, _prefix, attributeText) => {
      const item = attrs(attributeText),
        key = item.key;
      if (!key) return '（訊息 key：（未提供））';
      const selected = item.bundle
        ? catalog.resources.find((resource) => resource.key === item.bundle)?.parameter ||
          item.bundle.replaceAll('.', '/')
        : catalog.defaultBundle;
      let value = selected ? catalog.bundles.get(selected)?.get(key) : null;
      if (value == null) value = `（訊息 key：${key}）`;
      for (let i = 0; i < 10; i++) {
        const arg = item[`arg${i}`];
        if (arg != null)
          value = value.replaceAll(
            `{${i}}`,
            arg.includes('${') || arg.includes('<%') ? '示意值' : arg,
          );
      }
      return value.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
    },
  );
}
