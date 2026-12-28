# 分析人員操作指南

本指南供負責設定、分析、報表交付與元件庫管理的人員使用。需求方的操作說明見[報表使用指南](USER_GUIDE.md)。

## 分析一個專案

```sh
./bin/screentrace <專案路徑>
```

不需要事先設定。可使用絕對路徑、相對路徑或 `~/`；結果寫入 `<ScreenTrace 根目錄>/analyze/<專案資料夾名稱>/`（已設定分析結果根目錄時改寫入該目錄），完成後自動開啟報表。路徑不存在時以結束碼 2 顯示「找不到專案資料夾」。若該輸出資料夾已存放另一個來源資料夾的分析結果，會以結束碼 2 停止分析，不覆寫既有結果；請先移除或改名該資料夾。偵測到 Struts 2 時以結束碼 2 顯示 `UNSUPPORTED_FRAMEWORK` 訊息、不產生任何結果；選單中則顯示訊息後回到選單。原始專案保持唯讀。Windows 請執行 `bin\screentrace.cmd <專案路徑>`。

環境不完整時可先執行 `./bin/screentrace doctor`（Windows：`bin\screentrace.cmd doctor`），檢查 Java、Maven、Node、Playwright Chromium 與 JS parser；缺項時以結束碼 1 列出，再執行 `setup` 補齊。

不帶參數執行 `./bin/screentrace` 時，從選單「分析專案」（未設定專案根目錄時直接輸入路徑，設定後從根目錄的子資料夾挑選，或選「輸入其他路徑…」）分析完成並顯示摘要後，會詢問是否開啟報表：Enter 開啟、Esc 回到選單；兩者都會回到選單。選單的「開啟報表」直接開啟。

## 設定（選用）

在可互動的終端機執行下列指令，或從選單選「設定」，再選「專案根目錄」或「預設瀏覽器」：

```sh
./bin/screentrace config
```

### 專案根目錄

需要經常從同一個資料夾挑選專案時，依提示設定專案根目錄與分析結果根目錄。設定後，不帶參數執行 `./bin/screentrace` 選單的「分析專案」會列出根目錄下的子資料夾，並可使用：

```sh
./bin/screentrace analyze <專案名稱>
./bin/screentrace report <專案名稱>
```

`analyze` 讀取設定的專案並產生圖與預覽資料，只印出報表路徑、不開啟瀏覽器，適合腳本使用；`report` 以既有分析重新產生可離線開啟的單一 HTML。`analyze <路徑>`（參數含 `/`、`\` 或以 `~`、`.` 開頭）不需設定，直接分析該資料夾並只印出報表路徑。

未設定專案根目錄時使用 `analyze <專案名稱>`／`report`：在互動終端機會先請你設定專案根目錄與分析結果根目錄；沒有互動終端機時以結束碼 2 提示改用 `<專案路徑>` 或執行 `config`，不會等待輸入或輸出堆疊追蹤。

### 預設瀏覽器

清單只列出這台電腦偵測到的瀏覽器與「系統預設」：macOS 檢查 `/Applications` 與 `~/Applications` 的 Google Chrome、Microsoft Edge、Firefox、Safari；Windows 檢查 App Paths 登錄或常見安裝路徑的 `chrome.exe`、`msedge.exe`、`firefox.exe`。選擇存在 `~/.screentrace/config.json` 的 `browser` 欄位；舊設定檔沒有這個欄位仍可讀取。

開啟報表時使用設定的瀏覽器；沒有設定（或設定的瀏覽器已不存在）時依序使用 Chrome、Edge，都找不到才用系統預設瀏覽器。報表的自動存檔只支援 Chrome／Edge，用其他瀏覽器開啟時 CLI 會提示「不支援自動存檔，請用『下載單一 md』保存」。指定瀏覽器開啟失敗時改用系統預設瀏覽器，再失敗則請直接開啟 CLI 印出的 HTML 路徑。

## 管理元件庫

R17 起報表與 md 不顯示元件庫建議與覆寫；以下指令仍可驗證與保存 manifest，供日後使用。只匯入經 JSON Schema 驗證的 manifest。範例 manifest 是虛構資料，僅供格式參考。

```sh
./bin/screentrace library validate <manifest.json>
./bin/screentrace library import <manifest.json>
./bin/screentrace library list
```

不帶 `--project` 的匯入只會驗證並儲存，不會選用。指定專案才會綁定：

```sh
./bin/screentrace library import <manifest.json> --project <專案名稱>
```

同一專案只能綁定一份元件庫；再次綁定會更換。解除綁定：

```sh
./bin/screentrace library unbind --project <專案名稱>
```

相同名稱與版本但內容不同時，預設拒絕覆蓋。先比較 manifest，再明確使用 `--replace`；更換內容後，受影響專案需重新產生報表。`library list` 顯示已儲存項目的名稱、版本與內容摘要前 12 碼，以及各專案目前的綁定。

## 交付前檢查

1. 確認圖、預覽與單一 HTML 均來自同一次分析。
2. 在同一環境重跑分析與報表，確認決定性輸出一致；時間戳等契約明定欄位除外。
3. 檢查報表大小；超過 100 MB 會警告，仍需確認傳遞方式與使用者設備可正常開啟。
4. 搜尋 HTML 與 md 輸出，確認沒有專案根目錄、分析輸出目錄、使用者家目錄或其他本機絕對路徑。
5. 確認 context path 的值與來源已呈現在證據中；未設定時不可自行猜測。
6. 對照需求方的[報表使用指南](USER_GUIDE.md)，確認可找到畫面、試操作、標記，並在 Chrome 中設定進度檔與交付 md。

## 疑難排解

### 角色

沒有設定 `personas` 時，分析器會自動建議角色：

- **React 專案**：依路由守衛的身分條件建議（未登入、各角色值）。前端沒有角色值的中文對照時，若建立該角色帳號的畫面標題是「建立〇〇帳號」這類寫法，報表以〇〇稱呼並註明來源。
- **Spring MVC／JSP 專案**：讀 servlet 過濾器或攔截器（實作 `Filter`、`HandlerInterceptor`，或繼承 `OncePerRequestFilter`、`GenericFilterBean`）中「路徑前綴＋工作階段屬性＋轉到登入頁」的存取規則，例如 `/admin` 開頭、`/admin/login` 以外的網址需要 `session.operator` 為 true，否則轉到 `/admin/login`。依此建議兩個角色：「一般用戶」（屬性未設定，從 `/` 開始）與登入後的角色（屬性為 true，從登入頁開始，名稱取自登入頁 `<h1>` 去掉「登入」，例如「後台管理員」；取不到時為「管理者」）。只有受保護網址會呈現的畫面標記需要該屬性，登入頁標記為未登入；預覽與元件也依此判斷，例如登入頁不顯示只有登入後才有的導覽列。角色流程直接依 Spring 的端點、轉址、連結與表單計算。只採用唯一一條規則；有多條規則、使用 Spring Security 設定或依資料庫判斷權限時不會建議。

自動建議的描述以「自動建議」開頭並寫出依據，保留在圖中供追溯，但報表不顯示；報表只顯示分析人員設定的 `description`。要使用正式名稱或更精確的條件，照下方方式設定後重新分析，手動設定會取代建議（目前只支援 React 畫面，見下段）。

在 `~/.screentrace/config.json` 的 `personas` 中依專案路徑設定角色。`personas` 與 `contextPaths` 只在已用 `config` 設定專案根目錄（且該資料夾存在）的 config.json 中生效；任一角色格式錯誤時整份設定會被略過，以 `<專案路徑>` 分析時連設定的分析結果根目錄也不採用。手動設定的角色目前只套用於 React 專案，其他專案會警告並略過（Spring MVC／JSP 專案請使用自動建議的角色）。先設定空陣列 `[]` 並分析一次，可在圖中的 `application.personaDimensions` 查看條件維度。

```json
"personas": {
  "/workspace/reservio": [
    {"id": "guest", "name": "訪客", "description": "尚未登入的訪客", "startPaths": ["/"],
     "facts": [{"text": "loading", "truth": false}, {"text": "me", "truth": false}]},
    {"id": "customer", "name": "顧客", "description": "已登入的一般會員", "startPaths": ["/"],
     "facts": [{"text": "loading", "truth": false}, {"text": "me", "truth": true},
               {"text": "me.role === \"ROLE_USER\"", "truth": true}, {"text": "me.mustChangePassword", "truth": false}]}
  ]
}
```

限制：每個專案最多 8 個角色；`id` 須符合 `^[a-z][a-z0-9-]{0,31}$` 且不重複；`name` 最多 40 字；`facts` 為 1–32 筆，每筆 `text` 最多 200 字、`truth` 為布林值；`startPaths` 可省略（預設 `["/"]`），1–8 筆且都以 `/` 開頭。違反限制時，以專案名稱分析（`analyze <專案名稱>`、選單）會顯示「專案 … 角色 … 欄位 … 無效」；以 `<專案路徑>` 分析時不顯示錯誤，整份設定直接被略過，請改用專案名稱分析確認設定。

`description` 可省略，是報表上說明這個角色的一句話（最多 80 字）；沒有寫時報表只顯示角色名稱。條件本身在報表中列在「判定條件」。

`PERSONA_CONTRADICTORY` 表示角色條件矛盾，該角色被略過；`PERSONA_FACT_UNMATCHED` 表示條件未出現在畫面或導覽條件中；`PERSONA_DIMENSIONS_TRUNCATED` 表示維度超過 64 個，只列前 64 個。角色之間的轉換不在本次範圍。

分析摘要會逐一印出各角色的可達、可能、未到達與未判定導覽數量。報表在圖中有角色時才顯示角色功能：

- 每個角色在整份報表使用固定的淡底色（依角色順序：藍、琥珀、綠、紫；多個角色共用的畫面淡青，角色流程都走不到的畫面為中性灰）。
- 畫布總覽依角色分區；畫布左上角的角色按鈕把畫布換成該角色的流程圖（由左到右依步數排列，只顯示會走到與可能走到的畫面），清單也改成依步數列出。
- 功能地圖與左側「功能」清單先依角色、再依功能分組；預覽工具列標示畫面所屬角色。
- 「角色」分頁顯示所選角色的走到的畫面、判定條件、起點與流程看板；「全部角色對照」從右側滑入。報表不顯示角色走不到或不適用的畫面。

報表只讀 `application.personas`，不重新計算；要改變結果，請調整設定後重新分析。

### Spring MVC／JSP 的流程推論

報表的畫面與模擬依原始碼推論，以下行為都保留來源證據，可在 `application-graph.json` 追溯：

- **狀態畫面**：JSP 以 `${狀態欄位 eq 'X'}` 這類條件切換內容，且有送出按鈕把狀態改成下一個值時，每個狀態成為獨立畫面（例如待核保／核保中／核保通過）；共用同一個 JSP 的其他畫面（例如客戶看的明細）也會分出相同的狀態。
- **請求模式**：同一個 JSP 依模型屬性是否為空切換內容（例如 `${empty form.previousId ? '投保' : '續保'}`），且能從 handler 證明不同網址分別帶入空值與非空值時，分成兩個畫面，名稱取自頁面 `<h1>`。
- **模型事實**：handler 依 servlet 路徑設定的布林模型屬性（例如 `adminPage`）與由它推得的屬性（例如 `customerAccess = !adminPage && …`），決定共用 JSP 在各畫面顯示哪些元件、條件式連結前往哪裡。
- **正常流程**：handler 中沒有被 `if`、`catch`、`switch`、迴圈包住的回傳視為正常流程，模擬時直接前往並在狀態列列出其他可能。
- **工作階段事實**：來自上方角色段落的存取規則。

無法證明的部分（服務呼叫結果、資料庫狀態、多條規則）不會猜測：角色流程中標為「可能走到」，模擬時保留候選讓使用者選擇。

### md 的遷移目標（migration_target）

審查 md 的檔頭預設寫 `backend: "Spring Boot 4"`、`frontend: "Angular"`。要改寫或移除時，在 `~/.screentrace/config.json` 的 `migrationTargets` 依專案路徑設定，重新分析後生效：

```json
"migrationTargets": {
  "/workspace/shop": {"backend": "Spring Boot 3", "frontend": "React"},
  "/workspace/legacy": "none"
}
```

`"none"` 表示 md 不寫遷移目標。`backend`、`frontend` 都必須有值，每個 1～80 字、不含控制字元；格式錯誤時載入設定會失敗並指出專案。

### 缺少預覽或縮圖

確認分析輸出完整，再重新分析或執行 `report` 重建 HTML。若仍缺少，檢視 `application-graph.json` 與 `preview-model.json` 中的診斷；不要以空白預覽推斷原畫面沒有內容。

### React 預覽沒有套用樣式

React 畫面的預覽由原始碼靜態重建，會連結專案 import 的 CSS。來自套件的樣式（例如 `import 'bootstrap/dist/css/bootstrap.min.css'`）只有在專案已安裝 `node_modules` 時才找得到；找不到時寫入 `static-preview/diagnostics.json`，預覽仍會產生但沒有該樣式。ScreenTrace 不會替目標專案執行 `npm install`，請自行在目標專案安裝後重新分析。

若看到 `STYLESHEET_PACKAGE_MISSING`，代表 React 原始碼匯入了 CSS 套件，但前端目錄的 `node_modules` 找不到該套件；分析仍會完成，畫面詳情會列出缺少套件。可先在分析對象的前端目錄執行套件安裝（例如 `npm ci`），再重新分析。

React 預覽中無法靜態證明的文字顯示為「示例值」；只在特定條件出現的對話框預設關閉；`if (loading) return …` 這類分支在預覽中顯示一般狀態，但兩邊的按鈕都會列在右側欄。

### Context path 未設定

查看圖中設定證據。若工作區設定與伺服器設定均未提供，結果應明確顯示「未設定」；先取得部署設定，再重新分析，不要從 URL 外觀猜值。

CLI 與 API 頁的提示會指向 `config`，但 `config` 選單沒有 context path 項目；請直接在 `~/.screentrace/config.json` 的 `contextPaths` 以專案絕對路徑為鍵加入候選，例如 `"contextPaths": {"/workspace/shop": ["/shop"]}`（需先以 `config` 設定專案根目錄），再重新分析。

### 診斷代碼

R17 起報表不再顯示診斷與信心狀態。診斷的完整代碼、訊息、來源檔與行號保留在 `application-graph.json`；交給 AI 的 md 第 7 節「分析限制」列出 `UNRESOLVED`、`AMBIGUOUS` 項目與來源。報表只在受影響畫面顯示 JSF 未分析等提示，在 API 頁顯示 context path 提示。

### 路徑大小寫與符號連結

設定檔中的專案根目錄與輸出根目錄會在載入及儲存時解析為檔案系統提供的實際路徑；舊設定可保留大小寫變體或符號連結寫法，工具會在記憶體中正規化。執行 `config` 時若輸入與實際路徑不同，CLI 會顯示已採用路徑的中文提示。報表中的本機預覽資源會依實際輸出根目錄判定；真正位於輸出目錄外的資源仍會拒絕，並以「預覽資源位於分析輸出目錄之外，已拒絕」說明。請將該資源移入分析輸出，或修正產生預覽資料的來源；不要建立通往輸出目錄外的符號連結。

### CLI 沒有互動終端機

自動化流程建議直接使用 `./bin/screentrace <專案路徑>`，不需要設定或互動終端機。未設定時執行 `analyze`／`report` 會立即顯示「尚未設定專案根目錄。可直接執行 `./bin/screentrace <專案路徑>` 分析單一專案，或在終端機執行 `./bin/screentrace config` 設定專案根目錄」並以非零結束碼停止。

文件格式細節見[審查文件契約](REVIEW_MD_CONTRACT.md)、[審查狀態契約](REVIEW_STATE_CONTRACT.md)與[元件庫 Schema](schemas/component-library.schema.json)。
