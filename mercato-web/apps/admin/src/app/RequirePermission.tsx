import { Alert } from '@mantine/core';
import type { ReactNode } from 'react';

import { useCurrentStaff } from '../auth/currentStaff';

export function RequirePermission({
  permissions,
  children,
}: {
  permissions: string[];
  children: ReactNode;
}) {
  const current = useCurrentStaff();
  // 讀取中與失敗由版面處理，這裡只在確定有權限時顯示內容。
  if (current.status !== 'ready') {
    return null;
  }
  if (!current.can(...permissions)) {
    return <Alert color="red">你沒有權限檢視這個頁面。</Alert>;
  }
  return children;
}
