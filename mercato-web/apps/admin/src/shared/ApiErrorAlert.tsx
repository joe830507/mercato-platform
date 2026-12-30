import { Alert, Button, Stack, Text } from '@mantine/core';

import { ApiError, errorMessage } from './apiError';

/** 頁面內的 API 錯誤，附上錯誤編號方便回報。 */
export function ApiErrorAlert({
  error,
  message = errorMessage(error),
  onRetry,
}: {
  error: unknown;
  message?: string;
  onRetry?: () => void;
}) {
  return (
    <Alert color="red">
      <Stack align="flex-start" gap="xs">
        <Text>{message}</Text>
        {error instanceof ApiError && error.correlationId && (
          <Text size="sm">錯誤編號：{error.correlationId}</Text>
        )}
        {onRetry && <Button onClick={onRetry}>重試</Button>}
      </Stack>
    </Alert>
  );
}
