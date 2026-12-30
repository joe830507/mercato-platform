/**
 * 只保留可以顯示與回報的欄位。`detail`、`details` 與回應本文可能含個資，不放進錯誤物件。
 */
export class ApiError extends Error {
  readonly status?: number;
  readonly code?: string;
  readonly correlationId?: string;

  constructor(response?: Response, body?: unknown) {
    const { code, correlationId } = (body ?? {}) as { code?: string; correlationId?: string };
    super(code ?? 'UNKNOWN');
    this.name = 'ApiError';
    this.status = response?.status;
    this.code = code;
    this.correlationId = correlationId ?? response?.headers.get('X-Correlation-Id') ?? undefined;
  }
}

const messages: Record<string, string> = {
  INVALID_REQUEST: '輸入內容有誤，請檢查後再試。',
  FORBIDDEN: '你沒有權限執行這個操作。',
  NOT_FOUND: '找不到這筆資料，可能已被移除。',
  RATE_LIMITED: '操作太頻繁，請稍後再試。',
  INTERNAL_ERROR: '系統發生錯誤，變更未完成。請稍後再試。',
  SERVICE_UNAVAILABLE: '登入服務暫時無法使用，請稍後再試。',
};

/** 共用錯誤訊息（UI Spec 2.2），只看 `code`。`409` 的專屬 `code` 由各畫面處理。 */
export function errorMessage(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '連線中斷，無法確認是否完成。';
  }
  return messages[error.code ?? ''] ?? '系統發生錯誤，請稍後再試。';
}
