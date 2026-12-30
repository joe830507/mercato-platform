import { Alert, Button, Stack, Text } from '@mantine/core';

import type { AccountApiError } from './api';

/** 只依 `code` 決定訊息（UI Spec 2.2）。 */
function describe(code: string | undefined): { message?: string; retryable: boolean } {
  switch (code) {
    case 'INVALID_REQUEST':
      return { message: '輸入內容有誤，請檢查後再試。', retryable: false };
    case 'UNAUTHENTICATED':
      return { message: '登入已逾時，請重新登入。', retryable: false };
    case 'FORBIDDEN':
      return { message: '你沒有權限執行這個操作。', retryable: false };
    case 'ACCOUNT_NOT_ACTIVE':
      return { message: '這個帳號目前無法使用，請聯絡管理員。', retryable: false };
    case 'NOT_FOUND':
      return { message: '找不到這筆資料，可能已被移除。', retryable: false };
    case 'RATE_LIMITED':
      return { message: '操作太頻繁，請稍後再試。', retryable: true };
    case 'INTERNAL_ERROR':
      return { message: '系統發生錯誤，請稍後再試。', retryable: true };
    case 'SERVICE_UNAVAILABLE':
      return { message: '登入服務暫時無法使用，請稍後再試。', retryable: true };
    case 'NETWORK':
      return { message: '連線中斷，請稍後再試。', retryable: true };
    default:
      return { retryable: true };
  }
}

export function LoadError({
  title,
  error,
  notFoundMessage,
  retrying,
  onRetry,
}: {
  title: string;
  error: AccountApiError | Error;
  notFoundMessage?: string;
  retrying: boolean;
  onRetry: () => void;
}) {
  const { code, correlationId } = error as Partial<AccountApiError>;
  const { message, retryable } = describe(code);
  const shown = code === 'NOT_FOUND' && notFoundMessage ? notFoundMessage : message;
  return (
    <Alert color="red" title={title}>
      <Stack align="flex-start" gap="xs">
        {shown && <Text size="sm">{shown}</Text>}
        {correlationId && <Text size="sm">錯誤編號：{correlationId}</Text>}
        {retryable && (
          <Button variant="default" disabled={retrying} onClick={onRetry}>
            {retrying ? '處理中…' : '重試'}
          </Button>
        )}
      </Stack>
    </Alert>
  );
}
