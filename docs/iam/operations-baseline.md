# IAM 維運與告警基線

適用於值班 SRE、IAM 後端與資安應變人員。以 #24 合併提交 `4d901184` 的本機部署為現況，以下告警與處置流程供 P0 建置、演練及驗收。需求對應見 [IAM PRD / SRS](prd-srs.md)；升級、入口限流與撤銷同步採用 [PR #28 第十一節 Dennis 交棒規格](https://github.com/joe830507/mercato-platform/blob/01d2e4b/docs/design/iam.md)。

## 部署關係與實作邊界

圖中實線代表主線已有元件或連線設定，虛線代表需另行實作或驗證的資料流。Compose 僅啟動基礎設施，Spring 應用另行執行。

```mermaid
flowchart LR
    subgraph KC["Keycloak（本機 start-dev）"]
        B["mercato-buyer"]
        S["mercato-staff"]
    end
    A["Spring 應用／IAM"] -->|issuer、audience、JWKS| KC
    A -->|業務與審計交易| DB[("PostgreSQL／mercato_iam")]
    KC -.->|認證事件| F["事件過濾與聚合"]
    E["邊緣／Redis 限流"] -.-> F
    A -.->|狀態異動、審計防洩漏| F
    F -.->|安全計數與事件碼| O["OTel Collector"]
    A -->|OTLP 端點設定| O
    O --> L["LGTM：Loki 日誌、Mimir 指標、Tempo 追蹤"]
    L -.-> G["Grafana 告警規則"]
    G -.-> N["值班與資安通知"]
```

| 元件 | 主線可核對的行為 | P0 相依工作 |
| --- | --- | --- |
| Keycloak | 本機 Compose 指定 26.1，匯入兩份 Realm；買家可註冊、員工關閉註冊。啟用健康檢查，停用 Keycloak metrics。 | 依 [PR #28 的 D18](https://github.com/joe830507/mercato-platform/pull/28)，規劃先升級至 26.8.4，再實作同步與事件拉取。兩個 Realm 的 `accessTokenLifespan` 設為 270 秒；驗證信專用的 `actionTokenGeneratedByUserLifespan.verify-email` 設為 86400 秒，共用的 `actionTokenGeneratedByUserLifespan` 維持 300 秒，讓重設密碼信仍於 5 分鐘後到期。補買家 Email 驗證、員工強制 TOTP、雙 Realm 鎖定策略與認證事件轉接；依賴邊緣可信來源辨識及 Redis 做 IP 限流。見 [Realm 匯入檔](../../mercato-infra/local/keycloak)。 |
| PostgreSQL／應用 | Flyway V2 建立 `users_profile`（ACTIVE、SUSPENDED）與 `audit_logs`；trigger 阻擋應用角色 UPDATE、DELETE、TRUNCATE。既有員工角色為 ADMIN／OPERATOR。 | 資料驅動 RBAC、員工 DISABLED、每請求狀態查核、撤銷補償與首位 SUPER_ADMIN 初始化流程均須驗收。見 [IAM migration](../../mercato-core/modules/iam/src/main/resources/db/migration/iam/V2__create_iam_tables.sql)。 |
| 日誌與監控 | 本機 Compose 提供 LGTM；應用宣告 OTLP HTTP traces、metrics、logs 端點。 | 端點設定本身不能證明日誌送達。[#21](https://github.com/joe830507/mercato-platform/pull/21) 的 ERROR 日誌外送與三條通用規則在此基點尚未合併。IAM 仍須交付認證來源、計數器、過濾器、規則及通知路由，逐項驗證送達。見 [Compose](../../mercato-infra/local/compose.yaml) 與 [應用設定](../../mercato-core/app/src/main/resources/application.yml)。 |

## 安全審計與遙測邊界

- **IAM-FR-009**：應涵蓋登入成功／失敗／鎖定、單／全裝置登出、改密／重設、MFA 異動、開帳／停用／復用、停權／解封與角色權限異動。受限審計資料保留 UUIDv7、UTC、操作者與 Realm、來源 IP／user agent、目標、動作與結果、白名單前後狀態、高風險操作原因及關聯碼。依 D13，審計來源 IP 保存 180 天。規劃將 IP 分開存放於受控儲存，以事件 ID 關聯，屆期清除 IP，保留不可改寫的事件主體；驗收時確認到期後無法再由事件回查 IP。P1 再納入主動註銷。
- 成功審計與業務同交易，寫入失敗應回滾；已認證後台拒絕（403／404／409）依規格以獨立交易留痕，未認證 API 401 只產生安全日誌與指標。現有 writer 提供 MANDATORY 與 REQUIRES_NEW 兩條路徑；事件覆蓋率、拒絕入口與所需欄位仍須逐項驗收。
- **IAM-NFR-002**：writer 已做部分欄位限長與 NUL 清除，LogSanitizer 可處理日誌控制字元。仍須在序列化、任何日誌／例外輸出與匯出前套用欄位白名單，遞迴檢查快照、metadata、陣列及自由文字（含 reason），過濾控制字元並限長。禁止明文／雜湊密碼、各類 Token、Authorization、完整 Cookie、MFA Secret／Recovery Codes、卡號；命中敏感欄位時，**剔除／遮蔽該欄位後照常寫入審計紀錄**（不可阻擋整筆寫入，以免導致停權等高風險業務交易回滾），並同時遞增計數指標、記錄不含敏感值的 `ERROR` 日誌（僅帶固定事件碼）及觸發告警。見 [審計 writer](../../mercato-core/modules/iam/src/main/java/io/github/joe830507/mercato/iam/internal/audit/DefaultAuditLogWriter.java)。
- 計數器標籤限環境、Realm、固定動作／結果；單 IP 判斷在受控來源以短期分桶完成，只匯出達標數。通知只帶規則名、期間、環境、Realm、數量與 runbook 連結；帳號、IP、自由文字、headers、快照、原始例外及命中片段均不得轉送至遙測或告警。查案由授權人員在受控系統內進行。

## 登入入口防護（D1，待建置）

入口層依可信來源 IP 計數，登入（含驗證碼）、註冊與忘記密碼的表單送出共用同一額度，成功與失敗均計一次。起始額度為單一 IP 每 5 分鐘 20 次，第 21 次回 429。開頁、靜態檔、換發 Token 及點選重寄驗證信連結均不計入；重寄驗證信只受每帳號 60 秒冷卻限制。驗收時以同一 IP 混合送出三類表單，穿插上述排除項目，確認第 21 次表單送出才觸發入口限流。共用辦公室 NAT 會讓多位員工共用額度，上線前應以尖峰多人登入驗證誤限流比例，再依觀測調校。Keycloak 另按帳號連續密碼錯誤 5 次鎖定 15 分鐘。

## 告警與演練（IAM-NFR-005）

下表沿用 SRS 基線並納入 PR #28 的撤銷同步告警；另訂條件均註明「待驗證建議值」。監控 counter 在滑動窗口取增量並處理程序重啟。Warning 通知 IAM 值班佇列；Critical 立即呼叫 SRE 與 IAM 值班，涉及疑似入侵、異常授權或外洩時同步通知資安。以下驗證使用隔離環境與合成事件。

| 告警／訊號來源 | 窗口、條件與嚴重度 | 驗證與解除條件 |
| --- | --- | --- |
| 暴力破解。Realm 登入事件與可信邊緣失敗分桶；`mercato_iam_login_failed_total`、`mercato_iam_account_locked_total` | 5 分鐘同一 IP 失敗 ≥20 次（Warning）；或全系統鎖定 ≥5 次（Critical）。此規則計算失敗或鎖定事件，入口限流另按 D1 合計三類表單送出次數。 | 注入 19／20 次失敗、4／5 次鎖定，確認門檻兩側與跨 Realm 總數；檢查帳號第六次登入被拒、IP 限流回 429，成功登入或鎖定屆滿重設。窗口恢復後核對解除通知。 |
| 大量停權／異常角色異動。由成功提交的異動事件去重，計入 `mercato_iam_account_status_changed_total`、`mercato_iam_role_changed_total` | 10 分鐘停權／停用 ≥10 筆即 Critical；同一窗口未核准的角色異動 ≥5 筆亦為 Critical（角色異動數量為待驗證建議值）。 | 重播 9／10 筆、角色異動 4／5 筆，比對變更單；交易回滾與事件重送不得增加計數。查明操作者權限及影響範圍，窗口恢復再結案。 |
| 撤銷同步積壓（規劃）。以目前時間減去最舊待同步工作的建立時間，重試保留原建立時間。 | 年齡 >120 秒發 Warning，>300 秒升為 Critical。5 分鐘僅為告警門檻。 | 合成工作年齡為 120、121、300、301 秒時，依序驗證無告警、Warning、Warning、Critical；清空積壓後驗證解除通知。 |
| 審計寫入失敗。應用 `mercato_audit_write_failed_total` 與安全 ERROR 事件碼 | 5 分鐘增量 >0 即 Critical。 | 模擬一次寫入失敗，確認業務回滾、無成功審計，並收到通知；修復後驗證新交易可留痕。 |
| 審計敏感資料。寫入前守衛剔除／遮蔽敏感欄位後照常寫入審計，並遞增 `mercato_iam_sensitive_field_blocked_total` 與輸出安全 `ERROR` 日誌；另對審計庫及輸出端於受限環境做掃描 | 攔截剔除增量 >0 即 Critical；評估週期 1 分鐘為待驗證建議值。已落地或外送的命中容忍度為零，發現一筆即啟動外洩應變。 | 以無效合成標記覆蓋巢狀欄位、reason 與錯誤路徑。確認審計紀錄照常寫入且已剔除敏感欄位，同時輸出 `ERROR` 日誌並收到通知，DB、應用日誌、Loki、trace、通知皆無標記；掃描器僅回報類別與筆數。確認外洩時停止受影響外送、限制讀取、保全證據並由資安安排憑證撤換與影響評估，再驗證修正。 |
| JWKS 不可用。驗證器 `mercato_iam_jwks_unavailable_total` | 1 分鐘增量 >0 即 Critical。 | 模擬無可用金鑰且無法取得 JWKS，確認受保護請求回 503；恢復後以合成請求確認簽章及雙 Realm 隔離。 |

啟用前用合成資料走完「事件 → 儲存 → 規則 → 測試收件端 → 解除」；保存規則版本、UTC 時段、預期／實得計數與通知結果。另模擬來源中斷，確認 Grafana 顯示缺資料並通知值班檢查接收器；缺資料期間無法判定事件已解除。

## 值班處置手冊

### 首位 SUPER_ADMIN（IAM-FR-005，待實作）

1. 確認 staff Realm、IAM migration 與受控一次性初始化作業就緒。Compose 的 Keycloak bootstrap admin 只管理身分提供者；應用管理員需在 staff Realm 與應用權限資料各自建立對應。
2. 初始化作業以最小權限從秘密管理服務取得短效憑證，關閉命令回顯與內容記錄。序列化初始化，若已有任何 SUPER_ADMIN 即略過，不覆寫密碼；跨系統部分成功時先核對既有識別再續作，避免重建帳號。
3. 確認唯一的初始指派、首登改密與強制 TOTP 後方能使用後台。重跑驗證帳號數、指派及既有密碼均不變；撤銷一次性憑證、停用初始化入口，保存經過濾的審計結果。

### 員工遺失 MFA 裝置（D20，P0 人工處置）

1. 維運受理工單，以既有可信管道核實本人與 staff 帳號。核身失敗即停止重設並交 IAM 值班處理。
2. 授權維運人員在受控管理介面手動移除遺失裝置的 MFA 綁定，撤銷既有工作階段，要求員工重新綁定 TOTP。確認舊裝置失效、新裝置完成驗證後才恢復後台存取。
3. 在受限審計紀錄留存 UTC 時間、操作者、目標、工單關聯碼、原因碼與處置結果。工單、審計及遙測均禁止附上 QR 碼、種子、一次性驗證碼、復原碼或核身文件。

### 誤鎖與緊急停權（IAM-FR-003／006／007，目標流程）

1. 先辨識 Realm、時間及影響範圍，在受限介面核對 Keycloak 暫鎖、邊緣 IP 限流、IAM 業務狀態與 MFA 狀態。入口限流先核對 5 分鐘額度與 NAT 共用情形；帳號暫鎖由值班核實本人，優先等待 15 分鐘；必要時由有權 SUPER_ADMIN 依流程解除暫鎖並留痕，核對恢復登入與計數重設。業務停權另須授權及原因才能復用。
2. 緊急停權先核對目標與權限點，填非空且無敏感值的 reason。最後一位 ACTIVE SUPER_ADMIN 的停用／降權應回 409。確認買家 SUSPENDED／員工 DISABLED、成功審計與待同步的撤銷工作在同一資料庫交易寫入。交易提交後，由工作停用 Keycloak 帳號並登出全部 Session。
3. 以隔離身分驗證停權一經提交，既有 Access Token 即回 403，進行中訂單維持原狀。模擬交易回滾時應無撤銷工作；模擬 Keycloak 不可用時應保留工作並持續重試，相鄰重試最長間隔 30 秒。值班依最舊待同步工作的年齡處理積壓告警；即使已升級 Critical 仍持續重試。恢復後確認帳號已停用、全部 Session 已撤銷且無法刷新，再核對工作結清與告警解除。現況缺少完整狀態與撤銷流程；未驗收環境遇案應交 IAM 負責人確認可用控制，不能以直接改表代替。

### 健康檢查與回滾

1. 依[本機基礎設施說明](../../mercato-infra/local/README.md)核對 Compose 服務狀態：PostgreSQL 的 pg_isready、Redis 的 PING、Keycloak 管理埠 9000 的 `/health/ready`、Grafana 3000 的 `/api/health`；另查應用 `/actuator/health`、兩個 issuer 的 discovery／JWKS 及 Flyway 版本。健康端點正常後仍須驗證跨 Realm 拒絕、審計寫入與合成告警送達。
2. 上版前記錄應用、Realm 設定、migration、告警規則及通知路由版本；檢查備份可還原與 schema 向後相容性。若隔離、即時停權、審計或通知驗收失敗，停止擴大發布，保留停權狀態與 append-only 紀錄。
3. 回復已驗證相容的應用／Realm／規則版本。資料庫不相容時交 DBA 演練前向修補或受控還原，先核對新寫入的停權與稽核資料；禁止清空資料卷或覆寫審計歷史。重跑健康、登入／拒絕、審計與通知檢查，記錄版本與結果，經值班確認後恢復流量。
