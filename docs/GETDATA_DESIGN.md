# getData 第二版設計：具名查詢（Named Query）

> 狀態：設計稿（2026-12-17，同日改為通用版），尚未實作。第一版的程式在 `org.gslab.datasource`、`getData{Taker,Executor,Distributor}`；
> 授權與政策見 [VALIDATOR_DESIGN.md](VALIDATOR_DESIGN.md)。

## 1. 目的

讓 HiBA 能讀工廠裡**真實系統**的資料（ERP、MES、QMS、WMS、SCADA），不只是我們自己寫的模擬系統。
第一版是照著模擬系統的條件做的：沒有認證、只有 HTTP GET、結果很小、各系統的欄位名稱直接丟給使用端。真實系統會碰到以下問題：

| # | 真實系統的情況 | 第一版的限制 |
|---|---|---|
| 1 | API 幾乎都要認證（API key、Bearer token、帳號密碼） | 只送 `Accept`、`X-HiBA-Node` 兩個標頭 |
| 2 | 有些查詢要用 POST，或根本沒有 HTTP API（SQL 資料庫、OPC UA、Modbus） | 只有 HTTP GET |
| 3 | 訂單表、歷史趨勢常有幾百 KB 到幾 MB | 結果壓縮後要在 20 KB 內（HiBA 訊息上限 30 KB） |
| 4 | 每套系統的欄位名稱都不一樣（`order_id`、`VBELN`、`OrderNo`…） | 使用端（例：工廠總覽頁）寫死模擬系統的欄位 |
| 5 | 資料擁有者要能控制「開放讀哪些資料」 | 只有路徑前綴白名單（`allow: ["/api/"]` 底下全部可讀） |

## 1.1 設計原則：通用，不綁任何一套系統

1. **程式裡不出現任何系統、資料表、欄位或網址的名稱。** ERP、MES、`orders`、`8300` 這些只能出現在各節點的設定檔與範例裡。
2. **系統之間的差異全部靠設定表達**：查詢、參數、欄位對應、值對應、上限都是設定；換一個工廠只改設定，不改程式、不重新發版。
3. **能力用介面擴充**：連接器（http、jdbc…）與標準型別都是可插拔的；新增一種不用改 hiba-core。
4. **預設值只是預設**：大小上限、保留時間、逾時都可以在 env.json 改，程式只放保守的預設值。
5. **文件裡的 ERP／MES／SO 編號都只是例子**，來自我們的模擬環境，用來驗證，不是規格。

## 2. 核心想法

**發起者不指定路徑，只指定「查詢名稱＋參數」。** 查詢怎麼執行、要不要帶認證、回傳哪些欄位，全部由**資料所在節點**的設定決定。

```
發起者：  { "source": "erp", "query": "orders.open", "params": { "since": "2026-12-01" } }
                         │
資料節點：  DataSources.erp.queries["orders.open"]
              → 連接器 http：GET http://127.0.0.1:8300/api/orders?status=pending&since=2026-12-01
                 帶上 credentials 檔裡 erp-api 的 API key
              → 欄位對應：order_id → orderId、customer → customer …
              → 回傳標準欄位＋雜湊
```

這一個改變同時解決第 1 節的五個問題：

| 問題 | 怎麼解決 |
|---|---|
| 認證 | 認證資料放在資料節點的獨立檔案，設定只寫名稱；不出現在任務訊息、log、鏈上，發起者也無法自己塞標頭 |
| 多種系統 | 對發起者都是「查詢名稱＋參數」；底下換成 http、jdbc，之後再加 opcua 都一樣 |
| 開放範圍 | 資料擁有者明確列出開放的查詢，沒列的就讀不到（比路徑前綴嚴，符合「只能加嚴」） |
| 欄位不同 | 查詢在資料節點就對應成標準欄位，使用端只認標準欄位 |
| 大資料 | 小結果照舊放在回應裡；大結果改走檔案傳輸（第 7 節） |

## 3. 設定格式

### 3.1 env.json `DataSources`（各節點自己的設定，自動更新不會覆蓋）

```json
"DataSources": {
  "erp": {
    "type": "http",
    "url": "http://127.0.0.1:8300",
    "credential": "erp-api",
    "queries": {
      "orders.open": {
        "method": "GET",
        "path": "/api/orders",
        "query": { "status": "pending", "since": "{since}" },
        "params": { "since": { "type": "date", "required": false } },
        "rows": "$",
        "returns": "Order",
        "fields": { "orderId": "order_id", "customerName": "customer", "status": "status", "orderDate": "order_date" }
      },
      "order.get": {
        "path": "/api/orders/{orderId}",
        "params": { "orderId": { "type": "string", "pattern": "^SO-[0-9]{6}-[0-9]{3}$" } },
        "rows": "$",
        "returns": "Order"
      }
    }
  },
  "mes": {
    "type": "jdbc",
    "url": "jdbc:sqlite:/home/abcd/factory/mes.db",
    "queries": {
      "workorders.bySo": {
        "sql": "SELECT wo_id, so_id, sku, status, due_date FROM work_orders WHERE so_id = :soId",
        "params": { "soId": { "type": "string", "pattern": "^SO-[0-9]{6}-[0-9]{3}$" } },
        "returns": "WorkOrder",
        "fields": { "woId": "wo_id", "orderId": "so_id", "sku": "sku", "status": "status", "dueDate": "due_date" }
      }
    }
  }
}
```

- **公告給 broker 的資源**改成 `dataSource: ["erp/orders.open", "erp/order.get", "mes/workorders.bySo"]`（來源/查詢），
  broker 才能在找節點時就知道「哪台有這個查詢」，不用派到資料節點才發現沒有。舊的 `["erp", "mes"]` 不再公告（第一版的 `path` 請求已停用）。
- **沒寫 `fields`**：原樣回傳該系統的欄位（不對應）。寫了 `fields`：只回傳列出的欄位（同時是一層欄位白名單，可以藏起敏感欄位）。
- **`rows`**：HTTP 回應裡資料列在哪（`$` 是整個回應；`$.data.items` 之類）。只支援簡單的點號路徑，不做完整 JSONPath。

### 3.2 認證檔 `~/HiBA/credentials.json`

```json
{
  "erp-api": { "type": "header", "name": "X-API-Key", "value": "…" },
  "sap":     { "type": "bearer", "token": "…" },
  "mssql":   { "type": "password", "user": "hiba_ro", "password": "…" }
}
```

- 權限 600，擁有者是執行 HiBA 的使用者（目前五台都是 `abcd`）；權限比 600 寬就拒絕載入並記 WARN。
- 自動更新不會覆蓋（和 env.json 一樣不在 jar 裡）。
- **限制**：能用 `abcd` 登入的人讀得到它，這和 env.json 一樣。之後可以改成用 TPM 封存（sealed），只有這台的 TPM 解得開；第二版不做。
- 認證資料**只在資料節點的連接器裡使用**：不進任務 Map、不進回應、不進 log（log 只寫認證名稱）。

### 3.3 請求與回應

請求（發起端，本機 HTTP API）：

```json
{ "serviceName": "getData", "requestName": "getData", "source": "erp", "query": "orders.open", "params": { "since": "2026-12-01" } }
```

回應的 `data`（在第一版的欄位上增加）：

| 欄位 | 說明 |
|---|---|
| `source`、`query`、`node` | 讀了哪個來源的哪個查詢、在哪台執行 |
| `returns`、`rows` | 標準型別名稱、筆數 |
| `json` | 結果（已依 `fields` 對應）；檔案模式時不放 |
| `file`、`localPath` | 檔案模式：結果檔名與在發起節點上的位置 |
| `sha256`、`verified` | 對應後的結果（UTF-8 JSON）的雜湊；發起端重算並比對 |
| `sourceSha256` | 來源系統原始回應的雜湊（稽核用：證明對應前讀到了什麼） |

## 4. 參數

**參數一律宣告型別，沒宣告的參數直接拒絕。** 這是防注入攻擊的主要手段。

| 型別 | 檢查 |
|---|---|
| `string` | 必須有 `pattern`（正規表示式）或 `enum`；長度上限 128 |
| `int` | 可設 `min`、`max` |
| `date` | `YYYY-MM-DD` |
| `datetime` | ISO 8601 |
| `enum` | 只能是列出的值 |

- **HTTP**：`{名稱}` 出現在路徑時逐段做 URL 編碼（`/`、`..` 會被編碼，跳不出路徑）；出現在 `query` 時做查詢字串編碼。
  替換後的路徑仍要通過第一版的路徑檢查。POST 的 `body` 是 JSON 範本，參數只能填在值的位置。
- **SQL**：只能用 `:名稱` 參數綁定（PreparedStatement），**不做字串拼接**；設定檔裡的 `sql` 不能有 `;`（只能一句），
  只接受 `SELECT`／`WITH` 開頭。
- 沒填的選填參數：HTTP 從 `query` 裡拿掉那一項；SQL 綁 `NULL`（查詢自己寫 `(:since IS NULL OR …)`）。

## 5. 連接器

| type | 第二版 | 說明 |
|---|---|---|
| `http` | ✔ | GET、POST；不跟隨轉址；逾時與大小上限沿用第一版；預設只能連本機（`allowRemote` 才能連別台） |
| `jdbc` | ✔ | **任何有 JDBC 驅動的資料庫**（SQLite、PostgreSQL、SQL Server、Oracle、MySQL…），程式碼只用標準 JDBC，不分資料庫寫特例。`url` 是 JDBC URL，帳密用 `credential`。連線設 `readOnly`，每次查詢有逾時與筆數上限。驅動 jar 放在節點的 `~/HiBA/drivers/`（不進 HiBA 的 jar，也不用重新發版）；jar 內只帶 SQLite 驅動。驅動 jar 要列 SHA-256 在 env.json，對不上就不載入 |
| `opcua` | 之後 | 用同一個連接器介面加；查詢＝讀一組 node id |
| `file` | 之後 | 讀匯出目錄裡的 CSV／JSON |

連接器介面：`Result run(Source, Query, Map<String,Object> params, Credentials)` → 原始內容＋資料列。
連接器用 Java `ServiceLoader` 載入：內建的 http、jdbc 在 jar 裡，其他種類可以做成外掛 jar 放在 `~/HiBA/connectors/`（一樣要列雜湊、走 jar 簽章規則），**新增種類不用改 hiba-core**。

## 6. 標準型別（給使用端）：由設定定義，程式不內建

**hiba-core 不知道「訂單」「工單」是什麼。** 標準型別是一份型別目錄（schema catalog），程式只負責「照目錄檢查與對應」：

```json
// ~/HiBA/schemas/*.json（或之後放上鏈，讓大家用同一份）
{ "name": "Order", "version": 1,
  "fields": { "orderId": "string", "customerName": "string", "amount": "number", "status": "string", "orderDate": "date" },
  "values": { "status": ["pending", "shipped", "cancelled"] } }
```

- 查詢的 `returns` 指向目錄裡的型別名稱；沒寫 `returns` 就原樣回傳（只套 `fields` 白名單）。
- `fields` 做**欄位名稱與值的對應**，兩者都是通用機制：
  `"status": { "from": "STAT_CD", "map": { "10": "pending", "待出貨": "pending" } }`、
  `"amount": { "from": "NETWR", "type": "number" }`。值對不上目錄的 `values` 時記 WARN、原值照回，不丟資料。
- 對不上的欄位不填（不是錯誤）。回應帶 `returns` 與型別 `version`，使用端可以檢查自己認不認得。
- **我們會提供一組範例目錄**（Order、WorkOrder、Lot、Inspection、Pick、Machine，來自模擬工廠），放在 `deploy/examples/schemas/`，
  是給人參考的範例，不是程式的一部分；別的工廠可以換掉或只用其中幾個。
- 型別目錄要大家一致才有意義。第二版放各節點的檔案；之後可以放上鏈（像 ServicePolicy 一樣用投票改）。

## 7. 大資料：改走檔案傳輸

| 結果大小（壓縮後） | 做法 |
|---|---|
| ≤ 內嵌上限（預設 20 KB，受 HiBA 訊息上限限制） | 照第一版放在回應裡（`bodyGzip`） |
| > 內嵌上限、≤ 檔案上限（預設 50 MB） | 資料節點把結果寫成 `getdata/<requestId>.json.gz`，沿用 getFile 的檔案傳輸（8088 埠、TPM 簽章、收檔目錄白名單）逐層送到發起節點；回應只放檔名、`sha256`、筆數 |
| > 上限 | 拒絕，請改用參數縮小範圍（例：加日期區間） |

- 發起節點收到後重算雜湊，`verified` 才是 true；HTTP 回應帶 `localPath`，使用端自己讀檔（和 getFile 一樣）。
- 收檔目錄要加上 `getdata/`（`ReceivePathPolicy` 的允許目錄），結果檔保留一段時間後自動刪除（預設 24 小時）。
- 上限與保留時間都可以設定：`GetData.inlineMaxKB`、`GetData.fileMaxMB`、`GetData.retainHours`（全域），單一查詢可以再設 `maxMB` 調低（只能比全域嚴）。
- **不做分頁協定**：查詢自己可以宣告 `limit`、`offset` 參數（就是普通的 int 參數），由使用端決定要不要分頁。

## 8. 授權與政策

- **服務名稱仍是 `getData`**，發起者角色、Validator 簽章、broker 本機執行的授權（`localExecution`）都照現在的規則。
- **查詢層級的等級**：鏈上 ServicePolicy 的服務名稱本來就是任意字串，不用改合約。
  Validator 依任務內容算出 `getData/<來源>.<查詢>`（例：`getData/erp.customers.all`），
  政策表有這一項就用它的等級，沒有就用 `getData` 本身的等級（目前 L1）。所以「讀客戶個資」可以設成 L2，不影響其他查詢。
  等級仍由 Validator 算、發起者不能填，符合 VALIDATOR_DESIGN 的設計原則 1、3。
- **資料節點自己可以更嚴**：查詢可以寫 `"disabled": true` 暫時關掉，不用改鏈上政策（第 2c 階段的本地安全政策）。
- **第一版的 `path` 請求直接停用（12-17 決定）**：第二版上線後只接受具名查詢，`path` 請求一律拒絕（回明確的錯誤訊息），
  `allow` 設定與路徑前綴檢查的程式一起拿掉。使用端（hiba_ctl `data`、總覽頁）在同一版改成用查詢。

## 9. 稽核（之後）

日誌裡的待辦「把讀取的雜湊記到鏈上」放在這裡：查詢可以設 `"audit": "chain"`，資料節點在回傳前把
`{requestId, source, query, params 雜湊, sha256, 時間}` 寫進鏈上的稽核合約。會增加寫鏈的負擔，所以只用在重要的查詢；第二版不做，先把欄位留著。

## 10. 實作階段

| 階段 | 內容 | 驗證（用模擬系統） |
|---|---|---|
| G1 | 具名查詢：設定解析、參數檢查、`fields` 對應、`rows`；http 連接器改用查詢；資源公告「來源/查詢」；停用 `path` 請求、移除 `allow` | 141 的 ERP、205 的 WMS 寫查詢；總覽頁改用查詢讀 |
| G2 | 認證檔（`credentials.json`，權限檢查）；http 支援 header／bearer／basic | 模擬 ERP 改成要 API key；沒帶或帶錯都要讀不到 |
| G3 | jdbc 連接器（標準 JDBC，唯讀）；`drivers/` 目錄載入驅動並驗雜湊 | 11 的 MES 用 SQLite 讀 `mes.db`；另找一台裝 PostgreSQL 驗證同一份程式不用改 |
| G4 | 大資料走檔案傳輸 | SCADA 的趨勢資料（目前 116 KB）放大到幾 MB |
| G5 | 查詢層級的政策（`getData/<來源>.<查詢>`） | 提案把某個查詢設成 L2，確認 Validator 算出 L2 |
| G6 | 型別目錄（檔案）、值對應；範例目錄；總覽頁只認型別目錄 | 換掉一套模擬系統的欄位名稱和狀態值，只改設定，總覽頁與程式都不用改 |
| 之後 | 連接器外掛目錄（OPC UA、CSV）、型別目錄上鏈、鏈上稽核、認證 TPM 封存 | 有真實系統或需求時 |

G1–G3 是第二版的主體；G4、G5 可以分開上線。每個階段的新行為都先在一台上測，再改五台的 env.json。
**驗收條件（每個階段都要）**：`grep` hiba-core 的 `src/main` 找不到任何模擬系統的名稱、網址、欄位或編號格式。

## 11. 待決定

| # | 項目 | 結果／建議 |
|---|---|---|
| 1 | 查詢層級的等級要不要上鏈（`getData/<來源>.<查詢>`） | **已決定（12-17）：要** |
| 2 | `path` 請求什麼時候停用 | **已決定（12-17）：第二版直接停用**，不留過渡期 |
| 3 | 認證檔先用 600 權限的檔案，TPM 封存之後再做 | **已決定（12-17）：先用 600 權限的檔案**；TPM 封存列在「之後」 |
| 4 | 資料庫支援範圍 | **已依通用原則改**：標準 JDBC，任何驅動都行（驅動放 `drivers/`）；不再是「先只做 SQLite」 |
| 5 | 大小上限與保留時間 | **已依通用原則改**：可設定，預設 20 KB／50 MB／24 小時 |
| 6 | 標準型別 | **已依通用原則改**：程式不內建型別，改成型別目錄（設定檔）；6 種只當範例；值對應改在第二版就做 |
