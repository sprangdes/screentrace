# ADR 0194 頁面請求的其他結果、訊息、下載與資料狀態

## 背景

同一個請求可能成功、檢核不過、查無資料或業務例外。真實系統把這些訊息顯示在頁面上，報表原本只走成功路徑。

## 決定

1. **頁面結果。** `SpringPageOutcomes` 為 handler 寫入 `pageOutcomes`：model／flash 的訊息、`hasErrors()` 的欄位錯誤（依驗證群組，文字來自註記或 properties）、例外訊息，以及各自到達的畫面。登入、登出由 Spring Security 的成功／失敗處理器取得。
2. **顯示在原位置。** 預覽標出印出訊息的位置（`data-st-model-key`）、依訊息才顯示的區塊（`data-st-message-if`）與 `form:errors`（`data-st-error-for`）。沒有對應結果時不顯示這些區塊，所有流程狀態的畫面都一樣。
3. **改看。** 其他結果以「改看：…」列在狀態列；有條件的 `not empty X` 內容在畫面事實未知時也可切換（`data-st-alternative`）。查詢表單可改看查無資料。
4. **下載。** 設定 `Content-Disposition: attachment` 的 handler（含呼叫的工具方法）記為 `download`；報表顯示檔名並留在原頁。
5. **共用錯誤頁。** 抽象父類別與 `@ControllerAdvice` 的 `@ExceptionHandler` 也建立 handler 與畫面關聯。
6. **連結參數。** handler 把 `@RequestParam` 複製到表單物件時寫入 `requestModel`；點連結後，下一頁依參數顯示對應文字。只接受直接複製，或以該參數等於單一字面值為條件的複製。
7. **列的反向狀態。** 清單中的按鈕文字依該列資料二選一時，示例顯示兩列，各呈現一種。
8. **流程狀態延續。** 回到有流程狀態的畫面時，沿用這次操作最後看到的狀態。

## 後果

- 屬於 ADR 0186 的擴充：布林 model 屬性成為請求模式、`null` 欄位視為空值、以路徑變數載入的紀錄沿用該 id。
- 多個 handler 共用同一錯誤頁且其中一個沒有設定條件屬性時，頁內條件連結仍列出候選，不猜測。
