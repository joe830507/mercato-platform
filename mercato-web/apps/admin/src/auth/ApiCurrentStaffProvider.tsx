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
      if (data) {
        return data;
      }
      const failure = new ApiError(response, error);
      // 只有暫時性失敗（斷線、429、5xx）可沿用上次的權限。其他回應代表權限已不可信，
      // 以資料形式取代舊權限；之後再遇到暫時性失敗也不會把舊權限帶回來。
      if (response.status < 500 && response.status !== 429) {
        return failure;
      }
      throw failure;
    },
  });

  // 背景重讀遇到暫時性失敗時沿用上次的權限，避免卸載頁面而遺失填到一半的表單；
  // 後端仍是唯一的權限判斷者。
  const retry = () => void query.refetch();
  const value: CurrentStaff =
    query.data instanceof ApiError
      ? { status: 'error', error: query.data, retry }
      : query.data
        ? readyStaff(query.data, refetch)
        : query.isError
          ? { status: 'error', error: query.error, retry }
          : { status: 'loading' };

  return <CurrentStaffContext value={value}>{children}</CurrentStaffContext>;
}
