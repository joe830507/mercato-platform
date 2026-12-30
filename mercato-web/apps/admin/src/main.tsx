import '@mantine/core/styles.css';

import { StrictMode, type ReactNode } from 'react';
import { createRoot } from 'react-dom/client';
import { createBrowserRouter } from 'react-router';
import { RouterProvider } from 'react-router/dom';
import { z } from 'zod';

import { ApiProvider } from './api/ApiProvider';
import { AppProviders } from './app/AppProviders';
import { routes } from './app/routes';
import { ApiCurrentStaffProvider } from './auth/ApiCurrentStaffProvider';

z.config(z.locales.zhTW());

async function currentStaffProvider(): Promise<(props: { children: ReactNode }) => ReactNode> {
  // 假身分只存在於 `pnpm dev:fake`；正式建置時 DEV 為 false，整段會被移除。
  if (import.meta.env.DEV && import.meta.env.MODE === 'fake-staff') {
    const { FakeCurrentStaffProvider } = await import('./test/FakeCurrentStaffProvider');
    return FakeCurrentStaffProvider;
  }
  return ApiCurrentStaffProvider;
}

const CurrentStaffProvider = await currentStaffProvider();
const router = createBrowserRouter(routes);

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <AppProviders>
      <ApiProvider>
        <CurrentStaffProvider>
          <RouterProvider router={router} />
        </CurrentStaffProvider>
      </ApiProvider>
    </AppProviders>
  </StrictMode>,
);
