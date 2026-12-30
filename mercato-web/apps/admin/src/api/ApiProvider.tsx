import type { ApiClient } from '@mercato/api-client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { useState, type ReactNode } from 'react';

import { ApiContext } from './context';

export function ApiProvider({ client, children }: { client?: ApiClient; children: ReactNode }) {
  // 寫入類請求不可自動重送（ADR-0013）；查詢的重試由各功能明確開啟。
  const [queryClient] = useState(
    () =>
      new QueryClient({
        defaultOptions: {
          queries: { retry: false, refetchOnWindowFocus: false },
          mutations: { retry: false },
        },
      }),
  );
  const content = <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return client ? <ApiContext value={client}>{content}</ApiContext> : content;
}
