import { SessionExpiredError, type AuthSession } from './session';

const ME_PATH = '/api/v1/admin/me';
const REVOKE_ALL_PATH = '/api/v1/admin/me/sessions/revoke-all';

/**
 * API client 用的 fetch：附上 Access Token，並處理 401、403。
 * 只有明確收到 401 才重試一次；逾時或斷線一律不重送（ADR-0013）。
 */
export function createAuthFetch(
  session: AuthSession,
  baseFetch: (request: Request) => Promise<Response> = (request) => globalThis.fetch(request),
) {
  function send(request: Request, token: string) {
    request.headers.set('Authorization', `Bearer ${token}`);
    return baseFetch(request);
  }

  return async (request: Request): Promise<Response> => {
    const path = new URL(request.url).pathname;
    const revokeAll = path.endsWith(REVOKE_ALL_PATH);
    try {
      const retry = request.clone();
      const token = await session.accessToken();
      let response = await send(request, token);
      if (response.status === 401) {
        response = await send(retry, await session.refreshAfter(token));
        if (response.status === 401 && revokeAll) {
          throw new SessionExpiredError();
        }
      }
      if (response.status === 403) {
        const code = await errorCode(response);
        if (code === 'ACCOUNT_NOT_ACTIVE') {
          void session.logout('account-inactive');
        } else if (code === 'FORBIDDEN' && !path.endsWith(ME_PATH)) {
          session.notifyForbidden();
        }
      }
      return response;
    } catch (error) {
      if (error instanceof SessionExpiredError) {
        // 「登出所有裝置」要讓使用者知道其他裝置尚未登出，不可默默導向登入頁。
        void (revokeAll ? session.logout('revoke-expired') : session.login());
      }
      throw error;
    }
  };
}

async function errorCode(response: Response): Promise<unknown> {
  try {
    return ((await response.clone().json()) as { code?: unknown }).code;
  } catch {
    return undefined;
  }
}
