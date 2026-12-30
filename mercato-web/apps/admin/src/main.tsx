import '@mantine/core/styles.css';

import { createApiClient } from '@mercato/api-client';
import { StrictMode, type ReactNode } from 'react';
import { createRoot } from 'react-dom/client';
import { z } from 'zod';

import { ApiProvider } from './api/ApiProvider';
import { AppProviders } from './app/AppProviders';
import { AppRouter } from './app/AppRouter';
import { ApiCurrentStaffProvider } from './auth/ApiCurrentStaffProvider';
import { createAuthFetch } from './auth/authFetch';
import { AuthGate } from './auth/AuthGate';
import { createAuthSession } from './auth/session';

z.config(z.locales.zhTW());

/** 本機 Keycloak；部署時以建置環境變數 `VITE_OIDC_AUTHORITY` 指定。 */
const authority =
  import.meta.env.VITE_OIDC_AUTHORITY || 'http://localhost:8180/realms/mercato-staff';

async function app(): Promise<ReactNode> {
  // 假身分只存在於 `pnpm dev:fake`；正式建置時 DEV 為 false，整段會被移除。
  if (import.meta.env.DEV && import.meta.env.MODE === 'fake-staff') {
    const { FakeCurrentStaffProvider } = await import('./test/FakeCurrentStaffProvider');
    return (
      <ApiProvider>
        <FakeCurrentStaffProvider>
          <AppRouter />
        </FakeCurrentStaffProvider>
      </ApiProvider>
    );
  }
  const session = createAuthSession({ authority });
  const client = createApiClient({ fetch: createAuthFetch(session) });
  // 從 Keycloak 按「上一頁」回來時，瀏覽器可能還原舊畫面；重新載入以免停在處理中。
  window.addEventListener('pageshow', (event) => {
    if (event.persisted) {
      window.location.reload();
    }
  });
  return (
    <AuthGate session={session}>
      <ApiProvider client={client}>
        <ApiCurrentStaffProvider>
          <AppRouter />
        </ApiCurrentStaffProvider>
      </ApiProvider>
    </AuthGate>
  );
}

const content = await app();

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <AppProviders>{content}</AppProviders>
  </StrictMode>,
);
