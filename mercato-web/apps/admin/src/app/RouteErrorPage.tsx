import { Button } from '@mantine/core';

import { ErrorPage } from '../shared/ErrorPage';

/** 畫面發生未預期錯誤。不顯示錯誤內容，避免帶出個資。 */
export function RouteErrorPage() {
  return (
    <ErrorPage title="系統發生錯誤。" message="請重新載入頁面；若持續發生，請聯絡管理員。">
      <Button onClick={() => window.location.reload()}>重新載入</Button>
    </ErrorPage>
  );
}
