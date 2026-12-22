# ADR 0195 以某個角色檢視頁面（Spring Security）

## 背景

ADR 0188 的角色來自自訂過濾器。使用 Spring Security 的專案以 `intercept-url` 與 `sec:authorize` 控制誰看得到什麼。

## 決定

1. `SpringSecurityAccess` 依 `intercept-url` 的順序，把畫面路徑適用的 `access` 運算式寫入 SCREEN 的 `securityAccess`；角色名稱取自專案內的選單文字、列舉或字面對應，沒有就顯示角色代碼。
2. 預覽在 `sec:authorize` 內的元素標上 `data-st-role-access`。
3. 預覽工具列可選角色；只計算 `hasRole`、`hasAnyRole`、`permitAll`、`isAuthenticated`、`isAnonymous` 與 `and`／`or`／`!`。其他運算式視為未知並保留顯示。
4. 選擇角色只影響顯示，不改變圖、審查結果或匯出檔。

## 後果

資料層權限（例如只能看自己的申請）不在這裡判斷。
