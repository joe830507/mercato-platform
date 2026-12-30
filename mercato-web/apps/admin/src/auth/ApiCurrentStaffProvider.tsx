import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, type ReactNode } from 'react';

import { useApi } from '../api/context';
import { ApiError } from '../shared/apiError';
import { useAuth } from './authContext';
import { CurrentStaffContext, readyStaff, type CurrentStaff } from './currentStaff';

/** 以 `GET /api/v1/admin/me` 提供目前員工；Access Token 由 API client 附上。 */
export function ApiCurrentStaffProvider({ children }: { children: ReactNode }) {
  const api = useApi();
  const { onForbidden } = useAuth();
  const queryClient = useQueryClient();

  // 進行中的重讀不取消，同時多次呼叫只送一次。
  const refetch = useCallback(
    () =>
      void queryClient.refetchQueries({ queryKey: ['admin', 'me'] }, { cancelRefetch: false }),
    [queryClient],
  );

  // 使用中權限被調整：任何 API 回 403 FORBIDDEN 就重讀一次，更新導覽列。
  useEffect(() => onForbidden(refetch), [onForbidden, refetch]);

  const query = useQuery({
    queryKey: ['admin', 'me'],
    queryFn: async ({ signal }) => {
      const { data, error, response } = await api.GET('/api/v1/admin/me', { signal });
      if (!data) {
        throw new ApiError(response, error);
      }
      return data;
    },
  });

  // 只有從未讀到資料才算失敗。背景重讀失敗時沿用上次的權限，避免卸載頁面而遺失填到一半的表單；
  // 後端仍是唯一的權限判斷者。
  const value: CurrentStaff = query.data
    ? readyStaff(query.data, refetch)
    : query.isError
      ? { status: 'error', error: query.error, retry: () => void query.refetch() }
      : { status: 'loading' };

  return <CurrentStaffContext value={value}>{children}</CurrentStaffContext>;
}
