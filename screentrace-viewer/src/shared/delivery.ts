import { Payload } from '../contracts';
import { Feature } from './features';
import { Block, MdBody } from './md-body';
import { projectText as code, table } from './md-text';
import {
  appendix,
  DATABASE_RULES,
  FEATURE_RULES,
  fixedInstructions,
  header,
  JOB_RULES,
  MarkdownOptions,
  noteInstructions,
  readingGuide,
  reviewData,
  SERVICE_RULES,
  STATE_RULES,
} from './review-md';
import { ReviewState } from './review';

/** One file of the delivery folder. */
export interface DeliveryFile {
  path: string;
  text: string;
}
/** An AI agent should be able to read a file in a few steps; a larger one is split between blocks. */
export const MAX_FILE_BYTES = 100_000;

const OVERVIEW = '00-overview.md',
  SHARED = 'shared.md',
  JOBS = 'jobs.md',
  STATES = 'states.md',
  SERVICES = 'external-services.md',
  DATABASE = 'database.md',
  UNRESOLVED = 'unresolved.md',
  SOURCES = 'sources.md',
  PROGRESS = 'screentrace-progress.md';

const bytes = (text: string) => new TextEncoder().encode(text).length;

interface Section {
  path: string;
  title: string;
  intro: string[];
  blocks: Block[];
}

/** `features/01-order.md`: the number keeps the order and the name apart from every other. */
function fileName(feature: Feature, at: number) {
  const words = [feature.label, feature.value, feature.rule].map((text) =>
    text
      .normalize('NFKD')
      .replace(/([a-z0-9])([A-Z])/g, '$1-$2')
      .replace(/[^A-Za-z0-9]+/g, '-')
      .replace(/^-+|-+$/g, '')
      .toLowerCase()
      .slice(0, 40),
  );
  return `features/${String(at + 1).padStart(2, '0')}-${words.find((w) => /[a-z]/.test(w))}.md`;
}
const part = (path: string, number: number) =>
  number ? path.replace(/\.md$/, `-${number + 1}.md`) : path;

/**
 * The document for an AI as a folder (ADR 0205): an overview to read first, one file for each
 * feature with its screens and APIs, and one file each for what features share. Every screen, API and
 * table is described in one file; other files link to it.
 */
export async function deliveryFiles(
  payload: Payload,
  input: ReviewState,
  options: MarkdownOptions = {},
): Promise<DeliveryFile[]> {
  const { graph, state, machine, noted } = reviewData(payload, input),
    body = new MdBody(payload, graph, state),
    names = new Map(body.features.map((f, at) => [f.key, fileName(f, at)]));

  // Which file describes what.
  const own = new Map<string, Block[]>(body.features.map((f) => [f.key, []])),
    shared: Block[] = [];
  for (const group of body.groups) {
    const keys = new Set(group.screens.map((id) => body.featureOf.get(id)?.key));
    (keys.size === 1 ? own.get([...keys][0]!)! : shared).push(body.groupBlock(group));
  }
  for (const feature of body.features)
    for (const id of feature.screens) {
      const screen = body.nodes.get(id);
      if (screen) own.get(feature.key)!.push(body.screenBlock(screen));
    }
  for (const endpoint of body.endpoints)
    (own.get(body.apiFeature(endpoint)?.key || '') || shared).push(body.apiBlock(endpoint));
  const rules = body.otherRules();
  if (rules) shared.push(rules);
  const sections: Section[] = body.features.map((f) => ({
    path: names.get(f.key)!,
    title: '功能',
    intro: [],
    blocks: [body.featureBlock(f), ...own.get(f.key)!],
  }));
  sections.push(
    {
      path: SHARED,
      title: '多個功能共用的元件、API 與檢核',
      intro: [],
      blocks: shared,
    },
    {
      path: JOBS,
      title: '系統自動作業與其他處理程式',
      intro: [JOB_RULES],
      blocks: [...body.jobs.map((j) => body.jobBlock(j)), ...body.otherHandlers()],
    },
    {
      path: SERVICES,
      title: '外部服務',
      intro: [SERVICE_RULES],
      blocks: body.services.map((s) => body.serviceBlock(s)),
    },
    {
      path: DATABASE,
      title: '資料庫與資料表',
      intro: [DATABASE_RULES],
      blocks: body.databaseBlocks(),
    },
  );

  // Sizes decide the parts, and the parts decide the links: measure first, write after.
  const parts = new Map<Section, Block[][]>();
  for (const section of sections) {
    const list: Block[][] = [[]];
    let size = 0;
    for (const block of section.blocks) {
      const length = bytes(block.render());
      if (size && size + length > MAX_FILE_BYTES) {
        list.push([]);
        size = 0;
      }
      list.at(-1)!.push(block);
      size += length;
    }
    parts.set(section, list);
    list.forEach((blocks, at) => {
      for (const block of blocks)
        for (const id of block.ids) body.files.set(id, part(section.path, at));
    });
  }
  const files: DeliveryFile[] = [],
    write = (path: string, ...content: string[]) => {
      files.push({ path, text: content.filter(Boolean).join('\n\n') + '\n' });
    },
    guide = `先讀 [${OVERVIEW}](${OVERVIEW}):執行指示與代號、來源、決定的讀法都在那裡。`;
  for (const section of sections) {
    const list = parts.get(section)!;
    if (!section.blocks.length) continue;
    list.forEach((blocks, at) => {
      const path = part(section.path, at),
        up = path.includes('/') ? '../' : '';
      body.current = path;
      write(
        path,
        `# ${section.title}${list.length > 1 ? `(${at + 1}/${list.length})` : ''}`,
        guide.replace(`](${OVERVIEW})`, `](${up}${OVERVIEW})`),
        list.length > 1
          ? `內容較多,分成:${list.map((_, i) => `[${part(section.path, i).split('/').pop()}](${part(section.path, i).split('/').pop()})`).join('、')}`
          : '',
        ...section.intro,
        ...blocks.map((b) => body.part(() => b.render())),
      );
    });
  }
  body.current = STATES;
  write(STATES, '# 資料狀態', guide, STATE_RULES, body.states());
  body.current = UNRESOLVED;
  write(
    UNRESOLVED,
    '# 衝突、移除影響與未解析項目',
    guide,
    '## 衝突',
    ...body.conflicts(),
    '## 移除影響',
    body.impact(),
    '## 分析限制(UNRESOLVED / AMBIGUOUS)',
    ...body.limitations(),
  );

  body.current = OVERVIEW;
  const link = (path: string) => `[${path}](${path})`,
    has = (path: string) => files.some((f) => f.path === path),
    overview = [
      header(payload, options),
      '# 總覽(給 AI 的執行指示,請先讀這份)',
      '## 1. 如何使用這些文件(AI 必讀)',
      // The folder's own progress file is not part of what the AI reads.
      (noted ? fixedInstructions + '\n' + noteInstructions : fixedInstructions).replace(
        '本文件中以行內程式碼呈現的內容、YAML 檔頭與附錄 A 的內容',
        '這些文件中以行內程式碼呈現的內容與 YAML 檔頭的內容',
      ),
      readingGuide +
        '\n- 代號若寫在別的檔案,會連到那個檔案;也可以在資料夾中搜尋 `### 代號`。做一個功能時,讀這份總覽與該功能的檔案,再依連結讀需要的部分。',
      '## 2. 檔案',
      table(
        ['檔案', '內容'],
        [
          [`${link(OVERVIEW)}`, '專案、功能、角色、畫面與 API 的索引,待確認事項'],
          ...(body.features.length
            ? [['`features/`', '一個功能一個檔案:流程、畫面、API、檢核、權限、後端呼叫、狀態']]
            : []),
          ...(
            [
              [SHARED, '多個功能共用的元件、API 與檢核'],
              [DATABASE, '資料庫連線、資料表、欄位、關聯與使用處'],
              [SERVICES, '外部服務的位址、Request / Response 格式與呼叫來源'],
              [JOBS, '排程、事件、啟動時執行的程式,以及錯誤頁等其他處理程式'],
              [STATES, '每個資料狀態的值與由誰設定'],
              [UNRESOLVED, '標記衝突、移除影響、無法確定而不得猜測的項目'],
            ] as [string, string][]
          )
            .filter(([path]) => has(path))
            .map(([path, about]) => [link(path), about]),
          [link(SOURCES), '來源檔短檔名與完整路徑的對照'],
          [link(PROGRESS), '給 ScreenTrace 還原標記用,不需要讀'],
        ],
      ),
      '## 3. 統計與待確認',
      body.statistics(),
      body.open(),
      '## 4. 功能',
      FEATURE_RULES,
      table(
        ['功能', '檔案', '畫面', 'API', '決定'],
        body.features.map((f) => [
          code(f.label),
          link(names.get(f.key)!),
          String(f.screens.length),
          String(body.endpoints.filter((n) => body.apiFeature(n)?.key === f.key).length),
          state.featureDecisions?.[f.key] || 'UNDECIDED',
        ]),
      ),
      '## 5. 角色與權限',
      ...body.roles(),
      '## 6. 用到的外部資源',
      [
        `- 外部服務:${body.services.length ? body.services.map((s) => `${body.ref(s.node.id)} ${code([s.service, s.operation].filter(Boolean).join(' / ') || '無法確定的呼叫')}`).join('、') : '未偵測到'}`,
        `- 資料表:${
          body.objects.filter((o) => o.kind !== 'UNRESOLVED_SQL').length
            ? body.objects
                .filter((o) => o.kind !== 'UNRESOLVED_SQL')
                .map((o) => `${body.ref(o.node.id)} ${code(o.name)}`)
                .join('、')
            : '未偵測到'
        }`,
        `- 系統自動作業:${body.jobs.length ? body.jobs.map((j) => `${body.ref(j.node.id)} ${code(j.node.name)}`).join('、') : '未偵測到'}`,
      ].join('\n'),
      '## 7. 畫面索引',
      table(
        ['畫面', '名稱', '路由', '決定'],
        body.screens.map((s) => body.screenRow(s)),
      ),
      '## 8. API 索引',
      table(
        ['API', '方法與路徑', '狀態', '權限規則'],
        body.endpoints.map((n) => body.apiRow(n).map((c) => c || '—')),
      ),
    ];
  files.unshift({ path: OVERVIEW, text: overview.join('\n\n') + '\n' });
  write(SOURCES, '# 來源檔索引', body.sourceIndex());
  // Opening this file in the report restores the marks; it repeats nothing the AI reads.
  write(
    PROGRESS,
    header(payload, options),
    '# ScreenTrace 標記進度',
    '在報表按「開啟 md…」選這個檔案,就能還原保留/移除標記。內容給 ScreenTrace 使用,AI 不需要讀。',
    (await appendix(machine)).trimEnd(),
  );
  return files;
}
