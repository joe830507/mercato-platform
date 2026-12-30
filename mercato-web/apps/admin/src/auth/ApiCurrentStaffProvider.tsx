import { useQuery } from '@tanstack/react-query';
import type { ReactNode } from 'react';

import { useApi } from '../api/context';
import { CurrentStaffContext, readyStaff, type CurrentStaff } from './currentStaff';

/** 尚未帶 Access Token；登入流程（F2）完成前，後端會回 401，畫面停在錯誤狀態。 */
export function ApiCurrentStaffProvider({ children }: { children: ReactNode }) {
  const api = useApi();
  const query = useQuery({
    queryKey: ['admin', 'me'],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/v1/admin/me', { signal });
      if (!data) {
        throw new Error(error?.code ?? 'UNKNOWN');
      }
      return data;
    },
  });

  // 只有從未讀到資料才算失敗。背景重讀失敗時沿用上次的權限，避免卸載頁面而遺失填到一半的表單；
  // 後端仍是唯一的權限判斷者。
  const value: CurrentStaff = query.data
    ? readyStaff(query.data)
    : query.isError
      ? { status: 'error', retry: () => void query.refetch() }
      : { status: 'loading' };

  return <CurrentStaffContext value={value}>{children}</CurrentStaffContext>;
}
