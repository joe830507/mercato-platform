# P0a 第 1 項驗收報告：專案骨架、本機環境與 CI

> **結論**：第 1 項通過，附帶待修缺陷。GitHub Actions 第一次執行已成功。N2 的修正抽驗不通過：檔名寫錯會擋下，但放錯目錄的 migration 仍可能被靜默略過。
> **受測版本**：`af320e2`（公開 `main` 上對應 `da4d5a9`）
> **日期**：2026-12-27
> **驗收依據**：[`mercato.md`](../mercato.md) 第十一節、[P0a 測試計畫](../p0a-test-plan.md)第六節

## 一、驗收過程

| 受測版本 | 結果 | 主要原因 |
| ----- | ----- | ----- |
| `18b0267` | 不通過 | Linux 上 `./mvnw` 無法執行；跨模組可引用別的模組根套件類別；新增模組不會完整納入檢查 |
| `4f52d18` | 不通過 | 上述三項仍重現 |
| `ef32192` | 通過 | 三項已修（新模組需加入 `app` 才會納入檢查）；另發現 N1 至 N4 |
| `af320e2` | 通過（抽驗） | N1 已修、N2 部分修正、N3 已補說明、N4 暫緩；沒有發現退步 |

以上四個都是歷史整併前的本機版本，公開 repo 上查不到。公開 `main` 上對應的是 `da4d5a9`：用 `git diff` 比對，除 `docs/` 外與 `af320e2` 完全相同。

## 二、驗收結果

### `af320e2` 抽驗

| 項目 | 結果 | 內容 |
| ----- | ----- | ----- |
| Windows 的 `verify dependency:tree` | 通過 | 24 個測試，0 skip，沒有 Jackson 2 |
| Linux 容器、空 Maven repo 跑 CI 指令 | 通過 | 24 個測試（含 Testcontainers），0 skip，沒有 Jackson 2 |
| GitHub Actions 實際執行 | 通過 | `da4d5a9` 推送到 `main` 後的[第一次執行](https://github.com/joe830507/mercato-platform/actions/runs/52113647140)成功：24 個測試，0 skip，全程 1 分 8 秒 |
| README 的 `spring-boot:run` 步驟（N1） | 通過 | 全新 checkout、空 Maven repo，Windows 與 Linux 都啟動成功，`/actuator/health` 為 `UP` |
| 打包後的 app 與 Flyway | 通過 | 全新資料庫首次啟動，7 個 Schema 都套用 migration；重複啟動無錯誤 |
| migration 檔名與位置檢查（N2） | **不通過** | 見下表 |
| `api` 子套件的 Javadoc（N3） | 通過 | 與實際行為一致：沒標 `@NamedInterface("api")` 會被擋，標了就通過 |

### N2 逐項結果

每個案例都是獨立副本，只改一處，再跑完整 `verify`。

| 案例 | 預期 | 實際 |
| ----- | ----- | ----- |
| `V2_single_underscore.sql`（少一個底線） | 失敗 | 失敗 |
| `v3__lower.sql`（小寫 `v`） | 失敗 | 失敗 |
| 第 8 個模組只有 `v1__init_schema.sql` | 失敗 | 失敗 |
| `V2__probe.txt`（副檔名錯誤） | 失敗 | 失敗 |
| 第 8 個模組沒有任何 migration | 失敗 | 失敗 |
| 第 8 個模組的 migration 只放在下一層子目錄 | 失敗 | 失敗 |
| 子目錄裡的檔名錯誤 | 失敗 | 失敗 |
| 檔案放在 `db/migration/` 根目錄，沒進模組目錄 | 失敗 | **建置成功，檔案沒執行，沒有警告** |
| 既有模組的檔案放進 `db/migrations/`（目錄名多一個 s） | 失敗 | **建置成功，檔案沒執行，沒有警告** |
| 正常的 `V2__`、`V2.1__`、`R__`，加上 `.gitkeep`、`.DS_Store` | 通過 | 通過，migration 都有執行 |
| 既有模組子目錄裡的正常檔案 | 通過 | 通過，有執行 |
| `V2_1__probe.sql`（Flyway 允許用底線分隔版本） | 通過 | 被擋，錯誤訊息清楚 |
| 只有 `R__` 檔的第 8 個模組 | 通過 | 被測試擋下（測試要求有 V1） |
| `.hidden.sql` | 通過 | 被 Flyway 的命名檢查擋下 |

### `ef32192` 完整驗收（`af320e2` 未全部重測）

| 項目 | 結果 | 內容 |
| ----- | ----- | ----- |
| 一個指令啟動本機環境 | 通過 | PostgreSQL、Redis、Keycloak、Grafana LGTM 全部 healthy，不需 `.env` |
| 跨模組違規使建置失敗 | 通過 | 引用別的模組 `internal`、根套件、其他非 `api` 子套件都被擋下 |
| Jackson 2 攔截 | 通過 | compile 與 test scope 的依賴都被擋下 |
| Flyway 先於 JPA | 通過 | 暫時加入 JPA 與 Entity 驗證，migration 全部完成後 Hibernate 才啟動 |
| `Clock` bean | 通過 | UTC，可注入 |

## 三、缺陷狀態

| # | 嚴重度 | 狀態 | 問題 | 說明 |
| ----- | ----- | ----- | ----- | ----- |
| N1 | 中 | 已修 | README 的 `spring-boot:run` 在全新 checkout 必定失敗 | README 已補上 `install -DskipTests` |
| N2 | 中 | 部分修正 | migration 寫錯會被靜默略過 | 檔名錯誤已擋下；放在 `db/migration/` 根目錄或拼錯的目錄仍會漏掉。建議測試掃描各模組 `resources` 下所有 `.sql`，不在 `db/migration/<module>/` 內就失敗（建議做法未驗證） |
| N3 | 低 | 已補說明 | `api` 的子套件會被 Modulith 擋下，與 ArchUnit 規則不一致 | 行為不變，Javadoc 已寫明要標 `@NamedInterface("api")` |
| N4 | 低 | 暫緩 | 沒加入 `app` 的模組不會被掃描 | 不會被部署，風險有限 |
| N5 | 低 | 新增 | 三種合法寫法會被擋 | `V2_1__` 版本格式、只有 `R__` 的模組、`.hidden.sql`。都會明確報錯，不會靜默出錯；可以放寬，或寫明團隊慣例 |
| N6 | 低 | 新增 | GitHub Actions 出現淘汰警告 | `actions/setup-java@v4` 已停止更新；`checkout@v4` 與 `setup-java@v4` 使用的 Node.js 20 也已淘汰。目前不影響結果 |

其他：`compose.yaml` 仍固定 `container_name`，同一台機器無法跑兩套；CI 只在 `main` 的 push 與目標為 `main` 的 PR 觸發；PostgreSQL、Redis、Keycloak 映像只固定到主版或次版。

## 四、限制

* compose 以獨立的 project name 啟動，沒有測 README 不帶 `-p` 的原樣指令。
* 映像多半已在本機，沒有測完整下載時間。
* Linux 的 README 測試在容器內執行，資料庫與 Redis 位址以環境變數指向主機；Maven 指令本身照 README 逐字執行。
