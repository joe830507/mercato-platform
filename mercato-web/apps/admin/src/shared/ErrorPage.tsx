import { Stack, Text, Title } from '@mantine/core';
import type { ReactNode } from 'react';

/** 整頁訊息：找不到頁面、沒有權限、登出完成與無法預期的錯誤共用。 */
export function ErrorPage({
  title,
  message,
  children,
}: {
  title: string;
  message?: string;
  /** 可執行的動作，例如按鈕。 */
  children?: ReactNode;
}) {
  return (
    <Stack align="flex-start">
      <Title order={2}>{title}</Title>
      {message && <Text>{message}</Text>}
      {children}
    </Stack>
  );
}
