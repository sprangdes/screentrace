# ADR 0198 呼叫外部服務的位址與格式由原始碼推導

## 背景

有些專案以 SOAP 或 HTTP 向其他系統取得資料。原本的分析只到自己的 API 與後端呼叫鏈，看不到呼叫了哪些外部系統、送出與收到什麼，也就無法準備模擬伺服器。

## 決定

1. 每個外部作業是一個 `INTEGRATION` 節點：協定、服務、作業、位址（含來自哪個設定鍵）、namespace、SOAPAction、標頭，以及 Request、Response、Fault 的欄位樹（名稱、型別、必填、可重複、固定值或可能值、來源行號）。處理程式與 JSP 以既有的 `CALLS` 關聯連到它。
2. 格式依序取自：專案內的 WSDL 與 XSD、由 WSDL 產生的型別、傳遞資料的類別、程式自己組出的 XML／JSON，以及程式讀回應時用到的名稱。每份格式都標明來源；只由讀取的名稱反推的回應，註明實際可能更多。
3. 認得的呼叫方式：JAX-WS、Axis 1、Axis 2、Spring `WebServiceTemplate`、SAAJ、程式自組 SOAP、`RestTemplate`、`WebClient`、Feign、`HttpURLConnection`、Apache HttpClient、OkHttp。
4. 介面在外部套件、專案沒有 WSDL 或原始碼時，作業仍列出，格式標 `UNRESOLVED`，不依名稱猜測。
5. 只讀專案內的檔案。WSDL 的 import 不下載，也不連線任何服務。
6. 在報表中放在 API 頁的「外部服務」分組：使用者找「這個動作會呼叫什麼」時已經在這一頁，不另開頁籤。

## 後果

- 欄位、必填與固定值足以作為模擬伺服器的依據；模擬伺服器本身不在 ScreenTrace 內。
- `UNRESOLVED` 的作業需向對方取得 WSDL 或範例。
- 位址若在執行時才決定（資料庫、JNDI、環境變數），只列出設定鍵或運算式。
