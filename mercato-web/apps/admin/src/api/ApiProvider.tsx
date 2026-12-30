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
          // networkMode: 'always'：離線時照常送出並立即失敗。預設會暫停，恢復連線後自動送出寫入。
          queries: {
            retry: false,
            refetchOnWindowFocus: false,
            networkMode: 'always',
            // 'always' 會一併關掉「恢復連線後重讀」，查詢要保留。
            refetchOnReconnect: true,
          },
          mutations: { retry: false, networkMode: 'always' },
        },
      }),
  );
  const content = <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return client ? <ApiContext value={client}>{content}</ApiContext> : content;
}
