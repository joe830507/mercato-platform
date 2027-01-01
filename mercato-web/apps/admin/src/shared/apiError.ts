/**
 * 只保留可以顯示與回報的欄位。`detail`、`details` 與回應本文可能含個資，不放進錯誤物件。
 */
export class ApiError extends Error {
  readonly displayMessage?: string;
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

/** 共用訊息是為寫入操作寫的，或沒有涵蓋的情況，讀取改用這些文字。 */
const readMessages: Record<string, string> = {
  UNAUTHENTICATED: '登入已逾時，請重新登入。',
  ACCOUNT_NOT_ACTIVE: '這個帳號目前無法使用，請聯絡管理員。',
  INTERNAL_ERROR: '系統發生錯誤，請稍後再試。',
  NETWORK: '連線中斷，請稍後再試。',
};

/** 讀取失敗的訊息；`overrides` 放各畫面的專屬文案。 */
export function readErrorMessage(
  error: unknown,
  overrides: Record<string, string | undefined> = {},
): string {
  // 閘道的 `429` 不一定帶 `code`。
  const code = !(error instanceof ApiError)
    ? 'NETWORK'
    : error.status === 429
      ? 'RATE_LIMITED'
      : (error.code ?? '');
  return overrides[code] ?? readMessages[code] ?? messages[code] ?? '系統發生錯誤，請稍後再試。';
}

/** `400`、`401`、`403`、`404` 重試也不會成功。 */
export function isRetryableRead(error: unknown): boolean {
  return !(error instanceof ApiError && [400, 401, 403, 404].includes(error.status ?? 0));
}
