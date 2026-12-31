import { Alert, Button, Stack, Text } from '@mantine/core';

import { ApiError, errorMessage } from '../../shared/apiError';

/** 讀取失敗；只依 `code` 決定訊息（UI Spec 2.2）。重讀中停用按鈕。 */
export function LoadError({
  title,
  error,
  retrying,
  onRetry,
}: {
  title: string;
  /** 沒有 `error` 代表讀取成功但沒有資料。 */
  error?: Error | null;
  retrying: boolean;
  onRetry: () => void;
}) {
  const { code, correlationId } = (error ?? {}) as Partial<ApiError>;
  const retryable = !['UNAUTHENTICATED', 'FORBIDDEN', 'ACCOUNT_NOT_ACTIVE'].includes(code ?? '');
  return (
    <Alert color="red" title={title}>
      <Stack align="flex-start" gap="xs">
        {error && (
          <Text size="sm">
            {error instanceof ApiError ? errorMessage(error) : '連線中斷，請稍後再試。'}
          </Text>
        )}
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
