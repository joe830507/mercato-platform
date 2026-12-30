import { Button, Stack, Text } from '@mantine/core';

import { ApiErrorAlert } from '../../shared/ApiErrorAlert';
import { errorCode } from './api';
import { failureMessage } from './messages';

const FINAL_CODES = [
  'INVALID_REQUEST',
  'UNAUTHENTICATED',
  'FORBIDDEN',
  'ACCOUNT_NOT_ACTIVE',
  'NOT_FOUND',
];

/**
 * 讀取失敗。訊息與錯誤編號用共用元件；重試按鈕放在外面，
 * 因為 `ApiErrorAlert` 的按鈕無法在重讀中停用。
 */
export function LoadError({
  title,
  error,
  notFoundMessage,
  retrying,
  onRetry,
}: {
  title: string;
  error: unknown;
  notFoundMessage?: string;
  retrying: boolean;
  onRetry: () => void;
}) {
  const code = errorCode(error);
  return (
    <Stack align="flex-start" gap="xs" role="group" aria-label={title}>
      <Text fw={700}>{title}</Text>
      <ApiErrorAlert
        error={error}
        message={failureMessage(error, { NOT_FOUND: notFoundMessage })}
      />
      {!FINAL_CODES.includes(code ?? '') && (
        <Button variant="default" disabled={retrying} onClick={onRetry}>
          {retrying ? '處理中…' : '重試'}
        </Button>
      )}
    </Stack>
  );
}
