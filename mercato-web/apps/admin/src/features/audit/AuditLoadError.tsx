import { Alert, Button, Stack, Text } from '@mantine/core';

import { ApiError, errorMessage } from '../../shared/apiError';
import type { AuditApiError } from './api';

/** 共用訊息是為寫入操作寫的，或沒有涵蓋的情況，讀取改用這些文字。 */
const readMessages: Record<string, string> = {
  UNAUTHENTICATED: '登入已逾時，請重新登入。',
  ACCOUNT_NOT_ACTIVE: '這個帳號目前無法使用，請聯絡管理員。',
  INTERNAL_ERROR: '系統發生錯誤，請稍後再試。',
  NETWORK: '連線中斷，請稍後再試。',
};

/**
 * 不用共用的 `ApiErrorAlert`：它的重試按鈕無法在重讀中停用。
 * 訊息與 `ApiError` 仍沿用 `src/shared/`。
 */
export function AuditLoadError({
  error,
  retrying,
  onRetry,
}: {
  error: AuditApiError;
  retrying: boolean;
  onRetry: () => void;
}) {
  const retryable = ![400, 401, 403, 404].includes(error.status ?? 0);
  // 閘道的 `429` 不一定帶 `code`。
  const code = error.status === 429 ? 'RATE_LIMITED' : (error.code ?? '');
  const message =
    readMessages[code] ??
    errorMessage(code === error.code ? error : new ApiError(undefined, { code }));

  return (
    <Alert color="red" title="無法載入審計紀錄。">
      <Stack align="flex-start" gap="xs">
        <Text size="sm">{message}</Text>
        {error.correlationId && <Text size="sm">錯誤編號：{error.correlationId}</Text>}
        {retryable && (
          <Button variant="default" disabled={retrying} onClick={onRetry}>
            {retrying ? '處理中…' : '重試'}
          </Button>
        )}
      </Stack>
    </Alert>
  );
}
