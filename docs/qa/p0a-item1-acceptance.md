# P0a 第 1 項驗收報告：專案骨架、本機環境與 CI

> **結論**：通過，附帶待修缺陷。GitHub Actions 尚未實際執行，推送後第一次執行成功才算完全結案。
> **受測版本**：`ef32192`
> **日期**：2026-12-27
> **驗收依據**：[`mercato.md`](../mercato.md) 第十一節、[P0a 測試計畫](../p0a-test-plan.md)第六節

## 一、驗收過程

| 受測版本 | 結果 | 主要原因 |
| ----- | ----- | ----- |
| `18b0267` | 不通過 | Linux 上 `./mvnw` 無法執行；跨模組可引用別的模組根套件類別；新增模組不會完整納入檢查 |
| `4f52d18` | 不通過 | 上述三項仍重現 |
| `ef32192` | 通過 | 三項已修（新模組需加入 `app` 才會納入檢查） |

## 二、`ef32192` 驗收結果

| 項目 | 結果 | 內容 |
| ----- | ----- | ----- |
| Windows、空 Maven repo 的 `verify` | 通過 | 18 個測試，0 skip |
| Linux 容器、空 Maven repo 跑 CI 指令 | 通過 | 18 個測試（含 Testcontainers），0 skip |
| 一個指令啟動本機環境 | 通過 | PostgreSQL、Redis、Keycloak、Grafana LGTM 全部 healthy，不需 `.env` |
| 打包後的 app 連本機環境 | 通過 | `/actuator/health` 為 `UP` |
| 跨模組違規使建置失敗 | 通過 | 引用別的模組 `internal`、根套件、其他非 `api` 子套件都被擋下 |
| Jackson 2 攔截 | 通過 | compile 與 test scope 的依賴都被擋下 |
| Flyway | 通過 | 首次啟動 7 個 Schema 都套用 migration，重複啟動無錯誤，且先於 JPA 執行 |
| `Clock` bean | 通過 | UTC，可注入 |
| GitHub Actions 實際執行 | 未驗證 | 尚未推送 |

## 三、待修缺陷

| # | 嚴重度 | 問題 | 重現與建議 |
| ----- | ----- | ----- | ----- |
| N1 | 中 | README 的 `./mvnw -pl app spring-boot:run` 在全新 checkout 必定失敗 | 找不到內部模組的 `-SNAPSHOT`。先執行 `./mvnw install -DskipTests` 即可，請寫進 README |
| N2 | 中 | migration 檔名寫錯會被靜默略過，建置仍成功 | 例如 `V2_single_underscore.sql`、`v1__init_schema.sql`。建議開啟 Flyway 的 `validateMigrationNaming` 並比對模組清單（建議做法未驗證） |
| N3 | 低 | `api` 的子套件會被 Modulith 擋下，與 ArchUnit 規則不一致 | 子套件的 `package-info.java` 標 `@NamedInterface("api")` 即可通過 |
| N4 | 低 | 沒加入 `app` 的模組不會被掃描 | 不會被部署，風險有限 |

其他：`compose.yaml` 仍固定 `container_name`，同一台機器無法跑兩套；CI 只在 `main` 的 push 與目標為 `main` 的 PR 觸發；PostgreSQL、Redis、Keycloak 映像只固定到主版或次版。

## 四、限制

* compose 以獨立的 project name 啟動，沒有測 README 不帶 `-p` 的原樣指令。
* 映像多半已在本機，沒有測完整下載時間。
