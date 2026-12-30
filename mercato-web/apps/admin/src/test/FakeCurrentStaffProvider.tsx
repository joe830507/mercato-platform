import type { Me } from '@mercato/api-client';
import type { ReactNode } from 'react';

import { CurrentStaffContext, readyStaff, type CurrentStaff } from '../auth/currentStaff';
import { fakeStaff } from './fakeStaff';

/** 測試與 `pnpm dev:fake` 用的假實作；不發任何請求。 */
export function FakeCurrentStaffProvider({
  staff = fakeStaff(),
  state,
  children,
}: {
  staff?: Me;
  /** 要模擬讀取中或失敗時指定，會取代 `staff`。 */
  state?: CurrentStaff;
  children: ReactNode;
}) {
  return (
    <CurrentStaffContext value={state ?? readyStaff(staff)}>{children}</CurrentStaffContext>
  );
}
