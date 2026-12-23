import { expandGraphFragments } from './template-fragments.mjs';
import {
  templatePreview,
  snapshotMotionCss,
  requestDirectories,
  openStaticSnapshot,
  offlineIconAffordances,
  offlineDisclosureState,
} from './template-preview.mjs';
import { metadataValue } from './expansion-anchor.mjs';
import { lstat, mkdir, readdir, realpath } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { chromium } from 'playwright';
import { collectElementStyles, thumbnailDataUri, captureOptions } from './element-styles.mjs';
import {
  captureConcurrency,
  captureDeadline,
  exclusive,
  outputChains,
  runChains,
} from './capture-pool.mjs';
import {
  annotateConditions,
  annotateMessages,
  annotateSource,
  convertControls,
  expressionList,
  markupTokens,
  markupAttributes,
  addMarkupAttributes,
  replaceMarkupAttribute,
  stripMarkupAttributes,
  replaceDynamicExpressions,
} from './preview-markup.mjs';
import {
  deduplicateMappings,
  discoverSpringResourceMappings,
} from './spring-resource-mappings.mjs';
import {
  loadStrutsMessageCatalog,
  renderStrutsMessages,
  loadSpringMessageCatalog,
  renderSpringMessages,
} from './struts-messages.mjs';
import { loadStrutsMenus, expandStrutsMenus } from './struts-menu.mjs';
import { renderUnsupportedJsfTags } from './unsupported-components.mjs';
import { prepareReactPreview } from './react-preview.mjs';
import {
  assertOutputPathWithin,
  createDirectoryWithin,
  readAnalysisGraph,
  readBufferLimited,
  readUtf8Limited,
  resolveExistingDirectoryWithin,
  resolveExistingFileWithin,
  writeBufferWithin,
} from './safe-files.mjs';
/**
 * A root-absolute style URL with no local asset (a hard-coded context path such as /zeprs/images/x.gif) would be
 * computed as file:///zeprs/… outside the analysis output, which the preview reader must refuse. Its request is
 * already blocked, so it becomes an inert URL instead.
 */
const UNRESOLVED_ASSET = 'about:blank';

const [targetArg, outputArg, ...extraArgs] = process.argv.slice(2);
const previewV2 = extraArgs.includes('--preview-v2');
const styleOptions = captureOptions(extraArgs);
if (!targetArg)
  throw new Error('Usage: capture-static-jsp.mjs <target-project> [output-directory]');
const target = path.resolve(targetArg);
const output = path.resolve(outputArg || path.join(target, '.screentrace'));
await resolveExistingDirectoryWithin(target, target);
const projectRoot = target;
const graph = await readAnalysisGraph(output);
if (previewV2 && !['2.2', '2.3', '2.4'].includes(graph.schemaVersion))
  throw new Error(`新預覽只接受 schema 2.2、2.3、2.4，收到 ${graph.schemaVersion ?? '未設定'}`);
const styleCapture = {
  version: '2',
  schemaVersion: '2.2',
  screens: {},
  styles: {},
  defaults: {},
  diagnostics: [],
};
/** Model and flash attributes that carry a handler's message (ADR 0194). */
const messageKeys = new Set(
  graph.nodes.flatMap((node) => {
    try {
      return JSON.parse(node.attributes?.pageOutcomes || '[]').flatMap((o) =>
        Object.keys(o.model || {}),
      );
    } catch {
      return [];
    }
  }),
);
const endpointByPath = new Map(
  graph.nodes
    .filter((node) => node.type === 'ENDPOINT')
    .map((node) => [node.attributes?.path, node]),
);
const handlerByEndpoint = new Map(
  graph.relationships
    .filter((edge) => edge.type === 'HANDLED_BY')
    .map((edge) => [edge.from, edge.to]),
);
const screenByHandler = new Map(
  graph.relationships.filter((edge) => edge.type === 'RENDERS').map((edge) => [edge.from, edge.to]),
);
const WEB_ROOT_NAMES = ['src/main/webapp', 'WebContent', 'WebRoot', 'webapp', 'web'];
function nestedWebRoot(graph) {
  const roots = new Set();
  for (const node of graph.nodes) {
    const view = node.type === 'SCREEN' ? node.attributes?.view?.replaceAll('\\', '/') : null;
    if (!view) continue;
    const match = view.match(
      new RegExp(
        `^(.+?/(?:${WEB_ROOT_NAMES.map((name) => name.replaceAll('/', '\\/')).join('|')}))/`,
      ),
    );
    if (match) roots.add(match[1]);
  }
  return roots.size === 1 ? [...roots][0] : null;
}
let webRoot = path.join(target, 'src/main/webapp');
if (previewV2) {
  let found = false;
  for (const candidate of WEB_ROOT_NAMES) {
    try {
      await resolveExistingDirectoryWithin(target, path.join(target, candidate));
      webRoot = path.join(target, candidate);
      found = true;
      break;
    } catch {
      // Not a directory of the project: try the next web root name.
    }
  }
  // A Maven submodule (oussamazoghlami/SpringStrutsHibernate: StrutsSpringExample/src/main/webapp) has no top-level web root;
  // when every screen view lies under one nested web root, that is the application's.
  if (!found) {
    const nested = nestedWebRoot(graph);
    if (nested)
      try {
        await resolveExistingDirectoryWithin(target, path.join(target, nested));
        webRoot = path.join(target, nested);
      } catch {
        // The nested web root is unusable; keep the default.
      }
  }
}
const tagRoot = path.join(webRoot, 'WEB-INF/tags');
const strutsMessages = await loadStrutsMessageCatalog(target, webRoot);
const strutsMenus = await loadStrutsMenus(target, webRoot);
const springMessages = previewV2 ? await loadSpringMessageCatalog(target, webRoot) : new Map();
const htmlRoot = path.join(output, 'static-preview');
const screenshotRoot = path.join(output, 'screenshots');
const htmlRootReal = await createDirectoryWithin(output, htmlRoot);
const screenshotRootReal = await createDirectoryWithin(output, screenshotRoot);
async function exists(file, root = projectRoot, kind = 'file') {
  try {
    return kind === 'directory'
      ? !!(await resolveExistingDirectoryWithin(root, file))
      : !!(await resolveExistingFileWithin(root, file));
  } catch {
    return false;
  }
}
async function text(file) {
  const source = await readUtf8Limited(projectRoot, file);
  return /\.(?:jspf?|html?|tagx?)$/i.test(file)
    ? markupTokens(source)
        .map((t) =>
          t.name && !t.closing
            ? stripMarkupAttributes(
                t.text,
                (n) =>
                  n.startsWith('data-st-demo-') ||
                  [
                    'data-st-model-key',
                    'data-st-model-if',
                    'data-st-submitted-key',
                    'data-st-submitted-format',
                  ].includes(n),
              )
            : t.text,
        )
        .join('')
    : source;
}
async function writeOutput(file, content) {
  await writeBufferWithin(output, file, content);
}
const captureDiagnostics = [];
const conventionalAssetMappings = [
  [path.join(webRoot, 'resources'), 'resources'],
  [path.join(webRoot, 'css'), 'css'],
  [path.join(webRoot, 'js'), 'js'],
  [path.join(webRoot, 'images'), 'images'],
  [path.join(webRoot, 'style'), 'style'],
  [path.join(webRoot, 'script'), 'script'],
  [path.join(target, 'src/main/resources/static'), ''],
  [path.join(target, 'src/main/resources/public'), ''],
].map(([sourceDir, assetKey]) => ({
  urlPrefix: assetKey ? `/${assetKey}/` : null,
  assetKey,
  sourceDir,
}));
// Source files are reached through real paths; a symlinked project or output folder must compare
// and relativize real paths only (RV-504).
const realOrSelf = async (file) => {
  try {
    return await realpath(file);
  } catch {
    return path.resolve(file);
  }
};
const resourceMappings = deduplicateMappings([
  ...conventionalAssetMappings,
  ...(await discoverSpringResourceMappings(target, webRoot, (file) =>
    readUtf8Limited(projectRoot, file, 4 * 1024 * 1024),
  )),
]);
for (const mapping of resourceMappings) mapping.sourceDirReal = await realOrSelf(mapping.sourceDir);
const outputReal = await realOrSelf(output);
async function resourceEncodings(file) {
  const consumers = [];
  for (const ref of graph.nodes.filter((n) => n.attributes?.kind === 'STATIC_RESOURCE_REFERENCE')) {
    const raw = ref.attributes.href;
    if (!raw || /[:{]/.test(raw)) continue;
    const owners = graph.nodes.filter(
      (n) => n.type === 'SCREEN' && n.attributes?.view === ref.source.file,
    );
    for (const owner of owners) {
      const urls = raw.startsWith('/')
        ? [raw]
        : requestDirectories(graph, owner.id).map((base) => path.posix.normalize(base + raw));
      if (
        urls.some((url) => {
          const mapping = mappingFor(url);
          return (
            mapping &&
            path.resolve(mapping.sourceDirReal, url.slice(mapping.urlPrefix.length)) === file
          );
        })
      )
        consumers.push(owner.attributes.sourceEncoding || 'UTF-8');
    }
  }
  return [...new Set(consumers)];
}
async function copyAssets() {
  let copied = false;
  for (const mapping of resourceMappings)
    if (await exists(mapping.sourceDir, projectRoot, 'directory')) {
      const source = await resolveExistingDirectoryWithin(projectRoot, mapping.sourceDir);
      const destination = await assertOutputPathWithin(
        output,
        path.join(htmlRootReal, 'assets', mapping.assetKey),
      );
      await copyDirectory(source, destination, 0);
      copied = true;
    }
  // Once over the whole assets folder: a mapping with an empty asset key copies into the folder
  // itself, and rewriting per mapping rewrote the other mappings' stylesheets again (RV-509).
  if (copied)
    await rewriteCssUrls(await assertOutputPathWithin(output, path.join(htmlRootReal, 'assets')));
}
async function copyDirectory(source, destination, depth) {
  if (depth > 64) {
    captureDiagnostics.push(`Asset directory depth limit reached: ${source}`);
    return;
  }
  await mkdir(await assertOutputPathWithin(output, destination), { recursive: true });
  for (const entry of await readdir(source, { withFileTypes: true })) {
    if (++assetBudget.files > 100_000) {
      captureDiagnostics.push('Asset file count limit reached; remaining assets skipped.');
      return;
    }
    const from = path.join(source, entry.name),
      to = await assertOutputPathWithin(output, path.join(destination, entry.name));
    const info = await lstat(from);
    if (info.isSymbolicLink()) {
      captureDiagnostics.push(`Symbolic link asset skipped: ${path.relative(projectRoot, from)}`);
      continue;
    }
    if (info.isDirectory()) await copyDirectory(from, to, depth + 1);
    else if (
      info.isFile() &&
      info.size <= 8 * 1024 * 1024 &&
      assetBudget.bytes + info.size <= 1024 * 1024 * 1024
    ) {
      let content = await readBufferLimited(
        projectRoot,
        from,
        Math.min(8 * 1024 * 1024, 1024 * 1024 * 1024 - assetBudget.bytes),
      );
      if (/\.css$/i.test(from)) {
        try {
          new TextDecoder('utf-8', { fatal: true }).decode(content);
        } catch {
          const encodings = await resourceEncodings(from);
          if (encodings.length === 1 && encodings[0] !== 'UTF-8') {
            content = Buffer.from(
              new TextDecoder(encodings[0], { fatal: true }).decode(content),
              'utf8',
            );
            captureDiagnostics.push(
              'SOURCE_RESOURCE_ENCODING: ' + path.relative(projectRoot, from) + '; ' + encodings[0],
            );
          } else
            captureDiagnostics.push(
              'SOURCE_RESOURCE_ENCODING_UNRESOLVED: ' + path.relative(projectRoot, from),
            );
        }
        if (content.byteLength > 8 * 1024 * 1024) continue;
      }
      if (assetBudget.bytes + content.byteLength > 1024 * 1024 * 1024) {
        captureDiagnostics.push('Converted asset byte limit reached.');
        continue;
      }
      assetBudget.bytes += content.byteLength;
      await writeBufferWithin(output, to, content);
    } else if (info.isFile())
      captureDiagnostics.push(
        `Asset byte limit reached; skipped ${path.relative(projectRoot, from)}.`,
      );
  }
}
const assetBudget = { files: 0, bytes: 0 };
function mappingFor(url) {
  return resourceMappings
    .filter((mapping) => mapping.urlPrefix && url.startsWith(mapping.urlPrefix))
    .sort((a, b) => b.urlPrefix.length - a.urlPrefix.length)[0];
}
async function rewriteCssUrls(directory) {
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const file = await assertOutputPathWithin(output, path.join(directory, entry.name));
    if (entry.isSymbolicLink()) continue;
    if (entry.isDirectory()) await rewriteCssUrls(file);
    else if (entry.isFile() && entry.name.endsWith('.css')) {
      // Rewrite byte for byte: a stylesheet left in its own encoding (Big5, GBK) stays intact,
      // and only the ASCII url(...) references change (RV-509).
      const fileDir = await realOrSelf(path.dirname(file));
      const css = (await readBufferLimited(output, file, 8 * 1024 * 1024)).toString('latin1');
      await writeOutput(
        file,
        Buffer.from(
          css.replace(/url\(\s*(["']?)(\/[^)'"\s]+)(\1)\s*\)/g, (_, quote, url, closingQuote) => {
            const mapping = mappingFor(url);
            if (!mapping) return `url(${quote}${UNRESOLVED_ASSET}${closingQuote})`;
            const destination = path.join(
              htmlRootReal,
              'assets',
              mapping.assetKey,
              url.substring(mapping.urlPrefix.length),
            );
            return `url(${quote}${path.relative(fileDir, destination).replaceAll(path.sep, '/')}${closingQuote})`;
          }),
          'latin1',
        ),
      );
    }
  }
}
await copyAssets();
function attrs(source) {
  const values = {};
  for (const match of source.matchAll(/([\w:-]+)\s*=\s*(["'])([\s\S]*?)\2/g))
    values[match[1]] = match[3];
  return values;
}
function removeDirectives(source) {
  return source.replace(/<%@[^%]*%>/g, '').replace(/<%--[\s\S]*?--%>/g, '');
}
async function expandIncludes(source, currentFile, stack = new Set(), depth = 0) {
  if (depth >= 16) {
    captureDiagnostics.push('Include depth limit reached; remaining include not rendered.');
    return source;
  }
  let expanded = await replaceAsync(
    source,
    /<%@\s*include\s+file\s*=\s*(["'])(.*?)\1\s*%>/gi,
    async (match) => {
      const includePath = match[2];
      const file = includePath.startsWith('/')
        ? path.join(webRoot, includePath)
        : path.resolve(path.dirname(currentFile), includePath);
      if (stack.has(file) || !(await exists(file, webRoot))) return '';
      const next = new Set(stack);
      next.add(file);
      const included = await text(file);
      return expandIncludes(
        previewV2
          ? annotateSource(
              included,
              path.relative(target, file).replaceAll(path.sep, '/'),
              graph.nodes,
            )
          : included,
        file,
        next,
        depth + 1,
      );
    },
  );
  if (previewV2)
    expanded = await replaceAsync(
      expanded,
      /<(?:jsp:include|c:import)\b([^>]*?)(?:\/>|>[\s\S]*?<\/(?:jsp:include|c:import)\s*>)/gi,
      async (match) => {
        const includePath = attrs(match[1]).page ?? attrs(match[1]).url;
        if (!includePath || includePath.includes('${')) {
          captureDiagnostics.push('Dynamic include not rendered.');
          return '';
        }
        let file = includePath.startsWith('/')
          ? path.join(webRoot, includePath)
          : path.resolve(path.dirname(currentFile), includePath);
        if (
          match[0].startsWith('<c:import') &&
          !includePath.startsWith('/') &&
          !(await exists(file, webRoot))
        ) {
          const candidates = [];
          for (
            let parent = path.dirname(path.dirname(currentFile));
            parent.startsWith(webRoot) && parent !== path.dirname(parent);
            parent = path.dirname(parent)
          ) {
            const candidate = path.resolve(parent, includePath);
            if (await exists(candidate, webRoot)) candidates.push(candidate);
          }
          if (candidates.length === 1) {
            file = candidates[0];
            captureDiagnostics.push('JSP_IMPORT_BASE_INFERRED: ' + includePath);
          }
        }
        if (stack.has(file) || !(await exists(file, webRoot))) {
          captureDiagnostics.push('Missing or cyclic include not rendered.');
          return '';
        }
        const next = new Set(stack);
        next.add(file);
        return expandIncludes(
          annotateSource(
            await text(file),
            path.relative(target, file).replaceAll(path.sep, '/'),
            graph.nodes,
          ),
          file,
          next,
          depth + 1,
        );
      },
    );
  return expanded;
}
// Struts Tiles: a page definition's template is rendered with its resolved put values (screen.attributes.tilesAttributes).
const TILES_INSERT =
  /<tiles:(insert|insertAttribute|insertDefinition|insertTemplate)\b((?:[^>"']|"[^"]*"|'[^']*')*?)(?:\/>|>([\s\S]*?)<\/tiles:\1\s*>)/gi;
function tilesContext(screen) {
  const raw = screen.attributes?.tilesAttributes;
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    captureDiagnostics.push('Tiles attributes unreadable; template slots not rendered.');
    return null;
  }
}
function escapeHtml(value) {
  return String(value).replace(
    /[&<>"']/g,
    (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c],
  );
}
function tilesPagePath(value, currentFile) {
  return value.startsWith('/')
    ? path.join(webRoot, value)
    : path.resolve(path.dirname(currentFile), value);
}
function inlineTilesPuts(body, currentFile) {
  const result = {};
  for (const match of body.matchAll(/<tiles:put(?:-attribute|Attribute)?\b([^>]*?)\/?>/gi)) {
    const a = attrs(match[1]);
    if (!a.name || a.value === undefined) continue;
    result[a.name] =
      /\.(?:jspf?|html?)$/i.test(a.value) && !a.value.includes('${')
        ? { path: path.relative(target, tilesPagePath(a.value, currentFile)) }
        : { value: a.value };
  }
  return result;
}
async function tilesPage(file, context, stack, depth) {
  if (stack.has(file) || !(await exists(file))) {
    captureDiagnostics.push('Missing or cyclic Tiles page not rendered.');
    return '';
  }
  const next = new Set(stack);
  next.add(file);
  const included = await expandIncludes(
    annotateSource(
      await text(file),
      path.relative(target, file).replaceAll(path.sep, '/'),
      graph.nodes,
    ),
    file,
    next,
    depth + 1,
  );
  return expandTiles(included, context, file, next, depth + 1);
}
async function tilesEntry(entry, name, stack, depth) {
  if (entry?.path) return tilesPage(path.join(target, entry.path), null, stack, depth);
  if (entry?.definition)
    return tilesPage(path.join(target, entry.definition.template), entry.definition, stack, depth);
  if (entry && 'value' in entry) return escapeHtml(entry.value);
  captureDiagnostics.push(`Tiles attribute not rendered: ${name}`);
  return '';
}
/**
 * A layout's list attributes (put-list-attribute stylesheets/javascripts) are read with tilesx:useAttribute or
 * tiles:importAttribute and looped with c:forEach; each loop over one becomes its body once per listed value.
 */
function expandTilesLists(source, attributes) {
  const lists = new Map(
    Object.entries(attributes)
      .filter(([, entry]) => Array.isArray(entry?.list))
      .map(([name, entry]) => [name, entry.list]),
  );
  if (!lists.size) return source;
  for (const match of source.matchAll(
    /<tiles(?:x)?:(?:useAttribute|importAttribute)\b([^>]*?)\/?>/gi,
  )) {
    const a = attrs(match[1]);
    if (a.name && lists.has(a.name)) {
      if (a.id) lists.set(a.id, lists.get(a.name));
      if (a.toName) lists.set(a.toName, lists.get(a.name));
    }
  }
  return source.replace(
    /<c:forEach\b([^>]*?)>([\s\S]*?)<\/c:forEach\s*>/gi,
    (loop, attributeText, body) => {
      const a = attrs(attributeText),
        items = /^\$\{\s*([A-Za-z_][\w]*)\s*\}$/.exec(a.items ?? '')?.[1];
      if (!items || !a.var || !lists.has(items)) return loop;
      const variable = new RegExp(`\\$\\{\\s*${a.var}\\s*\\}`, 'g');
      return lists
        .get(items)
        .map((value) => body.replace(variable, value.replaceAll('$', '$$$$')))
        .join('');
    },
  );
}
async function expandTiles(source, context, currentFile, stack, depth) {
  if (depth >= 16) {
    captureDiagnostics.push('Tiles depth limit reached; remaining insert not rendered.');
    return source;
  }
  const attributes = context?.attributes ?? {};
  source = expandTilesLists(source, attributes);
  const strings = source.replace(
    /<tiles:getAsString\b((?:[^>"']|"[^"]*"|'[^']*')*?)\/?>/gi,
    (_, attributeText) => {
      const name = attrs(attributeText).name,
        entry = attributes[name];
      if (entry && 'value' in entry) return escapeHtml(entry.value);
      captureDiagnostics.push(`Tiles string attribute not rendered: ${name}`);
      return '';
    },
  );
  return replaceAsync(strings, TILES_INSERT, async (match) => {
    const tag = match[1].toLowerCase(),
      a = attrs(match[2]);
    const attribute =
      tag === 'insertattribute'
        ? a.name
        : tag === 'insert'
          ? (a.attribute ?? (a.name in attributes ? a.name : undefined))
          : undefined;
    if (attribute !== undefined) return tilesEntry(attributes[attribute], attribute, stack, depth);
    const page =
      tag === 'inserttemplate'
        ? a.template
        : tag === 'insert'
          ? (a.page ?? a.template ?? a.component)
          : undefined;
    if (page && !page.includes('${'))
      return tilesPage(
        tilesPagePath(page, currentFile),
        { attributes: inlineTilesPuts(match[3] || '', currentFile) },
        stack,
        depth,
      );
    captureDiagnostics.push(
      `Tiles insert not rendered: ${a.definition ?? a.name ?? a.attribute ?? page ?? tag}`,
    );
    return '';
  });
}
function placeholder(expression) {
  const value = expression.trim().replace(/^(?:session|request|application|page)Scope\./, '');
  const escaped = value.match(/^fn:escapeXml\((.+)\)$/);
  if (escaped) return placeholder(escaped[1]);
  // `empty x ? … : x.name`: a filled record shows its own value.
  const filled = value.match(/^(?:not\s+|!\s*)?empty\s+[\w.]+\s*\?([^?]*):([^?]*)$/);
  if (filled) {
    const side = filled[/^(?:not\s|!)/.test(value) ? 1 : 2].trim();
    return /^(['"]).*\1$/.test(side) ? side.slice(1, -1) : placeholder(side);
  }
  // Mirrored by `sample` in the viewer's journey-data.ts.
  if (
    /^fn:length\(/.test(value) ||
    /(?:^|\.)(?:page|pageNo|pageCount|totalPages|count|size)$/.test(value)
  )
    return '1';
  if (/\.\w*(?:At|Date|_at|_date)$/.test(value) && !/birthDate$/.test(value)) return '2026/01/01';
  if (
    /(^|[._])(premium|amount|total|price|fee)$/i.test(value) ||
    /[a-z](Premium|Amount|Total|Price|Fee)$/.test(value)
  )
    return '1,000';
  if (value.includes('pageContext')) return '';
  if (/\.id$/.test(value)) return '1';
  if (/\.(firstName|givenName)$/.test(value)) return 'Alex';
  if (/\.lastName$/.test(value)) return 'Johnson';
  if (/\.(address|street)$/.test(value)) return '123 Sample Street';
  if (/\.(city|town)$/.test(value)) return 'Taipei';
  if (/\.(telephone|phone|mobile)$/.test(value)) return '02-5555-0101';
  if (/\.(birthDate|date)$/.test(value)) return '2020-05-12';
  if (/\.(description|message|note)$/.test(value)) return 'Routine check-up';
  if (/\.type\.name$/.test(value)) return 'Dog';
  if (/\.(name|title)$/.test(value)) return /owner/.test(value) ? 'Alex Johnson' : 'Buddy';
  if (/errorMessage/.test(value)) return 'Validation message';
  // A record's value is named by its own property, not by the record: `p.owner_name` → `OwnerName`.
  // No spaces: the same text can be part of an id.
  const path = /^[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+$/.test(value) ? value.split('.') : null;
  if (path) {
    if (path.length > 2 && ['label', 'name', 'code', 'value'].includes(path.at(-1))) path.pop();
    return path.at(-1).replace(/(?:^|_+)([A-Za-z])/g, (_, c) => c.toUpperCase());
  }
  return value.split(/[.[' ]/)[0].replace(/^./, (c) => c.toUpperCase()) || 'Sample value';
}
function replaceExpressions(source, values = {}, facts = {}) {
  if (previewV2)
    return replaceDynamicExpressions(source, (expression) => {
      const value = expression.trim(),
        escaped = value.match(/^fn:escapeXml\((.+)\)$/)?.[1];
      const alternatives = value.match(
        /^(.+?)\s*\?\s*(['"])([^'"\\]*)\2\s*:\s*(['"])([^'"\\]*)\4$/,
      );
      if (alternatives) {
        const guard = alternatives[1].trim();
        const decision =
          jspBoolean(guard, facts, false) ??
          (/^empty\s+[\w.]+$/.test(guard) || /^[\w.]+\s+(?:eq|==)\s*['"]/.test(guard));
        return decision ? alternatives[3] : alternatives[5];
      }
      return (
        values[value] ??
        (Object.hasOwn(facts, value) ? facts[value] : undefined) ??
        (escaped ? (values[escaped] ?? placeholder(escaped)) : placeholder(value))
      );
    });
  return source.replace(/\$\{([^}]+)\}/g, (_, expression) => {
    const value = expression.trim(),
      escaped = value.match(/^fn:escapeXml\((.+)\)$/)?.[1];
    return (
      values[value] ?? (escaped ? (values[escaped] ?? placeholder(escaped)) : placeholder(value))
    );
  });
}

/**
 * Boolean attributes written as EL (`readonly="${not empty form.previousId}"`) take any value as
 * true in HTML, so sample text would lock the field. Decide them from the screen's facts; an
 * undecided one is left off so the preview stays usable (ADR 0187).
 */
function booleanAttributes(source, facts) {
  return source.replace(
    /(\s)(readonly|disabled|checked|selected|multiple|hidden|required)\s*=\s*(["'])\s*\$\{([^}]*)\}\s*\3/gi,
    (_, space, name, quote, guard) => {
      const text = guard.trim();
      const value =
        text === 'true' ? true : text === 'false' ? false : jspBoolean(text, facts, false);
      return value ? `${space}${name}=${quote}${name}${quote}` : '';
    },
  );
}

function jspBoolean(guard, facts, snapshot) {
  const atom = (text) => {
    const compare = text.match(/^([A-Za-z_][\w.]*)\s+(eq|ne|==|!=)\s+(['"])([A-Z][A-Z0-9_]*)\3$/);
    if (compare && Object.hasOwn(facts, compare[1]))
      return (facts[compare[1]] === compare[4]) === ['eq', '=='].includes(compare[2]);
    const flag = text.match(/^([A-Za-z_][\w.]*)\s+(eq|ne|==|!=)\s+(true|false)$/);
    if (flag && typeof facts[flag[1]] === 'boolean')
      return (facts[flag[1]] === (flag[3] === 'true')) === ['eq', '=='].includes(flag[2]);
    const empty = text.match(/^(not\s+|!\s*)?empty\s+([A-Za-z_][\w.]*)$/);
    if (empty && typeof facts['#empty:' + empty[2]] === 'boolean')
      return empty[1] ? !facts['#empty:' + empty[2]] : facts['#empty:' + empty[2]];
    const simple = text.match(/^(?:(not\s+|!\s*))?([A-Za-z_][\w.]*)$/);
    if (simple && typeof facts[simple[2]] === 'boolean')
      return simple[1] ? !facts[simple[2]] : facts[simple[2]];
    if (snapshot && /^not\s+empty\s+[A-Za-z_][\w.]*$/.test(text)) return false;
    return undefined;
  };
  const results = guard.split(/\s+(?:or|\|\|)\s+/).map((terms) => {
    const values = terms.split(/\s+(?:and|&&)\s+/).map((text) => atom(text.trim()));
    return values.includes(false)
      ? false
      : values.every((value) => value === true)
        ? true
        : undefined;
  });
  return results.includes(true)
    ? true
    : results.every((value) => value === false)
      ? false
      : undefined;
}

function screenModelFacts(screen) {
  // A request-mode screen has renders of its own (ADR 0186); a JSP state screen uses its base's.
  const own = (graph.relationships || []).filter(
    (edge) => edge.type === 'RENDERS' && edge.to === screen.id,
  );
  const renders = own.length
    ? own
    : (graph.relationships || []).filter(
        (edge) =>
          edge.type === 'RENDERS' && edge.to === (screen.attributes?.stateVariantOf || screen.id),
      );
  const facts = renders.map((edge) => {
    const values = Object.create(null);
    for (const item of edge.evidence || [])
      if (item.parser === 'SpringRequestCondition')
        try {
          const condition = JSON.parse(item.detail);
          if (condition.modelAttribute && ['true', 'false'].includes(condition.negated))
            values[condition.modelAttribute] = condition.negated === 'false';
          for (const [key, value] of Object.entries(condition.derivedFacts || {}))
            if (typeof value === 'boolean') values[key] = value;
        } catch {
          // Model hints are optional.
        }
    return values;
  });
  const common = Object.fromEntries(
    Object.entries(facts[0] || {}).filter(([key, value]) =>
      facts.every((candidate) => candidate[key] === value),
    ),
  );
  try {
    // Session values the application's access rule proves for this screen (ADR 0188).
    for (const [key, value] of Object.entries(JSON.parse(screen.attributes?.sessionFacts || '{}')))
      if (typeof value === 'boolean') common[key] = value;
  } catch {
    // No session facts.
  }
  try {
    for (const [key, value] of Object.entries(JSON.parse(screen.attributes?.requestFacts || '{}')))
      if (typeof value?.empty === 'boolean') common['#empty:' + key] = value.empty;
      else if (typeof value?.value === 'boolean') common[key] = value.value;
  } catch {
    // No request mode.
  }
  return common;
}

function stripJstlUrlDefinitions(source) {
  let depth = 0;
  return markupTokens(source)
    .map((token) => {
      if (token.name === 'c:url' && !token.closing && (depth || markupAttributes(token.text).var)) {
        if (!token.selfClosing) depth++;
        return '';
      }
      if (!depth) return token.text;
      if (token.name === 'c:url' && token.closing) depth--;
      return '';
    })
    .join('');
}

/**
 * A link that opens a `<c:url var>` with parameters keeps their written expressions, so following it
 * carries the values the journey knows (ADR 0194). Parameters written differently per branch are
 * left out.
 */
function annotateLinkQueries(source) {
  const known = new Map();
  let current;
  for (const token of markupTokens(source)) {
    if (token.name === 'c:url') {
      const variable = token.closing ? undefined : markupAttributes(token.text).var;
      current = variable && !token.selfClosing ? variable : undefined;
      if (variable) known.set(variable, [...(known.get(variable) || []), {}]);
    } else if (token.name === 'c:param' && !token.closing && current) {
      const { name, value } = markupAttributes(token.text);
      if (name && value)
        known.get(current).at(-1)[name] = value.replace(/^\$\{\s*(.*?)\s*}$/, '=$1');
    }
  }
  return markupTokens(source)
    .map((token) => {
      if (token.name !== 'a' || token.closing) return token.text;
      const variable = /\$\{\s*(?:fn:escapeXml\(\s*)?([A-Za-z_]\w*)\s*\)?\s*}/.exec(
        markupAttributes(token.text).href || '',
      )?.[1];
      const definitions = known.get(variable) || [],
        query = {};
      for (const [name, value] of Object.entries(Object.assign({}, ...definitions)))
        if (
          !/\$\{/.test(value) &&
          definitions.every((d) => d[name] === undefined || d[name] === value)
        )
          query[name] = value;
      return Object.keys(query).length
        ? addMarkupAttributes(token.text, { 'data-st-query': JSON.stringify(query) })
        : token.text;
    })
    .join('');
}

/** A search form opens empty: its fields repeat the last search, which has not happened yet. */
function blankSearchFields(source) {
  let search = false;
  const tokens = markupTokens(source);
  return tokens
    .map((token, at) => {
      if (token.name === 'form')
        search =
          !token.closing && (markupAttributes(token.text).method || 'get').toLowerCase() === 'get';
      if (search && token.name === 'option' && !token.closing)
        return token.text.replace(
          /\$\{[^}]*\?\s*(['"])\s*selected[^'"]*\1\s*:\s*(['"])\s*\2\s*\}/g,
          '',
        );
      // Marked, so a simulated search shows its own terms again (ADR 0196).
      if (search && token.name === 'select' && !token.closing) {
        const end = tokens.findIndex((t, i) => i > at && t.name === 'select' && t.closing);
        return tokens
          .slice(at + 1, end < 0 ? at + 1 : end)
          .some((t) => t.name === 'option' && /\$\{[^}]*\bselected\b/.test(t.text))
          ? addMarkupAttributes(token.text, { 'data-st-search-field': '' })
          : token.text;
      }
      if (!search || token.name !== 'input' || token.closing) return token.text;
      const { type = 'text', value } = markupAttributes(token.text);
      return ['text', 'search', 'date', 'number', 'tel', 'email'].includes(type.toLowerCase()) &&
        value?.includes('${')
        ? addMarkupAttributes(replaceMarkupAttribute(token.text, 'value', ''), {
            'data-st-search-field': '',
          })
        : token.text;
    })
    .join('');
}

/**
 * The form object's own initial values (`formDefaults`) in the fields bound to it (ADR 0196). A page
 * that shows an existing record holds that record's values instead.
 */
function fillFormDefaults(source, screen) {
  let forms, facts;
  try {
    forms = JSON.parse(screen.attributes?.formDefaults || '{}');
    facts = JSON.parse(screen.attributes?.requestFacts || '{}');
  } catch {
    return source;
  }
  let values, choice;
  return markupTokens(source)
    .map((token) => {
      if (token.name === 'form:form') {
        const a = token.closing ? {} : markupAttributes(token.text),
          model = a.modelattribute || a.commandname || 'command';
        const existing = Object.entries(facts).some(
          ([key, fact]) => key.startsWith(model + '.') && fact?.empty === false,
        );
        values = !token.closing && !existing && Object.hasOwn(forms, model) ? forms[model] : null;
        return token.text;
      }
      if (token.name === 'form:select')
        choice = token.closing || token.selfClosing ? null : markupAttributes(token.text).path;
      if (!values || token.closing || !token.name?.startsWith('form:')) return token.text;
      const a = markupAttributes(token.text),
        path = token.name === 'form:option' ? choice : a.path;
      const value = path && Object.hasOwn(values, path) ? values[path] : undefined;
      if (typeof value !== 'string') return token.text;
      if (token.name === 'form:input') return addMarkupAttributes(token.text, { value });
      if (token.name === 'form:checkbox')
        return value === (a.value ?? 'true')
          ? addMarkupAttributes(token.text, { checked: 'checked' })
          : token.text;
      if (token.name === 'form:radiobutton')
        return a.value === value
          ? addMarkupAttributes(token.text, { checked: 'checked' })
          : token.text;
      return token.name === 'form:option' && a.value === value
        ? addMarkupAttributes(token.text, { selected: 'selected' })
        : token.text;
    })
    .join('');
}

/** Rows of a list whose page also says what an empty one shows: never both at once (ADR 0196). */
function annotateListRows(source) {
  const tokens = markupTokens(source),
    known = new Set();
  for (const token of tokens)
    if (['c:if', 'c:when'].includes(token.name) && !token.closing) {
      const list = /^\$\{\s*empty\s+([\w.]+)\s*}$/.exec(markupAttributes(token.text).test || '');
      if (list) known.add(list[1]);
    }
  if (!known.size) return source;
  const loops = [];
  let row;
  return tokens
    .map((token) => {
      if (token.name === 'c:foreach') {
        if (token.closing) loops.pop();
        else if (!token.selfClosing) {
          const items = /^\$\{\s*([\w.]+)\s*}$/.exec(markupAttributes(token.text).items || '');
          loops.push(!!items && known.has(items[1]));
        }
        return token.text;
      }
      if (!loops.includes(true) || !token.name || token.name.includes(':')) return token.text;
      if (row) {
        if (token.name === row.name && !token.selfClosing) row.depth += token.closing ? -1 : 1;
        if (!row.depth) row = undefined;
        return token.text;
      }
      if (token.closing) return token.text;
      if (!token.selfClosing && !/^(?:br|hr|img|input|col|wbr)$/.test(token.name))
        row = { name: token.name, depth: 1 };
      return addMarkupAttributes(token.text, { 'data-st-list-row': '' });
    })
    .join('');
}

/** A part whose visibility one yes/no field decides, so it can follow that field (ADR 0196). */
function annotateStyleChoices(source) {
  const choice =
    /^\s*\$\{\s*([A-Za-z_][\w.]*)\s*\?\s*'(display:\s*[a-z-]+;?|)'\s*:\s*'(display:\s*[a-z-]+;?|)'\s*}\s*$/;
  return markupTokens(source)
    .map((token) => {
      if (!token.name || token.closing || token.name.includes(':')) return token.text;
      const parts = choice.exec(markupAttributes(token.text).style || '');
      return parts
        ? addMarkupAttributes(token.text, {
            'data-st-style-choice': JSON.stringify(parts.slice(1, 4)),
          })
        : token.text;
    })
    .join('');
}

/** A word that says whether a yes/no field was chosen, so it can follow the box ticked for it. */
function annotateTextChoices(source) {
  let rows = 0,
    raw = false;
  return markupTokens(source)
    .map((token) => {
      if (token.name === 'c:foreach' && !token.selfClosing) rows += token.closing ? -1 : 1;
      if (['title', 'option', 'textarea', 'script', 'style'].includes(token.name))
        raw = !token.closing && !token.selfClosing;
      if (token.name || rows || raw) return token.text;
      return token.text.replace(
        /\$\{\s*([A-Za-z_][\w.]*)\s*\?\s*'([^'\\{}<]*)'\s*:\s*'([^'\\{}<]*)'\s*}/g,
        (written, ...parts) =>
          addMarkupAttributes('<span>', {
            'data-st-text-choice': JSON.stringify(parts.slice(0, 3)),
          }) +
          written +
          '</span>',
      );
    })
    .join('');
}

/** A text that depends on whether the search it answers had a term, so it can follow the search. */
function annotateSearchTexts(source) {
  const terms = new Set();
  let search = false,
    rows = 0,
    raw = false;
  const tokens = markupTokens(source);
  for (const token of tokens) {
    if (token.name === 'form')
      search =
        !token.closing && (markupAttributes(token.text).method || 'get').toLowerCase() === 'get';
    else if (search && token.name === 'input' && !token.closing)
      terms.add(markupAttributes(token.text).name);
  }
  if (!terms.size) return source;
  return tokens
    .map((token) => {
      if (token.name === 'c:foreach' && !token.selfClosing) rows += token.closing ? -1 : 1;
      if (['title', 'option', 'textarea', 'script', 'style'].includes(token.name))
        raw = !token.closing && !token.selfClosing;
      if (token.name || rows || raw) return token.text;
      return token.text.replace(
        /\$\{\s*empty\s+(?:param\.)?([A-Za-z_]\w*)\s*\?\s*'([^'\\{}<]*)'\s*:\s*'([^'\\{}<]*)'\s*}/g,
        (written, name, blank, filled) =>
          terms.has(name)
            ? addMarkupAttributes('<span>', {
                'data-st-search-text': JSON.stringify([name, blank, filled]),
              }) +
              written +
              '</span>'
            : written,
      );
    })
    .join('');
}

/** A word in a link or button that depends on one compared value, so it can follow the journey. */
function annotateChoices(source) {
  const choice =
    /\$\{\s*([\w.]+)\s+(eq|ne|==|!=)\s+'([^'\\{}]*)'\s*\?\s*'([^'\\{}<]*)'\s*:\s*'([^'\\{}<]*)'\s*}/g;
  let rows = 0,
    action = false;
  return markupTokens(source)
    .map((token) => {
      if (token.name === 'c:foreach' && !token.selfClosing) rows += token.closing ? -1 : 1;
      if (['a', 'button'].includes(token.name)) action = !token.closing;
      if (token.name || rows || !action) return token.text;
      return token.text.replace(
        choice,
        (written, ...parts) =>
          addMarkupAttributes('<span>', { 'data-st-choice': JSON.stringify(parts.slice(0, 5)) }) +
          written +
          '</span>',
      );
    })
    .join('');
}

/**
 * A list whose rows offer different actions by their own data (`${n.enabled ? '停用' : '啟用'}`)
 * shows two sample rows, one for each side, so both actions can be followed (ADR 0194).
 */
function contrastRows(source) {
  const tokens = markupTokens(source);
  let result = '',
    cursor = 0;
  for (let i = 0; i < tokens.length; i++) {
    const begin = tokens[i];
    if (begin.name !== 'c:foreach' || begin.closing || begin.selfClosing || begin.start < cursor)
      continue;
    const variable = markupAttributes(begin.text).var;
    if (!/^[A-Za-z_]\w*$/.test(variable || '')) continue;
    const close = tokens.findIndex((token, at) => at > i && token.name === 'c:foreach');
    if (close < 0 || !tokens[close].closing) continue;
    const inner = tokens.slice(i + 1, close);
    if (inner.find((token) => token.name && !token.name.includes(':'))?.name !== 'tr') continue;
    const choice = new RegExp(
      `\\$\\{\\s*([^?{}'"]*\\b${variable}\\.\\w[^?{}]*?)\\s*\\?\\s*(['"])([^'"\\\\{}]*)\\2\\s*:\\s*(['"])([^'"\\\\{}]*)\\4\\s*}`,
      'g',
    );
    const differs = inner.some(
      (token, at) =>
        ['button', 'a'].includes(token.name) &&
        !token.closing &&
        !inner[at + 1]?.name &&
        new RegExp(choice.source).test(inner[at + 1]?.text || ''),
    );
    if (!differs) continue;
    const start = begin.start + begin.text.length,
      body = source.slice(start, tokens[close].start);
    result +=
      source.slice(cursor, tokens[close].start) +
      body.replace(
        choice,
        (_, guard, a, yes, b, no) => '${' + guard + ' ? ' + a + no + a + ' : ' + b + yes + b + '}',
      );
    cursor = tokens[close].start;
  }
  return result + source.slice(cursor);
}

function sampleFilteredRows(source, screen, sampleGuards) {
  const filter = (graph.behaviors || [])
    .filter((b) => b.triggerId === screen.id && b.event === 'load')
    .flatMap((b) => b.evidence || [])
    .filter((e) => e.parser === 'AcornStaticAnalyzer')
    .map((e) => {
      try {
        return JSON.parse(e.detail);
      } catch {
        return null;
      }
    })
    .find(
      (action) =>
        action?.operation === 'filterVisibility' &&
        /^\.[A-Za-z_][\w-]*$/.test(action.selector) &&
        /^#[A-Za-z_][\w-]*$/.test(action.inputSelector) &&
        /^data-[a-z][a-z0-9-]*$/.test(action.property),
    );
  if (!filter) return source;
  const tokens = markupTokens(source);
  const select = tokens.findIndex(
    (token) =>
      !token.closing &&
      ['select', 'form:select'].includes(token.name) &&
      markupAttributes(token.text).id === filter.inputSelector.slice(1),
  );
  if (select < 0) return source;
  const end = tokens.findIndex(
    (token, i) => i > select && token.closing && token.name === tokens[select].name,
  );
  if (end < 0) return source;
  const options = [
    ...new Set(
      tokens
        .slice(select + 1, end)
        .filter((token) => !token.closing && ['option', 'form:option'].includes(token.name))
        .map((token) => markupAttributes(token.text).value)
        .filter((value) => /^[A-Za-z0-9_.-]{1,64}$/.test(value || '')),
    ),
  ];
  if (options.length < 2 || options.length > 8) return source;
  let result = '',
    cursor = 0;
  for (let i = 0; i < tokens.length; i++) {
    const begin = tokens[i];
    if (begin.name !== 'c:foreach' || begin.closing || begin.selfClosing) continue;
    const variable = markupAttributes(begin.text).var;
    if (!/^[A-Za-z_][\w]*$/.test(variable || '')) continue;
    const close = tokens.findIndex((token, at) => at > i && token.name === 'c:foreach');
    if (close < 0 || !tokens[close].closing) continue;
    const rows = tokens
      .slice(i + 1, close)
      .filter(
        (token) =>
          token.name &&
          !token.closing &&
          (markupAttributes(token.text).class || '')
            .split(/\s+/)
            .includes(filter.selector.slice(1)),
      );
    if (
      rows.length !== 1 ||
      tokens
        .slice(i + 1, close)
        .some(
          (token) =>
            token.name &&
            ['a', 'button', 'input', 'select', 'textarea', 'form'].includes(token.name),
        )
    )
      continue;
    const row = rows[0],
      attributes = markupAttributes(row.text);
    const expression = attributes[filter.property]?.match(
      /(?:^|value\s*=\s*['"])\$\{([\w]+\.[\w]+)}(?:$|['"])/,
    )?.[1];
    if (!expression?.startsWith(variable + '.')) continue;
    const start = begin.start + begin.text.length;
    const body = source.slice(start, tokens[close].start);
    result += source.slice(cursor, begin.start);
    for (const [index, value] of options.entries()) {
      const hidden = filter.value === '===' ? index === 0 : index !== 0;
      const opening = replaceMarkupAttribute(row.text, filter.property, value).replace(
        /\s*(\/?)>$/,
        (_, slash) => (hidden ? ' hidden' : '') + slash + '>',
      );
      const sample =
        body.slice(0, row.start - start) +
        opening +
        body.slice(row.start - start + row.text.length);
      result += sample.replace(
        /\$\{([\w]+\.[\w]+)\s+(?:eq|==)\s+(['"])([\w.-]+)\2\s*\?\s*(['"])([^'"\\]*)\4\s*:\s*(['"])([^'"\\]*)\6}/g,
        (raw, property, _a, expected, _b, yes, _c, no) =>
          property === expression ? escapeHtml(value === expected ? yes : no) : raw,
      );
    }
    cursor = tokens[close].start + tokens[close].text.length;
    i = close;
  }
  if (cursor > 0) {
    const when = tokens.slice(0, select).findLast((token) => token.name === 'c:when');
    const test = when && !when.closing && markupAttributes(when.text).test;
    if (test && /^\$\{empty\s+[\w]+\.[\w]+}$/.test(test)) sampleGuards.add(test);
  }
  return result + source.slice(cursor);
}
let localTagDirs = new Map(),
  previewExpressions = new Set();
function declaredTagDirs(source) {
  for (const match of source.matchAll(/<%@\s*taglib\b([\s\S]*?)%>/g)) {
    const declaration = attrs(match[1]);
    if (declaration.prefix && declaration.tagdir)
      localTagDirs.set(declaration.prefix, path.join(webRoot, declaration.tagdir));
  }
}
async function expandTag(
  name,
  attributeText,
  body,
  slots,
  depth,
  directory = tagRoot,
  tagStack = [],
) {
  if (previewV2 && depth >= 12) {
    captureDiagnostics.push('JSP_TAG_DEPTH_LIMIT: local tag not rendered');
    return '';
  }
  if (depth > 12) return body;
  const file = path.join(directory, `${name}.tag`);
  if (!(await exists(file))) return body || '';
  if (previewV2 && tagStack.includes(file)) {
    captureDiagnostics.push('JSP_TAG_CYCLE: local tag not rendered');
    return '';
  }
  const values = attrs(attributeText);
  let template = await text(file);
  if (previewV2) {
    declaredTagDirs(template);
    expressionList(template).forEach((e) => previewExpressions.add(e));
    template = await expandIncludes(
      annotateSource(
        template,
        path.relative(target, file).replaceAll(path.sep, '/'),
        graph.nodes,
        metadataValue(values['data-st-expansion-anchor']),
      ),
      file,
      new Set([file]),
    );
  }
  template = removeDirectives(template);
  template = previewV2
    ? template.replace(/\$\{([^}]+)}/g, (raw, key) => values[key.trim()] ?? raw)
    : replaceExpressions(template, values);
  // Function replacers: page text such as jQuery's $('…') must not be read as $' patterns (RV-501).
  template = template.replace(/<jsp:doBody\b[^>]*\/>/g, () => body || '');
  template = template.replace(
    /<jsp:invoke\s+fragment=["']customScript["']\s*\/>/g,
    () => slots.customScript || '',
  );
  return expandTags(template, slots, depth + 1, [...tagStack, file]);
}
async function expandTags(source, slots = {}, depth = 0, tagStack = []) {
  if (previewV2) {
    if (depth > 12) {
      captureDiagnostics.push('Local tag expansion depth limit reached.');
      return source;
    }
    const tokens = markupTokens(source);
    let result = '';
    for (let i = 0; i < tokens.length; i++) {
      const token = tokens[i],
        parts = token.originalName?.split(':');
      if (!parts || parts.length !== 2 || token.closing || !localTagDirs.has(parts[0])) {
        result += token.text;
        continue;
      }
      let end = i,
        body = '';
      if (!token.selfClosing) {
        let nested = 1;
        for (end = i + 1; end < tokens.length; end++) {
          const next = tokens[end];
          if (next.name === token.name && !next.selfClosing) nested += next.closing ? -1 : 1;
          if (nested === 0) break;
          body += next.text;
        }
        if (end === tokens.length) {
          captureDiagnostics.push('Unclosed local tag not rendered.');
          result += body;
          i = end;
          continue;
        }
      }
      result += await expandTag(
        parts[1],
        token.text,
        body,
        slots,
        depth,
        localTagDirs.get(parts[0]),
        tagStack,
      );
      i = end;
    }
    return result;
  }
  // Expand paired tags before self-closing tags so jsp:body content remains available to layout.tag.
  const paired = /<petclinic:([\w-]+)\b([^>]*)>([\s\S]*?)<\/petclinic:\1\s*>/g;
  let result = '',
    cursor = 0;
  for (const match of source.matchAll(paired)) {
    result += source.slice(cursor, match.index);
    result += await expandTag(match[1], match[2], match[3], slots, depth);
    cursor = match.index + match[0].length;
  }
  result += source.slice(cursor);
  const selfClosing = /<petclinic:([\w-]+)\b([^>]*)\/>/g;
  result = await replaceAsync(result, selfClosing, (match) =>
    expandTag(match[1], match[2], '', slots, depth),
  );
  return result;
}
async function replaceAsync(source, expression, mapper) {
  const matches = [...source.matchAll(expression)];
  const replacements = await Promise.all(matches.map(mapper));
  let result = '',
    cursor = 0;
  matches.forEach((match, index) => {
    result += source.slice(cursor, match.index) + replacements[index];
    cursor = match.index + match[0].length;
  });
  return result + source.slice(cursor);
}
async function projectRequestAssets(source, screen) {
  const bases = requestDirectories(graph, screen.id);
  if (bases.length !== 1) return source;
  let result = '';
  for (const token of markupTokens(source)) {
    if (!token.name || token.closing) {
      result += token.text;
      continue;
    }
    const attrs = markupAttributes(token.text),
      key =
        token.name === 'link' && attrs.rel === 'stylesheet'
          ? 'href'
          : ['img', 'source', 'video', 'audio'].includes(token.name)
            ? 'src'
            : null;
    if (
      !key ||
      !attrs[key] ||
      attrs[key].includes('${') ||
      /^(?:[a-z][a-z0-9+.-]*:|\/\/)/i.test(attrs[key])
    ) {
      result += token.text;
      continue;
    }
    let candidate;
    try {
      const url = new URL(attrs[key], 'https://offline.invalid' + bases[0]);
      if (url.origin !== 'https://offline.invalid') {
        result += token.text;
        continue;
      }
      // The URL parser percent-encodes spaces and non-ASCII names; files on disk use the decoded
      // name (RV-522).
      candidate = path.join(htmlRootReal, 'assets', decodeURIComponent(url.pathname));
      if (!(await exists(candidate, htmlRootReal))) {
        result += token.text;
        continue;
      }
    } catch {
      result += token.text;
      continue;
    }
    const target = path.relative(htmlRootReal, candidate).replaceAll(path.sep, '/');
    result += replaceMarkupAttribute(token.text, key, target);
  }
  return result;
}
function rewriteAssetUrls(source) {
  return source
    .replace(/url\(\s*(['"]?)(\/[^)'"\s]+)\1\s*\)/g, (original, quote, url) => {
      const mapping = mappingFor(url);
      return mapping
        ? `url(${quote}assets/${mapping.assetKey}${url.substring(mapping.urlPrefix.length - 1)}${quote})`
        : `url(${quote}${UNRESOLVED_ASSET}${quote})`;
    })
    .replace(/\b(href|src|background)=(['"])(\/[^'"]*)/gi, (_, attribute, quote, url) => {
      const mapping = mappingFor(url);
      if (mapping)
        return `${attribute}=${quote}assets/${mapping.assetKey}${url.substring(mapping.urlPrefix.length - 1)}`;
      return attribute.toLowerCase() === 'background'
        ? `${attribute}=${quote}${UNRESOLVED_ASSET}`
        : _;
    });
}
/**
 * Scripts leave the preview, except markup templates (`type="text/template"`): they are data the
 * page copies, kept as an inert `<template>` so a page plan can use them (ADR 0192).
 */
function inertTemplates(script) {
  const open = script.match(/^<script\b([^>]*)>/i);
  const type = /\btype\s*=\s*["']?(?:text\/(?:html|template|x-[\w-]+)|x-tmpl[\w-]*)["']?/i;
  if (!open || !type.test(open[1])) return '';
  const id = /\bid\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)/i.exec(open[1])?.[0] ?? '';
  return `<template ${id}>${script.slice(open[0].length).replace(/<\/script\s*>$/i, '')}</template>`;
}
function htmlControls(source) {
  return source
    .replace(/<c:url\b[^>]*?\bvalue\s*=\s*(["'])(.*?)\1[^>]*\/>/gi, '$2')
    .replace(
      /<c:out\b([^>]*)\/>/g,
      (_, attributeText) =>
        attrs(attributeText).value || attrs(attributeText).default || 'Sample value',
    )
    .replace(
      /<fmt:formatDate\b([^>]*)\/>/g,
      (_, attributeText) => attrs(attributeText).value || '2020-05-12',
    )
    .replace(
      /<fmt:formatNumber\b([^>]*)\/>/g,
      (_, attributeText) => attrs(attributeText).value || '1,000',
    )
    .replace(/<spring:url\s+value=["']([^"']+)["'][^>]*\/>/g, '$1')
    .replace(/<form:form\b([^>]*)>/g, '<form$1>')
    .replace(/<\/form:form>/g, '</form>')
    .replace(/<form:input\b([^>]*)\/>/g, '<input$1/>')
    .replace(/<form:password\b([^>]*)\/>/g, '<input type="password"$1/>')
    .replace(/<form:textarea\b([^>]*)\/>/g, '<textarea$1></textarea>')
    .replace(
      /<form:select\b([^>]*)\/>/g,
      '<select$1><option>Sample option</option><option>Sample option 2</option></select>',
    )
    .replace(/\bpath=/g, 'name=')
    .replace(/<c:(?:if|when|otherwise|choose|out|set|forEach|remove)[^>]*>/g, '')
    .replace(/<\/c:(?:if|when|otherwise|choose|out|set|forEach|remove)>/g, '')
    .replace(/<spring:(?:bind|message)[^>]*>/g, '')
    .replace(/<\/spring:(?:bind|message)>/g, '')
    .replace(/<jsp:(?:body|attribute)[^>]*>/g, '')
    .replace(/<\/jsp:(?:body|attribute)>/g, '')
    .replace(/<script\b[\s\S]*?<\/script\s*>/gi, inertTemplates)
    .replace(/<(?:iframe|object|embed|base)\b[^>]*>[\s\S]*?<\/(?:iframe|object|embed)\s*>/gi, '')
    .replace(/<(?:iframe|object|embed|base)\b[^>]*\/?>/gi, '')
    .replace(/<meta\b(?=[^>]*http-equiv\s*=\s*["']?refresh)[^>]*>/gi, '')
    .replace(/(\s+)on([a-z]+)(\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+))/gi, '$1data-st-on-$2$3')
    .replace(
      /(\s+)href(\s*=\s*)(["'])\s*javascript:(?!\s*(?:void\s*\(?\s*0\s*\)?)?\s*;?\s*\3)([\s\S]*?)\3/gi,
      '$1data-st-on-href$2$3$4$3',
    )
    .replace(
      /\s+(href|src|action|formaction|xlink:href)\s*=\s*(["'])\s*(?:javascript:|file:|https?:|data:text\/html)[\s\S]*?\2/gi,
      '',
    )
    .replace(/@import\s+(?:url\()?\s*["']?[^;)]*(?:https?:|file:)[^;)]*;?/gi, '')
    .replace(/url\(\s*["']?(?:https?:|file:)[^)]*\)/gi, 'none')
    .replace(/\s+(?:items|modelAttribute|names)=["'][^"']*["']/g, '');
}
const CSP_META =
  "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src file: data:; style-src file: 'unsafe-inline'; font-src file:; script-src 'none'; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'\">";
/** The document's own <head> start tag; `<header>` is not one (RV-510). */
const HEAD_TAG = /<head(\s[^>]*)?>/i;
/**
 * Loading, error and empty content (`data-st-state`, ADR 0162) is hidden unless the viewer asks for
 * that state on the root element, so the screenshot and the default preview show the data state.
 */
const pageStateCss = [
  '[data-st-role-hidden],[data-st-alternative-off]{display:none!important}',
  'html:not([data-st-show-state]) [data-st-state]{display:none!important}',
  'html[data-st-show-state="empty"] [data-st-list-row]{display:none!important}',
  ...['loading', 'error', 'empty'].map(
    (state) =>
      `html[data-st-show-state="${state}"] [data-st-state]:not([data-st-state="${state}"]){display:none!important}`,
  ),
].join('');
function dynamicExpressions(source) {
  return [...source.matchAll(/\$\{[^}]+}/g)].map((match) => match[0]);
}
const reactPreview = previewV2
  ? await prepareReactPreview({ projectRoot, output, htmlRoot: htmlRootReal })
  : null;
if (reactPreview) captureDiagnostics.push(...reactPreview.diagnostics.map((item) => item.message));
async function renderReact(screen) {
  let source = reactPreview?.document(screen.id);
  if (!source) return null;
  // React previews get the same CSP as JSP ones (RV-513).
  source = source.replace(
    HEAD_TAG,
    (head) =>
      head +
      CSP_META +
      '<style data-st-preview-freeze>' +
      snapshotMotionCss +
      '</style><style data-st-page-states>' +
      pageStateCss +
      '</style>',
  );
  const htmlFile = await assertOutputPathWithin(
    output,
    path.join(htmlRootReal, `${screen.id.replace(/[^a-z0-9-]/gi, '_')}.html`),
  );
  await writeOutput(htmlFile, source);
  return { htmlFile, assets: reactPreview.assets, dynamicExpressions: [] };
}
async function renderJsp(screen) {
  if (screen.attributes?.rendering === 'static-reconstruction') return renderReact(screen);
  const view = screen.attributes?.view;
  if (!view || !(previewV2 ? /\.(?:jsp|jspf|html?|xhtml)$/i.test(view) : view.endsWith('.jsp')))
    return null;
  const jsp = path.join(target, view);
  if (!(await exists(jsp))) return null;
  const original = previewV2
    ? templatePreview(await text(jsp), screen, graph.nodes, graph.relationships)
    : await text(jsp);
  if (previewV2) {
    localTagDirs = new Map();
    previewExpressions = new Set();
    declaredTagDirs(original);
  }
  let source = await expandIncludes(
    previewV2 ? annotateSource(original, view, graph.nodes) : original,
    jsp,
    new Set([jsp]),
  );
  if (previewV2) source = await expandTiles(source, tilesContext(screen), jsp, new Set([jsp]), 0);
  if (previewV2)
    source = await expandGraphFragments(source, view, screen, graph, (file) =>
      readUtf8Limited(projectRoot, path.join(target, file)),
    );
  if (previewV2) declaredTagDirs(source);
  source = expandStrutsMenus(source, strutsMenus);
  source = removeDirectives(source);
  if (screen.attributes?.sourceEncoding)
    source = markupTokens(source)
      .map((t) => {
        if (t.name !== 'meta' || t.closing) return t.text;
        const a = markupAttributes(t.text);
        if (a.charset) return replaceMarkupAttribute(t.text, 'charset', 'UTF-8');
        if (a['http-equiv']?.toLowerCase() === 'content-type' && a.content)
          return replaceMarkupAttribute(
            t.text,
            'content',
            a.content.replace(/charset\s*=\s*[A-Za-z0-9_-]+/i, 'charset=UTF-8'),
          );
        return t.text;
      })
      .join('');
  const unresolved = previewV2 ? expressionList(source) : dynamicExpressions(source);
  const custom =
    source.match(
      /<jsp:attribute\s+name=["']customScript["'][^>]*>([\s\S]*?)<\/jsp:attribute>/,
    )?.[1] || '';
  source = source.replace(
    /<jsp:attribute\s+name=["']customScript["'][^>]*>[\s\S]*?<\/jsp:attribute>/g,
    '',
  );
  source = await expandTags(source, { customScript: custom });
  source = renderStrutsMessages(source, strutsMessages);
  source = renderSpringMessages(source, springMessages);
  source = renderUnsupportedJsfTags(source);
  const modelFacts = previewV2 ? screenModelFacts(screen) : {};
  const stateField = screen.attributes?.jspStateField;
  if (stateField) {
    modelFacts[stateField] = screen.attributes.jspStateValue;
    if (stateField.endsWith('.code'))
      modelFacts[stateField.replace(/\.code$/, '.label')] =
        screen.attributes.jspStateLabel || screen.attributes.jspStateValue;
  }
  const urls = {};
  source = source.replace(/<spring:url\b([^>]*?)\/>/g, (_, attributeText) => {
    const attributes = attrs(attributeText);
    if (attributes.var && attributes.value) {
      urls[attributes.var] = attributes.value.replace(/\{[^}]+\}/g, '1');
      return '';
    }
    return attributes.value || '';
  });
  source = source.replace(/<spring:url\b([^>]*)>([\s\S]*?)<\/spring:url>/g, (_, attributeText) => {
    const attributes = attrs(attributeText),
      value = attributes.value;
    if (attributes.var && value) urls[attributes.var] = value.replace(/\{[^}]+\}/g, '1');
    return '';
  });
  if (previewV2) {
    source = annotateTextChoices(annotateSearchTexts(annotateListRows(source)));
    source = fillFormDefaults(annotateStyleChoices(source), screen);
    source = stripJstlUrlDefinitions(annotateLinkQueries(blankSearchFields(source)));
    const sampleGuards = new Set();
    source = annotateChoices(contrastRows(sampleFilteredRows(source, screen, sampleGuards)));
    source = convertControls(
      annotateMessages(
        annotateConditions(
          source,
          (guard) =>
            sampleGuards.has(guard)
              ? true
              : messageKeys.has(/^\$\{\s*(?:not\s+|!\s*)empty\s+(\w+)\s*}$/.exec(guard)?.[1])
                ? undefined // Hidden until an outcome sets the message, in every state of the page.
                : jspBoolean(guard.replace(/^\$\{(.*)}$/, '$1').trim(), modelFacts, !!stateField),
          (guard) => {
            const test = guard.replace(/^\$\{(.*)}$/, '$1').trim();
            return (
              /^(?:not\s+|!\s*)empty\s+[A-Za-z_][\w.]*$/.test(test) &&
              jspBoolean(test, modelFacts, false) === undefined
            );
          },
          (guard) =>
            !messageKeys.has(/^\$\{\s*(?:not\s+|!\s*)?empty\s+(\w+)\s*}$/.exec(guard)?.[1]),
        ),
        messageKeys,
      ),
    );
    source = source.replace(/<%(?!@|--)[\s\S]*?%>/g, '示例值');
  }
  if (previewV2) source = await projectRequestAssets(source, screen);
  source = rewriteAssetUrls(
    htmlControls(replaceExpressions(booleanAttributes(source, modelFacts), urls, modelFacts)),
  );
  if (!/<html[\s>]/i.test(source))
    source = `<!doctype html><html><head></head><body>${source}</body></html>`;
  source = source
    .replace(/<html\b[^>]*>\s*<html\b[^>]*>/gi, '<html>')
    .replace(/<\/head>\s*<head\b[^>]*>/gi, '');
  // Every document, a fragment page included, gets a head and the CSP inside it (RV-510).
  if (!HEAD_TAG.test(source)) source = source.replace(/<html\b[^>]*>/i, '$&<head></head>');
  source = source.replace(HEAD_TAG, (head) => head + CSP_META);
  source = source
    .replace(/<script\b[\s\S]*?<\/script\s*>/gi, inertTemplates)
    .replace(/(\s)on([a-z]+)(\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+))/gi, '$1data-st-on-$2$3');
  if (previewV2) {
    source = source.replace(
      HEAD_TAG,
      (head) =>
        head +
        '<style data-st-preview-freeze>' +
        snapshotMotionCss +
        '</style><style data-st-page-states>' +
        pageStateCss +
        '</style>',
    );
  }
  const htmlFile = await assertOutputPathWithin(
    output,
    path.join(htmlRootReal, `${screen.id.replace(/[^a-z0-9-]/gi, '_')}.html`),
  );
  await writeOutput(htmlFile, source);
  return {
    htmlFile,
    assets: [...source.matchAll(/\b(?:href|src)=["'](assets\/[^"']+)/gi)].map(
      (match) => '/' + match[1],
    ),
    dynamicExpressions: previewV2
      ? [...new Set([...unresolved, ...previewExpressions, ...expressionList(source)])]
      : unresolved,
  };
}

const manifest = {},
  screenshots = {},
  interactions = {},
  reconstruction = {};
const allScreens = graph.nodes.filter((node) => node.type === 'SCREEN');
if (!previewV2 && allScreens.length > 500)
  captureDiagnostics.push(
    `Maximum of 500 screens reached; skipped ${allScreens.length - 500} screens.`,
  );
const screens = previewV2 ? allScreens : allScreens.slice(0, 500);
const concurrency = captureConcurrency(extraArgs);
const deadline = captureDeadline(extraArgs);
const renderExclusive = exclusive();
/** Captures one screen on its own page into `r`; results are merged in screen order below. */
async function captureScreen(screen, page, context, r) {
  try {
    const rendered = await renderExclusive(() => renderJsp(screen));
    if (!rendered) {
      if (previewV2) {
        const diagnostic = {
          code: 'PREVIEW_SOURCE_UNAVAILABLE',
          screenId: screen.id,
          message: '缺少可重建的畫面來源',
        };
        r.styleDiagnostics.push(diagnostic);
        r.styleScreen = {
          rendering: { mode: 'skipped', diagnostic: diagnostic.message },
          elements: [],
          diagnostics: [diagnostic],
        };
      }
      return;
    }
    r.manifest = `static-preview/${path.basename(rendered.htmlFile)}`;
    r.reconstruction = {
      view: screen.attributes?.view,
      assets: rendered.assets,
      dynamicExpressions: rendered.dynamicExpressions,
      rendering: { mode: 'reconstructed' },
    };
    await openStaticSnapshot(page, pathToFileURL(rendered.htmlFile).href);
    if (previewV2) {
      const disclosures = await offlineDisclosureState(page, graph, screen.id);
      const icons = await offlineIconAffordances(page);
      if (disclosures)
        captureDiagnostics.push(
          'OFFLINE_DISCLOSURE_STATE: ' + screen.id + '; count=' + disclosures,
        );
      if (icons || disclosures) {
        await writeOutput(rendered.htmlFile, await page.content());
        if (icons)
          captureDiagnostics.push('OFFLINE_ICON_AFFORDANCE: ' + screen.id + '; count=' + icons);
      }
    }
    const elementCount = await page.locator('*').count();
    if (!previewV2 && elementCount > 50_000)
      throw new Error(`Rendered page element limit exceeded: ${elementCount}`);
    if (previewV2) {
      const captured = await collectElementStyles(page, context, graph, screen.id, {
        ...styleOptions,
        outputUrl: pathToFileURL(outputReal).href,
      });
      r.styles = captured.styles;
      r.defaults = captured.defaults;
      r.styleDiagnostics.push(...captured.diagnostics);
      r.styleScreen = {
        elements: captured.elements,
        diagnostics: captured.diagnostics,
        ...r.reconstruction,
      };
    }
    const items = await page
      .locator('a[href], button, input[type="submit"], input[type="button"], form[action]')
      .evaluateAll((items) =>
        items
          .map((item, index) => {
            const box = item.getBoundingClientRect(),
              style = getComputedStyle(item);
            const form = item.tagName === 'FORM' ? item : item.closest('form');
            const target =
              item.getAttribute('href') ||
              item.getAttribute('formaction') ||
              form?.getAttribute('action') ||
              null;
            const css = Object.fromEntries(
              [
                'display',
                'position',
                'width',
                'height',
                'padding',
                'margin',
                'color',
                'backgroundColor',
                'border',
                'borderRadius',
                'boxShadow',
                'fontFamily',
                'fontSize',
                'fontWeight',
                'lineHeight',
                'textAlign',
                'cursor',
                'opacity',
              ].map((property) => [property, style[property]]),
            );
            return {
              id: `static-component-${index}`,
              type: item.tagName === 'A' ? 'LINK' : item.tagName === 'FORM' ? 'FORM' : 'BUTTON',
              label: (
                item.getAttribute('aria-label') ||
                item.getAttribute('value') ||
                item.textContent ||
                item.id ||
                ''
              )
                .replace(/\s+/g, ' ')
                .trim(),
              target,
              source: 'STATIC_RENDERED',
              visible:
                style.visibility !== 'hidden' &&
                style.display !== 'none' &&
                box.width > 0 &&
                box.height > 0,
              bounds: {
                x: box.left + window.scrollX,
                y: box.top + window.scrollY,
                width: box.width,
                height: box.height,
              },
              css,
            };
          })
          .filter((item) => item.visible && item.label),
      );
    for (const item of items) {
      const endpoint = endpointByPath.get(item.target);
      const handler = endpoint && handlerByEndpoint.get(endpoint.id);
      const targetScreenId = handler && screenByHandler.get(handler);
      if (targetScreenId) item.targetScreenId = targetScreenId;
    }
    const dimensions = await page.evaluate(() => ({
      width: document.documentElement.scrollWidth,
      height: document.documentElement.scrollHeight,
    }));
    const width = Math.min(4096, Math.max(1, dimensions.width));
    const height = Math.min(16384, Math.max(1, dimensions.height), Math.floor(16_000_000 / width));
    const file = `static-${screen.id.replace(/[^a-z0-9-]/gi, '_')}.png`;
    const screenshot = await page.screenshot({
      timeout: 5_000,
      // With fullPage, Playwright applies the clip to the document rather than the viewport.
      fullPage: true,
      clip: { x: 0, y: 0, width, height },
      scale: 'css',
      animations: 'disabled',
    });
    const capturedWidth = screenshot.readUInt32BE(16);
    const capturedHeight = screenshot.readUInt32BE(20);
    r.interactions = { width: capturedWidth, height: capturedHeight, items };
    await writeBufferWithin(output, path.join(screenshotRootReal, file), screenshot);
    r.screenshots = `screenshots/${file}`;
    if (previewV2) {
      r.styleScreen.thumbnail = await thumbnailDataUri(
        context,
        screenshot,
        capturedWidth,
        capturedHeight,
      );
      r.styleScreen.width = capturedWidth;
      r.styleScreen.height = capturedHeight;
      if (width < dimensions.width || height < dimensions.height) {
        const diagnostic = {
          code: 'SCREENSHOT_DIMENSION_LIMIT',
          screenId: screen.id,
          message: '預覽截圖超過安全尺寸，元素與樣式完整保留',
          actual: `${dimensions.width}x${dimensions.height}`,
          limit: `${width}x${height}`,
        };
        r.styleDiagnostics.push(diagnostic);
        r.styleScreen.diagnostics.push(diagnostic);
      }
    }
  } catch (error) {
    r.reconstruction = {
      view: screen.attributes?.view,
      rendering: { mode: 'skipped', diagnostic: String(error?.message || error) },
    };
    if (previewV2) {
      const diagnostic = {
        code: 'PREVIEW_CAPTURE_FAILED',
        screenId: screen.id,
        message: '預覽擷取失敗，未宣稱資料完整',
      };
      r.styleDiagnostics.push(diagnostic);
      r.styleScreen = {
        ...(r.styleScreen || {}),
        ...r.reconstruction,
        diagnostics: [diagnostic],
      };
    }
  }
}
const results = new Map(screens.map((screen) => [screen, { styleDiagnostics: [] }]));
const browser = await chromium.launch({ headless: true });
try {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    javaScriptEnabled: false,
  });
  await context.route('**/*', async (route) => {
    const url = route.request().url();
    if (!url.startsWith('file:')) return route.abort('blockedbyclient');
    try {
      await resolveExistingFileWithin(htmlRootReal, fileURLToPath(url));
      return route.continue();
    } catch {
      return route.abort('blockedbyclient');
    }
  });
  const pages = [];
  for (let slot = 0; slot < Math.min(concurrency, screens.length); slot++) {
    const page = await context.newPage();
    page.setDefaultNavigationTimeout(5_000);
    page.setDefaultTimeout(3_000);
    pages.push(page);
  }
  // Screens whose preview or screenshot file names coincide stay in one chain, in screen order.
  const chains = outputChains(screens, (screen) => screen.id.replace(/[^a-z0-9-]/gi, '_'));
  // Past the deadline no new screen starts; finished screens are still written below, and the
  // rest are reported instead of the CLI ending the whole capture (RV-105).
  const skipped = await runChains(
    chains,
    pages.length,
    (screen, slot) => captureScreen(screen, pages[slot], context, results.get(screen)),
    () => deadline === null || Date.now() < deadline,
  );
  if (skipped.length)
    captureDiagnostics.push(
      `CAPTURE_DEADLINE_REACHED: ${skipped.length} of ${screens.length} screens not captured`,
    );
  for (const screen of skipped) {
    const diagnostic = {
      code: 'PREVIEW_CAPTURE_DEADLINE',
      screenId: screen.id,
      message: '預覽擷取時間已用完，此畫面未擷取',
    };
    const r = results.get(screen);
    r.styleDiagnostics.push(diagnostic);
    if (previewV2)
      r.styleScreen = {
        rendering: { mode: 'skipped', diagnostic: diagnostic.message },
        elements: [],
        diagnostics: [diagnostic],
      };
  }
} finally {
  await browser.close();
}
for (const screen of screens) {
  const r = results.get(screen);
  if ('manifest' in r) manifest[screen.id] = r.manifest;
  if ('reconstruction' in r) reconstruction[screen.id] = r.reconstruction;
  if ('styles' in r) {
    Object.assign(styleCapture.styles, r.styles);
    Object.assign(styleCapture.defaults, r.defaults);
  }
  styleCapture.diagnostics.push(...r.styleDiagnostics);
  if ('styleScreen' in r) styleCapture.screens[screen.id] = r.styleScreen;
  if ('interactions' in r) interactions[screen.id] = r.interactions;
  if ('screenshots' in r) screenshots[screen.id] = r.screenshots;
}
await writeOutput(path.join(htmlRoot, 'manifest.json'), JSON.stringify(manifest, null, 2));
await writeOutput(
  path.join(htmlRoot, 'reconstruction.json'),
  JSON.stringify(reconstruction, null, 2),
);
await writeOutput(path.join(screenshotRoot, 'manifest.json'), JSON.stringify(screenshots, null, 2));
await writeOutput(
  path.join(screenshotRoot, 'interactions.json'),
  JSON.stringify(interactions, null, 2),
);
await writeOutput(
  path.join(htmlRoot, 'diagnostics.json'),
  JSON.stringify([...captureDiagnostics].sort(), null, 2),
);

// Compact: an intermediate file read only by the report step, and the largest one; indentation
// alone added about a third to its size (R63).
if (previewV2)
  await writeOutput(path.join(htmlRoot, 'element-styles.json'), JSON.stringify(styleCapture));
