import { createApiClient } from '@mercato/api-client';
import { render } from '@testing-library/react';
import type { ReactNode } from 'react';
import { createMemoryRouter } from 'react-router';
import { RouterProvider } from 'react-router/dom';

import { ApiProvider } from '../api/ApiProvider';
import { AppProviders } from '../app/AppProviders';
import { routes } from '../app/routes';

/** 以指定的 CurrentStaff provider 開啟某個網址。 */
export function renderApp(
  path: string | { pathname: string; state: unknown },
  staffProvider: (children: ReactNode) => ReactNode,
) {
  const router = createMemoryRouter(routes, { initialEntries: [path] });
  // Node 的 fetch 不接受相對網址，測試時補上 jsdom 的 origin。
  const client = createApiClient({
    baseUrl: window.location.origin,
    fetch: (request) => globalThis.fetch(request),
  });
  return render(
    <AppProviders>
      <ApiProvider client={client}>{staffProvider(<RouterProvider router={router} />)}</ApiProvider>
    </AppProviders>,
  );
}
