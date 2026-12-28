import { projectSimulationData } from './simulation-data';
import { applyRole, previewRoles, roleOpens, VISITOR } from './preview-roles';
import {
  attachSimulation,
  offerAlternatives,
  outcomeButtons,
  OutcomeChoice,
} from './simulation-ui';
import { setJourney } from './simulation';
import type { Revival } from './plan-host';
import { applyJourney, resetJourney, restoreInputs, snapshotInputs } from './journey-data';
import { inertDocument } from './inert-document';
import { iconSprite, icon, iconButton } from './shell-ui';
import { initializeComponentLabels, componentLabelsForScreen } from './labels';
import { screenNames, NameHint } from './names';
import { Payload, requireGraph, requirePreview } from './contracts';
import { element, text } from './text';
import { indexGraph, searchScreens } from './map';
import { canvas, CanvasTransform, CanvasView } from './canvas';
import { prototypeViewer } from './prototype';
import { PrototypeHistory } from './prototype-history';
import { apiEndpoints, apiPage } from './api-page';
import { callSources } from './usage';
import { schemaPage } from './schema-page';
import { screenPanel, PanelTab, showPanelTab } from './screen-panel';
import { reviewStage, RailState, Stage } from './review-stage';
import { featureMap } from './feature-map';
import { features } from './shared/features';
import { placeBadge, decisionLabel, decisionSwitch } from './review-ui';
import { previewDocument, previewSelector } from './preview';
import {
  deliveryFiles,
  generateMarkdown,
  importMarkdown,
  markdownSizeWarning,
  zip,
} from './shared/review-md';
import {
  autosaveSupported,
  chooseSaveFile,
  chooseOpenFile,
  isCancel,
  isMissing,
  writeFile,
  handleStore,
  FileHandle,
  FolderHandle,
  PermissionHandle,
  folderSupported,
  chooseFolder,
  loadFolder,
  loadFile,
  folderFileName,
  saveFolder,
  existingFile,
} from './progress-file';
import { revealInPreview } from './reveal';
import {
  graphPersonas,
  personaView,
  flowGroups,
  factLabel,
  reachLabel,
  reachHelp,
  reachText,
  reachSummary,
  personaDescription,
  PersonaView,
  rolePartition,
  roleTint,
} from './personas';
import { personaPage } from './persona-page';
import { suggestedPersonaNames, withSuggestedPersonaNames } from './shared/persona-names';
import { splitter, LIST_SPLIT } from './splitter';
import {
  loadReview,
  saveReview,
  componentDecision,
  screenDecision,
  effectiveComponent,
  setScreen,
  setComponent,
  setApi,
  setFeature,
  featureDecision,
  effectiveScreen,
  screenInherited,
  setDecisionNote,
  setCanvasLayout,
  exportableNotes,
  statistics,
  conflicts,
  apiConflicts,
  ReviewState,
  Decision,
  DecisionNote,
} from './shared/review';

/** How long a message that something worked stays beside the save menu before it fades. */
const STATUS_SHOWN_MS = 5000;

type Filter = 'ALL' | 'UNDECIDED' | 'KEEP' | 'REMOVE';
const root = document.querySelector<HTMLDivElement>('#app')!;

/** Fields from earlier report versions (the component library mapping) that this report no longer uses.
 * Reasons and notes are used again (ADR 0155) and are kept. */
function withoutRetiredFields(state: ReviewState): { state: ReviewState; dropped: boolean } {
  const { component_overrides, orphan_component_overrides, manifest_sha256, ...rest } =
    state as ReviewState & Record<string, unknown>;
  const dropped =
    !!component_overrides || !!(orphan_component_overrides as unknown[] | undefined)?.length;
  return { state: rest as ReviewState, dropped };
}
/** Whether the state holds anything worth keeping: a keep／remove decision, a note or hand-placed cards. */
function hasMarks(state: ReviewState): boolean {
  const decided = (values: Record<string, Decision>) =>
    Object.values(values).some((d) => d !== 'UNDECIDED');
  const notes = exportableNotes(state);
  return (
    Object.keys(state.canvasLayouts || {}).length > 0 ||
    decided(state.screenDecisions) ||
    Object.values(state.componentDecisions).some(decided) ||
    decided(state.apiDecisions || {}) ||
    decided(state.featureDecisions || {}) ||
    Object.keys(notes.features).length > 0 ||
    Object.keys(notes.screens).length > 0 ||
    Object.keys(notes.components).length > 0 ||
    Object.keys(notes.apis).length > 0
  );
}

try {
  const payload = JSON.parse(document.querySelector('#st-data')!.textContent!) as Payload;
  requirePreview(payload.preview, requireGraph(payload.graph));
  const sourceGraph = requireGraph(payload.graph),
    sourceIndex = indexGraph(sourceGraph),
    documentsByScreen = new Map<string, Document>(),
    dynamicScreens = new Set<string>(),
    hints = new Map<string, NameHint>();
  for (const screen of sourceIndex.screens) {
    const parsed = inertDocument(payload.documents[screen.id] || '');
    documentsByScreen.set(screen.id, parsed);
    hints.set(screen.id, {
      title: parsed.querySelector('title')?.textContent || undefined,
      heading: parsed.querySelector('h1')?.textContent || undefined,
    });
    if (
      payload.preview.screens?.find((item) => item.graphScreenId === screen.id)?.dynamicExpressions
        ?.length
    )
      dynamicScreens.add(screen.id);
  }
  // Links that lead to a screen and the roles it is for name it in plain words (ADR 0163).
  const linkLabels = new Map<string, { label: string; from: string }[]>();
  for (const relation of sourceIndex.relations)
    if (relation.from !== relation.to)
      for (const trigger of relation.triggers) {
        const component = sourceIndex.nodes.get(trigger);
        if (
          component?.type !== 'COMPONENT' ||
          !['LINK', 'BUTTON'].includes(component.attributes.kind)
        )
          continue;
        linkLabels.set(relation.to, [
          ...(linkLabels.get(relation.to) || []),
          { label: component.name, from: relation.from },
        ]);
      }
  // Suggested roles named by the screen that creates their accounts (ADR 0178).
  const namedGraph = withSuggestedPersonaNames(
    sourceGraph,
    suggestedPersonaNames(sourceGraph, (id) => hints.get(id)?.heading),
  );
  const roles = new Map<string, string[]>();
  for (const persona of (namedGraph.application.personas || []) as {
    name?: string;
    screens?: Record<string, string>;
  }[])
    for (const [id, status] of Object.entries(persona.screens || {}))
      if (status === 'APPLIES' && persona.name)
        roles.set(id, [...(roles.get(id) || []), persona.name]);
  const displayNames = screenNames(sourceIndex.screens, hints, sourceIndex.routes, {
    linkLabels,
    roles,
  });
  const graph = {
      ...namedGraph,
      nodes: sourceGraph.nodes.map((node) =>
        node.type === 'SCREEN' ? { ...node, name: displayNames.get(node.id) || node.name } : node,
      ),
    },
    index = indexGraph(graph);
  initializeComponentLabels(
    index,
    documentsByScreen,
    dynamicScreens,
    payload.preview.elements || [],
  );
  const mdPayload: Payload = { ...payload, graph: namedGraph, componentLibrary: undefined };
  // Features by deterministic rules (ADR 0156); the same grouping the md and the review state use.
  const featureList = features(index),
    featureByScreen = new Map<string, (typeof featureList)[number]>();
  for (const feature of featureList)
    for (const id of feature.screens) featureByScreen.set(id, feature);
  const orderedScreens = [...index.screens].sort(
    (a, b) => a.name.localeCompare(b.name, 'zh-Hant') || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
  );
  // Personas exist only when the analyst set them up; without them nothing about personas is shown.
  const personaViews = graphPersonas(graph).map((persona) => personaView(index, persona));

  let storage: Storage | undefined;
  try {
    storage = window.localStorage;
  } catch {}
  const restored = loadReview(storage, graph, payload.fingerprint),
    initial = withoutRetiredFields(restored.state);
  let reviewState = initial.state;

  // ---- view state
  let page: 'screens' | 'api' | 'schema' | 'personas' = 'screens',
    current: string | undefined,
    filter: Filter = 'ALL',
    // The overview layout shown when no screen is open: the free map or the features (依角色步驟 is its own page).
    listMode: 'list' | 'features' = 'list',
    query = '',
    canvasTransform: CanvasTransform | undefined;
  let buttonsOpen = false,
    fieldsOpen = false,
    highlightComponent: string | undefined,
    selectedApi: string | undefined,
    selectedTable: string | undefined,
    personaId: string | undefined,
    panelTab: PanelTab = 'buttons',
    lastOverview: 'screens' | 'personas' = 'screens',
    lastReviewed: string | undefined;
  // The flow rails beside an open screen start folded; the person's choice holds while moving between screens.
  let rails: RailState = { in: false, out: false };
  // Note editors left open (screen panel keys and API IDs), so rebuilding a panel keeps them open.
  const notesOpen = new Set<string>(),
    apiNotesOpen = new Set<string>(),
    featureNotesOpen = new Set<string>(),
    featuresCollapsed = new Set<string>();
  /** A screen's own decision, or its feature's when it has none. */
  const screenState = (id: string) => effectiveScreen(graph, reviewState, id);
  const activePersona = (): PersonaView | undefined =>
    personaViews.find((view) => view.persona.id === personaId);
  const history = new PrototypeHistory();

  // ---- top bar
  const header = document.querySelector('header')!;
  header.classList.add('topbar');
  document.body.prepend(iconSprite());
  document.title = `${graph.application.name} · ScreenTrace`;
  document.querySelector('#application')!.textContent = graph.application.name;
  document.querySelector<HTMLElement>('#application')!.title = graph.application.name;
  const tabs = element('nav', undefined, 'page-tabs');
  tabs.setAttribute('aria-label', '主要分頁');
  // Four places to work (ADR 0189, 0199): the overview in its layouts, the review of one screen, the APIs and the
  // database.
  const overviewTab = element('button', undefined, 'page-tab'),
    reviewTab = element('button', undefined, 'page-tab'),
    apiTab = element('button', undefined, 'page-tab'),
    schemaTab = element('button', undefined, 'page-tab');
  overviewTab.append(element('span', '流程總覽'));
  reviewTab.append(element('span', '審查'));
  apiTab.append(element('span', 'API'));
  schemaTab.append(element('span', 'Schema'));
  overviewTab.dataset.page = 'overview';
  reviewTab.dataset.page = 'review';
  apiTab.dataset.page = 'api';
  schemaTab.dataset.page = 'schema';
  tabs.append(overviewTab, reviewTab, apiTab, schemaTab);
  const actions = element('div', undefined, 'topbar-actions');
  const progress = element('details', undefined, 'progress-menu'),
    progressSummary = element('summary', undefined, 'progress-button'),
    progressPanel = element('div', undefined, 'popover progress-panel');
  progressSummary.setAttribute('aria-label', '確認進度');
  progress.append(progressSummary, progressPanel);
  const saveStatus = element('span', undefined, 'save-status');
  saveStatus.setAttribute('role', 'status');
  const download = element('button', undefined, 'primary download-md');
  download.append(icon('import'), element('span', '交付 md'));
  download.dataset.mdExport = 'true';
  // A dot on the button while there are marks that are neither in a progress file nor in a downloaded md.
  const unsavedDot = element('span', undefined, 'unsaved-dot');
  unsavedDot.setAttribute('aria-hidden', 'true');
  download.append(unsavedDot);
  const openMd = element('button', '開啟 md…', 'menu-row');
  openMd.dataset.mdImport = 'true';
  const saveMenu = element('details', undefined, 'save-menu'),
    saveSummary = element('summary', undefined, 'file-state'),
    savePanel = element('div', undefined, 'popover save-panel');
  saveSummary.setAttribute('aria-label', '進度檔');
  saveMenu.append(saveSummary, savePanel);
  const fileInput = element('input');
  fileInput.type = 'file';
  fileInput.accept = '.md,text/markdown,text/plain';
  fileInput.hidden = true;
  fileInput.setAttribute('aria-label', '開啟 md');
  const help = element('details', undefined, 'help-menu'),
    helpSummary = element('summary', undefined, 'icon-button');
  helpSummary.setAttribute('aria-label', '說明');
  helpSummary.title = '說明';
  helpSummary.append(element('span', '?'));
  const helpPanel = element('div', undefined, 'popover help-panel');
  helpPanel.append(element('h2', '操作說明'));
  const helpList = (title: string, items: string[]) => {
    helpPanel.append(element('h3', title));
    const list = element('ul');
    for (const item of items) list.append(element('li', item));
    helpPanel.append(list);
  };
  helpList('快捷鍵', [
    'k 保留、x 移除、u 未確認（作用於目前畫面，或右側欄中選取的按鈕）',
    'n 前往下一個未確認的畫面',
    '/ 搜尋畫面',
    'f 全螢幕預覽（展示用，再按一次或 Esc 結束）',
    'Esc 返回總覽',
  ]);
  helpList('操作方式', [
    '觸控板兩指滑動或滑鼠拖曳移動畫布；兩指捏合或 ⌘／Ctrl＋滾輪縮放',
    '點一下畫面看它的關聯，點兩下查看完整預覽',
    '在預覽中點連結或按鈕，會模擬前往的畫面；點輸入欄位或表格，右側欄會標出對應的欄位',
    '右側欄的「備註」可寫下修改意見或移除理由，會寫進 md 交給 AI',
    'API 頁可直接標記 API；與畫面標記推導的狀態不一致時列為衝突',
    '標記會自動暫存在這個瀏覽器，但換電腦或清除瀏覽資料就會遺失；請存成進度檔，完成後用「交付 md」交給 AI',
  ]);
  helpList('狀態', [
    '綠色勾：保留',
    '紅色叉：移除',
    '虛線圓：未確認（按鈕列的 ↺ 表示跟隨畫面）',
    '隨畫面移除：畫面標記移除時，沒有個別標記的按鈕與欄位一起移除',
  ]);
  helpList('ScreenTrace 看不到的事', [
    '書籤或 Email 連結直接進入的畫面',
    '排程、批次工作或其他系統直接呼叫的 API',
    '比對不到已知網址格式的程式組成連結',
  ]);
  help.append(helpSummary, helpPanel);
  // The overview's three layouts sit at the right of the top bar while an overview is shown (ADR 0189).
  const layoutSwitch = element('div', undefined, 'segmented layout-switch');
  layoutSwitch.setAttribute('role', 'group');
  layoutSwitch.setAttribute('aria-label', '總覽版面');
  actions.append(layoutSwitch, progress, saveMenu, saveStatus, download, fileInput, help);
  header.append(tabs, actions);
  for (const menu of [progress, help, saveMenu])
    menu.addEventListener('keydown', (event) => {
      if (event.key === 'Escape' && menu.open) {
        event.stopPropagation();
        menu.open = false;
        menu.querySelector('summary')!.focus();
      }
    });
  // The path is fixed when the click starts: a menu that re-rendered under the click (its button
  // replaced) still counts the click as its own and stays open.
  document.addEventListener('click', (event) => {
    const path = event.composedPath();
    for (const menu of [progress, help, saveMenu])
      if (menu.open && !path.includes(menu)) menu.open = false;
  });

  // ---- shell
  const shell = element('div', undefined, 'shell'),
    nav = element('nav', undefined, 'sidebar'),
    main = element('main'),
    panel = element('aside', undefined, 'details-panel');
  nav.setAttribute('aria-label', '畫面清單');
  panel.setAttribute('aria-label', '畫面資訊');
  const searchBox = element('div', undefined, 'search-box'),
    search = element('input'),
    clearSearch = iconButton('清除搜尋', 'close');
  search.type = 'search';
  search.placeholder = '/owners/5/edit';
  search.id = 'screen-search';
  const slashKey = element('kbd', '/');
  slashKey.setAttribute('aria-hidden', 'true');
  slashKey.title = '按 / 搜尋';
  // The clear button shows only while there is something to clear.
  clearSearch.hidden = true;
  searchBox.append(icon('search'), search, clearSearch, slashKey);
  // The status filter sits in plain sight under the search box, each choice with its count (ADR 0189).
  const searchRow = element('label', undefined, 'search-row'),
    chips = element('div', undefined, 'filter-chips');
  searchRow.htmlFor = 'screen-search';
  chips.setAttribute('role', 'group');
  chips.setAttribute('aria-label', '依狀態篩選');
  searchRow.append(element('span', '搜尋畫面或網址', 'search-label'), searchBox);
  const notices = element('div', undefined, 'sidebar-notices'),
    list = element('div', undefined, 'screen-list');
  // The list's title with its fold button on the right; folded, the rail keeps the way back, search and the next screen.
  const sidebarHeader = element('div', undefined, 'sidebar-header'),
    collapseList = iconButton('收起畫面清單', 'chevronLeft');
  sidebarHeader.append(element('h2', '待審畫面'), collapseList);
  const rail = element('div', undefined, 'sidebar-rail'),
    expandList = iconButton('展開畫面清單', 'chevronRight'),
    railSearch = iconButton('搜尋畫面', 'search');
  expandList.classList.add('rail-toggle');
  const railCount = element('span', undefined, 'rail-count'),
    railNext = element('button', 'n', 'rail-next');
  railNext.type = 'button';
  railNext.setAttribute('aria-label', '下一個未確認');
  railNext.title = '下一個未確認（n）';
  rail.append(
    expandList,
    railSearch,
    element('span', undefined, 'rail-divider'),
    railCount,
    railNext,
  );
  const sidebarBody = element('div', undefined, 'sidebar-body');
  // The way through the review: the next screen nobody has decided on, always at the foot of the list.
  const nextButton = element('button', undefined, 'next-undecided');
  nextButton.type = 'button';
  nextButton.dataset.nextUndecided = 'true';
  nextButton.append(element('span', '下一個未確認'), element('kbd', 'n'));
  sidebarBody.append(sidebarHeader, searchRow, chips, notices, list, nextButton);
  nav.append(
    rail,
    sidebarBody,
    splitter(shell, {
      label: '畫面清單寬度',
      side: 'start',
      range: LIST_SPLIT,
      value: LIST_SPLIT.initial,
      property: '--list-split',
      unit: '',
      onChange: () => {},
    }),
  );
  // The screen details appear only while a screen is open; they fold into a rail on their own edge, mirroring the list.
  const panelBody = element('div', undefined, 'details-body'),
    collapseDetails = iconButton('收起標記面板', 'chevronRight'),
    detailsRail = element('div', undefined, 'details-rail'),
    expandDetails = iconButton('展開標記面板', 'chevronLeft');
  collapseDetails.classList.add('details-toggle');
  expandDetails.classList.add('rail-toggle');
  const railDecide = element('div', undefined, 'rail-decide');
  detailsRail.append(expandDetails, element('span', undefined, 'rail-divider'), railDecide);
  // The fold button sits at the end of the panel's role row; it is put there each time the panel is drawn.
  panel.append(detailsRail, panelBody);
  shell.append(nav, main, panel);
  if (restored.warning && !restored.warning.includes('覆寫'))
    notices.append(element('p', restored.warning, 'notice'));
  if (initial.dropped)
    notices.append(
      element(
        'p',
        '先前的進度含已不再使用的欄位（元件庫對應），已略過；保留／移除標記與備註不受影響。',
        'notice',
      ),
    );

  const visibleScreens = (): Set<string> | undefined =>
    filter === 'ALL'
      ? undefined
      : new Set(index.screens.filter((s) => screenState(s.id) === filter).map((s) => s.id));
  // A message that something worked fades after a few seconds; a failure stays until the next message.
  let sayTimer: number | undefined;
  const say = (message: string, state: 'saved' | 'error' = 'saved') => {
    window.clearTimeout(sayTimer);
    saveStatus.classList.remove('is-fading');
    saveStatus.textContent = message;
    saveStatus.dataset.state = state;
    if (state === 'saved')
      sayTimer = window.setTimeout(() => {
        saveStatus.classList.add('is-fading');
        sayTimer = window.setTimeout(() => {
          saveStatus.textContent = '';
          saveStatus.classList.remove('is-fading');
        }, 400);
      }, STATUS_SHOWN_MS);
  };
  // Counts every change to the decisions, so a remembered file opened later can tell
  // whether the person decided something in the meantime.
  let edits = 0;
  const persist = () => {
    edits++;
    if (saveReview(storage, reviewState))
      say('⚠ 無法暫存在瀏覽器，請在進度檔選單用「下載單一 md」保存', 'error');
  };
  // ---- keeping the marks: when the md was last downloaded, and whether marks exist that no file holds
  const exportKey = `screentrace:last-export:v1:${encodeURIComponent(graph.application.name)}:${payload.fingerprint}`;
  /** A short fingerprint of the marks, to tell on the next visit whether the last download still holds them. */
  const marksHash = (state: ReviewState) => {
    let hash = 0x811c9dc5;
    const text = JSON.stringify([
      state.screenDecisions,
      state.componentDecisions,
      state.apiDecisions || {},
      state.featureDecisions || {},
      exportableNotes(state),
      // The md also carries the card positions (format 6), so moving a card makes the last download stale.
      // Added only when there are any, so a fingerprint remembered before format 6 still matches.
      ...(Object.keys(state.canvasLayouts || {}).length ? [state.canvasLayouts] : []),
    ]);
    for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193);
    return (hash >>> 0).toString(16);
  };
  // -1: the marks restored from this browser are not known to be in any file.
  let exportedEdits = -1,
    lastExport: Date | undefined,
    reminded = false;
  try {
    const saved = JSON.parse(storage?.getItem(exportKey) || 'null');
    if (saved && typeof saved.at === 'string' && Number.isFinite(Date.parse(saved.at))) {
      lastExport = new Date(saved.at);
      if (saved.marks === marksHash(reviewState)) exportedEdits = 0;
    }
  } catch {
    /* the time is only a convenience */
  }
  const exportTime = (date: Date) =>
    date.toLocaleString('zh-TW', {
      hour12: false,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
    });

  const applyImported = (imported: Awaited<ReturnType<typeof importMarkdown>>) => {
    const clean = withoutRetiredFields(imported.state);
    reviewState = clean.state;
    persist();
    // What was just opened is a file the person has; until the next mark there is nothing unsaved.
    exportedEdits = edits;
    notices.querySelectorAll('[data-import-notice]').forEach((n) => n.remove());
    // A different analysis only matters when the file holds decisions that could now point elsewhere.
    const decided = hasMarks(clean.state);
    const messages = [
      imported.changed && decided ? '分析結果已變更，部分標記可能對應不到目前的畫面。' : '',
      imported.orphans.length
        ? `有 ${imported.orphans.length} 筆標記找不到對應的畫面、按鈕、API 或功能，已保留在檔案中。`
        : '',
      clean.dropped ? '檔案含已不再使用的欄位（元件庫對應），已略過。' : '',
    ].filter(Boolean);
    for (const message of messages) {
      const note = element('p', message, 'notice');
      note.dataset.importNotice = 'true';
      notices.append(note);
    }
    const first = notices.querySelector<HTMLElement>('p[data-import-notice]');
    if (first) {
      const dismiss = element('button', '知道了', 'notice-dismiss');
      dismiss.type = 'button';
      dismiss.onclick = () =>
        notices.querySelectorAll('[data-import-notice]').forEach((n) => n.remove());
      first.append(dismiss);
    }
    if (imported.orphans.length) {
      const list = element('ul', undefined, 'notice orphan-list');
      list.dataset.importNotice = 'true';
      list.dataset.mdOrphans = 'true';
      for (const orphan of imported.orphans)
        list.append(
          element(
            'li',
            `${orphan.featureKey !== undefined ? `功能 ${orphan.featureKey}` : orphan.apiId !== undefined ? `API ${orphan.apiId}` : orphan.screenId}${orphan.componentId ? ` / ${orphan.componentId}` : ''}${orphan.reason ? `：${orphan.reason}` : ''}`,
          ),
        );
      notices.append(list);
    }
  };
  // ---- progress file: the md the person chose, rewritten after every decision (Chrome／Edge)
  type FileState = 'unsupported' | 'none' | 'pending' | 'saving' | 'saved' | 'error';
  const fileKey = graph.application.name,
    suggestedName = `screentrace-review-${fileKey.replace(/[\\/:*?"<>|\s]+/g, '-')}.md`,
    folderName = folderFileName(fileKey);
  let fileHandle: FileHandle | undefined,
    defaultFolder: FolderHandle | undefined,
    // Startup is still looking for this report's remembered md: no automatic folder save yet.
    lookingUp = false,
    // The menu was already opened for the current pending decision (reset when it is made).
    pendingPrompted = false,
    folderTried = false,
    // The automatic default-folder save is running: no menu until it is done.
    folderSaving = false,
    fileState: FileState = autosaveSupported() ? 'none' : 'unsupported',
    fileError = '',
    promptDismissed = false,
    writeTimer: ReturnType<typeof setTimeout> | undefined,
    writing: Promise<void> = Promise.resolve();
  const fileLabels: Record<FileState, string> = {
    unsupported: '未自動存檔',
    none: '尚未設定進度檔',
    pending: '繼續上次進度',
    saving: '儲存中…',
    saved: '已自動儲存',
    error: '儲存失敗',
  };
  /** Marks exist that are neither written to a progress file nor in an md downloaded since the last change. */
  const unsaved = () =>
    edits !== exportedEdits &&
    !(fileHandle && (fileState === 'saved' || fileState === 'saving')) &&
    hasMarks(reviewState);
  const renderExport = () => {
    const pending = unsaved();
    download.dataset.unsaved = String(pending);
    download.title = [
      pending ? '有尚未保存到檔案的標記' : '',
      '下載一個 ZIP：總覽、每個功能一個檔案，以及資料庫、外部服務等共用檔案',
      lastExport ? `上次下載：${exportTime(lastExport)}` : '尚未下載過',
    ]
      .filter(Boolean)
      .join('\n');
  };
  /** The whole review as one md: what the automatic progress file holds, for browsers without it. */
  const progressButton = (primary = false) => {
    const button = menuButton('下載單一 md', () => void saveProgress(), primary);
    button.dataset.mdProgress = 'true';
    button.title = '整份內容與標記寫在同一個 md，之後可用「開啟 md」接續';
    return button;
  };
  const lastExportLine = () =>
    element(
      'p',
      lastExport ? `上次下載：${exportTime(lastExport)}` : '這份報表尚未下載過 md。',
      'muted last-export',
    );
  const menuButton = (label: string, action: () => void, primary = false) => {
    const button = element('button', label, primary ? 'menu-row primary' : 'menu-row');
    button.onclick = () => {
      saveMenu.open = false;
      action();
    };
    return button;
  };
  /** Sets the default folder; with `use`, this report's progress md is created there right away. */
  const folderButton = (use: boolean) => {
    const button = menuButton(
      defaultFolder ? '更換預設資料夾…' : '設定預設資料夾…',
      () => void pickFolder(use),
    );
    button.title = defaultFolder
      ? `目前的預設資料夾：${defaultFolder.name}`
      : '之後每份報表的進度檔都自動存在這個資料夾，不用再選位置';
    return button;
  };
  const renderFile = () => {
    if (fileState !== 'pending') pendingPrompted = false;
    renderExport();
    saveMenu.dataset.fileState = fileState;
    const dot = element('span', undefined, 'file-dot');
    // Plain status text, like a note beside the progress: the state, then the file it writes to.
    saveSummary.replaceChildren(dot, element('span', fileLabels[fileState]));
    if (fileHandle && ['saved', 'saving', 'error'].includes(fileState))
      saveSummary.append(element('span', '·'), element('code', fileHandle.name, 'file-name'));
    saveSummary.title = fileHandle
      ? `${fileLabels[fileState]}：${fileHandle.name}`
      : fileLabels[fileState];
    savePanel.replaceChildren(element('h2', '進度檔'));
    const name = fileHandle?.name || '';
    const text = (value: string) => savePanel.append(element('p', value, 'muted'));
    // A sentence naming the file: the name is its own element so a long one wraps instead of overflowing.
    const fileText = (before: string, after: string) => {
      const line = element('p', before, 'muted');
      line.append(element('code', name, 'panel-file'), after);
      savePanel.append(line);
    };
    if (fileState === 'unsupported') {
      text(
        '這個瀏覽器不支援自動存檔。標記只暫存在這個瀏覽器，換電腦或清除瀏覽資料就會遺失；請用「下載單一 md」保存，之後用「開啟 md」接續。',
      );
      savePanel.append(lastExportLine(), progressButton(true), openMd);
      return;
    }
    if (fileState === 'none') {
      if (defaultFolder) {
        const line = element('p', '預設資料夾：', 'muted');
        line.append(
          element('code', defaultFolder.name, 'panel-file'),
          '。進度檔會存成 ',
          element('code', folderName, 'panel-file'),
          '，之後每次標記都會自動寫入。要交給 AI 時按「交付 md」。',
        );
        savePanel.append(
          line,
          menuButton('存到預設資料夾', () => void useFolder(defaultFolder!, true), true),
          menuButton('選擇其他位置…', () => void choose()),
          folderButton(true),
        );
      } else {
        text('選擇一個 md 檔的存放位置，之後每次標記都會自動寫入。要交給 AI 時按「交付 md」。');
        savePanel.append(menuButton('選擇存放位置…', () => void choose(), true));
        if (folderSupported()) savePanel.append(folderButton(true));
      }
      savePanel.append(progressButton(), openMd, lastExportLine());
      if (!promptDismissed)
        savePanel.append(
          menuButton('稍後再說', () => {
            promptDismissed = true;
          }),
        );
      return;
    }
    if (fileState === 'pending') {
      fileText('上次的進度檔：', '。載入後以進度檔的內容為準。');
      savePanel.append(
        menuButton('繼續上次進度', () => void resume(), true),
        openMd,
        menuButton('選擇新的存放位置…', () => void choose()),
      );
      return;
    }
    if (fileState === 'error') {
      fileText('寫入 ', ` 失敗：${fileError}。標記仍保留在這個頁面。`);
      savePanel.append(
        menuButton(
          '重試',
          () => {
            writing = writing.then(writeNow);
          },
          true,
        ),
        menuButton('選擇新的存放位置…', () => void choose()),
      );
      return;
    }
    fileText('每次標記都會自動寫入 ', '。');
    savePanel.append(
      menuButton('更換存放位置…', () => void choose()),
      openMd,
    );
    if (folderSupported()) savePanel.append(folderButton(false));
  };
  const writeNow = async () => {
    if (!fileHandle) return;
    fileState = 'saving';
    renderFile();
    try {
      await writeFile(fileHandle, await generateMarkdown(mdPayload, reviewState));
      fileState = 'saved';
    } catch (error) {
      fileState = 'error';
      fileError = String(error instanceof Error ? error.message : error);
    }
    renderFile();
  };
  const scheduleWrite = () => {
    if (!fileHandle || fileState === 'pending') return;
    clearTimeout(writeTimer);
    fileState = 'saving';
    renderFile();
    writeTimer = setTimeout(() => {
      writing = writing.then(writeNow);
    }, 500);
  };
  /** Show the pending choice (the file's progress or this page's marks) and count it as asked. */
  const askPending = () => {
    fileState = 'pending';
    renderFile();
    pendingPrompted = true;
    saveMenu.open = true;
  };
  const maybePrompt = () => {
    if (folderSaving) return;
    if (fileState === 'none' && defaultFolder && !folderTried && !lookingUp && !promptDismissed) {
      // A default folder the browser already lets this page write to: save there without asking.
      folderTried = true;
      folderSaving = true;
      const folder = defaultFolder;
      void folder
        .queryPermission({ mode: 'readwrite' })
        .catch(() => 'prompt')
        .then((permission) => (permission === 'granted' ? useFolder(folder) : undefined))
        .finally(() => {
          folderSaving = false;
          // Not granted, or the save failed: ask for a place as without a default folder.
          if (fileState === 'none') maybePrompt();
        });
      return;
    }
    if (
      (fileState === 'none' && !promptDismissed) ||
      (fileState === 'pending' && !pendingPrompted)
    ) {
      if (fileState === 'pending') pendingPrompted = true;
      renderFile();
      setTimeout(() => {
        saveMenu.open = true;
      });
    }
  };
  const grant = async (handle: PermissionHandle) => {
    if (
      (await handle.queryPermission({ mode: 'readwrite' })) !== 'granted' &&
      (await handle.requestPermission({ mode: 'readwrite' })) !== 'granted'
    )
      throw Error('沒有取得檔案的寫入權限');
  };
  const remember = async (handle: FileHandle) => {
    fileHandle = handle;
    try {
      await handleStore().save(fileKey, handle);
    } catch {
      /* the shortcut is lost, the file still works */
    }
  };
  const choose = async () => {
    try {
      const handle = await chooseSaveFile(suggestedName);
      await grant(handle);
      await remember(handle);
      // Queue behind any write in progress, and drop a pending one: this write covers it.
      clearTimeout(writeTimer);
      await (writing = writing.then(writeNow));
      if (fileState === 'saved') say(`已設定進度檔：${handle.name}`);
    } catch (error) {
      if (!isCancel(error)) say(`無法設定進度檔：${String(error)}`, 'error');
    }
  };
  /** Use `folderName` in the default folder as this report's progress md: an existing one is
   * loaded like a remembered file, a missing one is created and written. Only runs while no
   * progress file is set; it stops when one was set (chosen, remembered) during its awaits,
   * and with `clicked` (a button started it) says so instead of doing nothing silently. */
  const useFolder = async (folder: FolderHandle, clicked = false) => {
    const taken = () => {
      if (fileHandle === undefined && fileState === 'none') return false;
      if (clicked) {
        renderFile();
        say(`已在使用進度檔${fileHandle ? `：${fileHandle.name}` : ''}，未改用預設資料夾`);
      }
      return true;
    };
    try {
      if (taken()) return;
      await grant(folder);
      const existing = await existingFile(folder, folderName),
        filled = existing && (await existing.getFile()).size > 0;
      if (taken()) return;
      if (existing && filled) {
        fileHandle = existing;
        // Marks on this page and a file with marks: let the person choose which wins.
        if (hasMarks(reviewState)) askPending();
        else await resume(edits);
        return;
      }
      const created = existing || (await folder.getFileHandle(folderName, { create: true }));
      if (taken()) return;
      await remember(created);
      clearTimeout(writeTimer);
      await (writing = writing.then(writeNow));
      if (fileState === 'saved') say(`已設定進度檔：${folder.name}/${folderName}`);
    } catch (error) {
      if (!isCancel(error)) say(`無法使用預設資料夾：${String(error)}`, 'error');
    }
  };
  const pickFolder = async (use: boolean) => {
    try {
      const folder = await chooseFolder();
      defaultFolder = folder;
      try {
        await saveFolder(folder);
      } catch {
        /* remembered for this page only */
      }
      if (use) await useFolder(folder, true);
      else {
        renderFile();
        say(`已設定預設資料夾：${folder.name}`);
      }
    } catch (error) {
      if (!isCancel(error)) say(`無法設定預設資料夾：${String(error)}`, 'error');
    }
  };
  /** Read `handle` into the page; with `since`, give up (returning false) when a decision
   * was made after that edit count, so the person's newer choices are not overwritten. */
  const load = async (handle: FileHandle, since?: number) => {
    await grant(handle);
    const file = await handle.getFile();
    if (file.size > 64 * 1024 * 1024) throw Error('檔案超過 64 MiB 安全上限');
    const text = await file.text(),
      imported = text.trim() ? await importMarkdown(text, mdPayload) : undefined;
    if (since !== undefined && edits !== since) return false;
    if (imported) applyImported(imported);
    await remember(handle);
    fileState = 'saved';
    renderFile();
    render();
    return true;
  };
  const resume = async (since?: number) => {
    const handle = fileHandle;
    if (!handle) return;
    try {
      if (await load(handle, since)) say(`已載入上次進度：${handle.name}`);
      else {
        // Decided before the remembered file arrived: keep those decisions and let the
        // person choose whether the file replaces them.
        askPending();
      }
    } catch (error) {
      if (isMissing(error)) {
        // The remembered file is gone (moved or deleted): forget it and ask for a new place,
        // instead of offering a file that can never load.
        fileHandle = undefined;
        fileState = 'none';
        promptDismissed = false;
        // The default folder is tried again: it creates a new md there (or loads one that is
        // there now), or the menu asks for a place when the folder needs permission first.
        folderTried = false;
        try {
          await handleStore().remove?.(fileKey);
        } catch {
          /* it is only offered again after a reload */
        }
        say(
          `上次的進度檔 ${handle.name} 已不存在（可能被移動或刪除）${defaultFolder ? '。' : '，請重新選擇存放位置。'}`,
          'error',
        );
        if (defaultFolder) maybePrompt();
        else {
          renderFile();
          saveMenu.open = true;
        }
        return;
      }
      fileState = 'pending';
      renderFile();
      say(`無法載入上次進度：${String(error)}`, 'error');
    }
  };
  const openProgress = async () => {
    if (!autosaveSupported()) {
      fileInput.click();
      return;
    }
    try {
      const handle = await chooseOpenFile();
      await load(handle);
      say('已開啟 md');
    } catch (error) {
      if (!isCancel(error)) say(`開啟失敗：${String(error)}`, 'error');
    }
  };
  const changed = () => {
    persist();
    scheduleWrite();
    maybePrompt();
    renderExport();
    render();
  };
  const decide = {
    screen: (id: string, value: Decision) => {
      reviewState = setScreen(reviewState, id, value);
      changed();
    },
    component: (screenId: string, componentId: string, value: Decision) => {
      reviewState = setComponent(reviewState, screenId, componentId, value);
      highlightComponent = componentId;
      changed();
    },
    api: (id: string, value: Decision) => {
      reviewState = setApi(reviewState, id, value);
      selectedApi = id;
      changed();
    },
    feature: (key: string, value: Decision) => {
      reviewState = setFeature(reviewState, key, value);
      changed();
    },
  };
  /** Typing a note keeps it and saves it, without rebuilding anything the person is typing in. */
  let noteDirty = false;
  const keepNote = (next: ReviewState) => {
    reviewState = next;
    noteDirty = true;
    persist();
    scheduleWrite();
    renderExport();
  };
  const note = {
    screen: (screenId: string, componentId: string | undefined, value: DecisionNote) => {
      try {
        keepNote(
          componentId === undefined
            ? setDecisionNote(reviewState, 'screen', screenId, value)
            : setDecisionNote(reviewState, 'component', screenId, componentId, value),
        );
      } catch (error) {
        say(`備註未儲存：${String(error instanceof Error ? error.message : error)}`, 'error');
      }
    },
    api: (id: string, value: DecisionNote) => {
      try {
        keepNote(setDecisionNote(reviewState, 'api', id, value));
      } catch (error) {
        say(`備註未儲存：${String(error instanceof Error ? error.message : error)}`, 'error');
      }
    },
    feature: (key: string, value: DecisionNote) => {
      try {
        keepNote(setDecisionNote(reviewState, 'feature', key, value));
      } catch (error) {
        say(`備註未儲存：${String(error instanceof Error ? error.message : error)}`, 'error');
      }
    },
    /** Leaving a note field: show its new state (the 「已填」 mark, counts) once typing is done. */
    commit: () => {
      if (!noteDirty) return;
      noteDirty = false;
      maybePrompt();
      // Rebuilding now would swallow the click that moved focus away; wait until it has landed.
      setTimeout(render);
    },
  };
  window.addEventListener('beforeunload', (event) => {
    // Once per visit: marks only in this browser are lost with its data, so say so before leaving.
    if (reminded || !unsaved()) return;
    reminded = true;
    event.preventDefault();
    event.returnValue = '';
  });

  const renderProgress = () => {
    const counts = statistics(graph, reviewState),
      done = counts.screens.KEEP + counts.screens.REMOVE,
      total = index.screens.length,
      issues = conflicts(graph, reviewState),
      apiIssues = apiConflicts(graph, reviewState);
    // The count, a bar of what is kept and removed, and the conflicts, always in sight (ADR 0189).
    const meter = element('span', undefined, 'progress-meter'),
      bar = element('span', undefined, 'progress-bar');
    for (const value of ['KEEP', 'REMOVE'] as const) {
      const part = element('span', undefined, `progress-part decision-${value}`);
      part.style.width = `${total ? (counts.screens[value] / total) * 100 : 0}%`;
      bar.append(part);
    }
    bar.setAttribute('aria-hidden', 'true');
    const line = element('span', undefined, 'progress-line');
    line.append(
      element('span', `已確認 ${done} / ${total}`, 'progress-count'),
      element(
        'span',
        `保留 ${counts.screens.KEEP} · 移除 ${counts.screens.REMOVE}`,
        'progress-split',
      ),
    );
    meter.append(line, bar);
    progressSummary.replaceChildren(meter);
    const conflictTotal = issues.length + apiIssues.length;
    if (conflictTotal) {
      const pill = element('span', undefined, 'conflict-pill');
      pill.dataset.conflictPill = String(conflictTotal);
      pill.append(icon('warning'), element('span', `${conflictTotal} 衝突`));
      progressSummary.append(pill);
    }
    progressSummary.dataset.done = String(done);
    progressPanel.replaceChildren(element('h2', '確認進度'));
    const row = (label: string, value: Filter, count: number) => {
      const button = element('button', undefined, 'progress-row');
      button.dataset.progressFilter = value;
      button.append(element('span', label), element('strong', String(count)));
      button.onclick = () => {
        filter = value;
        progress.open = false;
        page = 'screens';
        render();
      };
      return button;
    };
    progressPanel.append(
      element('h3', '畫面'),
      row('保留', 'KEEP', counts.screens.KEEP),
      row('移除', 'REMOVE', counts.screens.REMOVE),
      row('未確認', 'UNDECIDED', counts.screens.UNDECIDED),
    );
    progressPanel.append(
      element('h3', '按鈕'),
      element(
        'p',
        `保留 ${counts.components.KEEP} · 移除 ${counts.components.REMOVE} · 隨畫面移除 ${counts.inherited}`,
        'muted',
      ),
    );
    const apiLine = element('p', `保留 ${counts.apis.KEEP} · 移除 ${counts.apis.REMOVE}`, 'muted');
    apiLine.dataset.progressApis = 'true';
    progressPanel.append(element('h3', 'API（直接標記）'), apiLine);
    const featureCounts = { KEEP: 0, REMOVE: 0 };
    for (const feature of featureList) {
      const value = featureDecision(reviewState, feature.key);
      if (value !== 'UNDECIDED') featureCounts[value]++;
    }
    const featureLine = element(
      'p',
      `保留 ${featureCounts.KEEP} · 移除 ${featureCounts.REMOVE} · 畫面隨功能決定 ${counts.screensInherited}`,
      'muted',
    );
    featureLine.dataset.progressFeatures = 'true';
    progressPanel.append(element('h3', '功能'), featureLine);
    const conflictBox = element('div', undefined, 'progress-conflicts'),
      conflictCount = issues.length + apiIssues.length;
    conflictBox.dataset.conflictCount = String(conflictCount);
    conflictBox.append(element('h3', `衝突 ${conflictCount} 個`));
    if (!conflictCount) conflictBox.append(element('p', '沒有衝突', 'muted'));
    for (const issue of apiIssues) {
      const api = index.nodes.get(issue.apiId),
        link = element(
          'button',
          `API ${api ? `${api.attributes.httpMethod || api.attributes.method || ''} ${api.attributes.path || api.attributes.route || api.name}`.trim() : issue.apiId}：${issue.decision === 'KEEP' ? '標記保留，但呼叫來源都已移除' : '標記移除，但仍有呼叫來源'}`,
          'link-row',
        );
      link.dataset.apiConflictLink = issue.apiId;
      link.onclick = () => {
        progress.open = false;
        showApi(issue.apiId);
      };
      conflictBox.append(link);
    }
    for (const issue of issues) {
      const link = element(
        'button',
        `${index.nodes.get(issue.screenId)?.name || '畫面'} → ${index.nodes.get(issue.targetScreenId)?.name || '畫面'}`,
        'link-row',
      );
      link.onclick = () => {
        progress.open = false;
        openScreen(issue.screenId, { component: issue.componentId });
      };
      conflictBox.append(link);
    }
    progressPanel.append(conflictBox);
  };

  const renderSidebar = () => {
    const counts = statistics(graph, reviewState).screens;
    railCount.textContent = `未確認 ${counts.UNDECIDED}`;
    chips.replaceChildren();
    const filterName = (value: 'ALL' | 'UNDECIDED' | 'KEEP' | 'REMOVE') =>
      value === 'ALL' ? '全部' : decisionLabel(value);
    for (const value of ['ALL', 'UNDECIDED', 'KEEP', 'REMOVE'] as const) {
      const chip = element('button', undefined, 'filter-chip');
      chip.type = 'button';
      chip.append(
        element('span', filterName(value)),
        element(
          'span',
          String(value === 'ALL' ? index.screens.length : counts[value]),
          'filter-count',
        ),
      );
      chip.dataset.stateFilter = value;
      chip.setAttribute('aria-pressed', String(filter === value));
      chip.onclick = () => {
        filter = value;
        render();
      };
      chips.append(chip);
    }
    const visible = visibleScreens(),
      matches = searchScreens(index, query);
    list.replaceChildren();
    const shown = (id: string) => !(visible && !visible.has(id)) && !(query && !matches.has(id));
    const conflicted = new Set(conflicts(graph, reviewState).map((c) => c.screenId));
    const row = (id: string, persona?: PersonaView, roleKey?: string) => {
      const screen = index.nodes.get(id)!,
        status = screenState(id),
        button = element('button', undefined, 'screen-row');
      button.dataset.screenList = id;
      button.dataset.decision = status;
      button.setAttribute('aria-current', current === id ? 'page' : 'false');
      const label = element('span', undefined, 'screen-row-text');
      label.append(
        element('strong', screen.name),
        element('code', index.routes.get(id)?.[0] || text.noUrl),
      );
      button.append(label);
      // Under a role's heading: the step the role first sees the screen at, and 「可能」 when the role may not get there.
      const role = roleKey ? personaViews.find((v) => v.persona.id === roleKey) : undefined,
        step = role?.depth.get(id);
      if (step !== undefined) {
        const number = element('span', String(step), 'screen-row-step');
        number.title = `第 ${step} 步`;
        button.prepend(number);
      } else if (roleKey) button.prepend(element('span', undefined, 'screen-row-step'));
      if (conflicted.has(id)) {
        const warn = icon('warning');
        warn.classList.add('screen-row-conflict');
        warn.setAttribute('role', 'img');
        warn.setAttribute('aria-label', '有衝突');
        button.append(warn);
      }
      if (role?.reach.get(id) === 'POSSIBLE') {
        const maybe = element('span', '可能', 'screen-row-maybe');
        maybe.title = reachHelp.POSSIBLE;
        button.append(maybe);
      }
      if (persona) {
        const reach = persona.reach.get(id)!,
          tag = element('span', reachLabel[reach], 'persona-reach');
        tag.dataset.reach = reach;
        button.dataset.personaReach = reach;
        button.append(tag);
      }
      if (status !== 'UNDECIDED') {
        const mark = icon(status === 'KEEP' ? 'check' : 'close'),
          inherited = screenInherited(graph, reviewState, id);
        mark.classList.add('status-mark', `decision-${status}`);
        if (inherited) {
          mark.classList.add('is-inherited');
          button.dataset.inherited = 'true';
        }
        mark.setAttribute('role', 'img');
        mark.setAttribute(
          'aria-label',
          inherited ? `隨功能${decisionLabel(status)}` : decisionLabel(status),
        );
        button.append(mark);
      } else {
        // Undecided screens show an empty dashed ring, so every row says where it stands.
        const open = element('span', undefined, 'status-open');
        open.setAttribute('role', 'img');
        open.setAttribute('aria-label', decisionLabel('UNDECIDED'));
        button.append(open);
      }
      button.onclick = () => openScreen(id);
      return button;
    };
    const persona = activePersona();
    if (persona) {
      // The persona's flow: what it is, then its screens step by step from the start URL.
      const summary = element('section', undefined, 'persona-summary');
      summary.dataset.personaSummary = persona.persona.id;
      summary.dataset.roleTint = roleTint(graph, persona.persona.id);
      const about = personaDescription(persona.persona);
      summary.append(element('strong', persona.persona.name));
      if (about) summary.append(element('p', about));
      summary.append(element('p', reachSummary(persona), 'muted'));
      const facts = element('details', undefined, 'persona-conditions');
      facts.append(
        element('summary', '判定條件'),
        element(
          'p',
          persona.persona.facts.map(factLabel).join('、') || '（沒有條件）',
          'persona-facts-line',
        ),
      );
      summary.append(facts);
      list.append(summary);
      for (const group of flowGroups(index, persona)) {
        // The list is the role's flow, step by step; screens it does not reach are left out.
        if (group.reach === 'UNREACHED' || group.reach === 'EXCLUDED') continue;
        const ids = group.screens.filter(shown);
        if (!ids.length) continue;
        const section = element('div', undefined, 'persona-group');
        section.dataset.personaGroup = group.key;
        const title = element('h3', `${group.title} · ${ids.length}`);
        section.append(title);
        for (const id of ids) section.append(row(id, persona));
        list.append(section);
      }
      if (!list.querySelector('.screen-row'))
        list.append(element('p', '沒有符合的畫面', 'empty-list'));
      return;
    }
    // With roles, each role heads its own part of the list (ADR 0188).
    const roles = rolePartition(index);
    // A role's heading: its colour as a small square, its name, and how many of its screens are listed.
    const roleHeading = (key: string, label: string, count: number) => {
      const heading = element('div', undefined, 'role-heading');
      heading.dataset.roleTint = roleTint(graph, key);
      const swatch = element('span', undefined, 'role-swatch');
      swatch.setAttribute('aria-hidden', 'true');
      heading.append(
        swatch,
        element('span', label, 'role-heading-name'),
        element('span', `${count} 個畫面`, 'role-heading-count'),
      );
      return heading;
    };
    if (roles) {
      for (const key of roles.keys) {
        // In the role's order of steps, then by name.
        const depth = personaViews.find((v) => v.persona.id === key)?.depth,
          step = (id: string) => depth?.get(id) ?? Number.MAX_SAFE_INTEGER,
          ids = orderedScreens
            .filter((s) => roles.of.get(s.id) === key && shown(s.id))
            .sort((a, b) => step(a.id) - step(b.id));
        if (!ids.length) continue;
        const group = element('section', undefined, 'role-group');
        group.append(roleHeading(key, roles.label(key), ids.length));
        for (const screen of ids) group.append(row(screen.id, undefined, key));
        list.append(group);
      }
      if (!list.childElementCount) list.append(element('p', '沒有符合的畫面', 'empty-list'));
      return;
    }
    for (const screen of orderedScreens) if (shown(screen.id)) list.append(row(screen.id));
    if (!list.childElementCount) list.append(element('p', '沒有符合的畫面', 'empty-list'));
  };

  // The screen list is the review queue: it stays beside an open screen and folds into a rail only when asked (ADR 0189).
  let listCollapsed = false;
  const syncList = () => {
    shell.dataset.sidebar = listCollapsed ? 'collapsed' : 'expanded';
    sidebarBody.inert = listCollapsed;
    expandList.setAttribute('aria-expanded', 'false');
    collapseList.setAttribute('aria-expanded', 'true');
  };
  const setList = (
    collapsed: boolean,
    focus: HTMLElement = collapsed ? expandList : collapseList,
  ) => {
    listCollapsed = collapsed;
    syncList();
    focus.focus();
  };
  expandList.onclick = () => setList(false);
  railSearch.onclick = () => setList(false, search);
  collapseList.onclick = () => setList(true);
  nextButton.onclick = () => nextUndecided();
  railNext.onclick = () => nextUndecided();
  let detailsCollapsed = false;
  const syncDetails = () => {
    shell.dataset.details =
      page !== 'screens' || !current ? 'hidden' : detailsCollapsed ? 'collapsed' : 'open';
    panelBody.inert = shell.dataset.details !== 'open';
    collapseDetails.inert = shell.dataset.details !== 'open';
    expandDetails.setAttribute('aria-expanded', 'false');
    collapseDetails.setAttribute('aria-expanded', 'true');
  };
  const setDetails = (collapsed: boolean) => {
    detailsCollapsed = collapsed;
    syncDetails();
    (collapsed ? expandDetails : collapseDetails).focus();
  };
  expandDetails.onclick = () => setDetails(false);
  collapseDetails.onclick = () => setDetails(true);
  const renderPanel = () => {
    if (page !== 'screens' || !current) {
      panelBody.replaceChildren();
      railDecide.replaceChildren();
      return;
    }
    // Folded, the panel still decides: K／X／U as three buttons, and a warning when the screen has a conflict.
    const id = current;
    railDecide.replaceChildren(
      decisionSwitch('這個畫面', screenDecision(reviewState, id), (v) => decide.screen(id, v), {
        compact: true,
        rail: true,
        screen: id,
      }),
    );
    if (conflicts(graph, reviewState).some((c) => c.screenId === id || c.targetScreenId === id)) {
      const warn = icon('warning');
      warn.classList.add('rail-conflict');
      warn.setAttribute('role', 'img');
      warn.setAttribute('aria-label', '有衝突');
      railDecide.append(warn);
    }
    const shown = panel.querySelector<HTMLDetailsElement>(
      `[data-screen-panel="${CSS.escape(current)}"] .panel-buttons`,
    );
    if (shown) buttonsOpen = shown.open || (buttonsOpen && !!highlightComponent);
    const fieldsShown = panel.querySelector<HTMLDetailsElement>(
      `[data-screen-panel="${CSS.escape(current)}"] .panel-fields`,
    );
    if (fieldsShown) fieldsOpen = fieldsShown.open;
    const feature = featureByScreen.get(current);
    screenPanel(panelBody, index, reviewState, current, {
      inherited: screenInherited(graph, reviewState, current)
        ? { decision: screenState(current), feature: feature?.label || '' }
        : undefined,
      setScreen: decide.screen,
      setComponent: decide.component,
      setNote: note.screen,
      commitNote: note.commit,
      notesOpen,
      fieldsOpen,
      onFieldsToggle: (open) => {
        fieldsOpen = open;
      },
      api: (id) => showApi(id),
      tab: panelTab,
      onTab: (tab) => {
        panelTab = tab;
      },
      buttonsOpen,
      onButtonsToggle: (open) => {
        buttonsOpen = open;
      },
      highlight: highlightComponent,
      positions: (() => {
        const found = previewPositions(current);
        return found.size ? found : undefined;
      })(),
      hover: (id) => pointAt(id),
      locate: (id) => locate(id),
    });
    // Whose screen this is and at which step of that role's flow, at the top of the panel.
    // The row ends with the panel's fold button, with or without a role.
    const roles = rolePartition(index),
      roleKey = roles?.of.get(current),
      tag = element('div', undefined, 'panel-role');
    if (roles && roleKey) {
      const chip = element('span', roles.label(roleKey), 'panel-role-chip'),
        view = personaViews.find((v) => v.persona.id === roleKey),
        step = view?.depth.get(current);
      chip.dataset.roleTint = roleTint(graph, roleKey);
      tag.append(chip);
      if (step !== undefined) tag.append(element('span', `第 ${step} 步`, 'panel-step'));
      if (view?.reach.get(current) === 'POSSIBLE')
        tag.append(element('span', '可能走到', 'panel-maybe'));
    }
    tag.append(element('span', undefined, 'panel-role-spacer'), collapseDetails);
    panelBody.querySelector('.panel-header')?.prepend(tag);
    const persona = activePersona();
    if (persona) {
      const reach = persona.reach.get(current)!,
        note = element(
          'p',
          `角色「${persona.persona.name}」：${reachText(persona, current)}`,
          'persona-status',
        );
      note.dataset.personaStatus = reach;
      panelBody.querySelector('.panel-header')?.append(note);
    }
    if (highlightComponent) {
      const row = panel.querySelector<HTMLElement>(
          `[data-component-row="${CSS.escape(highlightComponent)}"]`,
        ),
        tab = row?.closest<HTMLElement>('[data-tab-panel]')?.dataset.tabPanel as
          PanelTab | undefined;
      if (tab && tab !== panelTab) {
        panelTab = tab;
        showPanelTab(panel, tab);
      }
      requestAnimationFrame(() => row?.scrollIntoView({ block: 'nearest' }));
    }
  };

  // ---- main area: the canvas (zooming into the open screen) or the API page
  let simulation: ReturnType<typeof attachSimulation> | undefined,
    view: CanvasView | undefined,
    stage: (Stage & { id: string }) | undefined,
    frame: HTMLIFrameElement | undefined,
    viewer: HTMLElement | undefined,
    stageControls: HTMLElement[] = [];
  /** Puts the states and the demo-content switch where they are seen: above the preview, or in the full-window bar. */
  const placeControls = () => {
    const slot = presenting
      ? viewer?.querySelector('.present-controls')
      : stage?.top.querySelector('.stage-controls');
    slot?.append(...stageControls);
  };
  const thumbnail = (id: string) => {
    const value = payload.preview.screens?.find((s) => s.graphScreenId === id)?.thumbnail;
    return value?.startsWith('data:image/') ? value : undefined;
  };
  /** With a persona chosen, the map keeps only the screens on its flow unless the person asks for the rest.
   * The list's search and status filter belong to the review page; they do not narrow the overview map. */
  // The free map shows every screen in its role or URL areas; a role's own flow lives on 依角色步驟 (ADR 0189).
  // Hand-placed cards are kept per layout: the role areas or the URL areas.
  const canvasLayoutKey = () => (rolePartition(index) ? 'roles' : 'areas');
  const canvasState = () => ({
    query: '',
    visible: undefined,
    screenStatus: (id: string) => screenState(id),
    persona: undefined,
    arranged: reviewState.canvasLayouts?.[canvasLayoutKey()] || {},
    conflict: (id: string) => {
      const issue = conflicts(graph, reviewState).find((c) => c.screenId === id);
      if (!issue) return undefined;
      const label = componentLabelsForScreen(index, id).get(issue.componentId);
      return `${label ? `「${label}」` : '保留的按鈕'}會前往已標記移除的「${index.nodes.get(issue.targetScreenId)?.name || '畫面'}」。`;
    },
  });
  const nodesFor = (doc: Document, id: string, component: string) => {
    const nodes = new Set<HTMLElement>(
      doc.querySelectorAll<HTMLElement>(`[data-st-component-id="${CSS.escape(component)}"]`),
    );
    for (const record of payload.preview.elements || [])
      if (record.graphScreenId === id && record.graphComponentId === component)
        try {
          const node = doc.querySelector<HTMLElement>(previewSelector(record.path));
          if (node) nodes.add(node);
        } catch {}
    return [...nodes];
  };
  /** Top-left of each button in the captured preview; buttons that were not visible there have no entry. */
  const previewPositions = (id: string) => {
    const result = new Map<string, { x: number; y: number }>();
    for (const record of payload.preview.elements || []) {
      if (
        record.graphScreenId !== id ||
        !record.graphComponentId ||
        !record.bounds ||
        record.bounds.width <= 0 ||
        record.bounds.height <= 0
      )
        continue;
      const old = result.get(record.graphComponentId),
        { x, y } = record.bounds;
      if (!old || y < old.y || (y === old.y && x < old.x))
        result.set(record.graphComponentId, { x, y });
    }
    return result;
  };
  /** A dashed frame drawn over the button, so the page's own styles and decision outlines stay untouched. */
  const pointAt = (component: string | undefined) => {
    stage?.light(component);
    const doc = frame?.contentDocument;
    if (!doc || !current) return;
    doc.querySelectorAll('[data-st-viewer-pointer]').forEach((node) => node.remove());
    if (!component) return;
    for (const node of nodesFor(doc, current, component)) {
      const rect = node.getBoundingClientRect();
      if (!rect.width || !rect.height) continue;
      const box = doc.createElement('div');
      box.dataset.stViewerPointer = 'true';
      box.style.cssText = `position:absolute;left:${rect.left + doc.defaultView!.scrollX - 4}px;top:${rect.top + doc.defaultView!.scrollY - 4}px;width:${rect.width + 8}px;height:${rect.height + 8}px;border:3px dashed #eab308;border-radius:6px;pointer-events:none;z-index:2147483646;box-sizing:border-box;`;
      doc.body.append(box);
    }
  };
  const markRow = (component: string) => {
    panel
      .querySelectorAll('.button-row.is-highlighted')
      .forEach((row) => row.classList.remove('is-highlighted'));
    const row = panel.querySelector<HTMLElement>(`[data-component-row="${CSS.escape(component)}"]`);
    if (!row) return;
    row.classList.add('is-highlighted');
    // A field's row is on the fields tab: show that tab first.
    const tab = row.closest<HTMLElement>('[data-tab-panel]')?.dataset.tabPanel as
      PanelTab | undefined;
    if (tab && tab !== panelTab) {
      panelTab = tab;
      showPanelTab(panel, tab);
    }
    for (let parent = row.parentElement; parent && parent !== panel; parent = parent.parentElement)
      if (parent instanceof HTMLDetailsElement) parent.open = true;
    buttonsOpen = true;
    row.scrollIntoView({ block: 'nearest' });
  };
  /** From the list: keep the button highlighted in the preview and bring it into view. */
  const locate = (component: string) => {
    highlightComponent = component;
    markRow(component);
    const doc = frame?.contentDocument;
    if (!doc || !current) return;
    decorate(doc, current);
    const node = doc.querySelector<HTMLElement>('[data-spotlight]');
    if (node)
      revealInPreview(node, frame!, viewer?.querySelector('.prototype-scroll') ?? null, 'smooth');
  };
  /** From the preview: show which list row a clicked button is. */
  const selectFromPreview = (doc: Document, id: string) => {
    const owners = new Map<Element, string>();
    for (const record of payload.preview.elements || []) {
      if (record.graphScreenId !== id || !record.graphComponentId) continue;
      try {
        const node = doc.querySelector(previewSelector(record.path));
        if (node) owners.set(node, record.graphComponentId);
      } catch {
        /* an unreadable path maps nothing */
      }
    }
    const ownerOf = (target: EventTarget | null) => {
      for (let node = target as Element | null; node; node = node.parentElement) {
        const component = owners.get(node);
        if (component) return component;
      }
      return undefined;
    };
    doc.addEventListener(
      'click',
      (event) => {
        const component = ownerOf(event.target);
        if (component) {
          highlightComponent = component;
          markRow(component);
          decorate(doc, id);
        }
      },
      true,
    );
    // Pointing at a button in the preview marks the flow cards it leads to.
    doc.addEventListener('mouseover', (event) => {
      if (current === id) stage?.light(ownerOf(event.target));
    });
    doc.documentElement.addEventListener('mouseleave', () => {
      if (current === id) stage?.light(undefined);
    });
  };
  // ---- how far the preview can be trusted (ADR 0157): demo data and content shown only under conditions
  let showTrust = false;
  const PAGE_STATES: [string, string][] = [
    ['', '有資料'],
    ['loading', '載入中'],
    ['error', '發生錯誤'],
    ['empty', '沒有資料'],
  ];
  const TRUST_STYLE = `[data-st-viewer-trust~="demo"]:not([data-review-status]):not([data-spotlight]){outline:2px dashed #2563eb!important;outline-offset:1px}
[data-st-viewer-trust~="conditional"]:not([data-review-status]):not([data-spotlight]){outline:2px dashed #d97706!important;outline-offset:3px}
[data-st-viewer-trust~="demo"][data-st-viewer-trust~="conditional"]:not([data-review-status]):not([data-spotlight]){outline-style:dotted!important}
.st-dynamic-placeholder{outline:2px solid #64748b!important}`;
  /** Marks, inside the preview, what is demonstration data and what only shows under some condition. */
  const applyTrust = (doc: Document, id: string) => {
    doc
      .querySelectorAll('[data-st-viewer-trust]')
      .forEach((n) => n.removeAttribute('data-st-viewer-trust'));
    doc.getElementById('st-viewer-trust-style')?.remove();
    if (!showTrust) return;
    const style = doc.createElement('style');
    style.id = 'st-viewer-trust-style';
    style.textContent = TRUST_STYLE;
    (doc.head || doc.documentElement).append(style);
    const mark = (node: Element | null, token: 'demo' | 'conditional') => {
      if (!node) return;
      const tokens = new Set(
        (node.getAttribute('data-st-viewer-trust') || '').split(' ').filter(Boolean),
      );
      tokens.add(token);
      node.setAttribute('data-st-viewer-trust', [...tokens].sort().join(' '));
    };
    // Demo data: rows and values the preview filled in, and every field that prints data.
    doc
      .querySelectorAll(
        '[data-st-demo-row],[data-st-demo-text],[data-st-demo-parts],[data-st-demo-key]',
      )
      .forEach((node) => mark(node, 'demo'));
    doc.querySelectorAll('[data-st-conditional]').forEach((node) => mark(node, 'conditional'));
    for (const record of payload.preview.elements || []) {
      if (record.graphScreenId !== id) continue;
      const kind = record.graphComponentId
          ? index.nodes.get(record.graphComponentId)?.attributes.kind
          : undefined,
        conditional = !!(record as { conditions?: unknown[] }).conditions?.length;
      if (kind !== 'DISPLAY_FIELD' && !conditional) continue;
      let node: Element | null = null;
      try {
        node = doc.querySelector(previewSelector(record.path));
      } catch {
        continue;
      }
      if (kind === 'DISPLAY_FIELD') mark(node, 'demo');
      if (conditional) mark(node, 'conditional');
    }
  };
  /** Decision outlines and badges inside the preview, reapplied in place whenever decisions change. */
  const decorate = (doc: Document, id: string) => {
    doc.querySelectorAll('[data-review-badge]').forEach((node) => node.remove());
    doc.querySelectorAll<HTMLElement>('[data-review-status],[data-spotlight]').forEach((node) => {
      node.style.outline = node.dataset.originalOutline || '';
      delete node.dataset.reviewStatus;
      delete node.dataset.spotlight;
    });
    for (const record of payload.preview.elements || []) {
      if (record.graphScreenId !== id || !record.graphComponentId) continue;
      const decided = componentDecision(reviewState, id, record.graphComponentId) !== 'UNDECIDED',
        spotlight = record.graphComponentId === highlightComponent;
      if (!decided && !spotlight) continue;
      let node: HTMLElement | null = null;
      try {
        node = doc.querySelector<HTMLElement>(previewSelector(record.path));
      } catch {
        continue;
      }
      if (!node) continue;
      if (node.dataset.originalOutline === undefined)
        node.dataset.originalOutline = node.style.outline;
      if (spotlight) {
        node.style.outline = '3px solid #eab308';
        node.dataset.spotlight = 'true';
      }
      if (!decided) continue;
      const effective = effectiveComponent(reviewState, id, record.graphComponentId, graph),
        color = effective === 'KEEP' ? '#13795b' : '#b42318';
      node.dataset.reviewStatus = effective;
      if (!spotlight) node.style.outline = `3px solid ${color}`;
      const badge = doc.createElement('span');
      badge.dataset.reviewBadge = record.graphComponentId;
      badge.textContent = decisionLabel(effective);
      badge.style.cssText = `display:inline-block;background:${color};color:white;font:600 11px system-ui;padding:2px 5px;border-radius:4px;pointer-events:none;`;
      placeBadge(node, badge);
    }
    applyTrust(doc, id);
  };
  // Building a preview inlines its images and takes long enough to stall the zoom, so it is prepared as soon as
  // the person points at a screen; decisions are applied on load, so a prepared document never goes stale.
  const prepared = new Map<string, string>();
  let preparing: string | undefined;
  const previewHtml = (id: string) => {
    let html = prepared.get(id);
    if (html === undefined) html = previewDocument(payload, id);
    prepared.delete(id);
    prepared.set(id, html);
    if (prepared.size > 4) prepared.delete(prepared.keys().next().value!);
    return html;
  };
  const prepare = (id: string | undefined) => {
    if (!id || prepared.has(id) || preparing === id || !index.nodes.has(id)) return;
    preparing = id;
    setTimeout(() => {
      if (preparing === id) {
        preparing = undefined;
        previewHtml(id);
      }
    }, 0);
  };
  const renderFocus = (id: string, host: HTMLElement, top: HTMLElement) =>
    new Promise<void>((shown) => {
      const preview = element('section', undefined, 'preview'),
        trust = element('button', undefined, 'trust-toggle');
      trust.type = 'button';
      trust.dataset.trustToggle = 'true';
      trust.append(icon('dashedSquare'), element('span', '標示示範內容'));
      trust.title = '框出示範資料（藍色虛線）與依條件才出現的內容（橘色虛線）';
      const syncTrust = () => {
        trust.setAttribute('aria-pressed', String(showTrust));
      };
      // Loading, error and empty content stays hidden until asked for, one state at a time (ADR 0162).
      const pageStates = element('div', undefined, 'segmented page-state-switch');
      pageStates.dataset.pageStateSwitch = 'true';
      pageStates.setAttribute('role', 'group');
      pageStates.setAttribute('aria-label', '畫面狀態');
      pageStates.title =
        '依程式中的條件名稱（loading、error、清單長度為 0 等）判斷，可能不完全準確';
      pageStates.hidden = true;
      // States of one JSP page are separate screens (ADR 0183); the switch moves between them (ADR 0185).
      const screenStates = element('div', undefined, 'segmented page-state-switch');
      screenStates.dataset.screenStateSwitch = 'true';
      screenStates.setAttribute('role', 'group');
      screenStates.setAttribute('aria-label', '流程狀態');
      screenStates.title = '依原始碼中的狀態條件與送出按鈕推論；每個狀態是獨立的畫面';
      const stateBase = index.nodes.get(id)?.attributes.stateVariantOf || id,
        family = [...index.nodes.values()]
          .filter(
            (n) =>
              n.type === 'SCREEN' &&
              n.attributes.stateVariant &&
              (n.id === stateBase || n.attributes.stateVariantOf === stateBase),
          )
          .sort(
            (a, b) =>
              Number(a.attributes.jspStateOrder ?? 99) - Number(b.attributes.jspStateOrder ?? 99),
          );
      // Always shown: a screen without states reads as its one state, 「預設」.
      if (family.length < 2) {
        const only = index.nodes.get(id)?.attributes,
          button = element('button', only?.jspStateLabel || only?.stateVariant || '預設');
        button.type = 'button';
        button.setAttribute('aria-pressed', 'true');
        screenStates.append(button);
      } else
        for (const state of family) {
          const button = element(
            'button',
            state.attributes.jspStateLabel || state.attributes.stateVariant,
          );
          button.type = 'button';
          button.setAttribute('aria-pressed', String(state.id === id));
          if (state.id !== id) button.onclick = () => openScreen(state.id, { simulated: true });
          screenStates.append(button);
        }
      const fillPageStates = (doc: Document) => {
        const present = new Set(
          [...doc.querySelectorAll('[data-st-state]')].map((n) => n.getAttribute('data-st-state')),
        );
        const states = PAGE_STATES.filter(([value]) => !value || present.has(value));
        pageStates.replaceChildren();
        pageStates.hidden = states.length < 2;
        const show = (value: string) => {
          if (value) doc.documentElement.setAttribute('data-st-show-state', value);
          else doc.documentElement.removeAttribute('data-st-show-state');
          for (const button of pageStates.querySelectorAll('button'))
            button.setAttribute('aria-pressed', String(button.dataset.pageState === value));
        };
        for (const [value, label] of states) {
          const button = element('button', label);
          button.type = 'button';
          button.dataset.pageState = value;
          button.onclick = () => show(value);
          pageStates.append(button);
        }
        show('');
      };
      // The page as one role sees it (ADR 0195); offered only when the application names roles.
      const roleSwitch = element('select', undefined, 'preview-role');
      roleSwitch.dataset.previewRole = 'true';
      roleSwitch.setAttribute('aria-label', '以哪個角色檢視');
      roleSwitch.title = '依 Spring Security 設定與頁面的角色條件，只顯示這個角色看得到的內容';
      roleSwitch.hidden = !accessRoles.size;
      for (const [value, label] of [['', '全部角色'] as [string, string], ...accessRoles]) {
        const option = element('option', label);
        option.value = value;
        roleSwitch.append(option);
      }
      roleSwitch.value = previewRole;
      const showRole = (doc: Document) => {
        // Whoever sees the sign-in page has not signed in, so it shows no menu of theirs (ADR 0196).
        const signsIn = index.nodes.get(id)?.attributes.autoRedirect === 'LOGIN_PAGE';
        applyRole(doc, signsIn ? VISITOR : previewRole || undefined);
        if (previewRole && !roleOpens(payload, id, previewRole))
          viewer
            ?.querySelector('.prototype-status')
            ?.prepend(element('span', `「${accessRoles.get(previewRole)}」沒有權限開啟這個畫面。`));
      };
      roleSwitch.onchange = () => {
        previewRole = roleSwitch.value;
        const doc = frame?.contentDocument;
        if (doc && current) showRole(doc);
      };
      syncTrust();
      trust.onclick = () => {
        showTrust = !showTrust;
        syncTrust();
        const doc = frame?.contentDocument;
        if (doc && current) applyTrust(doc, current);
      };
      frame = element('iframe');
      simulation = undefined;
      const own = frame,
        revival = pendingRevival;
      pendingRevival = undefined;
      preview.setAttribute('aria-busy', 'true');
      own.setAttribute('sandbox', 'allow-same-origin');
      own.title = index.nodes.get(id)!.name;
      own.onload = () => {
        const doc = own.contentDocument;
        if (!doc || !own.getAttribute('srcdoc')) return;
        projectSimulationData(payload, id, doc);
        setJourney(payload, [...history.trail, id]);
        // Typed values follow the simulated flow; going back shows what was typed there.
        if (arrival !== 'direct')
          applyJourney(payload, id, doc, index.routes.get(id)?.[0] || '', arrival === 'history');
        const saved = arrival === 'history' ? history.current?.inputs : undefined;
        if (saved) restoreInputs(doc, saved);
        revival?.moment.place(doc);
        fillPageStates(doc);
        const nothing = searched && doc.querySelector('[data-st-state="empty"]');
        searched = false;
        if (nothing) {
          const [button] = outcomeButtons([
            {
              label:
                (nothing.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 40) || '查無資料',
              run: () =>
                pageStates.querySelector<HTMLButtonElement>('[data-page-state="empty"]')?.click(),
            },
          ]);
          button.dataset.outcome = 'empty';
          viewer?.querySelector('.prototype-status')?.append(button);
        }
        offerAlternatives(doc, viewer?.querySelector('.prototype-status'));
        showRole(doc);
        decorate(doc, id);
        selectFromPreview(doc, id);
        preview.setAttribute('aria-busy', 'false');
        shown();
        doc.addEventListener('keydown', onKey);
        simulation = attachSimulation(payload, id, own, viewer!, {
          focus: (target, notice, outcomes, searched, revival) =>
            openScreen(target, {
              notice,
              outcomes,
              searched,
              revival,
              refresh: true,
              simulated: true,
            }),
          api: (target) => showApi(target),
          thumbnail,
          html: previewHtml,
          back: () => {
            rememberInputs();
            const visit = history.move(-1, viewerScroll());
            if (visit) openScreen(visit.screenId, { push: false });
          },
        });
        if (revival) void simulation.revive(revival);
        setTimeout(() => {
          if (current === id) prepare(nextUndecidedId());
        }, 800);
        const spotlight = doc.querySelector('[data-spotlight]');
        if (spotlight)
          revealInPreview(spotlight, own, viewer?.querySelector('.prototype-scroll') ?? null);
      };
      own.srcdoc = previewHtml(id);
      preview.append(own);
      const scroll = history.current?.screenId === id ? history.current.scroll : 0;
      viewer = prototypeViewer(index, payload, id, preview, own, history, {
        presenting,
        present: () => setPresenting(!presenting),
        back: () => showCanvas(),
        focus: (target) => openScreen(target),
        move: (delta) => {
          rememberInputs();
          const visit = history.move(delta, viewerScroll());
          if (visit) openScreen(visit.screenId, { push: false });
        },
        scroll,
        top,
      });
      // The states and the demo-content switch sit above the preview, or in the full-window bar.
      stageControls = [roleSwitch, screenStates, pageStates, trust];
      host.replaceChildren(viewer);
      placeControls();
      // A simulated click that requested APIs on the way here says so on the screen it arrived at.
      const status = viewer.querySelector('.prototype-status');
      if (pendingNotice && status) status.textContent = pendingNotice;
      if (pendingOutcomes.length) status?.append(...outcomeButtons(pendingOutcomes));
      pendingNotice = undefined;
      pendingOutcomes = [];
    });
  const highlightTriggers = (triggers: string[] | undefined) => {
    const doc = frame?.contentDocument;
    if (!doc || !current) return;
    doc.querySelectorAll<HTMLElement>('[data-line-trigger]').forEach((node) => {
      node.style.outline = node.dataset.lineTrigger || '';
      delete node.dataset.lineTrigger;
    });
    for (const component of triggers || [])
      for (const node of nodesFor(doc, current, component)) {
        node.dataset.lineTrigger = node.style.outline;
        node.style.outline = '3px solid #2347c5';
        revealInPreview(node, frame!, viewer?.querySelector('.prototype-scroll') ?? null);
      }
  };
  // One free map for every persona (a role's flow lives on 依角色步驟); it is built once and kept.
  let canvasKey: string | undefined;
  const ensureCanvas = () => {
    const key = '';
    // Returning from a screen puts the same map back, where the person left it.
    if (view && canvasKey === key) {
      if (!main.contains(view.element)) main.replaceChildren(view.element);
      return view;
    }
    if (canvasKey !== undefined && canvasKey !== key) canvasTransform = undefined;
    canvasKey = key;
    view = canvas(index, payload, {
      ...canvasState(),
      transform: canvasTransform,
      onTransformChange: (state) => {
        canvasTransform = state;
      },
      onOpen: (id) => openScreen(id),
      onIntent: prepare,
      onArrange: (positions) => {
        try {
          reviewState = setCanvasLayout(reviewState, canvasLayoutKey(), positions);
          changed();
        } catch (error) {
          say(`排版未儲存：${String(error instanceof Error ? error.message : error)}`, 'error');
        }
      },
      onDecideMany: (ids, value) => {
        for (const id of ids) reviewState = setScreen(reviewState, id, value);
        changed();
      },
    });
    main.replaceChildren(view.element);
    return view;
  };
  const viewerScroll = () => viewer?.querySelector('.prototype-scroll')?.scrollTop || 0;
  // The overview offers its three layouts in one place (ADR 0189): the free map, by feature, and by role step.
  const layouts: { key: 'canvas' | 'features' | 'personas'; label: string }[] = [
    ...(personaViews.length ? [{ key: 'personas' as const, label: '依角色步驟' }] : []),
    { key: 'features', label: '依功能' },
    { key: 'canvas', label: '自由畫布' },
  ];
  const layoutButtons = layouts.map((layout) => {
    const button = element('button', layout.label);
    button.type = 'button';
    button.dataset.overviewLayout = layout.key;
    button.onclick = () => {
      setPresenting(false);
      current = undefined;
      if (layout.key === 'personas') page = 'personas';
      else {
        page = 'screens';
        listMode = layout.key === 'features' ? 'features' : 'list';
      }
      render();
    };
    layoutSwitch.append(button);
    return button;
  });
  const mountLayoutSwitch = () => {
    const on = page === 'personas' ? 'personas' : listMode === 'features' ? 'features' : 'canvas';
    for (const button of layoutButtons)
      button.setAttribute('aria-pressed', String(button.dataset.overviewLayout === on));
  };
  // Full-window preview keeps the review going: a floating bar to decide, move on and leave (ADR 0189).
  const presentBar = element('div', undefined, 'present-bar');
  presentBar.setAttribute('role', 'toolbar');
  presentBar.setAttribute('aria-label', '審查工具');
  const renderPresentBar = () => {
    if (!current) return;
    const id = current,
      counts = statistics(graph, reviewState).screens,
      next = element('button', undefined, 'present-next'),
      ways = element('span', undefined, 'present-ways');
    next.type = 'button';
    next.append(element('span', '下一個未確認'), element('kbd', 'n'));
    next.onclick = () => nextUndecided();
    // Leaving full window is on the top bar beside the screen's name; here: decide, see the ways, move on.
    const into = element('span', undefined, 'present-in'),
      out = element('span', undefined, 'present-out');
    into.append(icon('arrow'), element('span', `進來 ${stage?.counts.in ?? 0}`));
    out.append(element('span', `出去 ${stage?.counts.out ?? 0}`), icon('arrow'));
    ways.append(into, out);
    const divider = () => {
      const line = element('span', undefined, 'present-divider');
      line.setAttribute('aria-hidden', 'true');
      return line;
    };
    const parts: HTMLElement[] = [
      decisionSwitch('這個畫面', screenDecision(reviewState, id), (v) => decide.screen(id, v), {
        screen: id,
        keys: true,
      }),
      divider(),
      ways,
    ];
    if (conflicts(graph, reviewState).some((c) => c.screenId === id || c.targetScreenId === id)) {
      const warn = element('span', undefined, 'present-conflict');
      warn.append(icon('warning'), element('span', '衝突'));
      parts.push(warn);
    }
    const count = element(
      'span',
      `${counts.KEEP + counts.REMOVE} / ${index.screens.length}`,
      'present-count',
    );
    count.title = '已確認的畫面';
    parts.push(divider(), next, count);
    presentBar.replaceChildren(...parts);
  };

  const render = () => {
    shell.dataset.page = page;
    const zoomed = page === 'screens' && !!current;
    // The top bar shows the layouts on an overview and the review's progress, file and delivery on the review.
    header.dataset.view =
      page === 'api' || page === 'schema' ? 'api' : zoomed ? 'review' : 'overview';
    shell.dataset.review = String(zoomed);
    if (!zoomed) detailsCollapsed = false;
    syncList();
    syncDetails();
    overviewTab.setAttribute(
      'aria-current',
      page === 'personas' || (page === 'screens' && !current) ? 'page' : 'false',
    );
    reviewTab.setAttribute('aria-current', page === 'screens' && current ? 'page' : 'false');
    apiTab.setAttribute('aria-current', page === 'api' ? 'page' : 'false');
    schemaTab.setAttribute('aria-current', page === 'schema' ? 'page' : 'false');
    if (page === 'personas' || (page === 'screens' && !current))
      lastOverview = page === 'personas' ? 'personas' : 'screens';
    renderProgress();
    renderSidebar();
    renderPanel();
    if (page === 'personas') {
      main.replaceChildren(
        personaPage(index, personaViews, {
          selected: personaId,
          status: screenState,
          conflicts: conflicts(graph, reviewState),
          // A screen opens as that persona; a screen its flow does not reach is shown with the rest of the map.
          onOpen: (screenId, id) => {
            personaId = id;
            openScreen(screenId);
          },
        }),
      );
      mountLayoutSwitch();
      view = undefined;
      frame = undefined;
      viewer = undefined;
      simulation = undefined;
      return;
    }
    if (page === 'schema') {
      main.replaceChildren(
        schemaPage(index, {
          selected: selectedTable,
          onSelect: (id) => {
            selectedTable = id;
          },
          links: {
            api: (id) => showEndpoint(id),
            service: (id) => showApi(id),
            screen: (id) => openScreen(id),
          },
        }),
      );
      view = undefined;
      frame = undefined;
      viewer = undefined;
      simulation = undefined;
      return;
    }
    if (page === 'api') {
      const apis = apiPage(index, reviewState, {
        selected: selectedApi,
        onSelect: (id) => {
          selectedApi = id;
        },
        onCaller: (screenId, componentId) => openScreen(screenId, { component: componentId }),
        onEndpoint: (id) => showEndpoint(id),
        onTable: (id) => showSchema(id),
        setApi: decide.api,
        setNote: note.api,
        commitNote: note.commit,
        notesOpen: apiNotesOpen,
      });
      const hint = (
        (graph.diagnostics as { code?: string; evidence?: unknown }[] | undefined) || []
      ).find((d) => d?.code === 'CONTEXT_PATH_HINT');
      if (hint) {
        const note = element(
          'p',
          `有 ${Array.isArray(hint.evidence) ? hint.evidence.length : 0} 個呼叫因為網址前綴無法確認，相關 API 可能被誤列為未被使用；請分析人員以 ./bin/screentrace config 設定 context path 後重新分析。`,
          'notice',
        );
        note.dataset.contextPathReminder = 'true';
        apis.querySelector('.api-heading')?.append(note);
      }
      main.replaceChildren(apis);
      view = undefined;
      frame = undefined;
      viewer = undefined;
      simulation = undefined;
      return;
    }
    if (listMode === 'features' && !current) {
      // Deciding on a feature draws the overview again: it stays where the person was reading.
      const scrollers = ['.feature-map', '.fo-side'],
        offsets = scrollers.map((selector) => main.querySelector(selector)?.scrollTop || 0);
      main.replaceChildren(
        featureMap(index, featureList, reviewState, {
          open: (id) => openScreen(id),
          setFeature: decide.feature,
          setNote: note.feature,
          commitNote: note.commit,
          notesOpen: featureNotesOpen,
          collapsed: featuresCollapsed,
          status: (id) => ({
            decision: screenState(id),
            inherited: screenInherited(graph, reviewState, id),
          }),
        }),
      );
      mountLayoutSwitch();
      scrollers.forEach((selector, at) => {
        const scroller = main.querySelector(selector);
        if (scroller) scroller.scrollTop = offsets[at];
      });
      view = undefined;
      frame = undefined;
      viewer = undefined;
      simulation = undefined;
      return;
    }
    // An open screen is the main body of the review: its preview between two foldable flow rails (ADR 0189).
    if (current) {
      if (!stage || stage.id !== current || !main.contains(stage.element)) {
        const id = current;
        stage = {
          id,
          ...reviewStage(index, id, {
            rails: () => rails,
            onRails: (next) => {
              rails = next;
            },
            open: (target) => openScreen(target),
            intent: prepare,
            triggers: highlightTriggers,
            status: screenState,
          }),
        };
        stage.element.append(presentBar);
        main.replaceChildren(stage.element);
        void renderFocus(id, stage.host, stage.top);
      } else {
        stage.update();
        if (frame?.contentDocument) decorate(frame.contentDocument, current);
      }
      renderPresentBar();
      return;
    }
    stage = undefined;
    const canvasView = ensureCanvas();
    canvasView.update(canvasState());
    mountLayoutSwitch();
  };

  const accessRoles = previewRoles(payload);
  let previewRole = '';
  let pendingNotice: string | undefined;
  let pendingOutcomes: OutcomeChoice[] = [],
    pendingRevival: Revival | undefined,
    searched = false;
  // How the shown screen was reached: by a simulated action, by the history buttons, or directly.
  let arrival: 'simulated' | 'history' | 'direct' = 'direct';
  const rememberInputs = () => {
    const doc = frame?.contentDocument;
    if (history.current && doc && current === history.current.screenId)
      history.current.inputs = snapshotInputs(doc);
  };
  const openScreen = (
    id: string,
    options: {
      component?: string;
      push?: boolean;
      notice?: string;
      outcomes?: OutcomeChoice[];
      /** Reached by a query form: the page's empty result can be chosen. */
      searched?: boolean;
      /** Shown as it was when it sent a request, then goes on with another answer (ADR 0197). */
      revival?: Revival;
      refresh?: boolean;
      simulated?: boolean;
    } = {},
  ) => {
    const refreshing = options.refresh && current === id;
    arrival = options.simulated ? 'simulated' : options.push === false ? 'history' : 'direct';
    if (options.push !== false) rememberInputs();
    if (arrival === 'direct') resetJourney();
    pendingNotice = options.notice;
    pendingOutcomes = options.outcomes || [];
    searched = !!options.searched;
    pendingRevival = options.revival;
    if (pendingNotice && current === id && viewer && !refreshing) {
      const status = viewer.querySelector('.prototype-status');
      if (status) status.textContent = pendingNotice;
      pendingNotice = undefined;
    }
    if (options.push !== false) {
      if (!current || page !== 'screens') history.start(id);
      else history.visit(id, viewerScroll());
    }
    if (current !== id) buttonsOpen = false;
    highlightComponent = options.component;
    if (options.component) buttonsOpen = true;
    if (current !== id) {
      frame = undefined;
      viewer = undefined;
      simulation = undefined;
    }
    // A simulated action that lands on the same screen shows it afresh.
    if (refreshing) stage = undefined;
    page = 'screens';
    current = id;
    lastReviewed = id;
    render();
  };
  // Presenting lays the preview over the whole window, top bar and side panels included; the layout underneath stays.
  let presenting = false;
  const setPresenting = (on: boolean) => {
    presenting = on && page === 'screens' && !!current;
    document.body.dataset.presenting = String(presenting);
    placeControls();
    viewer
      ?.querySelector<HTMLButtonElement>('.prototype-present')
      ?.setAttribute('aria-pressed', String(presenting));
  };
  // Leaving a screen goes back to the overview layout it was opened from.
  const showCanvas = () => {
    setPresenting(false);
    // A screen opened as a role shows that role's steps in the list; going back to the overview ends that.
    personaId = undefined;
    page = lastOverview;
    current = undefined;
    highlightComponent = undefined;
    frame = undefined;
    viewer = undefined;
    simulation = undefined;
    render();
  };
  const showApi = (id?: string) => {
    setPresenting(false);
    page = 'api';
    selectedApi = id;
    current = undefined;
    render();
  };
  /** An API or a job on the API page; a screen's own URL at the button that calls it, or the screen it shows. */
  const showEndpoint = (id: string) => {
    const node = index.nodes.get(id);
    if (node?.type !== 'ENDPOINT' || apiEndpoints(index).some((n) => n.id === id)) {
      showApi(id);
      return;
    }
    const caller = callSources(graph).get(id)?.[0];
    if (caller) {
      openScreen(caller.screenId, { component: caller.componentId });
      return;
    }
    const handlers = (graph.relationships || [])
        .filter((e) => e.type === 'HANDLED_BY' && e.from === id)
        .map((e) => e.to),
      shown = (graph.relationships || []).find(
        (e) =>
          (handlers.includes(e.from) || e.from === id) &&
          ['RENDERS', 'FORWARDS_TO'].includes(e.type) &&
          index.nodes.get(e.to)?.type === 'SCREEN',
      );
    if (shown) openScreen(shown.to);
    else showApi(id);
  };
  const showSchema = (id?: string) => {
    setPresenting(false);
    page = 'schema';
    if (id) selectedTable = id;
    current = undefined;
    render();
  };
  // The overview returns to the layout last shown; the review returns to the screen last open, or the next undecided one.
  overviewTab.onclick = () => {
    if (page === 'personas' || (page === 'screens' && !current)) return;
    setPresenting(false);
    personaId = undefined;
    page = lastOverview;
    current = undefined;
    highlightComponent = undefined;
    render();
  };
  reviewTab.onclick = () => {
    if (page === 'screens' && current) return;
    const id = lastReviewed || nextUndecidedId() || orderedScreens[0]?.id;
    if (id) openScreen(id);
  };
  apiTab.onclick = () => showApi();
  schemaTab.onclick = () => showSchema();
  let searchTimer: ReturnType<typeof setTimeout> | undefined;
  const applySearch = () => renderSidebar();
  search.oninput = () => {
    clearSearch.hidden = !search.value;
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => {
      query = search.value.trim();
      applySearch();
    }, 150);
  };
  clearSearch.onclick = (event) => {
    // Inside the search label: keep the click from also focusing the field through the label.
    event.preventDefault();
    search.value = '';
    clearSearch.hidden = true;
    query = '';
    applySearch();
    search.focus();
  };

  // ---- md download / open
  const save = (content: BlobPart, type: string, name: string) => {
    const url = URL.createObjectURL(new Blob([content], { type })),
      link = element('a');
    link.href = url;
    link.download = name;
    link.hidden = true;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  const noteExport = () => {
    exportedEdits = edits;
    lastExport = new Date();
    try {
      storage?.setItem(
        exportKey,
        JSON.stringify({ at: lastExport.toISOString(), marks: marksHash(reviewState) }),
      );
    } catch {
      /* the time is only a convenience */
    }
    renderFile();
  };
  // The delivery is a folder in one ZIP: every browser can save it, and nothing old stays in it (ADR 0205).
  download.onclick = async () => {
    download.disabled = true;
    try {
      const now = new Date(),
        folder = `screentrace-${payload.graph.application.name.replace(/[^\p{L}\p{N}._-]+/gu, '-').slice(0, 60)}`,
        files = await deliveryFiles(mdPayload, reviewState, { generatedAt: now.toISOString() });
      save(
        zip(
          files.map((f) => ({ path: `${folder}/${f.path}`, text: f.text })),
          now,
        ),
        'application/zip',
        `${folder}.zip`,
      );
      noteExport();
      say(`已下載 ZIP（${files.length} 個檔案）`);
    } catch (error) {
      say(`下載失敗：${String(error)}`, 'error');
    } finally {
      download.disabled = false;
    }
  };
  const saveProgress = async () => {
    try {
      const md = await generateMarkdown(mdPayload, reviewState);
      save(md, 'text/markdown;charset=utf-8', 'screentrace-review.md');
      noteExport();
      say(markdownSizeWarning(md) ? 'md 超過 5 MB，仍完整下載' : '已下載 md');
    } catch (error) {
      say(`下載失敗：${String(error)}`, 'error');
    }
  };
  openMd.onclick = () => {
    saveMenu.open = false;
    void openProgress();
  };
  fileInput.onchange = async () => {
    const file = fileInput.files?.[0];
    if (!file) return;
    try {
      if (file.size > 64 * 1024 * 1024) throw Error('檔案超過 64 MiB 安全上限');
      applyImported(await importMarkdown(await file.text(), mdPayload));
      scheduleWrite();
      say('已開啟 md');
      render();
    } catch (error) {
      say(`開啟失敗：${String(error)}`, 'error');
    } finally {
      fileInput.value = '';
    }
  };

  // ---- keyboard
  const nextUndecidedId = () => {
    const ids = orderedScreens.map((s) => s.id),
      start = current ? ids.indexOf(current) : -1;
    for (let step = 1; step <= ids.length; step++) {
      const id = ids[(start + step + ids.length) % ids.length];
      if (screenState(id) === 'UNDECIDED') return id;
    }
    return undefined;
  };
  const nextUndecided = () => {
    const id = nextUndecidedId();
    if (id) openScreen(id);
    else say('全部畫面都已確認');
  };
  const onKey = (event: KeyboardEvent) => {
    const target = event.target as Element | null,
      editable = target?.closest?.('input,textarea,select,[contenteditable="true"]');
    if (
      event.altKey &&
      ['ArrowLeft', 'ArrowRight'].includes(event.key) &&
      page === 'screens' &&
      current
    ) {
      event.preventDefault();
      rememberInputs();
      const visit = history.move(event.key === 'ArrowLeft' ? -1 : 1, viewerScroll());
      if (visit) openScreen(visit.screenId, { push: false });
      return;
    }
    if (event.altKey || event.ctrlKey || event.metaKey) return;
    if (event.key === 'Escape' && editable) {
      (target as HTMLElement).blur();
      return;
    }
    if (event.key === 'Escape') {
      if (simulation?.closeDialog()) return;
      if (presenting) {
        event.preventDefault();
        setPresenting(false);
        return;
      }
      if (page === 'screens' && current) {
        event.preventDefault();
        showCanvas();
      }
      return;
    }
    if (editable) return;
    const key = event.key.toLowerCase();
    if (key === '/') {
      event.preventDefault();
      // The search is on the review page's list: open the review first when elsewhere.
      if (page !== 'screens' || !current) {
        const id = lastReviewed || nextUndecidedId() || orderedScreens[0]?.id;
        if (id) openScreen(id);
      }
      if (listCollapsed) {
        listCollapsed = false;
        syncList();
      }
      search.focus();
      return;
    }
    if (key === 'n' && page === 'screens') {
      event.preventDefault();
      nextUndecided();
      return;
    }
    if (key === 'f' && page === 'screens' && current) {
      event.preventDefault();
      setPresenting(!presenting);
      return;
    }
    const value = ({ k: 'KEEP', x: 'REMOVE', u: 'UNDECIDED' } as Record<string, Decision>)[key];
    if (!value || page !== 'screens' || !current) return;
    event.preventDefault();
    const row = (document.activeElement as Element | null)?.closest?.(
      '[data-component-row]',
    ) as HTMLElement | null;
    // Fields are read-only in the panel: the key decides the screen instead.
    if (row && !row.dataset.field) decide.component(current, row.dataset.componentRow!, value);
    else decide.screen(current, value);
  };
  document.addEventListener('keydown', onKey);
  list.addEventListener('pointerover', (event) =>
    prepare(
      (event.target as Element).closest<HTMLElement>('[data-screen-list]')?.dataset.screenList,
    ),
  );
  setTimeout(() => prepare(nextUndecidedId()), 1000);

  if (!storage) say('⚠ 無法暫存在瀏覽器，請在進度檔選單用「下載單一 md」保存', 'error');
  renderFile();
  if (fileState === 'none') {
    const startEdits = edits;
    lookingUp = true;
    Promise.all([loadFile(fileKey).catch(() => undefined), loadFolder().catch(() => undefined)])
      .then(async ([remembered, folder]) => {
        if (folder && !defaultFolder) {
          defaultFolder = folder;
          if (!fileHandle) renderFile();
        }
        let handle = remembered;
        // No file remembered for this report: an md already in the default folder is its progress file.
        if (
          !handle &&
          folder &&
          (await folder.queryPermission({ mode: 'readwrite' })) === 'granted'
        ) {
          // An empty md holds no progress: it is reused when the first mark is saved.
          const found = await existingFile(folder, folderName);
          if (found && (await found.getFile()).size > 0) handle = found;
        }
        // Decided: a missing file found below may fall back to the default folder at once.
        lookingUp = false;
        if (!handle || fileHandle) return;
        fileHandle = handle;
        fileState = 'pending';
        renderFile();
        if (
          edits === startEdits &&
          (await handle.queryPermission({ mode: 'readwrite' })) === 'granted'
        )
          await resume(startEdits);
        else askPending();
      })
      .catch(() => {
        /* no remembered file */
      })
      .finally(() => {
        lookingUp = false;
        // Marked while looking: the default folder can be used now that nothing was found.
        // (Without one, the menu already opened for that mark.)
        if (fileState === 'none' && edits !== startEdits && defaultFolder && !folderTried)
          maybePrompt();
      });
  }
  render();
  root.replaceChildren(shell);
  root.dataset.ready = 'true';
} catch (error) {
  root.replaceChildren(element('p', String(error)));
  root.dataset.error = 'true';
}
