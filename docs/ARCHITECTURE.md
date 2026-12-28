# ScreenTrace Technical Architecture

R3 WP18 controller flows: `SpringControllerReturns` in `screentrace-adapter-spring` classifies annotation-handler returns with JavaParser, retaining each return line, class/method, original expression and enclosing branch conditions. Literal views use `RENDERS`; application-relative `redirect:`/`forward:` and constant RedirectView targets resolve through existing endpoints into `FORWARDS_TO`. A constant redirect prefix plus an unknown whole path segment becomes an `INFERRED` template, never a concrete runtime value. `SpringControllerFlow` projects only proven navigation/form `TRIGGERS → HANDLED_BY → RENDERS/FORWARDS_TO` chains into `NAVIGATES_TO`; AJAX responses do not imply page navigation. All endpoint candidates and return branches remain visible, including validation self returns. Mutable/aliased ModelAndView values, unsupported targets and unknown methods remain unresolved; redirect recursion has a cycle guard and depth 10. No graph schema change. Details: [ADR 0037](adr/0037-controller-return-flow.md).

R107 adds Spring JSP branch correlation. Return evidence connects finite conditional views and private helpers, records named query and servlet-path conditions, and preserves the compatible endpoint alias on a render edge. The viewer uses this evidence when projecting routes and simulating requests. JSP URL alternatives retain the source guard and request query, while Tiles definitions each own the components of their shared body. Details in [ADR 0182](adr/0182-spring-jsp-flow-resolution.md).

WP74 keeps resource references in graph `SOURCE_ARTIFACT` nodes (`STATIC_RESOURCE_REFERENCE`, `StaticResourceParser` evidence) and conditional request alternatives in source-proven component attributes. `SpringSubmittedModel` JSON v1 evidence on RENDERS carries direct scalar input bindings; capture emits inert markers and the viewer owns per-payload submitted strings. These are projections of the canonical graph, with no core framework dependency or schema version change. Details and limits: [ADR 0094](adr/0094-public-batch4-workflow-repairs.md).

## Current POC implementation

The current implementation analyzes server-rendered JSP applications using Struts 1, Spring MVC, Spring Boot, or their supported combinations, and Spring Boot back ends with React single-page front ends (ADR 0088, ADR 0089); a project that also contains JSP or Thymeleaf views keeps both the server-rendered and the React screens.

R3 WP17 parser behavior: `JspTagFileExpander` in `screentrace-parser-jsp` follows statically declared taglib `tagdir` mappings, substitutes only literal call-site attributes, expands nested tag files and `<jsp:doBody/>`, and guards recursion at depth 12 with cycle/depth diagnostics. Dynamic attributes remain unresolved. Components are projected from each consuming JSP, retaining both the page call-site and tag-file definition as evidence. `SpringMvcAnalyzer` resolves a relative JSP URL only when exactly one controller route is proven to render that JSP; it joins the relative value to that route's directory and records `INFERRED` evidence. Multiple routes remain `AMBIGUOUS`; no route remains `UNRESOLVED`. ADR 0094 adds a bounded, complete same-source literal choose exception for `c:set`; arbitrary assignments and EL evaluation remain excluded.

```text
Target source (read-only) -> scanner -> selected Spring and/or Struts adapter -> ApplicationGraph JSON -> embedded standalone HTML
```

`screentrace-core` has no Spring dependency. `screentrace-scanner` inventories files and technology signals only. `screentrace-parser-jsp` is the shared, framework-neutral parser for JSP, JSPF, literal interactive targets, JSP includes, Tiles definitions, and literal Spring URL-tag variables. `screentrace-adapter-spring` consumes that contribution and adds annotation and XML Controller endpoint correlation, `SimpleUrlHandlerMapping`, `InternalResourceViewResolver`, and Tiles view resolution. `screentrace-adapter-struts` consumes the same contribution, resolves Struts 1 Action mappings, ActionForms, local/global forwards, and Spring XML-managed Action beans. When the scanner reports both Struts and Spring MVC/Boot (from `spring-webmvc`/`spring-boot` build declarations), the CLI runs both adapters, merges them through the core graph merger and then applies `UrlGraphContribution.enrich`; a Struts project without those declarations (e.g. classic Struts + Spring XML) is resolved by the Struts adapter alone. React screens are added by `ReactGraphContribution` from inside both Spring analyzers, and `PersonaFlows.enrich` runs in the CLI before validation. The static JSP renderer expands supported local markup and resources into `static-preview/`; Playwright Chromium then captures each rendered page, all DOM elements, deduplicated computed-style differences and graph-component correspondence without starting the target application. `screentrace-report` strictly validates analysis schemas 2.2/2.3/2.4 and injects the graph (without `application.path`), Preview, packed documents, asset manifest, optional component library, tool version and fingerprint into a compiled `screentrace-viewer` template. `screentrace-cli` persists the workspace configuration in `~/.screentrace/config.json`, writes each result to `<output-root>/<project-name>/`, and opens the single report HTML with file://; no report server runs.

Since R17 (ADR 0084–0086) the viewer has a screens page, an API page and, when the graph has personas, a personas page (`main.ts`). It is split into graph projection/search (`map.ts`), the overview canvas (`canvas.ts`, `groups.ts`, `overview.ts`), the review stage around an open screen with its foldable flow rails (`review-stage.ts`, R115, ADR 0189), relation helpers (`relations.ts`), the screen side panel (`screen-panel.ts`, `review-ui.ts`), the API page (`api-page.ts`, `endpoint-presentation.ts`, `usage.ts`), the personas page (`persona-page.ts`, `personas.ts`), preview document assembly and click simulation (`preview.ts`, `prototype.ts`, `simulation*.ts`), progress-file autosave (`progress-file.ts`), shared splitters/bars (`splitter.ts`, `proportion.ts`) and shared review state (`shared/`). Element styles are captured and used for simulation overlays but are no longer displayed. URL search strips a context-path prefix only when `UrlResolution` evidence records an adopted value. Preview style records contain computed-style deltas from clean browser defaults for each captured non-script/style DOM element; this preserves effects from inline and external styles without embedding the original CSS source.

R11 WP39 removes the screen viewer's operation/inspection and element-visibility modes. Preview clicks continue through the existing static simulation path; Alt/Option-click and touch long-press select without simulation. The right panel keeps operation, API, validation, style, and technical evidence in fixed tabs; toolbar overflow actions remain keyboard accessible. These presentation changes do not alter graph data, simulation results, review state, or Markdown contracts. WP40's always-visible decision controls are not part of WP39. (Superseded by R17: the fixed tabs, the toolbar overflow "⋯" menu and Alt/Option-click select-only were removed — ADR 0084/0085; touch long-press remains in the WebKit simulation surface.)

OQ-016: `PreviewCaptureReader` normalizes computed local file URIs in styles/defaults into stable output-relative resource identifiers, rehashing changed style dictionaries and remapping element references. The original capture and packed documents remain unchanged; actual rendering still uses packed assets. URI paths outside the output root are rejected without disclosing paths. See [ADR 0047](adr/0047-report-local-resource-normalization.md).

## Prototype and Edit Mode

The report uses independent, durable contracts:

```text
application-graph.json   source-derived relationships and evidence
prototype-model.json     editable visual baseline projected from the graph
preview-model.json       static documents and graph-derived component trace data
screentrace-review.md    browser-generated reviewed migration instructions and machine state
```

The core EditOverlay model remains historical data; new analysis does not initialize it or consume it. Existing user-owned files are preserved. New review decisions use the shared composite-key TypeScript contract.

The viewer generates and imports a single review md file locally. Its human section isolates project text in bounded code spans; YAML and the final state appendix preserve complete IDs with strict escaping. A SHA-256 detects state corruption; orphan decisions remain intact. See [Review md contract](REVIEW_MD_CONTRACT.md). The legacy JSON generator and CLI export command have been removed at WP8.

## 1. Architectural Goal

ScreenTrace must separate framework-specific source interpretation from the canonical application representation.

The architecture therefore has three major stages:

```text
Source Project
     ↓
Discovery & Parsing
     ↓
Correlation / Analysis
     ↓
Application Graph
     ↓
Consumers
```

Consumers include:

- Single offline HTML report (screens / API / personas pages) — implemented
- Review md for AI-assisted migration — implemented
- REST API — planned; no server exists
- Flow Viewer — retired in R17 (relations are shown on the canvas)
- Documentation generator — planned
- Edit Mode — planned; only the core `EditOverlay` model exists
- Modernization analysis — planned

---

## 2. 實際模組與分析流程

根目錄 `pom.xml` 宣告七個 Maven 模組，另有四個 Node 套件（screentrace-js、screentrace-capture、screentrace-viewer、screentrace-desktop）。下圖只列目前存在的模組；箭頭表示資料流，不表示 Maven 相依方向。

```text
唯讀目標原始碼
        ↓
screentrace-scanner
        ↓
screentrace-parser-jsp ──→ screentrace-adapter-struts
   ↕ (node 子行程, JSON)  └──→ screentrace-adapter-spring
screentrace-js (Node)                ↓
JS / React AST          screentrace-core
                        Application Graph / merger / PersonaFlows
                                    ↓
                        screentrace-cli（協調）
                        1. writer.prepare：圖 / Prototype / Preview JSON
                        2. node screentrace-capture/capture-static-jsp.mjs --preview-v2
                           靜態 HTML / Chromium 截圖
                        3. node screentrace-capture/pack-preview.mjs
                        4. writer.generate
                                    ↓
                        screentrace-report
                        注入資料到 screentrace-viewer 建置產物
                                    ↓
                        file:// 單檔 HTML
```

JavaScript AST 分析模組 screentrace-js 已建立（WP4 增量一）；單一 HTML 檢視器由 WP7 新增。WP7 單檔可離線直接開啟；圖／預覽／CSS／圖片／字型與 bundle 全部內嵌，沒有 localhost 或 fetch 相對資源。

## 3. 模組責任

### screentrace-core

框架中立的 Application Graph、evidence、resolution、API contract、graph merger、完整性驗證，以及 Prototype、Preview、Edit Overlay 契約。新分析 schemaVersion 為 `2.2`（非 React）、`2.3`（React 身分條件）或 `2.4`（已設定角色），合併時取最高版本並嚴格驗證；`2.1` 僅供歷史相容資料／fixture。另含 `ApiUsage`、`StableGraphIds` 與角色流程 `PersonaFlows`。舊建構子與預設標 Deprecated，正式來源禁止使用。

### screentrace-scanner

`ProjectScanner` 建立原始碼清單與技術訊號；`SafeProjectFiles` 統一安全路徑、符號連結與檔案大小限制。

### screentrace-parser-jsp

共用 JSP/JSPF 標記解析、字面值互動目標、include、Tiles、`c:url`／`spring:url` 變數與 JSP tag file 展開，輸出 `JspAnalysis`。此模組同時是框架中立的圖貢獻模組：URL 引擎 `UrlResolution`／`UrlGraphContribution`、API 契約擷取 `ApiContractExtractor`（adapter-spring 的同名類別只是外觀）、`RouteTemplateInference`、通往 screentrace-js 的 `JavaScriptGraphContribution` 與 `ReactGraphContribution`、`ResourceGraphContribution`、`SourceEncodingContribution`、Thymeleaf 標記／片段與 `StrutsMenus`。

### screentrace-adapter-spring

透過 JavaParser 解析 Spring annotation、Controller 與 API 契約，並解析 XML Controller、view resolver、Tiles 和 JSP 路由對應。Spring MVC 與 Spring Boot 共用此模組（`SpringProjectAnalyzer` 依技術訊號委派 `SpringMvcAnalyzer` 或 `SpringBootAnalyzer`），沒有獨立 adapter-spring-boot 模組。另含 Controller 回傳流程、Security processor／重導／外部登入、Web Flow、表單綁定、Spring Data／DTO 示範資料等貢獻。

### screentrace-adapter-struts

解析 Struts 1 設定、Action Mapping、ActionForm、local/global forward，以及 Spring XML-managed Action；消費共用 JSP contribution 後建立圖關係。模組 servlet mapping 與邏輯 action path 會保留為同一 endpoint 的別名；forward、welcome-file、JSP action 標記、萬用字元 mapping 與 dispatch method 僅在規則及來源可證明時解析。Validator 規則會連到對應表單欄位，message resource 可提供靜態名稱與預覽文字。JSF／Struts-Faces 元件不轉成已解析的 graph 元件；分析器以診斷與受影響畫面標記此邊界。WP2 與 R16 的合成測試涵蓋設定行號、Dyna form-property、plugins/exceptions、多模組前綴、Dispatch/Lookup/Mapping/EventDispatch、Validator / ActionForm 檢核、Tiles 繼承與巢狀 include，以及 Struts 2 的完整拒絕。新 Struts 圖使用 schema 2.2；詳細規則與未解析界線見 [ADR 0003](adr/0003-struts-static-resolution.md)、[ADR 0078](adr/0078-r16-validator-field-binding-and-dispatch-actions.md)、[ADR 0079](adr/0079-r16-struts-messages-and-action-category.md) 與 [ADR 0080](adr/0080-r16-jsf-mixed-module-boundary.md)。

### screentrace-report

SingleHtmlAnalysisWriter 彙整嚴格圖／Preview 與靜態封裝；SingleHtmlReportGenerator 只注入資料並驗證建置雜湊。舊 ReportGenerator／PreviewModelGenerator／樣式資源已於 WP7 E 移除。ReviewResultGenerator 歷史 JSON 入口與測試已於 WP8 移除。

### screentrace-cli

工作區設定、專案選單、分析協調、capture／pack 啟動與 file:// 單檔開啟；md 下載／匯入由檢視器處理。分析流程目前位於 adapters 和 CLI，沒有獨立 analyzer 模組。

### screentrace-capture

Node 模組，使用 Playwright 1.55.1；靜態化 JSP、展開支援的標記與本地資源、移除 active markup，在關閉 JavaScript 的 Chromium context 內產生截圖、元件 bounds 與樣式。`safe-files.mjs` 提供安全讀寫。正式 CLI 使用 `--preview-v2`，輸入嚴格 schema 2.2／2.3／2.4，且需先有同一輸出目錄的分析圖；另以 `react-preview.mjs` 處理 React 重建 markup，以 `template-preview.mjs` 處理 Thymeleaf／HTML 模板；完整元素／差異樣式與預設字典寫入 `static-preview/element-styles.json`，由 PreviewCaptureReader 轉為 PreviewModel version 2。條件分支原文、動態運算式、640px PNG data URI 縮圖與超量診斷完整保留。舊 capture 入口維持歷史相容，WP7 隨舊檢視器移除；詳見 ADR 0018。

### screentrace-parser（規劃中）

統整多種解析器的概念性邊界；目前以實際存在的 `screentrace-parser-jsp` 實作，不是 Maven aggregator。

### screentrace-analyzer（規劃中）

若未來需要拆分分析協調與關係解析，再建立獨立模組；目前功能由 adapters、core merger 與 CLI 負責。

### screentrace-server（規劃中）

未建立獨立 REST server。原 CLI localhost HTTP server 已於 WP7 E 移除，沒有新增此模組。

### screentrace-ui（規劃中）

未建立此模組；正式 UI 位於 screentrace-viewer。WP7 指定新增的名稱是 `screentrace-viewer`。

### 其他 Node 套件與共用檔案（已建立）

- `screentrace-js`：已建立的 Node 模組，由 `JavaScriptGraphContribution` 以 `node screentrace-js/cli.mjs` 子行程呼叫，stdin／stdout JSON，逾時 60 秒，Acorn / acorn-loose AST 與容錯診斷；ADR 0007 記錄釘選與 JSON 邊界。
  `screentrace-js/react/` 以 @babel/parser 解析 React／TSX：路由、渲染展開、元件、事件處理器效果與靜態重建預覽 markup，由 `ReactGraphContribution`（screentrace-parser-jsp）轉成圖；見 [ADR 0088](adr/0088-react-ast-analysis.md)、[ADR 0089](adr/0089-react-static-preview.md)。
- `screentrace-viewer`：WP7 TypeScript + esbuild 離線檢視器。`tsc --noEmit` 後以 esbuild 產生 `dist/viewer.js`、`viewer.sha256`、`viewer.version`、`template.html`、`viewer.css` 與 `review-md.mjs`；screentrace-report 把 `dist/` 打包為 jar 內的 `/viewer`。
- `screentrace-desktop`：R116 Electron 桌面 App，`./bin/screentrace gui` 開啟。不含分析邏輯：每個動作都以子行程執行 `bin/screentrace`（Windows 為 `screentrace.ps1`），分析即 `analyze <資料夾>`，專案清單與設定經由 CLI 的 `desktop` 指令（一行 JSON）。見 ADR 0190。
- `review-md`：不是獨立模組，而是 `screentrace-viewer/src/shared/review-md.ts`，建置另產出 ESM `dist/review-md.mjs` 供 Node 使用。

---

## 4. Application Graph

The Application Graph is the canonical representation of an analyzed system.

### 4.1 Schema contract and compatibility

`application-graph.json` is versioned. New analyses emit strict schema version `2.2`, or `2.3`/`2.4` for React audience / persona graphs. Historical reading accepts versions `1.0`, `2.0`, `2.1` and versionless legacy JSON; versionless JSON keeps the historical `2.1` default. Historical data cannot silently become `2.2`.

Schema 2 preserves schema-1 fields (`source`, `confidence`) and constructors. It adds an `evidence` collection to nodes, relationships, and diagnostics so multiple source assertions can support one discovered relationship. Each evidence item records source location, parser, resolution status, and optional detail. This keeps existing report output readable while allowing Struts, Spring, JSP, and Tiles adapters to contribute independently.

The graph remains framework-neutral. Framework identifiers belong in evidence/parser metadata or node attributes, never in node or edge type names.

Schema 2.1 adds `apiContracts`, keyed by `ENDPOINT` ID. A contract records the statically discovered request parameters/body and response status/body, including field type, location, source location, and confidence. `SCREEN -> CALLS -> ENDPOINT` represents an API invoked during page load; `COMPONENT -> TRIGGERS -> ENDPOINT` represents an API invoked by an interactive component. An absent or unresolved contract is never synthesized from runtime assumptions.

### R18：畫面適用條件（schema 2.3）

React 分析輸出 2.3，application.audiences 保存最多 16 個可渲染條件組合，超過時診斷並只保留畫面條件；SCREEN 可帶 `audience: [{text, truth, source}]`，表示 Guard 實際轉交 children 的來源條件。不同可達路徑以析取保留；只有可證明的相同原子真假、嚴格相等常值互斥、物件與屬性存取矛盾可用於後續過濾。元件 guard 不重複畫面已成立的條件。消費端保持嚴格證據驗證並接受 2.2／2.3（R19 起另含 2.4）；非 React 圖仍輸出 2.2，歷史圖不升版。review 狀態容器與存檔鍵不改。同網址多畫面透過 ENTRY_POINT（path）以 RENDERS 指向變體；入口可帶條件導向行為。不同投影的共用元件以穩定投影鍵分開，隱藏元素與原因仍保留於畫面資料。詳見 [ADR 0096](adr/0096-r18-audience-facts.md)、[ADR 0097](adr/0097-r18-audience-variants.md)。

R18 第三階段（不改 schema 版本）：React SCREEN 的 `view`／`viewSource` 為「頁面元件」，從路由元素（變體則從產生該變體的分支）出發，略過 Guard 與外框時改看傳入的 children，遇到一般元件時記為候選並只看其最後一個 `return`（拆分變體的元件改看該變體分支），候選中最後一個即頁面元件；被略過的元件仍在 `viewSources`。preview-model 的 React 畫面帶 `previewState`，記錄以「載入成功路徑」模擬掛載時載入函式（含元件呼叫的自訂 hook）後的狀態值與設定來源；這只影響靜態預覽，不影響 graph。前端以套件路徑 import 的 CSS 在 `node_modules` 中找不到該套件時，產生 `STYLESHEET_PACKAGE_MISSING` 診斷（每個套件一則），並在 `viewSources` 含該 import 檔的 SCREEN 上加 `missingStylePackages`（排序後以 `|` 串接）。詳見 [ADR 0103](adr/0103-r18-preview-state-page-components-and-style-packages.md)。

### R19：角色流程（schema 2.4）

角色由工作區 `config.json` 的 `personas` 依專案設定；條件以既有 audience 原子正規化。畫面與導覽判定為 `APPLIES`、`UNKNOWN` 或 `EXCLUDED`。`application.personaDimensions` 列出條件維度及來源，`application.personas` 保存角色、條件、起點、畫面與導覽判定及流程。流程從網址入口走訪渲染、導覽及重導，區分確定可達與可能可達，並保留未到達畫面。未設定角色時圖的位元組維持不變。詳見 [ADR 0107](adr/0107-r19-persona-settings-and-dimensions.md)、[ADR 0108](adr/0108-r19-persona-verdicts.md)、[ADR 0109](adr/0109-r19-persona-flows.md)。

外框重導依固定路由求值，條件不矛盾時才成為入口重導；身分維度以完整清單比對，並依畫面引用數截斷。未設定角色的 React 圖會新增外框重導行為，非 React 圖維持不變。見 [ADR 0110](adr/0110-r19-dimension-matching-and-shell-redirects.md)。

### R20：報表呈現角色流程

viewer 只讀 schema 2.4 的 `application.personas`，不重新判定。每個畫面依角色流程歸為確定可達、可能可達、未到達或不適用；總覽線只在流程中有同一對畫面之間的步驟時標成該角色的線，經由網址入口的步驟不畫成線。圖中沒有角色時不顯示任何角色控制項，md 與保留／移除標記不受角色影響。見 [ADR 0111](adr/0111-r20-persona-viewer.md)。

### R21：角色流程改以流程圖呈現

選了角色時，viewer 以該角色的流程重新排版畫布：每一步一欄，只畫從第 N 步到第 N+1 步的線，走不到與不適用的畫面放在最後兩欄且預設隱藏；排版只用圖中的 `flow`，不重新判定；報表上的步數只算畫面，經由網址入口的轉址不另算一步（圖中的 `depth` 不變）。角色可帶分析人員寫的 `description`（schema 2.4 選填欄位，未設定時不輸出）。見 [ADR 0112](adr/0112-r21-persona-presentation.md)。

### R80：頁面狀態變體

React 路由中以常值初始化、只有常值寫入的元件狀態，若不同值顯示不同元件，且步驟內的元件會寫入其他值（精靈步驟），每個值成為一個 SCREEN（`stateVariant`）。初始值沿用路由的畫面 ID 並由入口 RENDERS；其他值的 ID 加上 `:state:<名稱>=<值>`，只能經由 setter 寫入產生的 `NAVIGATES_TO` 到達。偵測與轉換在 `screentrace-js/react/state-variants.mjs`。見 [ADR 0158](adr/0158-r80-page-state-variants.md)。

R108 將此變體契約延伸到 Spring MVC JSP 的有限表單流程。Adapter 以 JSTL 條件、提交的常值與轉址關聯建立狀態畫面。捕捉器分別渲染各狀態，報表依使用的提交按鈕選取對應畫面。見 [ADR 0183](adr/0183-jsp-form-state-variants.md)。R110 以 controller 分支證明的模型事實（`JspScreenFacts`）判斷共用頁身在各畫面的元件歸屬與連結目的，並把狀態畫面延伸到共用同一 JSP 的其他畫面，見 [ADR 0185](adr/0185-jsp-screen-model-facts.md)。R111 以 `SpringRequestVariants` 依模型物件來源把同一 JSP 分成請求模式畫面（如新投保／續保），並以 `SpringMainPath` 標示 handler 的正常回傳，報表依此直接回放，見 [ADR 0186](adr/0186-spring-jsp-journey-replay.md)。R114 的 `SpringSessionRoles` 由過濾器的存取規則推論畫面的工作階段事實與兩個建議角色，並直接在 Spring 圖上計算角色流程，報表依角色分區，見 [ADR 0188](adr/0188-spring-session-roles.md)。

### R35：放大畫面的關聯線左進右出、依區塊合併

`canvas.ts` 的 `focusBundles` 依總覽的區塊（`grouped.groups`，角色流程為步驟欄）把進出的線分列，列依畫面位置排序；多畫面的列畫成一條合併線並附 `.focus-bundle` 標籤與畫面清單，單一畫面的列沿用原本的線。有合併線時預覽框左右留白加寬（R35 為固定 176px；R36 起改依標籤寬度計算，見下節）。見 [ADR 0126](adr/0126-r35-focus-line-bundles.md)。

### R36：放大畫面的標籤對齊與預覽比例

有標籤時 `drawLines` 先為每一列建立同寬的 `.focus-bundle`（填滿留白、留 `LABEL_GAP`），所有的線從標籤內側邊緣起訖；每側留白由 `margins()` 依該側最寬標籤的文字量測決定（最寬 `LABEL_SIDE_MAX` 140px，沒有線的一側 56px）；`box()` 讓預覽框高度不超過寬度 ÷ `SCREEN_RATIO`（1440／900），多出的高度留在上下。見 [ADR 0127](adr/0127-r36-focus-label-layout.md)。

### R37：畫面側欄的 API 方法標籤

### R115：審查舞台

開啟畫面不再放大畫布：`main.ts` 在主區域放 `review-stage.ts` 建立的舞台（「從哪裡來」欄、預覽、「會去哪裡」欄），預覽由同一個 `renderFocus` 建立；畫布元件留在記憶體，返回時直接放回。兩欄的資料來自 `overview.ts` 的 `partitionNavigation` 流程、`canvas.ts` 的 `focusLines` 與 `relations.ts` 的 `sharedNavigation`；決定改變時只重建兩欄，不重新載入預覽的 iframe。`screen-panel.ts` 以 `PanelTab` 分頁顯示按鈕、欄位與 API。見 [ADR 0189](adr/0189-review-stage-redesign.md)。

總覽的三種版面：`persona-page.ts` 把所有角色排成「角色 × 步驟」的表（取代 R32 的角色卡片與全部角色對照，`coverageScreens` 已移除），跨角色交接點與無法確定去向的來源由 `role-handoffs.ts` 依圖計算；`feature-map.ts` 改為功能卡片清單。

`screen-panel.ts` 的「呼叫的 API」每一列使用 `api-page.ts` 匯出的 `methodBadge` 與 `pathCode`，與 API 頁的方法標籤共用同一個元件與樣式。見 [ADR 0128](adr/0128-r37-panel-method-tags.md)。

### R34：React 預覽分析與 graph 分析同時執行

CLI 在建立 graph 前以 `ReactGraphContribution.prefetchPreview` 在背景啟動 React 預覽分析（`markup=true`），`writePreview` 取用其結果；不需要預覽時關閉即中止。兩段的請求與原本相同，輸出不變。見 [ADR 0125](adr/0125-r34-analysis-performance-security.md)。

### R33：縮小總覽的區名與畫面提示

總覽的區塊標籤（`.screen-group-label`）放在區塊框頂端加高的標題帶（`TITLE` 200），以 `scale(clamp(1, 0.4667 / --zoom, 2.4))` 反向放大，維持至少約 14px；縮小時第二行列出前 3 個畫面（`areaPreview`，依卡片位置排序）。連線只走區塊之間的間隔，不會經過標籤。縮小時滑過卡片顯示 `.card-tip`（名稱與網址），移動畫布時隱藏。只用 CSS 與 DOM，版面配置與 graph 不變。見 [ADR 0124](adr/0124-r33-overview-labels.md)。

### R32：API 方法色標、路徑參數、呼叫數長條，與角色頁改版

viewer 的 API 清單依方法上色、把網址中的 `{name}` 參數標示出來（`pathParts`，接回後與原網址相同），並在每一列的畫面數前加上與最多者相比的短長條（`sharePercent`，R29 的 `overlapPercent` 改用同一個函式）。API 詳情區在 1360px 以上的視窗分成左右兩欄（`.api-detail-main`／`.api-detail-side`），較窄時以 `display:contents` 還原為單欄與原本的區塊順序。角色頁改為上方角色卡片、下方流程看板（每一步一欄、每個畫面一張卡片）加右側條件與比較，另有「全部角色對照」檢視顯示「畫面 × 角色」覆蓋表（`coverageScreens`）；都只用各角色已有的 `reach` 與 `depth`，不重新判定。API 清單與角色頁右欄的寬度改為比例（`--split`），畫面清單改為視窗寬度的比例（`--list-split` × 1vw，保留收合動畫），由共用的 `splitter.ts` 分隔線拖曳或用鍵盤調整，比例只記在頁面的記憶中。只用 CSS 與 DOM，graph 不變。見 [ADR 0123](adr/0123-r32-api-persona-graphics.md)。

### R31：capture 封裝只剩正式入口

`screentrace-capture/pack-preview.mjs` 只匯出 `packStandaloneDocuments`：樣式表與 `@import` 一律以 CSS data URI 依雜湊存放一次。ADR 0021 保留給歷史 fixture 的 `packDocuments`（內嵌 `<style>`）已移除。見 [ADR 0122](adr/0122-r31-retire-inline-css-pack.md)。

### R30：API 狀態的標記判定只留在 viewer

Java 的 `ApiUsage` 只推導呼叫來源（IN_USE / UNREFERENCED），保留／移除標記與 REMOVABLE 只由 viewer 的 `deriveApiUsage` 判定；共用向量不變，Java 端只比對呼叫來源。見 [ADR 0121](adr/0121-r30-api-decisions-viewer-only.md)。

### R29：API 呼叫鏈與角色重疊長條

viewer 在 API 詳情的狀態原因下方加上三欄的呼叫鏈（畫面 → API → 處理程式，左右兩欄最多 5 格），在角色頁「和其他角色比較」的每一組加上依比例的長條。呼叫鏈的畫面來自 `chainScreens`（依畫面名稱排序、每個畫面的觸發元件不重複），長條長度來自 `overlapPercent`；只用 CSS 與 DOM。見 [ADR 0120](adr/0120-r29-call-chain-and-overlap-bars.md)。

### R28：API 頁與角色頁的圖形摘要

viewer 在 API 頁加上全部 API 與各分組的狀態分布條，在角色頁加上每個角色的觸及條、判定條件的成立標記，以及每一步的畫面數直條。圖形只畫頁面已計算的數量（`apiStatusCounts`、`reachShares`、`stepCounts`），共用的分段長條在 `screentrace-viewer/src/proportion.ts`，只用 CSS 與 DOM。見 [ADR 0119](adr/0119-r28-visual-summaries.md)。

### R27：入口只開啟不需要網址參數的畫面

角色流程（`screentrace-core` 的 `PersonaFlows`）從入口往下一步時，只開啟不需要網址參數的畫面；有 `entryQuery` 的畫面只能由直接指向它的導覽走到。見 [ADR 0118](adr/0118-r27-entry-renders-plain-version.md)。

### R26：沿著提早回傳算出輔助函式的結果

值的求值器（`screentrace-js/react/values.mjs`）遇到有多個 `return` 的函式時，依序走過本體：條件能確定的 `if` 進入對應分支，遇到 `return` 就算出它的值；遇到其他敘述或無法確定的條件就是無法判定。沒有傳入的參數因此能算出結果，例如 `safeInternalReturnTo(undefined)` 為 `null`。見 [ADR 0117](adr/0117-r26-early-return-helpers.md)。

### R25：網址參數由連結決定

同一路由依網址參數分成兩個畫面時，判定角色是否適用不帶參數的版本，不計「參數不是這些值」的條件，因為參數是由連進來的網址決定，不是角色。網址沒有決定版本的導覽最多是無法判定。見 [ADR 0116](adr/0116-r25-query-parameter-decided-by-link.md)。

### R24：角色判定認得「物件為否時的可選存取」

角色條件判定（`screentrace-js/react/audience.mjs`）新增一條規則：已知物件為否（例如 `me` 為否）時，直接接在它後面的可選存取（`me?.flag`）一定是 `undefined`，不可能為真。物件繼承的名稱（`toString`、`length` 等）與計算屬性不套用。見 [ADR 0115](adr/0115-r24-optional-access-on-false-object.md)。

### R23：角色頁改用 API 頁的版面

角色頁改為與 API 頁相同的清單＋詳情版面，沿用 API 頁的列、小節、畫面連結與標籤樣式；右側依角色列出流程、和其他角色的重疊與流程以外的畫面。R22 的比較表移除。見 [ADR 0114](adr/0114-r23-persona-page.md)。

### R22：角色比較依可見角色分組（已由 R23 取代）

角色比較頁把畫面依「哪些角色走得到」（`reached` 中的會走到或可能走到）分組，格子只顯示步數；分組、排序與步數都由 viewer 從圖中的角色資料計算，不重新判定。見 [ADR 0113](adr/0113-r22-persona-comparison.md)。

### 4.2 WP1 行為與檢核 schema 2.2

新增 `behaviors` / `validationRules`（皆依 ID 排序）。schema 2.2 節點與邊必須具來源相對路徑/行號、解析器名稱與解析狀態；COMPONENT 的 attributes.kind 必須是 BUTTON、LINK、SUBMIT、TEXT_INPUT、TEXTAREA、SELECT、CHECKBOX、RADIO、DATE_PICKER、FILE_INPUT、MULTI_SELECT、FORM、MODAL、TABLE、OTHER。

Behavior 欄位為 id、triggerId、event、type、targetId、guard、parentId、expression、evidence。type 包含 NAVIGATE、SUBMIT_FORM、CALL_API、OPEN_DIALOG、VALIDATE、UI_STATE_CHANGE、SELECT_CHANGE、UNKNOWN。guard / expression 保留原文；父行為可提供回呼觸發來源。targetId 缺值表示無靜態已知目標，不捏造節點。

ValidationRule 欄位為 id、kind、fields、message、layer、parameters、evidence。layer 只用 MARKUP / CLIENT / SERVER；需求方指定框架語意保留於 evidence.detail（OQ-001 已決定）。validator 拒絕不合法引用、缺證據、kind 以及父循環。

`StableGraphIds` 定義不含行號與絕對路徑的鍵與 matched / orphaned / new 比對。`ApiUsage.derive(graph)` 純函式輸出排序 callers 與 IN_USE / UNREFERENCED；保留／移除標記與 REMOVABLE 只由 viewer 的 `deriveApiUsage` 判定（[ADR 0121](adr/0121-r30-api-decisions-viewer-only.md)）：畫面決策以 screenId 為鍵，元件決策以 (screenId, componentId) 為鍵；共用元件在不同畫面各自決策。畫面 REMOVE 或該畫面的元件 REMOVE 才算移除來源。KEEP / UNDECIDED 皆保留；未偵測 caller 不授權移除。規則與相容策略見 [ADR 0002](adr/0002-behavior-model-and-stable-ids.md)。

### Example nodes

```text
SCREEN
COMPONENT
ENTRY_POINT
HANDLER
ENDPOINT
VIEW
SOURCE_ARTIFACT
FORM_MODEL
TEMPLATE_FRAGMENT
INTEGRATION
```

### Example edges

```text
RENDERS
CONTAINS
TRIGGERS
CALLS
HANDLED_BY
NAVIGATES_TO
DEFINED_IN
FORWARDS_TO
INCLUDES
BINDS_TO
DECLARED_BY
```

Example:

```text
SCREEN:query
   │ contains
   ↓
COMPONENT:searchButton
   │ triggers
   ↓
ENDPOINT:POST /query.do
   │ handled_by
   ↓
HANDLER:QueryAction.execute
   │ forwards_to
   ↓
SCREEN:result
```

---

## 5. Evidence Model

目前模型可接受缺 evidence 的舊資料；附件 C2 要求新的節點、邊、行為與檢核規則具有來源行號、解析器與解析狀態。WP1 已實作 schema 2.2 的嚴格驗證，歷史 schema 仍走相容路徑；所有 adapter 已遷移至嚴格 2.2（React 另為 2.3／2.4）；歷史 API 不供新分析使用。

Actual structure (`ApplicationGraph.AnalysisEvidence`):

```json
{
  "source": {"file": "src/main/webapp/WEB-INF/jsp/query.jsp", "line": 42},
  "parser": "JspParser",
  "resolution": "CONFIRMED",
  "detail": "optional structured detail"
}
```

Possible resolution states:

```text
CONFIRMED
INFERRED
AMBIGUOUS
UNRESOLVED
```

This is important because static analysis cannot always determine runtime behavior.

---

## 6. Struts V1 Analysis Pipeline

### Step 1 — Source inventory

Find:

```text
struts-config*.xml
*.jsp
*.java
web.xml
```

### Step 2 — Parse Struts configuration

Extract:

- action mapping path
- action class
- form bean
- forwards
- input page

Example:

```xml
<action
    path="/query"
    type="com.example.QueryAction"
    name="queryForm"
    input="/query.jsp">

    <forward
        name="success"
        path="/result.jsp"/>
</action>
```

Normalize to framework-neutral objects.

### Step 3 — Parse JSP

Discover:

- forms
- form actions
- anchors
- submit controls
- buttons
- inputs
- Struts tags

Example:

```jsp
<html:form action="/query">
    <html:text property="id" />
    <html:submit value="Search" />
</html:form>
```

### Step 4 — Resolve route relationships

Match:

```text
/query
```

from JSP action to Struts ActionMapping.

### Step 5 — Resolve forwards

Connect Action mappings to views.

### Step 6 — Generate Application Graph

Produce graph nodes, edges, evidence, and unresolved diagnostics.

### Step 7 — Serialize JSON

Expose initial graph output for validation before building a sophisticated UI.

---

## 7. Suggested Java Model

Conceptual only. The implemented records are `ApplicationGraph.GraphNode(id, type, name, attributes, source, confidence, evidence, audience)` and `ApplicationGraph.Relationship(id, type, from, to, confidence, source, evidence)`, plus `Behavior`, `ValidationRule` and `ApiContract`; the records below are not in the code.

```java
public record Screen(
        String id,
        String name,
        String viewPath,
        List<ComponentRef> components,
        List<EntryPointRef> entryPoints,
        List<AnalysisEvidence> evidence) {
}
```

```java
public record Endpoint(
        String id,
        String httpMethod,
        String path,
        ResolutionStatus resolutionStatus) {
}
```

```java
public record GraphEdge(
        String from,
        String to,
        EdgeType type,
        List<AnalysisEvidence> evidence) {
}
```

Prefer immutable data structures where practical.

---

## 8. Adapter Strategy

A parser extracts syntax.

An adapter interprets framework semantics.

For example:

```text
XML parser
   ↓
StrutsConfigAdapter
   ↓
Route / Handler / Forward contributions
```

Suggested extension point:

```java
public interface AnalysisAdapter {
    boolean supports(ProjectContext context);

    AnalysisContribution analyze(ProjectContext context);
}
```

A later implementation may split this into more focused interfaces such as:

```text
SourceParser
FrameworkAdapter
GraphContributor
ReferenceResolver
```

Do not over-engineer this before the first Struts pipeline works.

Current implementation: no `AnalysisAdapter`／`ProjectContext`／`AnalysisContribution` interface or `StrutsConfigAdapter` class exists. Adapters are concrete classes exposing `ApplicationGraph analyze(ProjectInventory)` (`StrutsProjectAnalyzer`, `SpringProjectAnalyzer`); `StrutsProjectAnalyzer` only orders the analysis stages, which live in package-private `Struts*` classes of the same package (ADR 0132). `ScreenTraceCli` selects them from scanner technology flags, rejects Struts 2 via `StrutsFrameworkDetector`, merges the graphs and runs `UrlGraphContribution.enrich` when both are present.

---

## 9. Persistence

Persistence is not mandatory for the first POC.

Initial approach:

```text
Project source
   ↓
Analysis execution
   ↓
ApplicationGraph object
   ↓
JSON file + single offline HTML (no REST response; the CLI server was removed in WP7 E)
```

Later persistence options may include:

- relational database
- document storage
- graph database

Do not introduce a graph database solely because the domain is graph-shaped.

---

## 10. UI Architecture

Initial UI should consume backend graph APIs. (Actual: the viewer reads graph data embedded in a single `file://` HTML; there are no backend graph APIs.)

Suggested views:

### Project Overview

- framework detection
- screen count
- route count
- unresolved references

### Screen Explorer

```text
Screen list | Screen preview | Trace details
```

### Trace Panel

Selecting a component displays:

```text
Component
   ↓
Action
   ↓
Endpoint
   ↓
Handler
   ↓
Target Screen
```

### Flow Viewer

Graph-oriented view showing screen transitions. (Retired in R17; screen transitions are shown as canvas lines and the panel's 「從哪些畫面可來到這裡」.)

### Edit Mode

Maintains a separate overlay model:

```text
Discovered Graph
      +
Edit Overlay
      ↓
Target-State View
```

Do not mutate discovery results when a user edits a prototype. (Not implemented: only the core `EditOverlay` model exists; no viewer or CLI creates overlays.)

---

## 11. AI Integration Strategy

AI is a secondary capability.

Appropriate future uses:

- explain a discovered flow in business language
- classify screens
- suggest component names
- identify potentially obsolete functions
- summarize modernization impact
- resolve ambiguous code patterns with explicit confidence markers

AI must not silently overwrite deterministic analysis results.

---

## 12. Architecture Decision Priorities

When trade-offs occur, prioritize in this order:

1. Trace correctness
2. Explainability
3. Framework extensibility
4. Testability
5. Performance
6. UI polish

### WP3 標記與圖貢獻

`JspAnalysis.markup` 按來源相對路徑提供 `MarkupAnalysis`，涵蓋 JSP/JSPF/HTML：元件種類、穩定 ID、原始屬性、行號、條件原文、迴圈、表單／欄位、事件運算式、MARKUP 檢核與彈窗行為。事件／檢核來源使用屬性實際行號。主解析直接掃描原始文字，忽略註解、scriptlet、script/style 與 EL 字串中的假標籤，保留真實行號；`preprocess` 僅保留既有相容 API，不作為解析入口。

R3 的 `JspTagFileExpander` 靜態讀取 taglib `tagdir` 內的 `.tag`，只代入呼叫處提供的字面屬性，遞迴展開自訂標籤及 `<jsp:doBody/>`。最大深度為 12，循環與超深度均產生診斷；動態屬性保留原運算式並維持未解析。tag file 產生的元件使用實際畫面作為擁有者，證據包含呼叫與定義位置。Spring adapter 只在該 JSP 有唯一 controller route 時，才以路由目錄解析相對 URL；多路由保持歧義，缺路由保持未解析。URL 變數只延續 ADR 0005 的 `c:url`／`spring:url` 邊界，`c:set` 不作為定義來源。

`UrlVariableResolver` 僅實作 v1.2 WP3.8 指定的同來源 URL 常值例外。Interaction 保留 `originalExpression`、`definitionEvidence` 及 `componentId`，投影至 include 使用者時不改寫定義來源。OQ-013 僅允許 spring:url 的單一靜態定義與使用位於同一已證明迴圈作用域；迴圈外／不同迴圈、第二次定義、EL 值與可能改寫均未解析，c:url 迴圈維持原邊界。來源字串 CONFIRMED 與後端路由對應信心分開；{name} 保留樣板，param 不解析，未知函式不作透明包裝。見 ADR 0005。

`MarkupGraphContribution` 將元件、MARKUP 規則、檢核／彈窗／導覽／表單行為整合到 canonical graph，遞迴展開 directive／jsp include、Tiles insert／put、定義參照與繼承。共享片段維持同一 component ID、各畫面 CONTAINS 所有權，包含位置的條件與 repeated 證據保留於所有權邊；元件 conditional／repeated 為任一使用處存在此性質的標記，詳情以該畫面的邊證據為準。

Spring 只在來源中的正式 `@ModelAttribute`、名稱、類別、欄位及表單提交／畫面 rendering 處理器作用域可唯一證明時綁定；同名非 Spring 註解、缺少／多個型別等保留 UNRESOLVED。Struts 以 action 對應的 form-bean、Dyna 屬性或可解析 ActionForm 欄位／getter 來源建立 BINDS_TO。未證明的欄位保留 `bindingStatus=UNRESOLVED`。已發現元件的存在性、kind、目標、模型綁定各自記錄信心，既有 UNRESOLVED 元件信心不升級。

WP3 未引入相依；Spring 輸出仍保留既有 schema 2.1 相容路徑，Struts 為 2.2。所有 adapter 統一為 2.2 與移除混合降版屬 WP5，尚未宣稱完成。WP4 已加入靜態 JavaScript 貢獻（見下節）。（此段為 WP3 當時狀態；WP5 已統一所有 adapter 為 2.2，見「WP5 增量四」。）

### WP4 靜態 JavaScript 貢獻

獨立 screentrace-js 模組以 Acorn／acorn-loose AST 解析，bindings 對 ScriptSources 的原始靜態 DOM 解析事件，api-table.json 識別公開第三方 API 並略過其內部。values 提供抽象值，modules 只解析安全的本地相對 import；analyzer 追蹤函式及回呼，預設深度 10、循環保護，所有失敗保留來源與診斷。

JavaScriptGraphContribution 以 JSON 邊界整合 Spring／Struts adapter 的 inline script、src、事件屬性、javascript URL 及 include 使用者。載入來源使用畫面 ID；失敗綁定保留 selector／UNRESOLVED 呼叫來源。CLIENT 規則、父子行為、HTTP method／URL／資料欄位、條件與呼叫鏈進入 canonical graph。已解析的前端請求建立 backendStatus=UNRESOLVED 的描述節點，後端匹配與統一 schema 2.2 已於 WP5 完成。ApiUsage 對 canonical 行為與簡化邊去重。見 ADR 0007–0010。

script src 的不透明 context 前綴依 v1.3／OQ-003，僅用於定位來源檔案；API URL 不套用該例外。相同來源可證明的單次常值定義附 evidence；未知 API context 部分保留樣板。目標程式不執行，渲染仍移除 script 並關閉 JavaScript。

### WP5 增量一

UrlResolution 為 Spring／Struts 的共用 URL 引擎，保留全部候選及信心、方法不符與 context 診斷。設定以 Properties／安全 SnakeYAML 2.4 解析，工作區 contextPaths 以專案絕對路徑為鍵、候選陣列為值，透過 ProjectInventory 傳入；無設定不推測。見 ADR 0011。圖關聯接入、契約與 SERVER 檢核、schema 退場已於增量二至四完成。

### WP5 增量二

UrlGraphContribution 對 canonical API／表單請求套用共用引擎，保留全部候選、方法診斷及載入／失敗綁定來源。唯一結果連端點，多候選 targetId=null 並建立全部歧義關聯。workspace context 證據使用 workspace:config.json 與設定鍵行號，detail 只有鍵／候選／採用值；reserved 目標名稱被 scanner／safe read 拒絕。圖輸出前遮蔽使用者家目錄文字，工作區真實設定路徑不進圖。見 ADR 0012／0013 與 OQ-004；契約／SERVER 檢核及 schema 退場已於增量三、四完成。

### WP5 增量三

共用 ApiContractExtractor 以來源 DTO 擷取欄位（含 getter／record／繼承），正式 import 唯一解析；無唯一型別時列出全部候選並標 AMBIGUOUS。Spring 辨識純後端 ResponseBody／ResponseEntity，Struts ActionContracts 擷取 ActionForm、getParameter 常值與設定 forward。SpringServerValidation 以 JavaParser AST 擷取正式 javax／jakarta constraints、Valid／Validated、InitBinder 與可解析 Validator，不執行目標程式；SERVER 規則用穩定 ID，endpointIds／validationRuleIds 保持雙向對照，fields 同時保留欄位與對應元件 ID。動態 groups／message 保留原文與 UNRESOLVED；循環與未證明註冊有診斷。見 ADR 0014。

### WP5 增量四與歷史入口

所有 adapter／CLI 新分析回傳 2.2 並通過 requireAnalysis。合併嚴格 2.2 輸入／輸出均驗證；混合版本與缺證據 2.2 拒絕，兩份 2.1 僅回傳明確標示的歷史圖，不升版。相同行為的證據合併、不同結果不擇一，CLI 再執行共用 URL 配對。ReportGenerator 歷史入口與原測試已於 WP7 E 移除；ReviewResultGenerator 與其測試已於 WP8 移除；新檢視器／共用 review／md 模組只接受嚴格 2.2（R18 起 2.3、R19 起 2.4 亦接受）。見 ADR 0015／0016。

### screentrace-viewer

WP7 新單檔檢視器；TypeScript 7.0.2／esbuild 0.28.2 僅建置期，執行期無 UI 框架。Java SingleHtmlReportGenerator 嚴格驗證 2.2／2.3／2.4，僅注入資料並驗證建置 script 雜湊。單檔 file:// 不 fetch 任何資源；CSP style-src unsafe-inline 依 v1.5 授權，script-src 僅雜湊，srcdoc sandbox 不含 allow-scripts。E 已移除舊 ReportGenerator 與 server。B 自製 SCC 分層；C srcdoc 及全部樣式／來源面板；D review 共用模組；E API 頁。資料／版本契約見 REVIEW_STATE_CONTRACT，設計見 ADR 0019–0021。

### WP8 本地 review md

shared/review-md 與 strict-graph 供瀏覽器／Node 共用，建置同時提供 ESM artifact。Acorn 8.18.0 MIT 只解析輸出運算式的內容邊界，不執行。`main.ts` 以 Blob 下載（`screentrace-review.md`）和檔案選擇器讀本地內容（原 md-controls 已併入）；R17 起 `progress-file.ts` 以 File System Access API 自動寫入使用者選擇的 md 進度檔，檔案 handle 存於 IndexedDB（ADR 0086）；通過最後附錄／已知鍵／決策／大小／SHA 驗證後才原子更新目前狀態。指紋不同／orphan 保留決策並提示，不猜測改名。正文／機器區隔離、格式、排序與容量見 REVIEW_MD_CONTRACT、ADR 0022–0025；元件庫覆寫已於 WP9 接入同一共用狀態模型。

### WP9 元件庫選用與覆寫

CLI LibraryStore／LibraryCommands 使用工作區內容 SHA-256 定址、專案明確綁定／解除與 --replace；ComponentLibrary 在 report 邊界以打包的 draft 2020-12 Schema 驗證，不改 core。Java analyze／report 只注入選用 manifest 與摘要；viewer／Node 共用 library 精確比對／kind 涵蓋率與 review 可逆來源分區。外庫覆寫保留 orphan，不參與有效建議／API。md 動態 v1/v2 與同一分區往返。（R17 起 viewer 忽略元件庫與覆寫，`matchLibrary` 已無呼叫端；md 匯出固定 v1，v2／v3 僅匯入相容；Java 端驗證與注入不變。）契約見 REVIEW_STATE_CONTRACT／REVIEW_MD_CONTRACT；設計 ADR 0027–0031。WP10 合成整合驗證見下節。

### WP10 合成來源與整合驗證（歷史紀錄）

WP10 當時使用自行撰寫的 source-only 分析資料，不是 Maven 模組或可啟動系統。coverage.json 以要求編號、檔案及原始 token 清單覆蓋 WP2–WP5。CLI 測試透過現有 analyze 入口使用隔離來源／工作區，綁定虛構 manifest，兩次經 adapter／嚴格 2.2／capture／pack／SingleHtmlAnalysisWriter，保存實際產物供 Node 使用；沒有替換 payload 的測試捷徑。每份目標來源分析前後 SHA-256 相同。

screentrace-viewer/test/synthetic-project.e2e.mjs 直接讀取 Java 產物，Node md 決定性與 file:// 標記、下載、清暫存、匯入還原共用正式資料與模組（預設只跑 Chromium，`ST_BROWSERS` 可加 Firefox／WebKit；R17 起測試改為確認沒有元件庫／覆寫 UI 且 md 為 format_version 1，也不再綁定虛構 manifest）。預覽比較限定同次測試的相同 Chromium／viewport／字型環境；沒有跨環境圖片 golden。完整圖／預覽／HTML 不忽略任何欄位，md 只正規化 generated_at。

本輪只含 fixture、決定性、E2E、USER_GUIDE／README／架構文件；既有 security.yml 已涵蓋新增 Java 與 *.e2e.mjs，不修改 CI、效能、格式化或相容入口。決定見 ADR 0032；使用步驟與實際合成報表截圖位置見 USER_GUIDE。

R3 WP19：畫面顯示名稱由 viewer names.ts 單一決定，唯一 title → 唯一 h1 → 人性化 view basename，重名追加主要 URL／穩定序號。卡片只顯示名稱與主要 URL，來源保留於右欄／檔案樹；display graph 不修改 canonical graph 或 md，見 ADR 0038。

R3 WP17／WP20：JspTagFileExpander 在 screentrace-parser-jsp 依已證明 tagdir 與呼叫屬性展開，保留呼叫／定義證據、循環與深度限制。僅已知字面屬性的 ${fn:escapeXml(var)} 做 XML 跳脫代入，動態屬性／未知函式保持資料及未解析邊界；不執行目標碼。Spring adapter 的 SpringControllerReturns 以 JavaParser 提取每個 return，保留 guard、來源與 INFERRED／AMBIGUOUS；經端點／handler 投射畫面邊，AJAX 不當成導頁。

R3 WP20：overview.ts 在 viewer 依相同連結目的／名稱／屬性跨至少兩個且 ≥50% 畫面計算全站導覽，混合關聯保留非導覽觸發者；canonical graph 與 schema 不變。總覽採穩定 ID 排序格狀座標、卡片間走廊正交路徑與進出邊 hover；聚焦將全站導覽另分組，未解析目的合併且保留所有觸發／證據。labels.ts 共用可讀元件標籤，diagnostics.ts 為每個現有代碼提供中文收合分類，英文與完整來源置技術明細（diagnostics.ts 與診斷抽屜已於 R17 移除，診斷只留在圖與 md §7）。主要 URL 先選直接 render 的路由，再選入站路由；全部候選仍保留。見 ADR 0039。

R4 UI1：shell-ui.ts 只建立本地 SVG 圖示與外殼控制元件，main.ts 組織頂部導覽／左側畫面脈絡／右側空狀態；診斷與元件庫原內容移至本地 dialog（兩者皆於 R17 移除）。CSS 變數提供系統字型與 AA 色彩，不載入外部資源。md-controls（已併入 main.ts）只更換檔案選擇的呈現入口，共用格式／決策／API 模組不變；見 ADR 0040。

R5 WP23：總覽改由流程邊（不含全站導覽與自我迴圈）做 sorted DFS 去回邊、DAG 最長路徑分層與重心排序；無流程關聯者獨立置右欄。保留卡片間走廊路由與聚焦版面，全站導覽只疊加較淡的線；>150 畫面或 >600 關聯使用原格狀保護。見 ADR 0049。單一 HTML 的 application.path 不注入，但指紋仍來自完整 canonical graph，見 ADR 0048。

R6 WP24–WP25：capture 縮圖為決定性的640px PNG，reader保留格式／範圍驗證。總覽卡片80%為縮圖，擴大既有走廊格距。prototype.ts 以原單一 sandbox iframe 顯示完整靜態文件，依原寬度縮放及內容高度撐高；FLIP使用父頁WAAPI300ms，reduced-motion直接切換。prototype-history.ts只在記憶體保存畫面與捲動位置，canvas保留平移縮放；流程視圖為明確切換入口（R17 已移除流程視圖）。所有預覽文字仍經DOM及textContent顯示，inert-document先中和會預載的屬性再由DOMParser解析，offline-css沿用本專案capture的資源token掃描，僅允許嵌入資源、遞迴隔離data CSS，另有iframe CSP。父頁攔截點擊／送出與鍵盤，目標腳本移除且sandbox無allow-scripts；WP25僅提示，不執行WP26模擬。canonical graph、review/md/API規則與指紋不變；見ADR0050／0051。

R6 WP26：simulation.ts 為純圖規則，exact preview path→元件→行為，保留全部候選／未知分支與來源證據，不執行條件。simulation-ui.ts 將效果轉為原型導覽、原生表單驗證／可能的 SERVER 訊息、既有 MODAL 覆蓋層及不發送的 API 提示；覆蓋率以真實靜態 DOM 計算，未配對／缺失文件不隱藏。WebKit 阻擋 sandbox 內父頁事件回呼，simulation-surface.ts 使用精確 DOM 矩形的父頁原生控制與暫時值同步，規則共用、目標 HTML／腳本不進父頁，原 iframe 保持無 allow-scripts。模擬狀態僅記憶體，重置重建；canonical graph、review/md、API 推導及指紋不變。見 ADR0052。（R17／ADR 0085 起表單一律視為通過檢核送出，不再做原生表單驗證；覆蓋率統計已移除。）

WP26驗收呈現補強（ADR0053）：操作模式以元素摘要為主，計算樣式收合、檢查模式保留樣式優先。送出結果窄條有高度上限及內部捲動，每個候選白話原因與完整證據分離、技術細節預設收合。覆蓋率分成互斥的圖支持行為／可直接輸入欄位／無法確認三類；不改推導、圖、review或md。（操作／檢查模式已於 R11 移除；元素摘要、樣式、覆蓋率與技術證據展開於 R17 移除。）

## R7 展開來源錨點

Java JspTagFileExpander 在原始檔案分組開啟標籤，臨時書籤保存來源鏈；書籤不進入任何輸出，也不參與 StableGraphIds、名稱、事件或檢核解析。展開後清除書籤，JspProjectParser 將旁表中的錨點加入元件 attributes.expansionAnchor。doBody 內容保留呼叫者的位置與同行序號。

capture 在 annotateSource 原文階段使用同一行號／序號规则，自訂 tag 展開時傳遞呼叫鏈。分組名稱轉小寫，但 tag 檔案查找保留原始名稱大小寫，避免大小寫不敏感檔案系統產生不同來源字串。componentLinks 僅在同畫面精確錨點相等時標記 ANCHOR；唯一候選為 INFERRED，多候選為 AMBIGUOUS 全列。無錨點候選時依既有 ID／name／field／來源證據標 HEURISTIC；移除無來源的同標籤第一筆猜測。

PreviewElement 增 optional expansionAnchor、matchBasis（ANCHOR／HEURISTIC）。PreviewCaptureReader 與 viewer 的 `requirePreview`（contracts.ts）驗證已知值、同畫面全部錨點候選與解析狀態。capture 原始 HTML 保留 data-st-expansion-anchor；打包成展示用文件時移除這個重複的工具屬性，圖與 preview model 保留完整錨點。原始 capture 文件、身分與安全處理不變。

Java 與 Node 仍有獨立 tag 展開器；共用 docs/examples/expansion-anchor-vectors.json，配合 CLI 整合與真實專案唯讀驗收降低漂移。WP29 的未對應原因分類已於下節實作。

## R7 WP29 預覽原因契約（OQ-018）

PreviewElement.unmappedReason 是可選的五類字串：NO_GRAPH_COMPONENT、AMBIGUOUS_CANDIDATES、ANCHOR_MISSING、DYNAMIC_OR_UNRESOLVED_SOURCE、OTHER；只用於 a/button/form/select/input/textarea 且元件未唯一對應。capture 配對完成後記錄，reader／viewer 拒絕未知值、已對應元件或非可操作元素誤用。舊預覽 fixture 缺少此欄位仍可讀取；新 capture 為適用元素輸出原因。沒有 graph schema 改動。

已對應但無法模擬的原因只由 viewer 推導，不寫入 unmappedReason。simulation.ts 的 assessSimulation 呼叫原 simulate／canSimulate，並共用 callback-root、事件適用、證據解析與 effect 判定；simulation-ui.ts 的 elementSimulationAssessment 統一 DOM 彈窗可用性與原生輸入條件；畫面／專案統計、右欄及點選提示使用同一 assessment（R17 移除統計後，`elementSimulationAssessment` 目前沒有呼叫端）。每個未知元素恰歸一類；原生可編輯欄位排除於未知分類，無行為與已記錄行為的歧義／目的未解析／類型或事件不支援用中文兩層呈現。見 ADR0055。

R7 決定性補強：capture 在元素樣式／bounds 量測前，先觸發版面、於 Node 有界輪詢各 FontFace 是否仍 loading；目標 JavaScript 始終停用。字型完成或失敗的 fallback 才記錄，5 秒逾時維持 capture 失敗診斷。沒有改寫或正規化原始 computed-style 數值，詳 ADR0055。

## WP69 公開應用流程修復

Spring adapter 的 `SpringWebFlowContribution` 只讀取登錄的 flow XML，將 entry、view-state、transition 與 submitter 事件投射到既有 framework-neutral graph；缺少／循環來源保留診斷。Spring ViewResolver 增加 properties，ModelAndView 增加受限制的常值 setter 追蹤。Struts 相對路徑支援 conventional legacy web roots。

JS AST 的來源 evidence 可攜帶固定操作 metadata（show/hide/toggle、setValue、message、reload、print、已識別日期元件）；viewer 以工具程式執行這些有界效果，不執行來源 JS。callback 分支維持人工選擇、未知值維持未知；pathname 前綴推導與已設定 context path 分開。預覽同一行的精確來源 ID 只在原候選集合內使用。schema 2.2、PreviewModel 2、資源邊界、review 與 API 規則不變。詳見 [ADR 0091](adr/0091-public-workflow-restoration.md)。

## WP70 — public workflow state and template projection

[ADR 0092](adr/0092-public-workflows-state-and-template-projection.md) adds bounded Thymeleaf URL normalization in the markup parser and physical HTML view correlation in the Spring adapter. Direct source-proven Spring Data paths emit INFERRED `simulationData` handler attributes and `simulationBindings` screen attributes. Capture emits graph-derived inert template bindings; the viewer stores demonstration CRUD state in a payload-scoped WeakMap, retaining preview records across cloned rows and refreshing same-screen returns. No target source, backend, database, review or graph is mutated. Graph 2.2 / Preview 2 and all existing assertions remain unchanged. Returned inline confirm gates continuation; common preview lookup narrows only within original anchor candidates. Snapshot CSS settles animations at a deterministic completed frame while ordinary hidden content stays hidden.

## WP72 有限工作流程語意

來源掃描以安全常值 web.docbase.dir 限定有效 web root。相對腳本／請求／預覽資源使用 canonical graph 的 GET 渲染鏈或直接公開頁 alias 目錄證據；多目錄與私有模板不猜測。JavaParser 保留有限 alias 賦值分支及 unresolvedReturnCount，Acorn 產生 callback、文字、樣式及選項條件效果。ModelFeedback、simulationData conditional 與多 readAll bindings 沿用既有 attributes／evidence 擴充點；Graph 2.2、Preview 2 不變。capture 僅投影有證據的模板標記，viewer 執行工具自己的狀態機，modal 移動原節點並還原，避免 duplicate ID。詳細邊界見 [ADR 0093](adr/0093-public-completeness-workflow-repairs.md)。

### WP76 來源編碼、片段、Security processor 與 DTO 示範契約

JSP 宣告編碼由 scanner 的受限位元組讀取處理，非 UTF-8 metadata 經 SourceEncoding evidence 進圖；capture 僅轉換產出，保留來源位元組。Thymeleaf 的具名片段、Struts 代理／具參數 action 鏈、Spring Security DSL 均在各 adapter／parser 貢獻既有圖節點與證據，不進 Core。

有限 JavaScript workflowGate／display／class／confirm 操作與 DTO scalar 欄位契約由同一圖供 viewer 消費。DTO contract 的 scope 為 submitted-fields-only，認證、session、SQL、關聯、日期計算仍未知；未選列的更新只顯示來源正常目的且明示未回放資料。來源條件未知時保留所有候選，巢狀候選可直接選取。決定與邊界見 [ADR 0095](adr/0095-public-batch5-workflow-repairs.md)。

### R18 第一階段驗收補正

依 [ADR 0099](adr/0099-r18-review-corrections.md)，schema 2.3 的 SCREEN attributes.audienceSummary 僅供顯示，原始 audience 保留且逐條記入 evidence；supersedesScreenId 識別拆分前決策的 orphan。Context 同一性只在唯一 Provider、相同 setter 寫入與回傳區域值、同 Context 消費端的來源證據成立時使用；未知與反向案例不修剪。既有 schema、決策鍵與 md v1 不變。

### R18 第二次驗收補正

同 Context／同 hook／唯一 Provider 的來源 audience 與行為 guard 可用於目的變體投影；Context setter 或已知 writer 會使舊身分事實失效，修改後僅使用 OQ-037 窄證據。固定路由的原始 useLocation pathname 及字面陣列 includes 可求值，轉換值、參數路由與 splat 保持自由。SCREEN attributes.audienceOriginal 與 evidence 保存完整原式；ReactAudienceTarget evidence 保存每個目的的條件，供模擬選擇清單顯示。共用元件的投影鍵納入目的變體與條件，避免第一次記錄的行為流入其他身分。欄位契約與 schema 版本不變；見 [ADR 0100](adr/0100-r18-context-navigation-and-route-facts.md)。

R18 WP81：React handler/load 的字面 prop 分支與渲染層共用確定性 evaluator；state 初值不作常值。有限物件分派表最多 20 屬性，未知 key 為 INFERRED，全 key 迭代須有同物件 Object.keys／for…in 證明。ReactDispatchTable evidence 隨跨函式傳遞，後端 matching 保留其推定狀態。audience 比對鍵保持正規化，顯示使用 optional 原式並省略未登入時必成立的 optional 子句。見 [ADR 0101](adr/0101-r18-dispatch-props-and-optional-display.md)。

R18 WP82：SpringBootAnalyzer 明確啟用 Spring API 的字面路徑優先與有設定檔的 Boot 預設 context；傳統 JSP／MVC／Struts 入口不變。SpringExternalCalls 以唯一 Security builder 或 XML 等價設定的公開＋CSRF 忽略雙證據，為無 caller 端點加附註 metadata；不更動 ApiUsage、D4／D5、md、決策鍵或 schema。兩個設定來源在 API 頁顯示。詳見 [ADR 0102](adr/0102-r18-spring-api-paths-and-external-call-notes.md)。

## R78 功能分組、後端呼叫鏈與 md 系統分析章節

功能分組由 viewer 的 `shared/features.ts` 依圖中既有資訊推導（Struts module、處理程式類別、Tiles 定義前綴、網址前綴），不寫入 Application Graph；review state 以功能 key 保存功能標注，畫面未個別標記時繼承。`screentrace-parser-jsp` 的 `BackendCallChains` 以 JavaParser 追蹤處理程式經欄位呼叫的專案類別（最多 4 層），結果寫入 HANDLER 的 `backendCalls` attribute 與 `BackendCallChains` evidence，schema 不變；Spring 與 Struts adapter 完成分析後套用。md 的 §8～§11 由 viewer 共用模組產生。見 [ADR 0156](adr/0156-r78-features-backend-calls-and-system-md.md)。

## R79 顯示欄位與預覽可信度

印出資料的元素以 core 元件 kind `DISPLAY_FIELD` 表示（`ComponentKind` 新增值，schema 不升版），由 `screentrace-parser-jsp` 的 `DisplayFields`（JSP、Thymeleaf）與 `screentrace-js` 的 React 渲染器產生，attributes 含 `expression`、`property`、`displayName`、`labelSource`。元件 ID 沿用既有規則，capture 不需新增對應。viewer 的預覽可信度標示只讀 capture 既有的 `data-st-demo-*`、`data-st-conditional` 與預覽元素資料。見 [ADR 0157](adr/0157-r79-display-fields-and-preview-trust.md)。

## R81 系統自動作業

Spring adapter 的 `SpringBackgroundJobs` 把 `@Scheduled`、`@EventListener`／`@TransactionalEventListener` 與 `ApplicationRunner`／`CommandLineRunner` 建成 HANDLER，attributes 含 `trigger`、`triggerText`（白話執行時機）、`triggerExpression` 與選填的 `triggerNote`、`triggerProperty`、`eventType`、`eventPublishers`；在 `BackendCallChains` 之前套用，因此作業也有後端呼叫鏈。schema 不變。viewer 的 `shared/jobs.ts` 讀取這些 attributes，API 頁列為「系統自動作業」分組（不計入 API），md 為 §12。見 [ADR 0159](adr/0159-r81-background-jobs.md)。

## R82 資料狀態變更

`BackendCallChains` 追蹤時記錄 setter、builder 與欄位指定寫入的專案列舉常數，寫入 HANDLER 的 `stateChanges` attribute（含該列舉全部常數與前端對照文字）；`StateLabels` 以 `screentrace-js` 的 `state-labels` 模式擷取前端字面對照，所有對照一致才採用。viewer 的 `shared/states.ts` 依列舉彙整，API 頁列為「資料狀態」分組，md 為 §13。schema 不變。見 [ADR 0160](adr/0160-r82-state-changes.md)。

## R96 背景作業共用化

`BackgroundJobs`（原 Spring adapter 的 `SpringBackgroundJobs`）與 `ScheduleText` 移到 `screentrace-parser-jsp`，Spring 與 Struts 管線都套用；另認得 XML `task:scheduled`、TaskScheduler／ScheduledExecutorService 呼叫、Quartz Job 與 `@Async`（觸發種類 `ASYNC`）。見 [ADR 0171](adr/0171-r96-more-background-jobs.md)。

## R121 外部服務、資料庫與後端規則

`screentrace-parser-jsp` 的 `io.screentrace.parser.backend` 在兩個 adapter 產生圖之後由 `BackendResources.enrich` 套用，只讀原始碼。`TextFlow` 逐句組合字串，`Calls` 找出送往資料庫與其他伺服器的呼叫，`Reach` 反查會走到該處的處理程式與 JSP；`ExternalServices` 與 `DatabaseSchema` 再合併 WSDL、型別、建表檔與對應檔。

Core 新增節點類型 `DATABASE_OBJECT`、`DATA_SOURCE` 與關聯類型 `ACCESSES`；外部服務沿用 `INTEGRATION` 與 `CALLS`。結構化內容以固定鍵順序的 JSON 字串放在 attributes，schema 版本不變。HANDLER 另有 `serverChecks`、`accessRules`、`calculations` 與未解析的呼叫，ENDPOINT 有網址規則的 `accessRules`。帳號、密碼與權杖在 `Secrets` 移除，不進入圖。

viewer 由 `shared/backend.ts`、`shared/rules.ts` 讀取並驗證這些 attributes，`backend-view.ts` 供 API 頁使用，`schema-page.ts` 為 Schema 頁。見 ADR [0198](adr/0198-external-services.md)～[0202](adr/0202-checks-and-access-rules.md)。

## R122 md 正文與交付資料夾

`shared/md-body.ts` 把每個項目寫成一個區塊並管理短代號與來源檔名；`shared/review-md.ts` 組成單一 md 並負責附錄 A 與匯入；`shared/delivery.ts` 以同一組區塊組成交付資料夾，跨檔的代號自動加連結；`shared/zip.ts` 寫出不壓縮的 ZIP。見 ADR [0203](adr/0203-review-md-blocks.md)～[0205](adr/0205-delivery-folder.md)。
