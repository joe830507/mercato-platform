import {
  ErrorResponse,
  ErrorTimeout,
  InMemoryWebStorage,
  UserManager,
  WebStorageStateStore,
  type INavigator,
} from 'oidc-client-ts';

import { safeLocation } from './safeLocation';

export type SignedOutReason =
  | 'signed-out'
  | 'signed-out-all'
  | 'account-inactive'
  | 'revoke-expired';

export type AuthState =
  | { status: 'starting' }
  | { status: 'redirecting' }
  | { status: 'authenticated' }
  | { status: 'signing-out' }
  | { status: 'signed-out'; reason: SignedOutReason }
  | { status: 'logout-incomplete' }
  | { status: 'login-failed' }
  | { status: 'unavailable' };

/** Keycloak 拒絕換發（閒置過久、超過 Session 上限或 Session 已撤銷），需要重新登入。 */
export class SessionExpiredError extends Error {
  constructor() {
    super('SESSION_EXPIRED');
    this.name = 'SessionExpiredError';
  }
}

/** 已經開始登出或前往登入頁，不可再送出請求。 */
export class SessionEndedError extends Error {
  constructor() {
    super('SESSION_ENDED');
    this.name = 'SessionEndedError';
  }
}

/** sessionStorage 的「登出進行中」標記；值只有登出原因，不含個資。 */
export const LOGOUT_MARKER = 'mercato-admin.logout-pending';

/** Access Token 剩下不到這個秒數就先換發。 */
const EXPIRING_SECONDS = 30;

export type AuthSession = ReturnType<typeof createAuthSession>;

export function createAuthSession({
  authority,
  redirectNavigator,
}: {
  authority: string;
  /** 測試用；預設整頁導向。 */
  redirectNavigator?: INavigator;
}) {
  const origin = window.location.origin;
  const manager = new UserManager(
    {
      authority,
      client_id: 'mercato-admin',
      redirect_uri: `${origin}/`,
      post_logout_redirect_uri: `${origin}/`,
      response_type: 'code', // oidc-client-ts 的 code flow 一律使用 PKCE S256
      scope: 'openid',
      // Keycloak 沒有回應時不可一直停在處理中。
      requestTimeoutInSeconds: 10,
      // 只在需要時換發；背景自動換發會讓閒置逾時失效。
      automaticSilentRenew: false,
      monitorSession: false,
      // Token 只放記憶體；sessionStorage 只放登入往返的 state 與 PKCE verifier。
      userStore: new WebStorageStateStore({ store: new InMemoryWebStorage() }),
      stateStore: new WebStorageStateStore({ store: window.sessionStorage }),
    },
    redirectNavigator,
  );

  let state: AuthState = { status: 'starting' };
  let started: Promise<void> | undefined;
  let refreshing: Promise<string> | undefined;
  const listeners = new Set<() => void>();
  const forbiddenListeners = new Set<() => void>();

  function setState(next: AuthState) {
    state = next;
    listeners.forEach((listener) => listener());
  }

  /** 登入已結束（登出或重新登入）後不可再送請求或換發。 */
  function assertActive() {
    if (state.status !== 'authenticated') {
      throw new SessionEndedError();
    }
  }

  function replaceUrl(path: string) {
    window.history.replaceState(window.history.state, '', path);
  }

  async function login() {
    if (state.status === 'redirecting' || state.status === 'signing-out') {
      return;
    }
    const returnTo = safeLocation(window.location.href, origin);
    setState({ status: 'redirecting' });
    try {
      await manager.signinRedirect({
        state: { returnTo },
        redirectMethod: 'replace',
        // 上次登出沒有完成時，不可直接沿用 Keycloak 上一個人的 Session。
        prompt: window.sessionStorage.getItem(LOGOUT_MARKER) ? 'login' : undefined,
      });
    } catch {
      setState({ status: 'unavailable' });
    }
  }

  async function redirectToLogout(reason: SignedOutReason) {
    window.sessionStorage.setItem(LOGOUT_MARKER, reason);
    setState({ status: 'signing-out' });
    try {
      // 帶上記憶體中的 id_token_hint，並在導向前清除本機 Token。
      await manager.signoutRedirect({ state: { reason } });
    } catch {
      await manager.removeUser();
      setState({ status: 'logout-incomplete' });
    }
  }

  async function logout(reason: SignedOutReason = 'signed-out') {
    if (state.status === 'authenticated') {
      await redirectToLogout(reason);
    }
  }

  async function retryLogout() {
    if (state.status === 'logout-incomplete') {
      await redirectToLogout('signed-out');
    }
  }

  async function run() {
    const url = new URL(window.location.href);
    const hasState = url.searchParams.has('state');
    const pendingLogout = window.sessionStorage.getItem(LOGOUT_MARKER) !== null;

    if (hasState && (url.searchParams.has('code') || url.searchParams.has('error'))) {
      replaceUrl('/');
      try {
        const user = await manager.signinRedirectCallback(url.href);
        const { returnTo } = (user.state ?? {}) as { returnTo?: string };
        window.sessionStorage.removeItem(LOGOUT_MARKER);
        replaceUrl(safeLocation(returnTo ?? '/', origin));
        setState({ status: 'authenticated' });
      } catch (error) {
        const unreachable = error instanceof ErrorTimeout || error instanceof TypeError;
        setState({
          status: pendingLogout
            ? 'logout-incomplete'
            : unreachable
              ? 'unavailable'
              : 'login-failed',
        });
      }
    } else if (pendingLogout) {
      replaceUrl('/');
      if (!hasState) {
        setState({ status: 'logout-incomplete' });
        return;
      }
      try {
        const response = await manager.signoutRedirectCallback(url.href);
        const { reason } = (response?.userState ?? {}) as { reason?: SignedOutReason };
        window.sessionStorage.removeItem(LOGOUT_MARKER);
        setState({ status: 'signed-out', reason: reason ?? 'signed-out' });
      } catch {
        setState({ status: 'logout-incomplete' });
      }
    } else {
      replaceUrl(safeLocation(url.href, origin));
      await login();
    }
  }

  async function currentUser() {
    assertActive();
    const user = await manager.getUser();
    assertActive();
    if (!user) {
      throw new SessionExpiredError();
    }
    return user;
  }

  /** 同一分頁同時只換發一次，其他呼叫等同一個結果。 */
  function renew(): Promise<string> {
    refreshing ??= (async () => {
      try {
        const current = await currentUser();
        if (!current.refresh_token) {
          throw new SessionExpiredError();
        }
        const user = await manager.signinSilent();
        assertActive();
        if (!user) {
          throw new SessionExpiredError();
        }
        return user.access_token;
      } catch (error) {
        // 連線中斷或 Keycloak 故障不等於登出，原樣往外拋。
        if (error instanceof ErrorResponse && error.error === 'invalid_grant') {
          throw new SessionExpiredError();
        }
        throw error;
      } finally {
        refreshing = undefined;
      }
    })();
    return refreshing;
  }

  return {
    getState: () => state,
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => void listeners.delete(listener);
    },
    /** 處理登入或登出的返回網址；沒有時整頁導向 Keycloak。只執行一次。 */
    start: () => (started ??= run()),
    login,
    logout,
    retryLogout,
    async accessToken(): Promise<string> {
      const user = await currentUser();
      if (user.expires_in === undefined || user.expires_in > EXPIRING_SECONDS) {
        return user.access_token;
      }
      try {
        return await renew();
      } catch (error) {
        // 提早換發暫時失敗時，還沒過期的 Token 仍可使用。
        if (!(error instanceof SessionExpiredError) && !user.expired) {
          assertActive();
          return user.access_token;
        }
        throw error;
      }
    },
    /** 收到 401 後換發；若別的請求已經換過，直接用新的。 */
    async refreshAfter(rejectedToken: string): Promise<string> {
      const user = await currentUser();
      return user.access_token !== rejectedToken ? user.access_token : renew();
    },
    onForbidden(listener: () => void) {
      forbiddenListeners.add(listener);
      return () => void forbiddenListeners.delete(listener);
    },
    notifyForbidden: () => forbiddenListeners.forEach((listener) => listener()),
  };
}
