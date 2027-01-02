# 付款與金流（Payment）系統分析與設計

> **依據**：[付款 PRD & SRS](../payment/prd-srs.md)（以下簡稱 PRD）、[`mercato.md`](../mercato.md) 第六至十一節、[測試計畫](../p0a-test-plan.md)。與訂單之間的契約以[訂單設計](ordering.md)第五、七、十四節為準。需求內容不在此重抄，只寫怎麼做。
> **架構取捨**：[ADR-0017](../adr/ADR-0017-payment-single-confirmation-and-mock-psp-isolation.md)（結果不明、單一確認入口、退款先查再送、對帳只記錄、Mock PSP 隔離）、[ADR-0016](../adr/ADR-0016-checkout-lease-and-single-payment-decision.md)、[ADR-0005](../adr/ADR-0005-payment-expiry-cancel-arbitration-and-inventory-fsm.md)、[ADR-0004](../adr/ADR-0004-transactional-outbox-and-event-publisher-abstraction.md)、[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md)、[ADR-0012](../adr/ADR-0012-jooq-data-access.md)。
> **標示**：〔已實作〕是 main（`a8aed53`）上已有的行為，其餘都是本次設計、尚未寫程式。「實測」指 2027-01-02 在拋棄式 PostgreSQL 18.7 容器執行 SQL，不代表 Java 已完成。

## 一、範圍與元件

### 1.1 範圍

PRD 的 P0：發起付款、查單、Webhook、退款、人工收尾、每日對帳、Mock PSP。不含 OpenAPI（後端下一步產出）與畫面。訂單能不能成立、要不要退款，由 `ordering` 決定，不在本模組。

### 1.2 元件與相依

```mermaid
flowchart LR
    BUYER["買家"]
    STAFF["後台員工"]
    PSP["金流商<br/>P0 是 Mock PSP"]
    subgraph CORE["mercato-core"]
        subgraph PAY["payment"]
            API["買家與後台 API"]
            HOOK["Webhook 端點<br/>驗簽"]
            CHARGE["發起付款"]
            CONFIRM["付款確認服務<br/>唯一能改付款結果"]
            QUERY["查單排程"]
            CMD["退款指令消費者"]
            EXEC["退款執行緒"]
            REFUND["退款狀態服務<br/>唯一能改退款狀態"]
            RECON["對帳"]
            GW["PaymentGateway"]
        end
        ORD["ordering"]
        IAM["iam"]
        OB["outbox-core"]
    end
    DB[("mercato_payment")]
    BUYER --> API
    STAFF --> API
    PSP -- "簽章通知" --> HOOK
    API --> CHARGE
    API --> REFUND
    API --> RECON
    API -- "iam.api：身分、權限、審計" --> IAM
    CHARGE -- "ordering.api：唯讀查詢" --> ORD
    CHARGE --> CONFIRM
    HOOK --> CONFIRM
    HOOK --> REFUND
    QUERY --> CONFIRM
    CMD --> REFUND
    EXEC --> REFUND
    CHARGE --> GW
    QUERY --> GW
    EXEC --> GW
    RECON --> GW
    GW --> PSP
    CONFIRM --> DB
    REFUND --> DB
    RECON --> DB
    CONFIRM -- "同交易寫事件" --> OB
    REFUND -- "同交易寫事件" --> OB
    OB -. "request_refund" .-> CMD
    OB -. "付款成功、退款完成" .-> ORD
```

實線是呼叫方向，虛線是事件投遞。

| 模組 | 依賴 | 不依賴 |
| ----- | ----- | ----- |
| `payment` | `ordering.api`（只用 `findCheckoutForPayment`）、`iam.api`、`outbox-core`、`event-envelope` | `inventory`、`catalog`、`cart` |
| `ordering` | – | `payment`，只共用事件契約 |

`payment → ordering → inventory → catalog` 是單一方向，沒有循環。`payment` 只訂閱 `mercato.payment.commands.v1`，不訂閱訂單事件。

### 1.3 必守規則

1. **同一把鍵只送出一次扣款。** 重送、當機、多個實例都一樣。
2. **結果不明不當失敗。** 只有金流商明確說失敗，或送出很久後仍查無交易，才轉失敗。
3. **付款結果只有一個入口**，退款狀態也只有一個入口。其他程式不可更新這兩張表的 `status`。
4. **呼叫金流商時不持有資料庫連線**，也沒有外層交易。
5. **對帳只記錄，不改帳。**
6. **卡號不經過我方後端**，付款代碼、通知原文與密鑰都不落庫。

## 二、資料模型

### 2.1 ER 圖

```mermaid
erDiagram
    payments ||--o| refunds : "最多一筆全額退款"
    payments |o..o{ payment_webhook_events : "以編號對應，無外鍵"
    reconciliation_runs ||--o| reconciliation_reports : "完成才有"
    reconciliation_reports ||--o{ reconciliation_discrepancies : "差異"
    reconciliation_discrepancies ||--o| reconciliation_resolutions : "最多處置一次"
    payments {
        varchar payment_id PK
        varchar checkout_id
        varchar buyer_id UK "與結帳、鍵合起來唯一"
        varchar idempotency_key UK
        varchar content_hash "SHA-256"
        bigint amount_minor "取自 ordering 的快照"
        timestamptz payment_deadline_at "快照"
        varchar status
        varchar failure_code "我方定義"
        varchar review_reason "需要人工查看"
        varchar provider_transaction_id UK
        timestamptz provider_processed_at "只供對帳"
        timestamptz first_confirmed_at "寫入後不變"
        timestamptz next_query_at
    }
    refunds {
        varchar refund_id PK "也是金流商冪等鍵"
        varchar payment_id FK, UK
        varchar order_id
        varchar reason_code
        varchar status
        integer attempt_count "呼叫前就加一"
        boolean auto_retry
        timestamptz next_attempt_at "執行中時是租約到期時間"
        uuid lease_token
        varchar settlement_method "PROVIDER、MANUAL"
        varchar external_reference_no "線下憑證"
    }
    payment_webhook_events {
        varchar provider PK
        varchar provider_event_id PK
        varchar body_hash "不存原文"
        varchar event_type
        varchar outcome
    }
    reconciliation_runs {
        varchar run_id PK
        date target_date "台北日期"
        varchar status "RUNNING、COMPLETED、FAILED"
        uuid lease_token
    }
    reconciliation_reports {
        varchar report_id PK
        varchar run_id FK, UK
        integer report_version "同日第幾份"
        integer discrepancy_count
    }
    reconciliation_discrepancies {
        varchar discrepancy_id PK
        varchar report_id FK
        integer line_no
        varchar discrepancy_type
        varchar local_id "我方快照"
        varchar provider_transaction_id "金流商快照"
    }
    reconciliation_resolutions {
        varchar discrepancy_id PK, FK
        varchar resolution_note
        varchar resolved_by
    }
```

圖中省略部分欄位，完整內容見 [2.3](#23-v2-migration-草案)。沒有跨 schema 的外鍵，`checkout_id` 與 `order_id` 只是文字。

### 2.2 欄位、約束與索引

| 項目 | 規則 |
| ----- | ----- |
| 內部編號 | 前綴加上去掉連字號的 UUIDv7：付款 `pay_`、退款 `rfd_`、對帳執行 `rcr_`、報告 `rcp_`、差異 `rcd_` |
| `uq_payments_key` | `(buyer_id, checkout_id, idempotency_key)` 唯一。**只有成功新增這一列的請求可以呼叫扣款** |
| `uq_payments_provider_transaction` | 一筆金流商交易只能屬於一筆付款 |
| `chk_payments_succeeded` | 成功就一定有首次確認時間、金流商交易編號與處理時間；沒成功就沒有首次確認時間 |
| `chk_payments_query` | 還沒有結果的付款，要嘛排了下次查單，要嘛標記給人工，不可能兩者都沒有。資料庫層保證不會有人忘記它 |
| `uq_refunds_payment` | 一筆付款最多一筆退款 |
| `fk_refunds_payment` | 以付款編號、結帳、金流商、金額、幣別五欄一起參照付款，退款**必定全額**、必定屬於同一個結帳 |
| `chk_refunds_schedule` | 沒完成的退款一定有下一次執行時間，只有 `MANUAL_REVIEW` 例外 |
| `chk_refunds_settlement` | 金流商退款要有對方的編號與時間；人工結案要有憑證、原因、操作者 |
| `uq_reconciliation_runs_running` | 同一天最多一個執行中，所以手動執行不需要 `Idempotency-Key` |
| `reconciliation_discrepancies` 的 `line_no`、`discrepancy_total` | 每一列都綁住報告上的差異總數，報告完成後**不能再補差異**；`trg_reconciliation_reports_complete` 在提交時確認沒有少 |

**狀態轉換也由資料庫把關**。`guard_payment`、`guard_refund` 擋下轉換表以外的改變、改動金額或 `first_confirmed_at`、對沒有成功的付款建立退款。正常流程不會觸發，觸發就代表程式有錯。

| 表 | 保護 |
| ----- | ----- |
| `reconciliation_reports`、`_discrepancies`、`_resolutions` | trigger 擋 `UPDATE`、`DELETE`、`TRUNCATE` |
| `payments`、`refunds` | trigger 擋 `DELETE`、`TRUNCATE` |

* **處置不更新差異列**，而是在 `reconciliation_resolutions` 新增一列。有處置就是已解決，沒有就是待處理。
* `refunds` 沒有獨立的租約到期欄位：執行中時，`next_attempt_at` 就是租約到期時間。到期的退款會自然回到待執行清單。
* 時間欄位都沒有預設值，一律由應用層的 `Clock` 傳入。
* **CHECK 算出 NULL 時 PostgreSQL 會放行**，所以可為空的欄位都明寫 `IS NULL` 或 `IS NOT NULL`，已逐一驗證，見 [2.4](#24-實測結果)。

| 索引 | 用途 |
| ----- | ----- |
| `idx_payments_query_due`（部分索引） | 查單掃描，只含還要查的 |
| `idx_refunds_due`（部分索引） | 退款執行，只含未完成的 |
| `idx_payments_checkout`、`idx_refunds_checkout` | 依結帳查詢 |
| `idx_*_created`、`idx_*_status_created` | 後台清單，不篩選或依狀態篩選 |
| `idx_payments_processed`、`idx_refunds_processed`（部分索引） | 對帳時取出某一天成功的紀錄 |

### 2.3 V2 migration 草案

檔名 `V2__create_payment_tables.sql`。`V1` 只建立了 schema，不修改。目前沒有任何資料，不需回填，也不需停機。

```sql
-- Timestamps have no DEFAULT on purpose: the application always supplies them from its Clock.
-- No column holds a card number, CVC, expiry date, payment method token, webhook body or secret.
-- Every CHECK is written so that it never evaluates to NULL, because PostgreSQL lets NULL pass.

-- One row per attempt to pay. The unique key is what makes a resent request charge only once.
CREATE TABLE mercato_payment.payments (
    payment_id              VARCHAR(64)  NOT NULL,
    checkout_id             VARCHAR(64)  NOT NULL,
    buyer_id                VARCHAR(128) NOT NULL,
    idempotency_key         VARCHAR(64)  NOT NULL,
    content_hash            VARCHAR(64)  NOT NULL,
    provider                VARCHAR(32)  NOT NULL,
    amount_minor            BIGINT       NOT NULL,
    currency                VARCHAR(3)   NOT NULL,
    payment_deadline_at     TIMESTAMPTZ  NOT NULL,
    status                  VARCHAR(16)  NOT NULL,
    failure_code            VARCHAR(32),
    review_reason           VARCHAR(32),
    provider_transaction_id VARCHAR(255),
    -- The provider's clock. Reconciliation uses it to pick the day; nothing else may read it.
    provider_processed_at   TIMESTAMPTZ,
    card_brand              VARCHAR(16),
    card_last4              VARCHAR(4),
    first_confirmed_at      TIMESTAMPTZ,
    query_count             INTEGER      NOT NULL,
    next_query_at           TIMESTAMPTZ,
    created_at              TIMESTAMPTZ  NOT NULL,
    updated_at              TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payments PRIMARY KEY (payment_id),
    CONSTRAINT uq_payments_key UNIQUE (buyer_id, checkout_id, idempotency_key),
    CONSTRAINT uq_payments_provider_transaction UNIQUE (provider, provider_transaction_id),
    -- Target of the refund foreign key: a refund is always the full amount of its payment.
    CONSTRAINT uq_payments_refundable UNIQUE (payment_id, checkout_id, provider, amount_minor, currency),
    CONSTRAINT chk_payments_key CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT chk_payments_hash CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_payments_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payments_amount CHECK (
        amount_minor > 0 AND (currency <> 'TWD' OR amount_minor % 100 = 0)),
    CONSTRAINT chk_payments_status CHECK (status IN ('PENDING', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_payments_succeeded CHECK (
        (status = 'SUCCEEDED') = (first_confirmed_at IS NOT NULL)
        AND (status = 'SUCCEEDED') = (provider_processed_at IS NOT NULL)
        AND (status <> 'SUCCEEDED' OR provider_transaction_id IS NOT NULL)),
    CONSTRAINT chk_payments_failed CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT chk_payments_review CHECK (
        review_reason IS NULL
        OR (review_reason = 'QUERY_WINDOW_EXCEEDED' AND status = 'UNKNOWN')
        OR (review_reason = 'SUCCESS_AFTER_FAILED' AND status = 'FAILED')
        OR (review_reason IN ('AMOUNT_MISMATCH', 'TRANSACTION_CONFLICT') AND status <> 'PENDING')),
    -- An unresolved payment is either queued for the next query or waiting for a person, never neither.
    CONSTRAINT chk_payments_query CHECK (
        query_count >= 0
        AND ((status = 'PENDING' AND next_query_at IS NOT NULL)
            OR (status = 'UNKNOWN' AND (next_query_at IS NULL) = (review_reason IS NOT NULL))
            OR (status IN ('SUCCEEDED', 'FAILED') AND next_query_at IS NULL))),
    CONSTRAINT chk_payments_card CHECK (
        (card_brand IS NULL OR card_brand ~ '^[A-Z_]{1,16}$')
        AND (card_last4 IS NULL OR card_last4 ~ '^[0-9]{4}$'))
);

CREATE INDEX idx_payments_checkout
    ON mercato_payment.payments (checkout_id, created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_created ON mercato_payment.payments (created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_status_created
    ON mercato_payment.payments (status, created_at DESC, payment_id DESC);
CREATE INDEX idx_payments_query_due
    ON mercato_payment.payments (next_query_at, payment_id) WHERE next_query_at IS NOT NULL;
CREATE INDEX idx_payments_processed
    ON mercato_payment.payments (provider, provider_processed_at) WHERE status = 'SUCCEEDED';

CREATE TABLE mercato_payment.refunds (
    refund_id             VARCHAR(64)  NOT NULL,
    payment_id            VARCHAR(64)  NOT NULL,
    checkout_id           VARCHAR(64)  NOT NULL,
    order_id              VARCHAR(64)  NOT NULL,
    provider              VARCHAR(32)  NOT NULL,
    amount_minor          BIGINT       NOT NULL,
    currency              VARCHAR(3)   NOT NULL,
    reason_code           VARCHAR(32)  NOT NULL,
    status                VARCHAR(16)  NOT NULL,
    -- Raised before each call, so a crash counts as an attempt.
    attempt_count         INTEGER      NOT NULL,
    auto_retry            BOOLEAN      NOT NULL,
    last_attempt_at       TIMESTAMPTZ,
    -- While a worker holds the lease this is also the time the lease ends.
    next_attempt_at       TIMESTAMPTZ,
    lease_token           UUID,
    provider_accepted_at  TIMESTAMPTZ,
    last_failure_code     VARCHAR(32),
    review_reason         VARCHAR(32),
    settlement_method     VARCHAR(16),
    provider_refund_id    VARCHAR(255),
    provider_processed_at TIMESTAMPTZ,
    external_reference_no VARCHAR(128),
    manual_reason         VARCHAR(500),
    settled_by            VARCHAR(128),
    completed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_refunds PRIMARY KEY (refund_id),
    -- At most one refund per payment, whatever number of commands arrive.
    CONSTRAINT uq_refunds_payment UNIQUE (payment_id),
    CONSTRAINT uq_refunds_provider_refund UNIQUE (provider, provider_refund_id),
    CONSTRAINT fk_refunds_payment
        FOREIGN KEY (payment_id, checkout_id, provider, amount_minor, currency)
        REFERENCES mercato_payment.payments (payment_id, checkout_id, provider, amount_minor, currency),
    CONSTRAINT chk_refunds_reason CHECK (reason_code IN (
        'ORDER_CANCELLED', 'DUPLICATE_PAYMENT', 'LATE_PAYMENT', 'OUT_OF_STOCK', 'STOCK_NOT_RECOVERABLE')),
    CONSTRAINT chk_refunds_status CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCEEDED', 'MANUAL_REVIEW')),
    CONSTRAINT chk_refunds_attempts CHECK (
        attempt_count >= 0 AND (status <> 'PENDING' OR (attempt_count = 0 AND auto_retry))),
    -- An unfinished refund always has a next step; only a person moves it out of MANUAL_REVIEW.
    CONSTRAINT chk_refunds_schedule CHECK (
        (status IN ('PENDING', 'PROCESSING')) = (next_attempt_at IS NOT NULL)),
    CONSTRAINT chk_refunds_lease CHECK (lease_token IS NULL OR status = 'PROCESSING'),
    CONSTRAINT chk_refunds_manual_review CHECK (
        status <> 'MANUAL_REVIEW' OR (NOT auto_retry AND last_failure_code IS NOT NULL)),
    CONSTRAINT chk_refunds_review_reason CHECK (
        review_reason IS NULL
        OR (status = 'SUCCEEDED' AND review_reason IN ('PROVIDER_SUCCESS_AFTER_MANUAL', 'FAILED_AFTER_SUCCESS'))),
    CONSTRAINT chk_refunds_completed CHECK (
        (status = 'SUCCEEDED') = (completed_at IS NOT NULL)
        AND (status = 'SUCCEEDED') = (settlement_method IS NOT NULL)),
    CONSTRAINT chk_refunds_settlement CHECK (
        (settlement_method IS NULL
            AND external_reference_no IS NULL AND manual_reason IS NULL AND settled_by IS NULL)
        OR (settlement_method IS NOT NULL AND settlement_method = 'PROVIDER'
            AND provider_refund_id IS NOT NULL AND provider_processed_at IS NOT NULL
            AND external_reference_no IS NULL AND manual_reason IS NULL AND settled_by IS NULL)
        OR (settlement_method IS NOT NULL AND settlement_method = 'MANUAL'
            AND external_reference_no IS NOT NULL AND manual_reason IS NOT NULL AND settled_by IS NOT NULL
            AND char_length(external_reference_no) >= 3 AND char_length(manual_reason) >= 5
            AND external_reference_no !~ '[[:cntrl:]]' AND manual_reason !~ '[[:cntrl:]]'))
);

CREATE INDEX idx_refunds_due
    ON mercato_payment.refunds (next_attempt_at, refund_id) WHERE next_attempt_at IS NOT NULL;
CREATE INDEX idx_refunds_checkout ON mercato_payment.refunds (checkout_id);
CREATE INDEX idx_refunds_created ON mercato_payment.refunds (created_at DESC, refund_id DESC);
CREATE INDEX idx_refunds_status_created
    ON mercato_payment.refunds (status, created_at DESC, refund_id DESC);
CREATE INDEX idx_refunds_processed
    ON mercato_payment.refunds (provider, provider_processed_at) WHERE status = 'SUCCEEDED';

-- One row per verified notification. Provider event ids are strings, so InboxGuard (UUID) cannot hold them.
CREATE TABLE mercato_payment.payment_webhook_events (
    provider                VARCHAR(32)  NOT NULL,
    provider_event_id       VARCHAR(255) NOT NULL,
    body_hash               VARCHAR(64)  NOT NULL,
    event_type              VARCHAR(32)  NOT NULL,
    outcome                 VARCHAR(32)  NOT NULL,
    payment_id              VARCHAR(64),
    refund_id               VARCHAR(64),
    provider_transaction_id VARCHAR(255),
    amount_minor            BIGINT,
    currency                VARCHAR(3),
    signed_at               TIMESTAMPTZ  NOT NULL,
    received_at             TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_payment_webhook_events PRIMARY KEY (provider, provider_event_id),
    CONSTRAINT chk_payment_webhook_events_hash CHECK (body_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_payment_webhook_events_type CHECK (event_type IN (
        'PAYMENT_SUCCEEDED', 'PAYMENT_FAILED', 'REFUND_SUCCEEDED', 'REFUND_FAILED', 'UNSUPPORTED')),
    -- RECEIVED exists only inside the transaction that handles the notification.
    CONSTRAINT chk_payment_webhook_events_outcome CHECK (outcome IN (
        'RECEIVED', 'APPLIED', 'NO_CHANGE', 'UNSUPPORTED', 'TARGET_NOT_FOUND', 'AMOUNT_MISMATCH', 'CONFLICT'))
);

CREATE INDEX idx_payment_webhook_events_payment
    ON mercato_payment.payment_webhook_events (payment_id, received_at) WHERE payment_id IS NOT NULL;

-- Mutable: who is reconciling which day right now. The result lives in the tables below.
CREATE TABLE mercato_payment.reconciliation_runs (
    run_id       VARCHAR(64) NOT NULL,
    provider     VARCHAR(32) NOT NULL,
    target_date  DATE        NOT NULL,
    run_type     VARCHAR(16) NOT NULL,
    status       VARCHAR(16) NOT NULL,
    lease_token  UUID,
    lease_until  TIMESTAMPTZ,
    requested_by VARCHAR(128),
    failure_code VARCHAR(32),
    started_at   TIMESTAMPTZ NOT NULL,
    finished_at  TIMESTAMPTZ,

    CONSTRAINT pk_reconciliation_runs PRIMARY KEY (run_id),
    CONSTRAINT uq_reconciliation_runs_report UNIQUE (run_id, provider, target_date, run_type),
    CONSTRAINT chk_reconciliation_runs_type CHECK (
        (run_type = 'SCHEDULED' AND requested_by IS NULL)
        OR (run_type = 'MANUAL' AND requested_by IS NOT NULL)),
    CONSTRAINT chk_reconciliation_runs_state CHECK (
        (status = 'RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL
            AND finished_at IS NULL AND failure_code IS NULL)
        OR (status = 'COMPLETED' AND lease_token IS NULL AND lease_until IS NULL
            AND finished_at IS NOT NULL AND failure_code IS NULL)
        OR (status = 'FAILED' AND lease_token IS NULL AND lease_until IS NULL
            AND finished_at IS NOT NULL AND failure_code IS NOT NULL))
);

-- Only one run per day at a time.
CREATE UNIQUE INDEX uq_reconciliation_runs_running
    ON mercato_payment.reconciliation_runs (provider, target_date) WHERE status = 'RUNNING';
CREATE INDEX idx_reconciliation_runs_date
    ON mercato_payment.reconciliation_runs (target_date DESC, started_at DESC, run_id DESC);

CREATE TABLE mercato_payment.reconciliation_reports (
    report_id                     VARCHAR(64) NOT NULL,
    run_id                        VARCHAR(64) NOT NULL,
    provider                      VARCHAR(32) NOT NULL,
    target_date                   DATE        NOT NULL,
    report_version                INTEGER     NOT NULL,
    run_type                      VARCHAR(16) NOT NULL,
    currency                      VARCHAR(3)  NOT NULL,
    local_payment_count           INTEGER     NOT NULL,
    local_payment_amount_minor    BIGINT      NOT NULL,
    local_refund_count            INTEGER     NOT NULL,
    local_refund_amount_minor     BIGINT      NOT NULL,
    provider_payment_count        INTEGER     NOT NULL,
    provider_payment_amount_minor BIGINT      NOT NULL,
    provider_refund_count         INTEGER     NOT NULL,
    provider_refund_amount_minor  BIGINT      NOT NULL,
    matched_count                 INTEGER     NOT NULL,
    discrepancy_count             INTEGER     NOT NULL,
    executed_at                   TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_reconciliation_reports PRIMARY KEY (report_id),
    CONSTRAINT uq_reconciliation_reports_run UNIQUE (run_id),
    CONSTRAINT uq_reconciliation_reports_version UNIQUE (provider, target_date, report_version),
    CONSTRAINT uq_reconciliation_reports_total UNIQUE (report_id, discrepancy_count),
    CONSTRAINT fk_reconciliation_reports_run
        FOREIGN KEY (run_id, provider, target_date, run_type)
        REFERENCES mercato_payment.reconciliation_runs (run_id, provider, target_date, run_type),
    CONSTRAINT chk_reconciliation_reports_counts CHECK (
        report_version >= 1
        AND local_payment_count >= 0 AND local_payment_amount_minor >= 0
        AND local_refund_count >= 0 AND local_refund_amount_minor >= 0
        AND provider_payment_count >= 0 AND provider_payment_amount_minor >= 0
        AND provider_refund_count >= 0 AND provider_refund_amount_minor >= 0
        AND matched_count >= 0 AND discrepancy_count >= 0)
);

-- line_no and discrepancy_total tie every line to the count in its report, so none can be added later.
CREATE TABLE mercato_payment.reconciliation_discrepancies (
    discrepancy_id          VARCHAR(64) NOT NULL,
    report_id               VARCHAR(64) NOT NULL,
    line_no                 INTEGER     NOT NULL,
    discrepancy_total       INTEGER     NOT NULL,
    discrepancy_type        VARCHAR(16) NOT NULL,
    record_kind             VARCHAR(16) NOT NULL,
    local_id                VARCHAR(64),
    local_amount_minor      BIGINT,
    local_currency          VARCHAR(3),
    local_status            VARCHAR(24),
    local_processed_at      TIMESTAMPTZ,
    -- Our id as the provider reports it. It may not exist on our side.
    provider_reference      VARCHAR(255),
    provider_transaction_id VARCHAR(255),
    provider_amount_minor   BIGINT,
    provider_currency       VARCHAR(3),
    provider_status         VARCHAR(16),
    provider_processed_at   TIMESTAMPTZ,

    CONSTRAINT pk_reconciliation_discrepancies PRIMARY KEY (discrepancy_id),
    CONSTRAINT uq_reconciliation_discrepancies_line UNIQUE (report_id, line_no),
    CONSTRAINT fk_reconciliation_discrepancies_report
        FOREIGN KEY (report_id, discrepancy_total)
        REFERENCES mercato_payment.reconciliation_reports (report_id, discrepancy_count),
    CONSTRAINT chk_reconciliation_discrepancies_line CHECK (line_no BETWEEN 1 AND discrepancy_total),
    CONSTRAINT chk_reconciliation_discrepancies_kind CHECK (record_kind IN ('PAYMENT', 'REFUND')),
    CONSTRAINT chk_reconciliation_discrepancies_snapshots CHECK (
        (discrepancy_type = 'MISSING_LOCAL'
            AND local_id IS NULL AND local_amount_minor IS NULL AND local_currency IS NULL
            AND local_status IS NULL AND local_processed_at IS NULL
            AND provider_transaction_id IS NOT NULL AND provider_amount_minor IS NOT NULL
            AND provider_currency IS NOT NULL AND provider_status IS NOT NULL
            AND provider_processed_at IS NOT NULL)
        OR (discrepancy_type = 'MISSING_PSP'
            AND local_id IS NOT NULL AND local_amount_minor IS NOT NULL AND local_currency IS NOT NULL
            AND local_status IS NOT NULL AND local_processed_at IS NOT NULL
            AND provider_reference IS NULL AND provider_amount_minor IS NULL
            AND provider_currency IS NULL AND provider_status IS NULL AND provider_processed_at IS NULL)
        OR (discrepancy_type IN ('AMOUNT_MISMATCH', 'STATUS_MISMATCH')
            AND local_id IS NOT NULL AND local_amount_minor IS NOT NULL AND local_currency IS NOT NULL
            AND local_status IS NOT NULL
            AND provider_transaction_id IS NOT NULL AND provider_amount_minor IS NOT NULL
            AND provider_currency IS NOT NULL AND provider_status IS NOT NULL
            AND provider_processed_at IS NOT NULL))
);

CREATE TABLE mercato_payment.reconciliation_resolutions (
    discrepancy_id  VARCHAR(64)  NOT NULL,
    resolution_note VARCHAR(500) NOT NULL,
    resolved_by     VARCHAR(128) NOT NULL,
    correlation_id  VARCHAR(128) NOT NULL,
    resolved_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_reconciliation_resolutions PRIMARY KEY (discrepancy_id),
    CONSTRAINT fk_reconciliation_resolutions_discrepancy
        FOREIGN KEY (discrepancy_id) REFERENCES mercato_payment.reconciliation_discrepancies (discrepancy_id),
    CONSTRAINT chk_reconciliation_resolutions_note CHECK (
        char_length(resolution_note) >= 5 AND resolution_note !~ '[[:cntrl:]]')
);

-- Backstop for the state machines: whatever the code does, a payment never goes backwards and
-- first_confirmed_at never changes.
CREATE FUNCTION mercato_payment.guard_payment()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'payment % must start as PENDING', NEW.payment_id;
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.payment_id, NEW.checkout_id, NEW.buyer_id, NEW.idempotency_key, NEW.content_hash, NEW.provider,
        NEW.amount_minor, NEW.currency, NEW.payment_deadline_at, NEW.created_at)
        IS DISTINCT FROM
       (OLD.payment_id, OLD.checkout_id, OLD.buyer_id, OLD.idempotency_key, OLD.content_hash, OLD.provider,
        OLD.amount_minor, OLD.currency, OLD.payment_deadline_at, OLD.created_at)
        OR (OLD.first_confirmed_at IS NOT NULL AND NEW.first_confirmed_at IS DISTINCT FROM OLD.first_confirmed_at)
        OR (OLD.provider_transaction_id IS NOT NULL
            AND NEW.provider_transaction_id IS DISTINCT FROM OLD.provider_transaction_id)
        OR (OLD.provider_processed_at IS NOT NULL
            AND NEW.provider_processed_at IS DISTINCT FROM OLD.provider_processed_at) THEN
        RAISE EXCEPTION 'payment %: a fixed field cannot change', OLD.payment_id;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('UNKNOWN', 'SUCCEEDED', 'FAILED'))
        OR (OLD.status = 'UNKNOWN' AND NEW.status IN ('SUCCEEDED', 'FAILED'))) THEN
        RAISE EXCEPTION 'payment %: % to % is not permitted', OLD.payment_id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION mercato_payment.guard_refund()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'refund % must start as PENDING', NEW.refund_id;
        END IF;
        -- SUCCEEDED is final, so this stays true once it has been seen.
        IF NOT EXISTS (SELECT 1 FROM mercato_payment.payments p
                       WHERE p.payment_id = NEW.payment_id AND p.status = 'SUCCEEDED') THEN
            RAISE EXCEPTION 'refund %: payment % has not succeeded', NEW.refund_id, NEW.payment_id;
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.refund_id, NEW.payment_id, NEW.checkout_id, NEW.order_id, NEW.provider, NEW.amount_minor,
        NEW.currency, NEW.reason_code, NEW.created_at)
        IS DISTINCT FROM
       (OLD.refund_id, OLD.payment_id, OLD.checkout_id, OLD.order_id, OLD.provider, OLD.amount_minor,
        OLD.currency, OLD.reason_code, OLD.created_at)
        OR (OLD.status = 'SUCCEEDED' AND
            (NEW.settlement_method, NEW.completed_at, NEW.external_reference_no, NEW.manual_reason, NEW.settled_by)
            IS DISTINCT FROM
            (OLD.settlement_method, OLD.completed_at, OLD.external_reference_no, OLD.manual_reason, OLD.settled_by))
    THEN
        RAISE EXCEPTION 'refund %: a fixed field cannot change', OLD.refund_id;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('PROCESSING', 'SUCCEEDED'))
        OR (OLD.status = 'PROCESSING' AND NEW.status IN ('SUCCEEDED', 'MANUAL_REVIEW'))
        OR (OLD.status = 'MANUAL_REVIEW' AND NEW.status IN ('PROCESSING', 'SUCCEEDED'))) THEN
        RAISE EXCEPTION 'refund %: % to % is not permitted', OLD.refund_id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_payments_guard
    BEFORE INSERT OR UPDATE ON mercato_payment.payments
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.guard_payment();
CREATE TRIGGER trg_refunds_guard
    BEFORE INSERT OR UPDATE ON mercato_payment.refunds
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.guard_refund();

-- A report is written together with all of its lines. Checked once, at commit.
CREATE FUNCTION mercato_payment.check_report_complete()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    lines BIGINT;
BEGIN
    SELECT count(*) INTO lines
    FROM mercato_payment.reconciliation_discrepancies d WHERE d.report_id = NEW.report_id;
    IF lines <> NEW.discrepancy_count THEN
        RAISE EXCEPTION 'report % has % lines, expected %', NEW.report_id, lines, NEW.discrepancy_count;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_reconciliation_reports_complete
    AFTER INSERT ON mercato_payment.reconciliation_reports
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.check_report_complete();

CREATE FUNCTION mercato_payment.prevent_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION '%.%: % is not permitted', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP;
END;
$$;

-- Financial records are never removed.
CREATE TRIGGER trg_payments_prevent_delete
    BEFORE DELETE ON mercato_payment.payments
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_payments_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.payments
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_refunds_prevent_delete
    BEFORE DELETE ON mercato_payment.refunds
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_refunds_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.refunds
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();

-- Written once, never changed.
CREATE TRIGGER trg_reconciliation_reports_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_reports
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_reports_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_reports
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_discrepancies_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_discrepancies
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_discrepancies_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_discrepancies
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_resolutions_prevent_mutation
    BEFORE UPDATE OR DELETE ON mercato_payment.reconciliation_resolutions
    FOR EACH ROW EXECUTE FUNCTION mercato_payment.prevent_mutation();
CREATE TRIGGER trg_reconciliation_resolutions_prevent_truncate
    BEFORE TRUNCATE ON mercato_payment.reconciliation_resolutions
    FOR EACH STATEMENT EXECUTE FUNCTION mercato_payment.prevent_mutation();
```

### 2.4 實測結果

2027-01-02，`postgres:18.7-alpine` 拋棄式容器，執行 Outbox V1 與 V2、本模組 V1 與 V2。付款、退款、Webhook、對帳的 SQL 依本文件的步驟撰寫，逾時設定同[第九節](#九交易鎖與逾時)。Mock PSP 用另外的連線與交易。每組測試用各自的資料庫，結束後已清除容器。

**付款與通知**

| 項目 | 結果 |
| ----- | ----- |
| 同一把鍵 20 個連線同時付款，共 20 輪 | 每輪 1 筆付款、**1 次扣款**、1 個事件。400 個回應是 20 個 `200` 與 380 個 `202`，付款編號相同 |
| 同鍵不同內容；另一位買家用相同的鍵；過期限後重送 | `409 IDEMPOTENCY_KEY_CONFLICT`；互不影響；回原本的結果，沒有再扣款 |
| 扣款後、記錄前當機 | 重送得到 `202`，不再扣款；60 秒後查單確認成功 |
| 同步回應、Webhook、查單同時到達，100 輪 | 每輪 1 個成功事件。之後再送成功與失敗各一次，**`first_confirmed_at` 都不變** |
| 同一通知 20 個連線同時到達，20 輪 | 每輪 1 次生效、19 次重複 |
| 同編號但內容不同 | 不處理 |
| 金額不符 | 維持 `UNKNOWN`、標記、停止查單、沒有事件；之後收到正確的成功結果仍可確認 |
| `FAILED` 之後收到成功；同一付款出現第二筆金流商交易 | 狀態不變，只標記，沒有事件 |
| 查無交易 | 建立後 10 分 29.999 秒仍是 `UNKNOWN`；10 分 30 秒轉 `FAILED` |
| 等鎖逾時 | 3 秒後 `55P03`，沒有變更 |

**退款**

| 項目 | 結果 |
| ----- | ----- |
| 同一筆付款的退款指令 20 個連線同時到達（10 個相同事件、10 個不同事件），20 輪 | 每輪只有 1 筆退款 |
| 查無付款、金額不符、結帳編號不符 | 拒絕，沒有退款 |
| 20 個執行者同時搶待退款 | 沒有一筆被兩人取得 |
| **租約過期後新舊執行者同時回報**，50 輪 | 一方成功、一方失敗，不論先後，最後都是 `SUCCEEDED`，1 個事件。舊執行者寫失敗一律被擋 |
| 一直失敗 | 第 0 秒、1 分、6 分、36 分、2 小時 36 分、8 小時 36 分共 6 次呼叫，然後 `MANUAL_REVIEW` |
| 逾時但其實已退款 | 下一次先查到成功，只呼叫過 1 次退款 |
| 連續當機 6 次，最後一次已經退款 | 只查詢就轉 `SUCCEEDED`，沒有第 7 次呼叫 |
| 連續當機 6 次，都沒送出 | 查詢後轉 `MANUAL_REVIEW` |
| 金流商回處理中 | 24 小時內查了 145 次，不消耗次數，只呼叫 1 次退款，之後 `MANUAL_REVIEW` |
| 後台重試 | 失敗時只呼叫 1 次就回 `MANUAL_REVIEW`；成功時 1 個事件 |
| 人工結案 | 金流商處理中、剛送出不到 10 分鐘：拒絕。金流商無法連線：允許 |
| 結案後金流商回報成功 | 標記，沒有第二個事件 |
| **查完金流商、鎖列之前，另一位員工重試並逾時，又回到 `MANUAL_REVIEW`**，20 輪 | 全部拒絕，沒有事件；之後再按會查到已退款。對照只確認狀態的寫法：結案成功，同一筆退款退了兩次 |
| 金流商回處理中，次數退回 0 | 下一次仍先查，只送過 1 次退款。對照以次數判斷的寫法：送了 2 次 |
| 人工結案與重試同時按，50 輪 | 每輪恰好一方成功，兩種勝負都出現過 |

**對帳、約束與負載**

| 項目 | 結果 |
| ----- | ----- |
| 同一天 20 個連線同時啟動，20 輪 | 每輪只有 1 個執行 |
| 租約過期被接手後，舊執行者寫報告 | 拒絕，只有接手者的報告 |
| 重跑；寫到一半中斷；差異數與報告不符；事後補差異 | 新增第 2 版；沒有留下報告；提交時拒絕；拒絕 |
| 20 人同時處置同一筆差異 | 1 人成功 |
| [7.3](#73-比對規則) 的規則，以腳本逐項推演 23 種情況（不經過資料庫） | 結果都與表格相同；退款失敗後隔天才成功，不論交易編號是否相同，兩天都零差異 |
| 不可變的表 `UPDATE`、`DELETE`、`TRUNCATE`；付款與退款 `DELETE`、`TRUNCATE` | 全部被 trigger 拒絕 |
| 直接用 SQL 改狀態，付款與退款各 16 種組合 | 只有轉換表內的會成功 |
| 未成功的付款、部分金額、第二筆退款、改首次確認時間 | 全部拒絕 |
| 29 個 CHECK，各欄位以代表值（可為空的含 NULL）組合，約 298 萬種 | 沒有任何一種算出 NULL |
| 20 個連線混合執行 1,200 次各種操作，3 輪 | 沒有死鎖、沒有等鎖逾時；每筆成功恰好 1 個事件；每筆退款最多 1 次真的退出去 |
| 查詢計畫（50 萬筆付款、5 萬筆退款） | 兩種掃描、清單、依結帳查詢、取一天的成功紀錄都用上表的索引，都在 1 毫秒內 |

## 三、狀態機

### 3.1 付款

```mermaid
stateDiagram-v2
    [*] --> PENDING : 新增付款並提交
    PENDING --> SUCCEEDED : 確認成功
    PENDING --> FAILED : 明確失敗或沒有送出
    PENDING --> UNKNOWN : 逾時、處理中、金額不符
    UNKNOWN --> SUCCEEDED : 查單或 Webhook 確認成功
    UNKNOWN --> FAILED : 明確失敗，或滿 10 分 30 秒仍查無
    SUCCEEDED --> [*]
    FAILED --> [*]
```

**確認服務的規則**。同步回應、Webhook、查單都用這張表，先鎖付款列再判斷。

| 目前狀態 | 成功，金額相符 | 成功，金額或幣別不符 | 明確失敗 | 處理中、結果不明 | 查無此交易 |
| ----- | ----- | ----- | ----- | ----- | ----- |
| `PENDING` | 轉 `SUCCEEDED`，發事件 | 轉 `UNKNOWN`，標記 `AMOUNT_MISMATCH` | 轉 `FAILED` | 轉 `UNKNOWN` | 未滿 10 分 30 秒轉 `UNKNOWN`，滿了轉 `FAILED` |
| `UNKNOWN` | 轉 `SUCCEEDED`，發事件 | 不變，標記 `AMOUNT_MISMATCH` | 轉 `FAILED` | 不變 | 同上 |
| `SUCCEEDED` | 不變 | 不變，標記並告警 | 忽略 | 忽略 | 忽略 |
| `FAILED` | 不變，標記 `SUCCESS_AFTER_FAILED` 並告警 | 不變，標記並告警 | 忽略 | 忽略 | 忽略 |

* **交易編號衝突**：同一筆付款出現與已存編號不同的成功交易，或這個交易編號已屬於另一筆付款，都標記 `TRANSACTION_CONFLICT` 並告警，不改結果。前者代表同一筆付款可能被扣兩次。
* **標記後停止自動查單**，立刻告警。之後若收到金額相符的成功結果仍會確認，並清除標記。
* **失敗的結果有帶金額時也要核對**，不符就照「金額不符」處理。
* `SUCCESS_AFTER_FAILED` 與 `AMOUNT_MISMATCH` 在 P0 沒有後台按鈕可以改狀態。由人工在金流商後台處理，並在對帳差異留下處置備註。

### 3.2 退款

```mermaid
stateDiagram-v2
    [*] --> PENDING : 收到退款指令
    PENDING --> PROCESSING : 執行者取得租約
    PROCESSING --> PROCESSING : 失敗待重試、處理中、換人接手
    PROCESSING --> SUCCEEDED : 金流商確認成功
    PROCESSING --> MANUAL_REVIEW : 第 6 次仍失敗，或等待超過 24 小時
    MANUAL_REVIEW --> PROCESSING : 後台重試
    MANUAL_REVIEW --> SUCCEEDED : Webhook 或查詢確認，或人工線下結案
    PENDING --> SUCCEEDED : Webhook 確認成功
    SUCCEEDED --> [*]
```

| 從 | 到 | 誰可以觸發 | 條件 | 同交易寫出 |
| ----- | ----- | ----- | ----- | ----- |
| – | `PENDING` | 退款指令 | 付款已成功、金額與結帳相符、還沒有退款 | 無 |
| `PENDING` | `PROCESSING` | 退款執行緒 | 取得租約 | 無 |
| `PROCESSING` | `PROCESSING` | 租約持有者 | 失敗且還有次數，或金流商處理中 | 無 |
| `PENDING`、`PROCESSING`、`MANUAL_REVIEW` | `SUCCEEDED` | 執行緒、Webhook、人工結案前的查詢 | 金流商回報成功且金額相符，**不需要租約** | `refund_completed` |
| `PROCESSING` | `MANUAL_REVIEW` | **租約持有者** | 次數用盡、等待逾時、金額不符，或後台重試失敗 | 無 |
| `MANUAL_REVIEW` | `PROCESSING` | 後台，`payment:refund:retry` | – | 審計 |
| `MANUAL_REVIEW` | `SUCCEEDED` | 後台，`payment:refund:manual_settle` | 先查過金流商，見 [6.4](#64-人工線下結案) | `refund_completed`、審計 |

其他組合一律拒絕。**成功是事實，誰知道都可以寫；失敗只是一次嘗試的結果，只有目前負責的人可以寫。**

`SUCCEEDED` 之後：

* 人工結案後又收到金流商成功：標記 `PROVIDER_SUCCESS_AFTER_MANUAL`，最優先告警，買家可能拿到兩次錢。
* 金流商成功後又說失敗：標記 `FAILED_AFTER_SUCCESS`，最優先告警，買家可能沒拿到錢。Mock 不會發生，Stripe 可能發生。
* 兩者都不改狀態、不再發事件，由人工與對帳處理。

## 四、發起付款

### 4.1 流程

```mermaid
sequenceDiagram
    participant B as 買家
    participant P as payment
    participant O as ordering.api
    participant D as mercato_payment
    participant G as 金流商
    B->>P: POST /api/v1/checkouts/{checkoutId}/payments（Idempotency-Key）
    P->>P: 身分、權限、輸入檢查（401、403、400）
    P->>D: 查鍵
    alt 鍵已存在
        P-->>B: 內容相同回目前狀態，不同回 409
    end
    P->>O: findCheckoutForPayment
    alt 不存在或不是本人
        P-->>B: 404 NOT_FOUND
    else 不可付款，或本地已有成功且未退款的付款
        P-->>B: 409
    end
    P->>P: 金流已啟用且取得名額，否則 503
    P->>D: 交易一：新增 PENDING，提交
    alt 沒有新增成功（同鍵的另一個請求先到）
        P->>D: 重讀
        P-->>B: 目前狀態，不扣款
    end
    P->>P: 再確認期限，以及建立未滿 30 秒
    P->>G: charge，此時沒有資料庫連線，最多 10 秒
    alt 明確成功或失敗
        G-->>P: 結果
        P->>D: 交易二：確認服務
        P-->>B: 200 與 SUCCEEDED 或 FAILED
    else 逾時、斷線、處理中
        P->>D: 交易二：轉 UNKNOWN，10 秒後查單
        P-->>B: 202
    end
```

* **金額、幣別、期限一律取自 `ordering` 並存成快照**，之後不再重新查詢。
* **本地已有成功付款的檢查**只是提早拒絕：付款成功事件還沒被 `ordering` 處理時，它仍會回 `PAYABLE`。已建立退款的付款不算，因為它沒有讓訂單成立。
* **處理中的付款不擋第二筆**。兩筆都成功時，由 `ordering` 裁決並退掉多的那筆。前端用提示避免重複付款。
* **名額在交易一之前取得**，所以金流未啟用或名額用完回 `503` 時一定沒有新增付款。其他 `503`（如資料庫故障）可能發生在扣款之後；不論哪一種，都用同一把鍵重試。

### 4.2 為什麼同一把鍵只會扣一次

1. 只有「`INSERT ... ON CONFLICT DO NOTHING` 成功且已提交」的那個請求，才會走到呼叫扣款。
2. 唯一鍵保證這樣的請求只有一個，不論有幾個實例。
3. 這個請求只呼叫一次，不重試。**逾時後也不重送扣款**，只查單。
4. 提交當下斷線、不確定有沒有寫入時，回 `500` 並且不呼叫扣款。

送給金流商的冪等鍵是 `payment_id`，只是多一層保護，不依賴它。

### 4.3 輸入與內容比對

| 項目 | 規則 |
| ----- | ----- |
| `Idempotency-Key` | `[A-Za-z0-9_-]{1,64}`，與結帳、調帳相同。P0 不刪除 |
| `paymentMethodToken` | `[A-Za-z0-9_-]{1,255}`。金流商在瀏覽器端代換的代碼，只在這次請求的記憶體內存在 |
| 像卡號的輸入 | 去掉空白與連字號後是 13 至 19 位數字，回 `400 INVALID_REQUEST` |
| 多餘的欄位 | 回 `400`。避免前端誤把卡號或 CVC 當成其他欄位送來卻沒人發現 |
| 內容雜湊 | SHA-256，依序為版本、`checkoutId`、`paymentMethodToken`，每個欄位前加長度 |

`400` 的回應與日誌只寫欄位名稱與原因，**不回顯內容**。請求的 record 要覆寫 `toString`。同一把鍵換一張卡會得到不同的代碼，所以回 `409 IDEMPOTENCY_KEY_CONFLICT`；前端每次重新按付款都要換新的鍵。

### 4.4 名額與逾時

| 項目 | 數值 | 說明 |
| ----- | ----- | ----- |
| 連線 | 2 秒 | 包含在整次 10 秒內 |
| 整次呼叫 | 10 秒 | 從開始到讀完回應主體 |
| 發起付款同時呼叫 | 每個實例 50 個 | 用完立刻回 `503`，不排隊 |
| 背景呼叫 | 查單 5 個、退款 5 個、對帳 1 個 | 與買家的名額分開，金流商變慢時不互相拖累 |

**JDK 的坑**：Java 25 的 `HttpRequest.timeout` 只算到收到標頭為止，主體慢慢傳就不受限（[JDK-8208693](https://bugs.openjdk.org/browse/JDK-8208693) 在 26 版才改）。轉接器要用 `sendAsync` 加 10 秒的等待上限，到時取消。

所有轉接器外面包一層 `GuardedPaymentGateway`：發現有進行中的交易就丟例外；未預期的例外一律轉成「結果不明」；記錄耗時與結果。

### 4.5 送出前的最後確認

提交交易一之後、呼叫扣款之前，再讀一次 `Clock`：

| 情況 | 結果 |
| ----- | ----- |
| 已超過 `payment_deadline_at` | 不送出，轉 `FAILED`，`failureCode` 是 `DEADLINE_PASSED` |
| 距離建立超過 30 秒 | 不送出，轉 `FAILED`，`failureCode` 是 `NOT_PROCESSED` |
| 其他 | 送出 |

兩種都回 `200`，因為付款已有結果，只是沒有扣款。30 秒這條讓查單能安心判斷「查無此交易」，見 [5.3](#53-查無此交易)。

## 五、查單與 Webhook

### 5.1 查單流程

```mermaid
sequenceDiagram
    participant S as 查單排程
    participant D as mercato_payment
    participant G as 金流商
    participant C as 確認服務
    S->>D: 交易一：取到期的付款（SKIP LOCKED），把 next_query_at 往後移，提交
    loop 每一筆，同時最多 5 筆
        S->>G: queryPayment，沒有資料庫連線
        G-->>S: 成功、失敗、處理中、查無、不明
        S->>C: 帶入得知結果當下的時間
        C->>D: 交易二：鎖付款、核對、更新、寫事件
    end
```

* 每 5 秒掃一次，每輪最多 50 筆。只查目前啟用的金流商。
* **不需要租約**：查單不改變金流商的資料，兩個實例重複查也無害。先把時間往後移，只是避免一起查同一筆；當機時下一次時間到了會再查。
* 付款已建立 24 小時仍沒有結果：標記 `QUERY_WINDOW_EXCEEDED`、告警、停止自動查單。狀態仍是 `UNKNOWN`，之後的 Webhook 仍可更新。

### 5.2 查單間隔

從付款建立起算。同步呼叫逾時轉 `UNKNOWN` 時，第一次在 10 秒後；一直停在 `PENDING`（當機）則在建立後 60 秒。

| 階段 | 間隔 | 理由 |
| ----- | ----- | ----- |
| 前 5 分鐘 | 15 秒 | 買家多半還在畫面前等 |
| 之後到付款期限加 30 分鐘 | 60 秒 | 這段時間內確認，訂單仍可成立。最多晚 1 分鐘知道 |
| 之後到建立滿 24 小時 | 10 分鐘 | 訂單已不可能成立，只剩退款，不必搶時間 |

一筆付款最多約 200 次查詢（20 + 40 + 140）。金流商長時間故障時，每輪上限讓查詢量固定；間隔會拉長，但不會遺漏。

### 5.3 查無此交易

請求可能還在路上，所以**查無一次不算失敗**。建立滿 **10 分 30 秒**仍查無，才轉 `FAILED`（`NOT_PROCESSED`，代表沒有處理到，可以重新付款）。

為什麼夠久：

1. 送出前檢查過建立未滿 30 秒，所以最晚在建立後 30 秒送出。
2. 整次呼叫最多 10 秒，所以建立後 40 秒，我方一定已斷線。
3. 從最晚可能送出的時間算起，到判定失敗剛好滿 10 分鐘，是最長請求時間（10 秒）的 60 倍。

因此不必另外記錄送出時間，少一次資料庫寫入。唯一擋不住的是檢查通過後、送出前，整個程序被暫停超過 10 分鐘。那時會出現「`FAILED` 之後成功」，由標記、告警與對帳處理，不會悄悄漏掉。

### 5.4 Webhook 流程

`POST /api/v1/webhooks/payments/{provider}`，不用 JWT，只認簽章。

```mermaid
sequenceDiagram
    participant G as 金流商
    participant W as Webhook 端點
    participant D as mercato_payment
    G->>W: 通知（時間戳、簽章、主體）
    alt 金流商不存在或未啟用
        W-->>G: 404
    else 主體超過 64 KB
        W-->>G: 413
    end
    W->>W: 用原始位元組驗簽，檢查正負 300 秒
    alt 驗簽失敗
        W-->>G: 401，不落庫
    end
    W->>D: 同一交易：新增通知紀錄
    alt 編號已存在
        W-->>G: 200，內容不同時告警
    else 新的通知
        W->>D: 鎖付款或退款，核對，更新狀態，寫事件，記下結果
        W-->>G: 200
    end
```

| 情況 | 回應 | `outcome` | 告警 |
| ----- | :-----: | ----- | :-----: |
| 生效 | 200 | `APPLIED` | – |
| 重複、亂序、已是終態 | 200 | 重複的不新增；其他 `NO_CHANGE` | – |
| 不支援的類型 | 200 | `UNSUPPORTED` | – |
| 查無付款或退款 | 200 | `TARGET_NOT_FOUND` | ✓ |
| 金額或幣別不符 | 200 | `AMOUNT_MISMATCH` | ✓ |
| 終態衝突、交易編號衝突 | 200 | `CONFLICT` | ✓ |
| 同編號但主體雜湊不同 | 200 | 不新增、不處理 | ✓ |
| 簽章正確但不是合法 JSON，或缺少必要欄位 | 400 | 不落庫 | ✓ |
| 資料庫故障、等鎖逾時 | 503 | 整筆回滾，等對方重送 | – |

* **去重用 `(provider, provider_event_id)`**，不用 `InboxGuard`：它只收 UUID，金流商的編號是字串。
* 新增通知紀錄是交易的第一步，同一通知同時到達時，後到的會等前一個提交，再看到已存在。
* `outcome` 先寫 `RECEIVED`，同一交易內改成結果。提交後不應看到 `RECEIVED`。
* **不存原文**，只存 [2.1](#21-er-圖) 的欄位與主體雜湊。日後要查原文，到金流商後台看。
* 支援的類型與必填欄位如下（另都要有 `eventId`、`type`）。缺必填欄位回 `400`、不落庫；`200` 沒有回應主體；其他類型只要有 `eventId` 與 `type` 就回 `200`、不處理。`amountMinor` 與 `currency` 同時出現或同時省略。

| `type` | 必填 | 選填（有帶金額就核對） |
| ----- | ----- | ----- |
| `payment.succeeded` | `paymentId`、`transactionId`、`amountMinor`、`currency`、`processedAt` | – |
| `payment.failed` | `paymentId`、`failureCode`（開放字串） | `transactionId`、`amountMinor`、`currency`、`processedAt` |
| `refund.succeeded` | `refundId`、`transactionId`（退款交易編號）、`amountMinor`、`currency`、`processedAt` | – |
| `refund.failed` | `refundId`、`failureCode` | 同 `payment.failed` |

* 退款失敗的通知不改狀態，執行緒下次會自己查。唯一例外是退款早已成功，這時標記 `FAILED_AFTER_SUCCESS`，見 [3.2](#32-退款)。

### 5.5 簽章規格

| 項目 | 規則 |
| ----- | ----- |
| `X-Mercato-Timestamp` | Unix 秒，十進位數字 |
| `X-Mercato-Signature` | `v1=` 加 64 個小寫十六進位字元 |
| 待簽內容 | 時間戳文字、`.`、**原始主體位元組**。不可先解析再序列化 |
| 演算法 | HMAC-SHA256，密鑰以 UTF-8 位元組使用 |
| 比對 | `MessageDigest.isEqual`，恆定時間 |
| 時間 | 與注入的 `Clock` 相差 300 秒以內，剛好 300 秒算通過 |
| 輪替 | 設定可放 1 至 2 把密鑰，依序計算，全部算完再判斷，任一相符就通過 |
| 事件編號 | 在主體的 `eventId`，受簽章保護。**沒有未簽章的事件編號標頭** |

缺少標頭、重複標頭、格式錯誤、過期、簽章不符都回同一個 `401 UNAUTHENTICATED`，不說明是哪一項。日誌只記金流商、原因代碼與 `correlationId`，不含主體、簽章與密鑰。

**可以重算的範例**。密鑰是示範用的假值：

```text
密鑰：demo-only-not-a-real-secret
時間戳：1798855200（2027-01-02T02:00:00Z）
主體（189 位元組，單行，結尾沒有換行）：
{"eventId":"evt_demo_0001","type":"payment.succeeded","paymentId":"pay_demo_0001","transactionId":"mpt_demo_0001","amountMinor":128000,"currency":"TWD","processedAt":"2027-01-02T02:00:00Z"}

X-Mercato-Timestamp: 1798855200
X-Mercato-Signature: v1=ebd248cffa6af93b7ca22335669d8130bc7596ec1ba3f169ebbf259116a044e6
```

```bash
printf '%s' '1798855200.{"eventId":"evt_demo_0001","type":"payment.succeeded","paymentId":"pay_demo_0001","transactionId":"mpt_demo_0001","amountMinor":128000,"currency":"TWD","processedAt":"2027-01-02T02:00:00Z"}' \
  | openssl dgst -sha256 -hmac 'demo-only-not-a-real-secret'
```

### 5.6 加進現有的安全過濾鏈

`IamSecurityConfiguration`〔已實作〕只有一條過濾鏈，依序是：公開路徑、Outbox 管理、`/api/v1/admin/**`、`/api/v1/**`（買家）、其他拒絕。Webhook 路徑目前會落在買家規則而被拒絕。修改兩處：

1. 新增一個只比對 `POST` 與完整路徑的 matcher，放在買家規則**之前**並 `permitAll`：

   ```java
   private static final RequestMatcher PAYMENT_WEBHOOK = PathPatternRequestMatcher.withDefaults()
           .matcher(HttpMethod.POST, "/api/v1/webhooks/payments/{provider}");
   ```

2. `requiredRealm` 對這個路徑回空值，帳號狀態檢查就不會把它當成買家路徑。

* 同一路徑的 `GET`、`HEAD`、`OPTIONS`，以及底下的其他路徑，仍落在買家規則，維持現在的結果。其他規則的順序與內容都不變。
* 不另開第二條過濾鏈：`correlationId`、錯誤格式、標頭設定會變成兩份，容易不一致。
* 金流商不會帶 `Authorization`。若帶了無效的 Bearer Token，仍會先得到 `401`，不影響安全。
* 控制器以 `HttpServletRequest` 讀原始位元組，最多讀 64 KB 加 1 位元組，不相信 `Content-Length`。不可宣告 `@RequestBody` 物件。
* `EndpointAuthorizationMatrixIntegrationTest` 加上這個路徑的每個方法，確認只有 `POST` 改變。

### 5.7 首次確認時間

`first_confirmed_at` 取「知道結果的那一刻」，也就是同步回應返回、查單返回、Webhook 驗簽通過的當下，**在等資料庫鎖之前**就先取好。等鎖可能花 3 秒，剛好跨過寬限期會改變裁決。

同時有兩個來源時，以先拿到鎖的為準，之後的都不改。付款成功事件帶的是同一個值。金流商回報的時間另存 `provider_processed_at`，只供對帳，不用來裁決。

## 六、退款

### 6.1 收到退款指令

消費者以 group `payment` 訂閱 `mercato.payment.commands.v1`，寫法同 `InventoryCommandConsumer`〔已實作〕。

1. 設定逾時，再進入 `InboxGuard`。
2. 鎖付款列，核對。
3. 新增 `PENDING` 退款，`next_attempt_at` 為現在。**不在這裡呼叫金流。**

| 情況 | 結果 |
| ----- | ----- |
| 已有退款 | 略過，算處理成功 |
| 查無付款、付款沒有成功、金額、幣別或結帳編號不符 | `NonRetryableEventException`，轉 `FAILED` 並告警 |
| 不認得的類型、版本、格式 | 同上 |
| 資料庫暫時故障 | 丟一般例外，由 Outbox 重試 |

`NonRetryableEventException` 的說明原本寫「只用於契約錯誤，不用於業務拒絕」。這裡仍適用：退款指令一定來自我方已發出的付款成功事件，對不上就是資料錯誤，重試也不會變好。轉 `FAILED` 後，同一個結帳後面的指令會停住，這是刻意的，金錢對不上時應該先查明再繼續。查明後用既有的重送功能處理。

### 6.2 執行與重試

```mermaid
sequenceDiagram
    participant W as 退款執行緒
    participant D as mercato_payment
    participant G as 金流商
    participant B as Outbox
    W->>D: 短交易：取一筆到期的退款，記下原本的狀態，換新租約，次數加一，提交
    alt 原本不是 PENDING
        W->>G: queryRefund，沒有資料庫連線
        G-->>W: 成功、處理中、不明、查無、失敗
    end
    alt 原本是 PENDING，或查無、已失敗
        W->>G: refund，冪等鍵固定是 refund_id
        G-->>W: 結果
    end
    W->>D: 短交易：鎖退款列
    alt 成功
        W->>D: 轉 SUCCEEDED，不看租約
        W->>B: 同交易寫 refund_completed
    else 處理中
        W->>D: 退回這一次的次數，10 分鐘後再查
    else 失敗或不明，租約仍是自己的
        W->>D: 還有次數就排下次，否則轉 MANUAL_REVIEW 並告警
    else 租約已被接手
        W->>W: 什麼都不寫
    end
```

* **怎麼判斷第一次送出**：看取得租約**之前**的狀態，只有 `PENDING` 才算第一次，可以直接送；其他一律先查。這個狀態要在改成 `PROCESSING` 之前讀出並交給執行者。**不可用 `attempt_count` 判斷**：金流商回處理中時會退回次數，它可能回到 0，下一次就會被誤認為第一次，跳過查詢又送一次退款。
* **重試間隔**：1 分、5 分、30 分、2 小時、6 小時。首次加 5 次重試共 6 次，全部失敗約在 8 小時 36 分後。前兩次處理短暫抖動，後三次撐過大多數金流商故障；整段短於[訂單告警](ordering.md#十二觀測)的 24 小時，人工還有時間處理。
* **租約 2 分鐘**：查詢加退款最多 20 秒，加上前後兩個各 10 秒上限的短交易，共 40 秒。租約到期就由任何執行者接手。
* **呼叫 `refund` 前先確認租約還沒到期**：第一次送出也一樣，用注入的 `Clock` 與取得租約時的到期時間比較。已到期就放棄，不送出、不寫任何結果，交給接手者。這避免執行者停頓很久後醒來，在退款已經人工結案時又送出一次。這個檢查**只能縮小風險**：檢查後到送出前仍可能暫停，最後的保護仍是冪等鍵與先查再送。
* **結果不明也算一次失敗，但不送退款**：先查的那一步不明時，不會接著呼叫 `refund`，避免對一個狀態不明的金流商再送一次。
* **次數用完但上次當機**：再取得一次租約，只查詢、不送退款、不加次數。查到成功就完成，否則轉 `MANUAL_REVIEW`。
* **金流商回「已受理、處理中」**：不算失敗、不消耗次數，每 10 分鐘查一次，從第一次受理算起最長 24 小時，超過轉 `MANUAL_REVIEW`（`PENDING_TIMEOUT`）。
* 每 5 秒掃一次，同時最多 5 筆。金額不符直接轉 `MANUAL_REVIEW`（`AMOUNT_MISMATCH`），不重試。

**退款失敗代碼（`refunds.last_failure_code`）**

| `last_failure_code` | 來源 | 意思 |
| ----- | ----- | ----- |
| `PROVIDER_REJECTED` | 金流商 | 金流商明確拒絕退款，或其他無法對應的拒絕原因 |
| `INSUFFICIENT_FUNDS` | 金流商 | 商戶於金流商帳戶餘額不足，無法退款 |
| `CARD_EXPIRED` | 金流商 | 原付款卡片已過期或失效，金流商無法原路退回 |
| `INVALID_REQUEST` | 金流商 | 金流商回報退款請求無效（例如原交易不存在、不可退款或已退過） |
| `PROVIDER_INDETERMINATE` | 系統 | 呼叫金流商逾時、斷線、5xx 或回應不明，無法確定結果 |
| `NOT_PROCESSED` | 系統 | 連續當機或重試機會耗盡後，向金流商查詢仍查無此筆退款 |
| `PENDING_TIMEOUT` | 系統 | 金流商受理後持續處理中超過最長等待時間（預設 24 小時） |
| `AMOUNT_MISMATCH` | 系統 | 金流商回報的退款金額或幣別與我方紀錄不符 |

轉接器負責把金流商的明確失敗代碼對應到前四項，對不到的用 `PROVIDER_REJECTED`，原始代碼只進日誌。

**為什麼每次都先查**：金流商的冪等鍵通常只保留一段時間，過了就會當成新的退款。例如 [Stripe 在至少 24 小時後刪除](https://docs.stripe.com/api/idempotent_requests)。自動重試都在 9 小時內，但後台重試可能在幾天後。先查的結果不受保留時間影響；冪等鍵則補上「查詢當下請求還在路上」的空隙。兩層都要有。

### 6.3 後台重試

1. 一個交易：`MANUAL_REVIEW → PROCESSING`，`next_attempt_at` 為現在，清空受理時間，寫審計。狀態不對回 `409 INVALID_STATUS_TRANSITION`。
2. 回 `202`。由同一個退款執行緒處理，不另寫同步呼叫的路徑。
3. 執行**一次**，一樣先查再送。失敗直接回 `MANUAL_REVIEW`，不自動重試。`auto_retry` 為 `false` 就是這個意思。
4. 執行到一半當機：接手者只查詢，不再送一次，沒成功就回 `MANUAL_REVIEW`。

重複按重試時，第二次會因狀態已是 `PROCESSING` 得到 `409`，不會多送。

### 6.4 人工線下結案

員工已用匯款等方式把錢還給買家，才使用這個動作。

```mermaid
sequenceDiagram
    participant S as 員工
    participant P as payment
    participant G as 金流商
    participant D as mercato_payment
    S->>P: POST /api/v1/admin/refunds/{refundId}/manual-settle（憑證單號、原因）
    P->>P: 權限與輸入檢查（401、403、400）
    P->>D: 讀退款並記下 last_attempt_at，不存在回 404，不是 MANUAL_REVIEW 回 409
    P->>G: queryRefund，沒有資料庫連線
    alt 已成功
        P->>D: 照正常流程轉 SUCCEEDED 並發事件
        P-->>S: 409 REFUND_HANDLED_BY_PROVIDER
    else 處理中，或剛送出不到 10 分鐘且沒有明確失敗
        P-->>S: 409 REFUND_HANDLED_BY_PROVIDER
    else 查無、已失敗、查詢失敗、金額不符
        P->>D: 鎖退款列，重新讀取狀態與 last_attempt_at
        alt 狀態已不是 MANUAL_REVIEW
            P-->>S: 409 INVALID_STATUS_TRANSITION
        else last_attempt_at 與查詢前不同
            P-->>S: 409 REFUND_HANDLED_BY_PROVIDER（RECENTLY_SENT）
        else 都沒有變
            P->>D: 轉 SUCCEEDED，同交易寫事件與審計
            P-->>S: 200
        end
    end
```

| 欄位 | 規則 |
| ----- | ----- |
| `externalReferenceNo` | 去除前後空白後 3 至 128 個 Unicode 字元，不含控制字元 |
| `reason` | 去除前後空白後 5 至 500 個 Unicode 字元，不含控制字元 |

* **剛送出不到 10 分鐘也拒絕**：上一次退款可能逾時、還在路上，這時查詢會回「查無」，立刻線下退款就可能退兩次。理由同 [5.3](#53-查無此交易)。
* **鎖列後要再確認 `last_attempt_at` 沒有改變**：查詢金流商最多 10 秒，這段時間沒有鎖。另一位員工可能剛好按了重試，退款送出後逾時，又回到 `MANUAL_REVIEW`。狀態看起來沒變，但有一筆退款還在路上，手上的查詢結果已經過時。這時一律拒絕，退款不變、不發事件，照一般拒絕寫 `DENIED` 審計。員工再按一次就會重新查詢。
* 查詢結果寫入審計的 `providerCheck`：`NOT_FOUND`、`FAILED`、`AMOUNT_MISMATCH`，查詢失敗是 `UNAVAILABLE`。`200` 回應也帶同一個 `providerCheck`；它不存進退款，查詢退款時沒有。
* `409` 的 `details.providerStatus` 是 `SUCCEEDED`、`PROCESSING` 或 `RECENTLY_SENT`，畫面可據此說明。
* 結案也會發 `refund_completed`，訂單才能離開 `CANCELLING`。

## 七、對帳

### 7.1 什麼時候跑、跑哪一天

* **營業日是台北日期**，範圍為當天 00:00（含）到隔天 00:00（不含）。
* **依金流商回報的處理時間決定屬於哪一天**，兩邊用同一個時鐘，午夜前後不會因為時鐘差異而誤報。
* 每 5 分鐘檢查一次：台北時間 03:00 以後，最近 7 天裡每一天，是否都有在該日結束後的 03:00 以後產出的報告。沒有就執行，由舊到新。這一個規則同時涵蓋每日排程、失敗重試與漏跑補跑，應用停機幾天也會自己補上。
* 失敗後至少隔 30 分鐘再試。同一天連續失敗 3 次告警。
* **手動**可選昨天到 90 天前（可設定）。90 天足夠涵蓋一季的查帳，也避免誤選很久以前、金流商已不提供明細的日期而得到整份都是 `MISSING_PSP` 的報告。

### 7.2 流程

```mermaid
sequenceDiagram
    participant S as 排程或後台
    participant R as 對帳執行緒
    participant D as mercato_payment
    participant G as 金流商
    S->>D: 新增 RUNNING，同一天已有就拒絕（後台回 409，成功回 202）
    R->>D: 取得或接手租約（5 分鐘）
    loop 每一頁
        R->>G: fetchSettlementRecords，沒有資料庫連線
        R->>D: 延長租約，失去租約就停止
    end
    R->>D: 唯讀快照交易：讀我方紀錄
    R->>R: 在記憶體比對
    R->>D: 同一交易：核對租約，寫報告與全部差異，RUNNING 轉 COMPLETED
    alt 任一步失敗
        R->>D: 轉 FAILED，沒有報告
    end
```

* 手動執行的審計與新增 `RUNNING` 同一交易。回應含 `runId`，用 `GET .../runs/{runId}` 查進度。
* 我方紀錄在拉完金流商清單**之後**，用一個 `REPEATABLE READ` 唯讀交易讀取，避免讀到一半有人更新。
* 報告一律新增一版，不覆寫。拉取失敗、當機、失去租約都不會留下半份報告。
* 差異超過 10,000 筆視為設定錯誤（例如連到別的帳號），轉 `FAILED`（`TOO_MANY_DISCREPANCIES`）並告警，不寫報告。

### 7.3 比對規則

比對鍵是金流商交易編號加我方編號（付款 `payment_id`、退款 `refund_id`）。我方「已成功」指付款或退款的狀態是 `SUCCEEDED`。

「成功時間」指金流商回報的處理時間。

1. 逐筆看金流商清單。找不到我方編號，不論成功或失敗，都是 `MISSING_LOCAL`。
2. 找得到時，**先看這筆是失敗還是成功**，再套用下面對應的表。失敗紀錄不可先比對交易編號，否則較早的失敗嘗試會被誤判成多出來的交易。
3. 我方當天已成功、但沒有對到任何金流商紀錄的，是 `MISSING_PSP`。對到是指有一筆成功紀錄落在下方成功表的後三列，或有一筆失敗紀錄被判為差異。判為「不算差異」的失敗紀錄不算對到。

**金流商是失敗：退款**

退款會自動重試 8 小時 36 分，後台重試可能更晚，所以失敗與成功常常不在同一天的清單。我方退款也沒有 `FAILED` 狀態。由上往下，第一個符合的生效。

| 我方退款 | 結果 |
| ----- | ----- |
| 還沒成功：`PENDING`、`PROCESSING`、`MANUAL_REVIEW` | 一致 |
| 人工線下結案 | 一致，這正是改走線下的原因 |
| 金流商退款成功，但交易編號與這筆不同 | 較早的失敗嘗試，不算差異 |
| 金流商退款成功，交易編號相同，這筆失敗早於成功時間；而且成功時間不在這一天，或這一天的清單也有同編號的成功紀錄 | 較早的失敗嘗試，不算差異 |
| 金流商退款成功，交易編號相同，其他情況 | `STATUS_MISMATCH` |

最後一列包含兩種情況：這一天只有失敗紀錄，我方卻記錄這一天成功；或失敗發生在成功**之後**，即使隔了幾天。後者代表退款先成功、後來被退回，買家沒有收到錢，不可忽略。

**金流商是失敗：付款**

一筆付款只送出一次，沒有「較早的嘗試」，所以只看狀態。

| 我方付款 | 結果 |
| ----- | ----- |
| `FAILED` | 一致 |
| `PENDING`、`UNKNOWN` | `STATUS_MISMATCH` |
| `SUCCEEDED` | `STATUS_MISMATCH` |

**金流商是成功：付款與退款**

由上往下，第一個符合的生效。

| 情況 | 結果 |
| ----- | ----- |
| 我方已成功，但記的是另一個交易編號；或同一個我方編號的第二筆成功 | `MISSING_LOCAL`，多出的這筆 |
| 金額或幣別不同 | `AMOUNT_MISMATCH` |
| 我方還沒成功、是 `FAILED`，或是人工結案 | `STATUS_MISMATCH` |
| 都相同 | 一致 |

**例子**：退款第 1 天 23:50 失敗，第 2 天 00:25 重試成功。第 1 天的清單只有失敗紀錄，但 03:00 對帳時我方已是 `SUCCEEDED`。它是較早的失敗嘗試，所以第 1 天沒有差異；第 2 天的成功紀錄與我方一致，也沒有差異。之後重跑這兩天，結果相同。

* **一筆紀錄只產生一個差異**。金額不符優先：失敗紀錄要判為 `STATUS_MISMATCH` 時，如果金額也不同，就記 `AMOUNT_MISMATCH`。兩邊的狀態、金額、時間都存進快照，不會漏看。
* **人工線下結案的退款不算 `MISSING_PSP`**，因為錢本來就不是從金流商退的。
* 判為一致或不算差異的失敗紀錄不比對金額，因為沒有動到錢。報告的筆數、總額與一致筆數只計成功的紀錄。

### 7.4 差異處置

* 後台待辦**預設只看每個日期最新的一份報告**，避免重跑後同一筆差異出現兩次。舊報告仍可指定查看；指定 `reportId` 時，沒帶 `resolved` 回全部。
* 處置新增一列 `reconciliation_resolutions`，同交易寫審計。備註 5 至 500 個 Unicode 字元，不含控制字元。已處置過回 `409 INVALID_STATUS_TRANSITION`。
* 重跑後還存在的差異會出現在新報告，要重新處置。它代表問題仍在。
* **不提供改帳、補扣、補退。** 修正走退款的重試或人工結案，或在金流商後台處理。

## 八、每個中斷點的結果

「中斷」包含程序被砍、資料庫斷線、失去租約。

**付款**

| 中斷在 | 我方 | 金流商 | 之後 | 結果 |
| ----- | ----- | ----- | ----- | ----- |
| 交易一提交前 | 沒有付款 | 沒有收到 | 同鍵重試會重新開始 | 沒扣款 |
| 交易一提交後、送出前 | `PENDING` | 沒有收到 | 60 秒後查單，查無；10 分 30 秒後 `FAILED` | 沒扣款，可換新鍵重付 |
| 送出後、金流商還沒處理 | `PENDING` | 處理中 | 查單得到最後結果 | 照金流商結果 |
| 金流商成功，交易二之前 | `PENDING` | 已扣款 | Webhook 或查單確認 | `SUCCEEDED`，發一個事件 |
| 交易二提交後、事件投遞前 | `SUCCEEDED` | 已扣款 | Outbox 重啟後繼續投遞 | 不掉單 |
| Webhook 交易中途 | 整筆回滾 | – | 對方重送，查單也會查到 | 不掉單 |

**退款**

| 中斷在 | 我方 | 金流商 | 之後 | 結果 |
| ----- | ----- | ----- | ----- | ----- |
| 處理指令中途 | 回滾，沒有 Inbox 紀錄 | – | Outbox 重送 | 一筆退款 |
| 建立退款後 | `PENDING` | – | 執行緒 5 秒內取走 | 正常執行 |
| 取得租約後、送出前 | `PROCESSING`，次數已加 | 沒有收到 | 租約到期，接手者先查，查無再送 | 退一次 |
| 金流商已退款、記錄前 | `PROCESSING` | 已退款 | 接手者查到成功 | 退一次，發一個事件 |
| 記錄後、事件投遞前 | `SUCCEEDED` | 已退款 | Outbox 繼續投遞 | 訂單會完成取消 |
| 第 6 次執行中 | `PROCESSING`，次數 6 | 不一定 | 接手者只查詢 | 成功，或轉人工 |
| 後台重試執行中 | `PROCESSING` | 不一定 | 接手者只查詢 | 成功，或回 `MANUAL_REVIEW` |
| 人工結案提交前 | `MANUAL_REVIEW` | – | 員工重新整理後再做 | 沒有變更 |

**對帳**

| 中斷在 | 結果 |
| ----- | ----- |
| 拉取途中 | 仍是 `RUNNING`；租約 5 分鐘後由其他實例接手，從第一頁重新開始 |
| 寫報告途中 | 整筆回滾，沒有半份報告；同上接手 |

**結論**

* **不會多扣**：扣款只由新增成功的那個請求呼叫一次，任何恢復流程都只查單。買家用不同的鍵付了兩次，由 `ordering` 裁決退款。
* **不會漏退**：退款列與指令的 Inbox 同一交易；沒完成的退款一定有下次執行時間（`chk_refunds_schedule`）；用盡次數就進人工待辦並告警。
* **不會多退**：一筆付款一筆退款，每次重送前先查，冪等鍵固定。人工結案前也先查。
* **不會掉單**：沒有結果的付款一定在查單或人工清單內（`chk_payments_query`）；成功與事件同一交易。

## 九、交易、鎖與逾時

**鎖順序**：Inbox 或通知紀錄 → `payments` → `refunds` → Outbox 的分區鎖。對帳的表自成一組：`runs` → `reports` → `discrepancies` → `resolutions`。

| 交易 | 依序取得的鎖 |
| ----- | ----- |
| 新增付款 | 新付款（唯一鍵） |
| 確認付款（同步、查單） | 付款 → Outbox |
| Webhook，付款類 | 通知 → 付款 → Outbox |
| Webhook，退款類 | 通知 → 退款 → Outbox |
| 取到期的付款 | 付款（`SKIP LOCKED`，不等待） |
| 退款指令 | Inbox → 付款 → 新退款 |
| 退款取得租約 | 退款（`SKIP LOCKED`，不等待） |
| 退款回報結果 | 退款 → Outbox |
| 後台重試 | 退款 → 審計 |
| 人工結案 | 退款 → Outbox → 審計 |
| 建立或接手對帳、延長租約 | 執行（手動時再寫審計） |
| 寫報告 | 執行 → 新報告 → 新差異 |
| 處置差異 | 新處置 → 審計 |

**不會死鎖**：每個交易都只依這個順序往後取得鎖，不會形成互相等待的環。容易漏掉的點：

* **通知與 Inbox** 一定是交易的第一步。等待同一通知時，自己還沒有其他鎖。
* **人工結案**鎖住退款後，要重新確認狀態與 `last_attempt_at`，理由見 [6.4](#64-人工線下結案)。查詢金流商時沒有鎖，查詢前讀到的資料可能已經過時。
* **新增退款的外鍵檢查**會對付款列取共用鎖，但同一交易已經持有更強的鎖。更新退款不會改外鍵欄位，不會回頭鎖付款。
* **退款的 guard trigger** 讀付款狀態時不加鎖。`SUCCEEDED` 是終態，讀到就不會再變。
* **Outbox 分區鎖**最後取得，一個交易只寫一個分區。審計是單純新增，不等別人。
* `first_confirmed_at` 的時間在取得任何鎖之前就取好。

| 逾時 | 數值 | 範圍 |
| ----- | ----- | ----- |
| 等鎖 `lock_timeout` | 3 秒 | 每個寫入交易 |
| 單句 `statement_timeout` | 5 秒 | 寫入交易與查詢 |
| 整筆 `transaction_timeout` | 10 秒 | 每個交易，包含對帳寫報告 |

* 做法同 `InventoryRepository.limitWaits`〔已實作〕：交易第一句以 `set_config(..., true)` 設定三個值，消費者在 `InboxGuard` **之前**設定。
* 整筆逾時會中斷連線，回滾也會失敗，要像 `InventoryService.inTransaction` 一樣還原成原本的錯誤。
* 隔離等級是 `READ COMMITTED`，取得鎖後才讀最新狀態。只有對帳的唯讀快照用 `REPEATABLE READ`。
* **交易內不呼叫金流商，也不呼叫 `findCheckoutForPayment`**。
* 提交前的逾時或資料庫錯誤回 `503`；提交當下斷線回 `500`。例外：扣款已送出、只是交易二失敗時回 `202`，因為付款確實存在、只是還沒有結果，查單會補上。

## 十、`PaymentGateway` 與 Mock PSP

### 10.1 介面草案

放在 `payment.internal.gateway`。核心只認識這裡的型別，不認識任何金流商的 SDK。

```java
/**
 * One payment provider. Implementations hold no database connection of ours while they wait, give up after
 * 10 seconds, and report a timeout or broken connection as Indeterminate instead of throwing.
 */
public interface PaymentGateway {
    /** Name used in the webhook path and stored with every payment, such as "mock". */
    String provider();

    PaymentResult charge(ChargeRequest request);
    PaymentResult queryPayment(PaymentQuery query);
    RefundResult refund(RefundRequest request);
    RefundResult queryRefund(RefundQuery query);

    /** Records processed in [from, to). Pass the cursor of the previous page, or null for the first. */
    SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor);
}

/** paymentMethodToken is used once and never stored; toString must leave it out. */
public record ChargeRequest(String paymentId, String checkoutId, long amountMinor, String currency,
                            String paymentMethodToken) {}

/** transactionId is null when the provider never answered; createdAt narrows the search by our own id. */
public record PaymentQuery(String paymentId, String transactionId, Instant createdAt) {}

/** refundId is also the provider's idempotency key and never changes. */
public record RefundRequest(String refundId, String paymentId, String paymentTransactionId,
                            long amountMinor, String currency) {}
/**
 * Must resolve authoritatively by refundId with precedence: SUCCEEDED > PROCESSING > latest FAILED.
 * providerRefundId is only a hint and must never hide a newer attempt after an earlier failure.
 */
public record RefundQuery(String refundId, String paymentTransactionId, String providerRefundId) {}

public sealed interface PaymentResult {
    record Succeeded(String transactionId, long amountMinor, String currency, Instant processedAt,
                     CardSummary card) implements PaymentResult {}
    record Failed(PaymentFailureCode code, String transactionId) implements PaymentResult {}
    record Processing(String transactionId) implements PaymentResult {}
    /** Only from a query. From charge it is treated as Indeterminate. */
    record NotFound() implements PaymentResult {}
    record Indeterminate(IndeterminateReason reason) implements PaymentResult {}
}

public sealed interface RefundResult {
    record Succeeded(String providerRefundId, long amountMinor, String currency,
                     Instant processedAt) implements RefundResult {}
    record Failed(RefundFailureCode code) implements RefundResult {}
    record Processing(String providerRefundId) implements RefundResult {}
    record NotFound() implements RefundResult {}
    record Indeterminate(IndeterminateReason reason) implements RefundResult {}
}

public enum IndeterminateReason { TIMEOUT, CONNECTION, PROVIDER_ERROR, INVALID_RESPONSE, UNEXPECTED }

/** brand and last4 may be null. */
public record CardSummary(String brand, String last4) {}

public record SettlementPage(List<SettlementRecord> records, String nextCursor) {}
public record SettlementRecord(Kind kind, String transactionId, String merchantReference, long amountMinor,
                               String currency, Status status, Instant processedAt) {
    public enum Kind { PAYMENT, REFUND }
    public enum Status { SUCCEEDED, FAILED }
}

/** Turns one provider's signed request into our own notification. Makes no remote call. */
public interface WebhookAdapter {
    String provider();
    /** Empty when a header is missing, malformed, out of the time window, or no secret matches. */
    Optional<VerifiedWebhook> verify(HttpHeaders headers, byte[] rawBody, Instant now);
}
```

* `VerifiedWebhook` 含事件編號、類型、我方編號、交易編號、同一組結果型別、簽章時間，以及用來比對內容的雜湊。
* 以 `sealed` 型別加 `switch` 處理結果，少處理一種就不能編譯。
* `Failed` 只用在金流商**明確說失敗**。`5xx`、看不懂的回應、逾時都是 `Indeterminate`。
* **`processedAt` 在四個地方必須是同一個來源**：同步回應、查詢、Webhook、結算清單。否則午夜前後會誤報。

### 10.2 P1 接 Stripe 的對應

依 2027-01-02 的 Stripe 官方文件確認，開工時要再核對版本。

| 介面 | Stripe | 注意 |
| ----- | ----- | ----- |
| `charge` | 建立並確認 PaymentIntent：`confirm=true`、`error_on_requires_action=true`，`metadata` 放 `paymentId`，冪等鍵為 `paymentId` | 卡片被拒轉 `Failed`；需要 3D 驗證的卡當作被拒，轉 `Failed`，原因是 `AUTHENTICATION_REQUIRED`，見[已定事項](#183-已定事項) |
| `queryPayment` | 有編號就直接讀取；沒有編號就以 `created` 範圍[列出 PaymentIntent](https://docs.stripe.com/api/payment_intents/list)，比對 `metadata` | 不用 Search：[剛建立的資料不保證查得到](https://docs.stripe.com/search)。也不可用重送建立來查詢 |
| `refund` | 建立 Refund，`metadata` 放 `refundId`，冪等鍵為 `refundId` | 狀態 `pending`、`requires_action` 轉 `Processing`；`failed`、`canceled` 轉 `Failed` |
| `queryRefund` | 一律依 PaymentIntent 列出全部 Refund 再比對 `metadata` 的 `refundId`，回傳優先順序為成功 > 處理中 > 最近一次失敗；不可只讀舊的 `providerRefundId`（避免舊失敗紀錄遮蔽重送後的新成功退款） | `providerRefundId` 僅作輔助 |
| `fetchSettlementRecords` | 列出 Balance Transaction，以來源的 Charge 或 Refund 的金額與建立時間為準 | 範圍前後多抓一小時再過濾，避免入帳時間與建立時間差幾秒 |
| `WebhookAdapter` | `Stripe-Signature` 的 `t` 與 `v1`，待簽內容同樣是時間戳、`.`、原始主體，容許 5 分鐘 | 訂閱 `charge.succeeded`（自帶卡別與時間）、`payment_intent.payment_failed`、`refund.*`。雜湊排除會變動的欄位 |

**核心不必改**：確認服務、退款執行、對帳、去重、審計都只用上面的型別。P1 新增的是轉接器、設定與前端的卡片元件，另外在發起付款補上[失敗上限](#十五後續階段)。3D 驗證 P1 不支援；以後要支援時，需要新的付款狀態與前端跳轉，會改到核心。

兩個 Stripe 的行為要先知道：

* **同一把冪等鍵會重播第一次的結果，[包含 `500`](https://docs.stripe.com/api/idempotent_requests)**，至少 24 小時。我方退款鍵固定，所以第一次若得到 `500`，9 小時內的自動重試都可能拿到同一個 `500`，最後轉 `MANUAL_REVIEW`，超過 24 小時後由後台重試才會成功。不會多退，只是變慢。P1 開工時評估轉接器能否在「先查到確定沒有退款」後換一把鍵；Stripe [不允許退款總額超過原付款](https://docs.stripe.com/refunds)，是這個做法的保底。
* **退款成功後仍可能失敗**，款項退回我方帳戶。由 [3.2](#32-退款) 的 `FAILED_AFTER_SUCCESS` 標記與告警處理。

### 10.3 供應商設定與防呆

`mercato.payment.provider` 只接受 `none`（預設）與 `mock`，P1 加入 `stripe`。其他值啟動失敗。

| 設定 | 環境 | 結果 |
| ----- | ----- | ----- |
| `none` | 任何 | 正常啟動。發起付款回 `503`；退款指令照常建立退款，但查單、退款執行、對帳都不啟動；Webhook 一律 `404`；後台重試、手動對帳、人工結案回 `503` |
| `mock` | 啟用中的 profile 至少一個，而且**全部**都是 `local` 或 `test` | 啟用 Mock PSP |
| `mock` | 其他，包含沒有指定 profile、`prod`、同時指定 `local,prod` | **啟動失敗** |

* **目前的情況**：程式裡只有 `IamSecurityConfiguration` 用 `acceptsProfiles("local")` 判斷是否公開 API 文件，沒有其他 profile 用法，現有測試也都沒有指定 profile。所以「沒有 profile」必須視為不允許，不能當成開發環境。
* 直接檢查 `Environment.getActiveProfiles()`，不用 `acceptsProfiles`：後者在 `local,prod` 時也會通過。
* 檢查寫在 `BeanFactoryPostProcessor`，早於資料庫連線與所有 Flyway，所以誤設時不會留下 Mock 的資料表。
* 需要 Mock 的整合測試自己加 `@ActiveProfiles("test")` 與 `mercato.payment.provider=mock`，不改全域測試設定。`test` 不會公開 API 文件。
* 本機開發設定 `SPRING_PROFILES_ACTIVE=local` 與 `MERCATO_PAYMENT_PROVIDER=mock`。

### 10.4 Mock PSP

放在 `payment.internal.mockpsp`，只透過 `PaymentGateway` 與 `WebhookAdapter` 被使用。加一條 ArchUnit 規則：`payment` 的其他套件不可依賴它。

**資料分開**

| 項目 | 做法 |
| ----- | ----- |
| schema | `mercato_mock_psp`，三張表：`transactions`（付款與退款）、`calls`（收到的每次呼叫，測試用來數扣款次數）、`webhook_deliveries`（待送通知） |
| migration | 放在 `classpath:mock-psp/migration/`，**不可放在 `db/migration/` 底下**：`ModuleFlywayConfiguration`〔已實作〕會自動執行那裡的每個目錄，正式環境也會建表 |
| 執行 | `provider=mock` 時，由 Mock 自己的設定類別建立一個 Flyway 執行，歷程表放在自己的 schema。不註冊成 Spring bean，不影響現有的 migration 流程 |
| 存取 | `JdbcClient`。jOOQ 產生器只處理 `mercato_<module>`，不為測試用途擴充它 |
| 交易 | 每次呼叫用 `REQUIRES_NEW` 自己提交。**不跟著我方交易回滾**，才能測出「我方當機但錢已扣」 |
| 保底 | 像真的金流商一樣，同一把鍵最多一筆處理中或成功的交易，同一筆付款也只能成功退款一次。明確失敗的退款嘗試各留一筆，有自己的交易編號與時間，也會出現在結算清單 |

**通知真的走 HTTP**：Mock 先把通知寫進自己的表並提交，再由自己的執行緒簽章後 `POST` 到 `http://localhost:{實際埠號}/api/v1/webhooks/payments/mock`。埠號在啟動後取得，所以隨機埠的測試也能用。沒有得到 `2xx` 就重送，最多 5 次。沒設定密鑰時，啟動時隨機產生一把放在記憶體。

**測試代碼**。整合測試與前端共用，預設卡別 `VISA`、末四碼 `0000`。時間都以注入的 `Clock` 計算，**不會真的等待**：逾時是立刻回 `Indeterminate`。

| 代碼 | 行為 |
| ----- | ----- |
| `tok_mock_success` | 立即成功，並送一次通知 |
| `tok_mock_declined` | 被拒，`CARD_DECLINED` |
| `tok_mock_insufficient_funds` | 被拒，`INSUFFICIENT_FUNDS` |
| `tok_mock_timeout_charged` | 逾時，但已扣款；查單得到成功。不送通知 |
| `tok_mock_timeout_not_charged` | 逾時，沒有扣款；查單查無 |
| `tok_mock_processing_success` | 先回處理中，60 秒後查單成功 |
| `tok_mock_processing_declined` | 先回處理中，60 秒後查單失敗 |
| `tok_mock_webhook_delayed` | 逾時且查單一直處理中，5 分鐘後才由通知確認成功 |
| `tok_mock_webhook_duplicate` | 成功，同一通知送 3 次 |
| `tok_mock_webhook_out_of_order` | 成功，之後再送一個失敗通知 |
| `tok_mock_webhook_amount_mismatch` | 逾時，通知的金額少 100 |
| `tok_mock_refund_fail_twice` | 付款成功；退款前 2 次失敗，第 3 次成功 |
| `tok_mock_refund_fail_always` | 付款成功；退款一直失敗 |
| `tok_mock_refund_timeout_refunded` | 付款成功；退款逾時但已退 |
| `tok_mock_refund_processing` | 付款成功；退款先處理中，10 分鐘後成功 |
| `tok_mock_recon_missing_local` | 付款成功；結算清單多一筆我方沒有的交易 |
| `tok_mock_recon_missing_psp` | 付款成功；結算清單沒有這筆 |
| `tok_mock_recon_amount_mismatch` | 付款成功；結算清單的金額多 100 |
| `tok_mock_recon_status_mismatch` | 付款成功；結算清單把同一筆交易（相同編號、同一天）顯示為失敗 |

* 不認得的代碼一律被拒（`INVALID_PAYMENT_METHOD`），不會當成成功。
* 測試另有 Java 物件 `MockPspControl`：讓指定付款的查單改回處理中、成功或失敗，暫停通知，設定退款失敗次數，讀取扣款次數。只有測試程式拿得到，**不提供 HTTP 控制端點**。

### 10.5 設定

| 設定（`mercato.payment.` 開頭） | 預設 | 說明 |
| ----- | :-----: | ----- |
| `provider` | `none` | 見 10.3 |
| `charge.max-concurrent` | 50 | 每個實例同時扣款 |
| `gateway.connect-timeout`、`gateway.timeout` | 2 秒、10 秒 | 總時間上限 30 秒，超過啟動失敗 |
| `query.window` | 24 小時 | 間隔寫在程式，不開放設定 |
| `refund.retry-delays` | 1 分、5 分、30 分、2 時、6 時 | 個數就是自動重試次數 |
| `refund.lease` | 2 分鐘 | 小於兩次呼叫加兩個短交易的時間就啟動失敗 |
| `refund.pending-max` | 24 小時 | 金流商處理中的最長等待 |
| `webhook.<provider>.secrets` | 無 | 1 至 2 把，只從環境變數或密鑰管理注入 |
| `reconciliation.run-after` | 03:00 | 台北時間 |
| `reconciliation.catch-up-days`、`reconciliation.manual-max-age-days` | 7、90 | 補跑與手動的範圍 |

±300 秒、64 KB、10 分 30 秒與 30 秒寫死在程式，不開放設定，因為彼此有前提關係。

## 十一、API

OpenAPI 由後端下一步產出到 `docs/api/payment-openapi.yaml`，以下是邊界。所有回應都是 `Cache-Control: no-store`。

### 11.1 端點

| 方法與路徑 | 權限點 | 說明 | 成功 |
| ----- | ----- | ----- | :-----: |
| `POST /api/v1/checkouts/{checkoutId}/payments` | `payment:own:create` | 發起付款，必帶 `Idempotency-Key` | 200、202 |
| `GET /api/v1/checkouts/{checkoutId}/payments` | `payment:own:read` | 這次結帳的付款，由新到舊，最多 20 筆 | 200 |
| `GET /api/v1/payments/{paymentId}` | `payment:own:read` | 單筆付款與退款進度 | 200 |
| `POST /api/v1/webhooks/payments/{provider}` | 無，驗簽 | 金流商通知 | 200 |
| `GET /api/v1/admin/payments`、`/{paymentId}` | `payment:refund:read` | 篩選 `status`、`needsReview`、`checkoutId`、`createdFrom`、`createdTo` | 200 |
| `GET /api/v1/admin/refunds`、`/{refundId}` | `payment:refund:read` | 篩選 `status`、`needsReview`、`checkoutId`、`createdFrom`、`createdTo` | 200 |
| `POST /api/v1/admin/refunds/{refundId}/retry` | `payment:refund:retry` | 重新退款一次 | 202 |
| `POST /api/v1/admin/refunds/{refundId}/manual-settle` | `payment:refund:manual_settle` | `externalReferenceNo`、`reason` | 200 |
| `POST /api/v1/admin/reconciliations/runs` | `payment:reconciliation:run` | `targetDate` | 202 |
| `GET /api/v1/admin/reconciliations/runs/{runId}` | `payment:reconciliation:read` | 執行進度與報告編號 | 200 |
| `GET /api/v1/admin/reconciliations/reports`、`/{reportId}` | `payment:reconciliation:read` | 篩選日期範圍 | 200 |
| `GET /api/v1/admin/reconciliations/discrepancies` | `payment:reconciliation:read` | 篩選 `reportId`、`targetDate`、`type`、`resolved`；沒帶 `reportId` 時只看各日期最新報告、預設未處置；帶 `reportId` 時預設回全部 | 200 |
| `POST /api/v1/admin/reconciliations/discrepancies/{discrepancyId}/resolve` | `payment:reconciliation:resolve` | `resolutionNote` | 200 |

* 後台清單沿用 `catalog` 的作法：`size` 1 至 100、預設 20，以時間與編號由新到舊，游標含檢查碼並綁定篩選條件。
* `needsReview=true`：付款是 `review_reason` 有值；退款是 `MANUAL_REVIEW` 或 `review_reason` 有值。`false` 是相反條件，不帶不篩選。
* `createdFrom` 含、`createdTo` 不含；`targetDateFrom`、`targetDateTo` 都含。起始晚於結束回 `400`。
* **後台寫入不需要 `Idempotency-Key`**：每個動作都指定了前置狀態，重複執行只會得到 `409`。
* 買家依結帳查詢時，本地沒有付款就再問 `findCheckoutForPayment`：是本人的回空清單，否則 `404`。

### 11.2 發起付款

```json
{ "paymentMethodToken": "tok_mock_success" }
```

```json
{
  "paymentId": "pay_019403f08a1b70009001",
  "checkoutId": "chk_019403f08a1b70007001",
  "status": "SUCCEEDED",
  "amountMinor": 128000,
  "currency": "TWD",
  "failureCode": null,
  "card": { "brand": "VISA", "last4": "0000" },
  "createdAt": "2026-12-26T13:46:01.120Z",
  "confirmedAt": "2026-12-26T13:46:02.480Z",
  "refundStatus": null
}
```

| `status` | 回應碼 | 前端 |
| ----- | :-----: | ----- |
| `SUCCEEDED` | 200 | 顯示已付款。訂單是否成立以訂單詳情為準 |
| `FAILED` | 200 | 依 `failureCode` 說明，期限內可換卡，用新的鍵 |
| `PENDING`、`UNKNOWN` | 202 | 顯示確認中，每 3 秒查一次付款。**不要提示重新付款** |

**刷卡被拒不是 HTTP 錯誤。** 重送同一把鍵得到的是目前狀態，可能由 `202` 變成 `200`。

| `failureCode` | 意思 |
| ----- | ----- |
| `CARD_DECLINED` | 發卡行拒絕，不說明原因 |
| `INSUFFICIENT_FUNDS` | 餘額或額度不足 |
| `CARD_EXPIRED` | 卡片過期 |
| `INVALID_PAYMENT_METHOD` | 付款代碼無效或已用過 |
| `AUTHENTICATION_REQUIRED` | 這張卡需要 3D 驗證，P1 不支援，當作被拒。請買家換一張卡 |
| `PROVIDER_REJECTED` | 金流商明確拒絕，其他原因 |
| `NOT_PROCESSED` | 沒有處理到，沒有扣款 |
| `DEADLINE_PASSED` | 送出前已超過期限，沒有扣款 |

轉接器負責把金流商的代碼對應到這張表，對不到的用 `PROVIDER_REJECTED`，原始代碼只進日誌。

### 11.3 誰看得到什麼

| 內容 | 買家 | 後台 |
| ----- | :-----: | :-----: |
| 編號、狀態、金額、時間、卡別與末四碼 | ✓ | ✓ |
| `failureCode` | 付款的 | 付款與退款的 |
| 退款狀態 | 只有 `PROCESSING`、`COMPLETED` | 完整，含 `MANUAL_REVIEW` |
| 退款次數、下次時間、失敗代碼、標記 | – | ✓ |
| 金流商交易編號 | – | ✓ |
| 憑證單號、結案原因、操作者 | – | ✓ |
| 買家編號 | – | ✓ |

買家的付款狀態也不顯示 `review_reason`，需要人工查看的付款對買家仍是「確認中」。

### 11.4 錯誤碼

依 `401 → 403 → 400 → 404 → 409` 回第一個；`503`、`500` 在哪一步故障就在哪一步回應。

| 狀態與 `code` | 觸發條件 | `details` |
| ----- | ----- | ----- |
| `401 UNAUTHENTICATED` | 沒登入、Token 無效；Webhook 驗簽失敗 | – |
| `403 FORBIDDEN`、`ACCOUNT_NOT_ACTIVE` | 沒有權限點、用錯 realm、帳號非 `ACTIVE` | – |
| `400 INVALID_REQUEST` | 輸入不合規則、像卡號、缺少標頭 | 欄位與原因，不含輸入值 |
| `404 NOT_FOUND` | 資源不存在或不是本人的；金流商未啟用 | – |
| `409 IDEMPOTENCY_KEY_CONFLICT` | 同鍵不同內容 | – |
| `409 PAYMENT_DEADLINE_PASSED` | `DEADLINE_PASSED` | `paymentDeadlineAt` |
| `409 CHECKOUT_ALREADY_PAID` | `ALREADY_PAID`，或本地已有成功且未退款的付款 | – |
| `409 CHECKOUT_CANCELLED` | `CLOSED` | – |
| `409 INVALID_STATUS_TRANSITION` | 退款不是 `MANUAL_REVIEW`；差異已處置 | `currentStatus`、`action` |
| `409 REFUND_HANDLED_BY_PROVIDER` | 人工結案時，金流商已退款、處理中、剛送出，或查詢期間又送出一次 | `providerStatus` |
| `409 RECONCILIATION_IN_PROGRESS` | 同一天正在對帳 | `runId` |
| `413 PAYLOAD_TOO_LARGE` | Webhook 主體超過 64 KB | – |
| `503 SERVICE_UNAVAILABLE` | 金流未啟用、名額用完、資料庫故障。名額用完時附 `Retry-After` | – |
| `500 INTERNAL_ERROR` | 未預期的錯誤，或提交時斷線 | – |

* 發起付款收到 `500`、`503` 或斷線，都可以用**同一把鍵**重試，不會多扣。
* `payment` 用自己的例外處理器，做法與 `catalog` 後台相同。`ordering.api` 丟出的例外要先包成自己的，否則 `IllegalArgumentException` 會被共用處理器當成輸入錯誤並回顯訊息。

## 十二、契約

### 12.1 確認 [`ordering.md` 7.3](ordering.md#73-退款指令)、[7.4](ordering.md#74-付款事件已確認)

欄位照該文件，不增減。本模組確認以下各點：

| 項目 | 確認內容 |
| ----- | ----- |
| `mercato.payment.request_refund` | 以 `paymentId` 保證最多一筆。五種 `reasonCode` 都接受並保存，不影響處理方式 |
| `mercato.payment.succeeded` | 與狀態同交易，每筆付款一次。`aggregateType` 是 `payment`，`aggregateVersion` 1，`idempotencyKey` 是 `{paymentId}:succeeded` |
| `mercato.payment.refund_completed` | 與狀態同交易，每筆退款一次，**人工結案也發**。`aggregateType` 是 `refund`，`aggregateVersion` 1，`idempotencyKey` 是 `{refundId}:completed` |
| `firstConfirmedAt` | 取自資料列，寫入後不變 |
| 付款失敗 | P0 不發事件，沒有消費者 |
| `partitionKey` | 都是 `checkoutId` |

* 不含 `providerTransactionId`：`ordering` 用不到，少一個可以反查金流商的資料外流處。
* 退款原因由 `ordering` 決定。取消中才到的付款是 `DUPLICATE_PAYMENT`（或同一筆付款，已裁決過而略過）；待付款直接取消後才到的是 `ORDER_CANCELLED`。本模組不解讀。
* topic 常數 `EventTopics.PAYMENT_COMMANDS_V1` 由 PAY4 新增，並加入 `OutboxRelay` 預先註冊失敗計數的清單。

### 12.2 OR6 之前收到退款完成事件，會不會遺漏

不會，但部署順序要注意。

* **OR5 已上線、OR6 還沒**：`ordering` 的消費者會略過 `refund_completed` 並算處理成功，之後不會再收到。這段期間的退款只來自裁決（重複、過晚、缺貨、無法恢復），訂單不是 `CANCELLING`，退款完成本來就不改訂單。所以略過沒有損失。
* **`CANCELLING` 從 OR6 才會出現**，而 OR6 同時包含取消與處理退款完成，兩者一起上線。
* **唯一的空隙是新舊版本同時執行**：新版讓訂單進入 `CANCELLING`，退款完成事件卻被舊版收到而略過，訂單就會一直停在 `CANCELLING`。因此**部署 OR6 時要先停掉全部舊實例，再啟動新版**；或先部署消費者、下一版才開放取消 API。P0 是單一實例，前者即可。
* OR5 之前沒有任何訂閱者，事件會重試後轉 `FAILED`。所以 `provider` 在 OR5 合併前必須維持 `none`。

## 十三、權限、審計與隱私

### 13.1 權限點

| 權限點 | 角色 | 保留 |
| ----- | ----- | :-----: |
| `payment:own:create`、`payment:own:read` | `BUYER` | – |
| `payment:refund:read`、`payment:refund:retry` | `SUPER_ADMIN`、`OPS_ADMIN` | – |
| `payment:reconciliation:read`、`payment:reconciliation:run`、`payment:reconciliation:resolve` | `SUPER_ADMIN`、`OPS_ADMIN` | – |
| `payment:refund:manual_settle` | `SUPER_ADMIN` | **✓** |

買家的兩個沿用 `checkout:own:create`、`order:own:read` 的命名。

**買家與後台互不相通**

* 路徑規則〔已實作〕要求買家路徑用買家 realm、後台路徑用員工 realm，用錯一律 `403`。角色指派也有外鍵，買家帳號拿不到員工角色。
* **目前的缺口**：`RoleAdminService` 只檢查權限點存在與是否保留，所以 `SUPER_ADMIN` 可以把 `*:own:*` 放進自訂的員工角色。因為有路徑規則，不會造成越權，但畫面會誤導。PAY2 一併補上：只屬於 `BUYER` 的權限點不可放進員工角色，回 `400 INVALID_REQUEST`。

**需要修改的檔案（PAY2）**

| 檔案 | 內容 |
| ----- | ----- |
| `iam/V<下一號>__add_payment_permissions.sql` | 比照 V4，新增 8 個權限與角色指派，可重複執行。訂單 OR2 用 V5，先合併的用較小的號碼 |
| `iam.api.Permissions` | 8 個常數 |
| `TokenRolePermissions` | `BUYER` 加 2 個、`OPS_ADMIN` 加 5 個、`SUPER_ADMIN` 再加 1 個 |
| `RoleAdminService` 與測試 | 拒絕買家專用的權限點 |
| `AuditFieldFilter` 與測試 | [13.2](#132-審計) 的白名單 |
| `IamSchemaMigrationTest`、`TokenRolePermissionsTest`、`RoleAdministrationIntegrationTest` | 預期的權限清單；保留權限由 5 個變 6 個 |
| `EndpointAuthorizationMatrixIntegrationTest` | 隨各端點的 PR 加入 |
| [`iam.md` 7.1](iam.md#71-角色與權限矩陣) 與保留權限數量的段落 | 矩陣加入 8 列，「五項」改六項 |
| [`iam/prd-srs.md`](../iam/prd-srs.md)、[`iam/db-schema.md`](../iam/db-schema.md)、[`iam/ui-spec.md`](../iam/ui-spec.md)、[ADR-0008](../adr/ADR-0008-identity-and-authorization-boundary.md) | 保留權限的清單與數量 |
| [`iam-openapi.yaml`](../api/iam-openapi.yaml) | 權限清單與 `GET /api/v1/me` 的範例 |
| `mercato-web/packages/api-client/src/generated/iam.ts` | 由 OpenAPI 重新產生，不手改 |
| `mercato-web/apps/admin/src` 的角色畫面與測試假資料 | 保留權限的清單 |

`IamSecurityConfiguration` 的 Webhook 例外放在 PAY6，和端點一起上線，避免先公開一個沒有處理者的路徑。

### 13.2 審計

成功與業務資料同一交易；`404`、`409` 回滾後以獨立交易寫 `DENIED`；`403` 由 `iam` 既有機制處理；`400` 與查詢不寫。排程、執行緒、Webhook 的自動動作不寫審計，留在本地紀錄。

| `action` | `resource_type` | 前後狀態（白名單） | 其他 |
| ----- | ----- | ----- | ----- |
| `PAYMENT_REFUND_RETRY` | `refund` | `status`、`attemptCount` | `metadata`：`checkoutId`、`paymentId` |
| `PAYMENT_REFUND_MANUAL_SETTLE` | `refund` | `status`、`settlementMethod`、`externalReferenceNo` | `reason`；`metadata` 再加 `providerCheck` |
| `PAYMENT_RECONCILIATION_RUN` | `reconciliation_run` | `status`、`targetDate` | – |
| `PAYMENT_DISCREPANCY_RESOLVE` | `reconciliation_discrepancy` | `resolved` | `reason` 為處置備註；`metadata`：`reportId`、`type`、`targetDate` |

被拒時 `metadata` 加 `code`、`currentStatus`。白名單要在 `AuditFieldFilter.RESOURCE_STATE_FIELDS` 新增三種類型，名稱都不含會被過濾的字（例如 `token`）。

### 13.3 隱私

| 資料 | 去處 |
| ----- | ----- |
| 完整卡號、CVC、有效期限 | 不經過我方。請求沒有這些欄位，像卡號的輸入直接拒絕 |
| `paymentMethodToken` | 只在該次請求的記憶體，只存雜湊 |
| 卡別、末四碼 | 資料庫與 API。不進事件、審計與日誌 |
| Webhook 主體與簽章 | 不存、不記日誌，只存雜湊 |
| 密鑰與 API Key | 只從環境變數或密鑰管理注入，設定物件的 `toString` 要遮掉 |
| 結案原因、憑證單號、處置備註 | 自由文字，畫面要提醒不要填卡號與個人資料 |

測試要用可辨識的假代碼付款，再搜尋日誌、Outbox、審計與所有資料表，確認找不到。

## 十四、觀測

付款、退款、結帳、買家、交易編號都不可當標籤，只放在日誌與 Trace。計數器啟動時先以 0 註冊，交易提交後才遞增。

| 指標 | 標籤 | 說明 |
| ----- | ----- | ----- |
| `mercato_payment_requests_total` | `result`：`succeeded`、`failed`、`accepted`、`replayed`、`key_conflict`、`not_payable`、`unavailable`、`error` | 每個通過輸入檢查的請求一次 |
| `mercato_payment_confirmations_total` | `source`：`sync`、`webhook`、`query`；`result`：`succeeded`、`failed`、`no_change` | 確認服務 |
| `mercato_payment_reviews_total` | `reason`：付款與退款的各種標記 | 需要人工查看 |
| `mercato_payment_gateway_calls_seconds` | `provider`、`operation`、`outcome`（五種結果） | 呼叫耗時與次數 |
| `mercato_payment_charge_permits_in_use` | – | 使用中的扣款名額 |
| `mercato_payment_webhooks_total` | `provider`、`result`：`applied`、`no_change`、`duplicate`、`unsupported`、`not_found`、`amount_mismatch`、`conflict`、`body_conflict`、`malformed`、`too_large` | 驗簽通過的通知 |
| `mercato_payment_webhook_rejected_total` | `provider`、`reason`：`missing_header`、`bad_timestamp`、`out_of_window`、`bad_signature` | 回 `401` 的 |
| `mercato_payment_refunds_total` | `result`：`completed`、`retry`、`manual_review`、`manual_settled`、`lease_lost` | 退款執行 |
| `mercato_payment_oldest_unresolved_seconds` | – | 最久沒有結果的付款 |
| `mercato_payment_refunds_manual_review` | – | 待人工處理的退款數 |
| `mercato_payment_oldest_refund_seconds` | – | 最久未完成、且不在人工處理的退款 |
| `mercato_payment_job_last_success_epoch_seconds`、`mercato_payment_job_failures_total` | `job`：`query`、`refund`、`reconciliation` | 背景工作健康度 |
| `mercato_payment_reconciliation_discrepancies_total` | `type`（四類） | 新報告的差異 |
| `mercato_payment_reconciliation_missing_days` | – | 應有而沒有報告的天數 |
| `mercato_outbox_failed_total{topic}`〔已有〕 | 付款指令、付款事件 | 事件轉 `FAILED` |

未知的 `provider` 路徑不可直接當標籤，一律記為 `unknown`。狀態類指標比照 `OutboxBacklogMetrics`：每 30 秒查一次並快取，失敗時回 NaN，跨實例取 `max`。

| 告警 | 試跑條件 |
| ----- | ----- |
| 可能重複收款或退款 | 標記 `TRANSACTION_CONFLICT`、`SUCCESS_AFTER_FAILED`、`PROVIDER_SUCCESS_AFTER_MANUAL`、`FAILED_AFTER_SUCCESS` 5 分鐘內增加 ≥ 1。**最優先** |
| 金額不符或通知無法處理 | `AMOUNT_MISMATCH`，或 `mercato_payment_webhooks_total` 的 `result` 為 `body_conflict`、`not_found`、`malformed`，5 分鐘內增加 ≥ 1。**最優先** |
| 付款事件或指令失敗 | 兩個 topic 的 `FAILED` 5 分鐘內增加 ≥ 1。**最優先** |
| 退款轉人工 | 5 分鐘內增加 ≥ 1 |
| 查單到期 | `QUERY_WINDOW_EXCEEDED` 5 分鐘內增加 ≥ 1 |
| 對帳差異 | 任一類 5 分鐘內增加 ≥ 1，另寫 `ERROR` 日誌 |
| 對帳缺報告 | 缺少天數 ≥ 1 且已過台北時間 12:00，或同一天連續失敗 3 次 |
| Webhook 驗簽失敗 | 5 分鐘內 ≥ 20，或 15 分鐘內超過全部通知的 10% 且 ≥ 5 筆 |
| 金流商異常 | 扣款的 `indeterminate` 5 分鐘內超過 10% 且 ≥ 20 筆 |
| 名額不足 | 使用中名額 ≥ 45，持續 2 分鐘 |
| 背景工作停擺 | 查單或退款超過 5 分鐘沒有成功執行 |
| 付款 5xx | 5 分鐘內超過 1%，且請求數 ≥ 100 |

都是試跑值，依實際流量校準。

## 十五、後續階段

**P1**

* 新增 Stripe 轉接器與前端卡片元件。切換後舊的 `mock` 付款不再查單與退款，正式資料不可與 Mock 混用同一個資料庫。
* **上線前要完成**：同一次結帳的付款失敗上限，例如 10 次，防止盜刷測卡。確切次數與錯誤碼在 P1 設計時決定。
* 後台畫面使用 [11.1](#111-端點) 的端點；對帳匯出另外設計。
* 付款失敗若要通知買家，再加事件類型，`ordering` 會略過不認得的類型。

**正式上線前**

* 依會計與稅務規定，訂出付款、退款與對帳紀錄的保存期限。

**P2 或之後**

* 3D 驗證：新增付款狀態與前端跳轉。
* 部分退款：`uq_refunds_payment` 改為每張訂單一次，外鍵不再包含金額，改以累計退款金額檢查上限。
* 多賣家：付款仍以結帳為單位，撥款與分帳另建資料表，不改付款狀態機。
* 拆服務：`findCheckoutForPayment` 變成遠端呼叫，要加逾時並在失敗時回 `503`；事件改走 Kafka，契約不變。

## 十六、後端 PR 切法

編號用 `PAY`。

| 順序 | PR | 內容 | 前置 |
| :-----: | ----- | ----- | ----- |
| PAY1 | OpenAPI 與事件契約 | `docs/api/payment-openapi.yaml`；與 OR1 共用的付款、退款 JSON Schema | 本文件，與 OR1 對齊 |
| PAY2 | `iam` 權限與審計白名單 | [13.1](#131-權限點) 的檔案 | 無 |
| PAY3 | 資料表、金流介面、Mock PSP | V2、jOOQ 產生碼、`PaymentGateway`、環境防呆、Mock 的扣款、查詢、退款與自己的 migration | 無 |
| PAY4 | 退款指令與退款執行 | 消費者、執行緒、退款完成事件、`PAYMENT_COMMANDS_V1` | PAY3 |
| – | **訂單 OR5** | 付款裁決，開始發退款指令 | **PAY4**、OR4 |
| PAY5 | 發起付款與查單 | 確認服務、付款成功事件、查單、買家查詢 | PAY1、PAY2、PAY3、OR3、**OR5** |
| PAY6 | Webhook | 驗簽、去重、安全過濾鏈、Mock 通知 | PAY5 |
| – | **訂單 OR6** | 取消與退款完成 | OR5、**PAY4** |
| PAY7 | 後台退款 | 查詢、重試、人工結案、審計 | PAY1、PAY2、PAY4 |
| PAY8 | 對帳 | 排程、手動、報告、差異、處置 | PAY1、PAY2、PAY5 |
| PAY9 | 告警與整體驗收 | Grafana 規則、失敗情境，與 OR9 一起 | 全部 |

**先後限制的理由**

* **PAY4 先於 OR5**：OR5 開始發退款指令，沒有消費者就會轉 `FAILED`。PAY4 先上線時沒有人發指令，不會有動作。它的測試直接寫入一筆已成功的付款，不需要 PAY5。
* **OR5 先於 PAY5**：PAY5 一有成功付款就會發事件。沒有人訂閱時會重試後轉 `FAILED`，買家付了錢卻沒有結果。
* **OR3 先於 PAY5**：需要 `findCheckoutForPayment`。OR4 先於 OR5，所以 PAY5 合併時已經能從結帳走到付款。
* **查單與發起付款放在同一個 PR**：沒有查單就會有永遠沒結果的付款。Webhook 只是比較快知道，可以晚一步。
* **OR7、OR8 與付款無關**，可照原本的順序進行。PAY7 最好在 OR6 之前或同時上線，否則退款卡在人工處理時沒有後台可用。

每個 PR 都能獨立合併：`provider` 預設 `none`，在本機或測試開啟 Mock 之前，不會有任何付款。

## 十七、需求追溯與測試

### 17.1 需求追溯

| 需求 | 設計位置 | PR |
| ----- | ----- | :-----: |
| `PAY-FR-001` 發起付款與逾期拒收 | [第四節](#四發起付款) | PAY5 |
| `PAY-FR-002` 換卡重試與防重複 | [3.1](#31-付款)、[4.1](#41-流程)、[11.2](#112-發起付款) | PAY5、OR5 |
| `PAY-FR-003` 結果不明與查單 | [5.1](#51-查單流程) 至 [5.3](#53-查無此交易) | PAY5 |
| `PAY-FR-004` Webhook | [5.4](#54-webhook-流程) 至 [5.6](#56-加進現有的安全過濾鏈) | PAY6 |
| `PAY-FR-005` 首次確認時間與事件 | [5.7](#57-首次確認時間)、[12.1](#121-確認-orderingmd-7374) | PAY5 |
| `PAY-FR-006` 退款與重試 | [6.1](#61-收到退款指令)、[6.2](#62-執行與重試) | PAY4 |
| `PAY-FR-007` 後台雙動作 | [6.3](#63-後台重試)、[6.4](#64-人工線下結案) | PAY7 |
| `PAY-FR-008` 對帳 | [第七節](#七對帳) | PAY8 |
| `PAY-FR-009` Mock PSP 與防呆 | [10.3](#103-供應商設定與防呆)、[10.4](#104-mock-psp) | PAY3、PAY6 |
| `PAY-FR-010` 查詢、隱私、審計 | [11.3](#113-誰看得到什麼)、[第十三節](#十三權限審計與隱私) | PAY2、PAY5、PAY7、PAY8 |
| `PAY-NFR-001` 冪等與不變量 | [2.2](#22-欄位約束與索引)、[4.2](#42-為什麼同一把鍵只會扣一次)、[第八節](#八每個中斷點的結果) | PAY3 至 PAY9 |
| `PAY-NFR-002` 驗簽、防呆、零敏感資料 | [5.5](#55-簽章規格)、[10.3](#103-供應商設定與防呆)、[13.3](#133-隱私) | PAY3、PAY5、PAY6 |
| `PAY-NFR-003` 可控時間 | [2.2](#22-欄位約束與索引)、[5.7](#57-首次確認時間)、[7.1](#71-什麼時候跑跑哪一天) | PAY3 至 PAY8 |
| `PAY-NFR-004` 觀測與告警 | [第十四節](#十四觀測) | PAY4 至 PAY9 |
| `PAY-NFR-005` 隔離與擴充 | [1.2](#12-元件與相依)、[10.1](#101-介面草案)、[10.2](#102-p1-接-stripe-的對應) | PAY3 |

### 17.2 失敗情境

整合測試使用 Testcontainers 的真實 PostgreSQL 與 Mock PSP。併發案例判斷最後結果，不限定哪一方先完成。每個案例結束後檢查不變量。

| 情境 | `payment` 負責的部分 | 測試代碼 |
| ----- | ----- | ----- |
| 1 至 4 庫存、重送結帳、變價、缺貨 | 不涉及；結帳失敗就沒有 `checkoutId` 可付款 | – |
| 5 金流逾時 | 只扣一次；期限前後各查出成功與失敗；過期限仍繼續查 | `timeout_charged`、`processing_success`、`processing_declined` |
| 6 通知重複或亂序 | 成功通知併發 10 次；成功後才到失敗 | `webhook_duplicate`、`webhook_out_of_order` |
| 7 晚到付款 | 首次確認時間照知道結果的時間，不照金流商時間；退款一次 | `webhook_delayed` |
| 8 付款撞逾時 | 等鎖時間不影響 `first_confirmed_at` | `timeout_charged` |
| 9 處理中斷 | [第八節](#八每個中斷點的結果)的每個中斷點 | `success` |
| 10 取消撞出貨 | 取消勝出時退款一次，出貨勝出時沒有退款 | `success` |
| 11 退款失敗 | 失敗後成功、一直失敗、逾時但已退款；重試與人工結案 | `refund_fail_twice`、`refund_fail_always`、`refund_timeout_refunded` |
| 12 紀錄不一致 | 四類各一筆差異、各告警一次；一致時零告警 | 四個 `recon_` |
| 13 付款兩次 | 兩筆都成功，都發事件；第二筆退款一次 | `success` 兩把鍵 |
| A 付款後秒取消 | 退款一次，重送指令不重複 | `success` |
| B 背景停擺 | 查單與退款停 46 分鐘後恢復，結果相同 | `timeout_charged` |
| C 恢復途中當機 | 付款成功事件重送，內容與 `firstConfirmedAt` 相同 | `timeout_charged` |
| R1 換卡成功 | 第一張 `FAILED`，新鍵成功；舊卡遲到的失敗通知不影響 | `declined` → `success` |
| R2 不延長期限 | 過期限後發起新付款回 `409`，Mock 的呼叫次數不變 | – |

**不變量**

| 不變量 | 檢查方式 |
| ----- | ----- |
| I4 | 每個 `checkout_id` 中，成功而沒有退款的付款最多一筆；其餘每筆恰好一筆退款 |
| I5 | 成功付款的金額合計，等於有效訂單金額加退款金額，含 `MANUAL_REVIEW` |
| I7 | 收斂後沒有 `PENDING`、`FAILED` 事件；全部重送一次，付款與退款的資料不變 |
| 本模組 | Mock 的扣款次數等於送出的付款數；成功的退款每筆付款最多一次；每筆成功恰好一個事件 |

### 17.3 其他重點

| 重點 | 要驗證的事 |
| ----- | ----- |
| 同鍵併發 | 20 個連線、兩個應用實例，Mock 只收到一次扣款 |
| 連線占用 | 連線池設為 2，20 個付款卡在金流商時，其他查詢仍能執行 |
| 沒有外層交易 | 在交易內呼叫 `PaymentGateway` 會丟例外 |
| 逾時上限 | 對方只回標頭、主體一直不結束，10 秒要中止 |
| 名額 | 第 51 個請求回 `503`，資料庫沒有新付款，同鍵重試成功 |
| 時間邊界 | 期限、30 秒、10 分 30 秒、24 小時、±300 秒，各測剛好與差 1 毫秒（簽章差 1 秒） |
| 簽章 | [5.5](#55-簽章規格) 的範例；新舊密鑰；改一個位元組；主體重新排版；重複標頭 |
| 安全過濾鏈 | 授權矩陣只有這個 `POST` 改變 |
| 環境防呆 | 沒有 profile、`prod`、`local,prod` 都啟動失敗，且 `mercato_mock_psp` 不存在；`none` 可以啟動 |
| 正式環境的 migration | `provider=none` 時沒有 `mercato_mock_psp` |
| 轉換 | [3.1](#31-付款) 與 [3.2](#32-退款) 的每一格，加上直接以 SQL 違反 |
| 送出前租約過期 | 執行者在 `queryRefund` 之後暫停到租約過期，恢復後不可送出退款 |
| 第一次送出 | 金流商回處理中、次數退回 0 之後，下一次仍先查，Mock 只收到一次退款 |
| 人工結案 | 六種金流商結果；剛好 10 分鐘前後；Unicode 與控制字元；**查詢後、鎖列前插入一次重試並回到 `MANUAL_REVIEW`，結案必須被拒，沒有事件** |
| 對帳 | 午夜前後 1 毫秒、同編號兩筆交易、人工結案、停機 3 天後補跑、分頁；[7.3](#73-比對規則) 三張表的每一列 |
| 對帳的失敗紀錄 | **退款失敗後隔天才成功，兩天都零差異**，失敗與成功的交易編號相同、不同各測一次，事後重跑也一樣；退款成功後才變失敗，要有一筆 `STATUS_MISMATCH` |
| 敏感資料 | [13.3](#133-隱私) 的搜尋；例外訊息也不可包含代碼 |
| 契約 | JSON Schema 兩邊驗證 |

## 十八、差異與已定事項

### 18.1 與 PRD 的差異

都已在本 PR 更正 PRD，業務決策與數值沒有改變。

| 位置 | 原本 | 改為 |
| ----- | ----- | ----- |
| `PAY-FR-002`、6.2 | 付款失敗通知 `ordering` | P0 只留本地紀錄，不發事件 |
| `PAY-FR-004`、`PAY-NFR-001` | Webhook 用 `InboxGuard` 去重 | 自己的 `(provider, provider_event_id)` 唯一鍵；`InboxGuard` 只用在退款指令 |
| `PAY-FR-005` | 事件含 `providerTransactionId` | 移除，與 `ordering.md` 一致 |
| `PAY-FR-006` | 以冪等鍵避免重複退款 | 加上每次重試前先查詢 |
| `PAY-FR-007` | 重試同步取得結果；結案只看狀態 | 重試回 `202`，由執行緒處理；結案前先查金流商 |
| `PAY-FR-008`、6.3 | 處置欄位放在差異表；可用 `Idempotency-Key` 防重疊 | 處置獨立一張表；以資料庫約束防重疊，回 `409` |
| `PAY-FR-009`、6.3 | 卡號測試代碼或測試控制介面 | 付款方式的測試代碼與 Java 控制物件，沒有 HTTP 控制端點 |
| 6.3 | 標頭 `X-Mercato-Event-Id` | 移除，事件編號在受簽章保護的主體內 |
| 第二節、6.3 | 6 個權限點 | 加上買家的 2 個 |
| 7.2 | OpenAPI 路徑 `contracts/openapi/` | `docs/api/payment-openapi.yaml`，與其他模組一致 |

### 18.2 待決定事項

沒有。原本的三題已由 owner 於 2027-01-02 決定，結果見 [18.3](#183-已定事項)。

### 18.3 已定事項

* 卡號不經過後端；同一把鍵只扣一次；處理中的付款不擋第二筆。
* 付款失敗 P0 不發事件；付款事件只有成功與退款完成兩種。
* 自動重試間隔、查單間隔、手動對帳最早 90 天，都可依試跑結果調整設定或程式，不需要再拍板。
* P0 沒有修改付款狀態的後台功能，異常付款由人工在金流商後台處理並記錄處置。
* 以下三項由 owner 於 2027-01-02 決定：
  * **P1 先不支援 3D 驗證**。需要驗證的卡當作被拒，付款轉 `FAILED`，請買家換一張卡。支援 3D 驗證留待後續擴充。
  * **P0 不限制付款失敗次數**，由 15 分鐘的付款期限控管。P1 上線前補上失敗上限，例如 10 次，防止盜刷測卡。
  * **付款、退款與對帳紀錄第一版不刪除**。正式上線前依會計與稅務規定訂出保存期限。這些表有 trigger 擋刪除，到時要一併以 migration 調整。

## 十九、交接重點

**後端**

* 先寫[第八節](#八每個中斷點的結果)的失敗測試，再寫流程。最容易寫錯的是：在交易內呼叫金流商、逾時後重送扣款、等到鎖之後才取時間、失敗結果忘了核對租約、只靠冪等鍵就重送退款、用 `attempt_count` 判斷是不是第一次送退款（要看取得租約前是不是 `PENDING`）、人工結案鎖列後只確認狀態。
* V2 直接採用 [2.3](#23-v2-migration-草案)，再產生 jOOQ 程式碼。業務 SQL 不可出現 `NOW()`。
* Mock 的 migration 不可放在 `db/migration/` 底下。
* 任何例外訊息、日誌、`toString` 都不可含付款代碼、主體與簽章。

**Alex**

* 每次按下付款都產生新的鍵；同一次按下因斷線、`500`、`503` 重試時用原本的鍵。
* `202` 顯示「付款確認中」並輪詢，不可出現重新付款的按鈕。同一結帳已有確認中的付款時，要先提醒再允許另外付款。
* `FAILED` 依 `failureCode` 說明，期限內可換卡。倒數以訂單的 `paymentDeadlineAt` 為準。
* 買家只看到「退款處理中」與「已退款」。
* 人工結案的視窗要寫明「錢已經用其他方式還給買家」才能按，並提醒不要填卡號與個人資料。`409 REFUND_HANDLED_BY_PROVIDER` 依 `providerStatus` 顯示不同說明。

**Mary**

* 測試矩陣依 [17.1](#171-需求追溯) 至 [17.3](#173-其他重點)。測試代碼見 [10.4](#104-mock-psp)。
* 最重要的三條：一把鍵只扣一次款；沒有結果的付款一定有人在查；一筆付款最多退一次。

**Dennis**

* 依[第十四節](#十四觀測)建立告警。值班手冊增加：可能重複收款時如何查金流商後台、退款轉人工找誰、付款事件失敗如何查明後重送。
* 展示與正式環境的 `mercato.payment.provider` 必須是 `none`，直到 P1。誤設成 `mock` 會啟動失敗，這是預期行為。
* Webhook 密鑰輪替：加入新密鑰、到金流商切換、確認沒有驗簽失敗後再移除舊的。
* 反向代理不可記錄 Webhook 與付款請求的主體。確認各實例有校時，誤差會直接影響 ±300 秒。
* 部署 OR6 時先停舊版再啟動新版，理由見 [12.2](#122-or6-之前收到退款完成事件會不會遺漏)。
