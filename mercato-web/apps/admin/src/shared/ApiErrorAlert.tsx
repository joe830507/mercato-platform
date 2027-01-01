import { Alert, Button, Stack, Text } from '@mantine/core';

import { ApiError, errorMessage, isRetryableRead, readErrorMessage } from './apiError';

/** 頁面內的 API 錯誤，附上錯誤編號方便回報。 */
export function ApiErrorAlert({
  error,
  title,
  message: fallback = errorMessage(error),
  retrying = false,
  onRetry,
}: {
  error: unknown;
  title?: string;
  message?: string;
  /** 重讀中：停用重試按鈕。 */
  retrying?: boolean;
  onRetry?: () => void;
}) {
  const message = error instanceof ApiError ? error.displayMessage ?? fallback : fallback;
  return (
    <Alert color="red" title={title}>
      <Stack align="flex-start" gap="xs">
        {message && <Text size="sm">{message}</Text>}
        {error instanceof ApiError && error.correlationId && (
          <Text size="sm">錯誤編號：{error.correlationId}</Text>
        )}
        {onRetry && (
          <Button variant="default" disabled={retrying} onClick={onRetry}>
            {retrying ? '處理中…' : '重試'}
          </Button>
        )}
      </Stack>
    </Alert>
  );
}

/** 讀取失敗：訊息不提寫入結果，重試沒有意義的錯誤不給按鈕。 */
export function LoadErrorAlert({
  title,
  error,
  notFoundMessage,
  retrying,
  onRetry,
}: {
  title: string;
  /** 沒有 `error` 代表讀取成功但沒有資料。 */
  error?: unknown;
  notFoundMessage?: string;
  retrying: boolean;
  onRetry: () => void;
}) {
  return (
    <ApiErrorAlert
      title={title}
      error={error}
      message={error ? readErrorMessage(error, { NOT_FOUND: notFoundMessage }) : ''}
      retrying={retrying}
      onRetry={isRetryableRead(error) ? onRetry : undefined}
    />
  );
}
