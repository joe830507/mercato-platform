import type { Me } from '@mercato/api-client';
import { createContext, useContext } from 'react';

export type CurrentStaff =
  | { status: 'loading' }
  | { status: 'error'; error?: unknown; retry: () => void }
  | {
      status: 'ready';
      staff: Me;
      /** 依 `permissions` 判斷；`roles` 只供顯示，不可拿來決定功能。 */
      can: (...permissions: string[]) => boolean;
      /**
       * 在背景重讀 `/api/v1/admin/me`；失敗時保留目前的權限。
       * `useApi()` 的請求收到 `403 FORBIDDEN` 時已自動重讀，不需另外呼叫。
       */
      refetch: () => void;
    };

export const CurrentStaffContext = createContext<CurrentStaff | null>(null);

export function readyStaff(staff: Me, refetch: () => void = () => {}): CurrentStaff {
  return {
    status: 'ready',
    staff,
    refetch,
    can: (...permissions) => permissions.every((p) => staff.permissions.includes(p)),
  };
}

/** 目前登入的員工與權限，資料來源是 `GET /api/v1/admin/me`。 */
export function useCurrentStaff(): CurrentStaff {
  const value = useContext(CurrentStaffContext);
  if (!value) {
    throw new Error('useCurrentStaff 必須在 CurrentStaff provider 內使用');
  }
  return value;
}
