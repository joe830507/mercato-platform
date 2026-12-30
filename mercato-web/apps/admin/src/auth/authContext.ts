import { createContext, useContext } from 'react';

import type { AuthSession } from './session';

export type AuthControls = Pick<AuthSession, 'logout' | 'onForbidden'>;

/** 預設值給假身分（`pnpm dev:fake`）用：沒有真的登入，登出不做任何事。 */
export const AuthContext = createContext<AuthControls>({
  logout: async () => {},
  onForbidden: () => () => {},
});

export function useAuth(): AuthControls {
  return useContext(AuthContext);
}
