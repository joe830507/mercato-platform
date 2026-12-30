import { createApiClient } from '@mercato/api-client';
import { waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';

import { fakeKeycloak } from '../test/fakeKeycloak';
import { fakeStaff } from '../test/fakeStaff';
import { server } from '../test/server';
import { createAuthFetch } from './authFetch';
import { safeLocation } from './safeLocation';
import { LOGOUT_MARKER, type AuthSession } from './session';

const ME = '*/api/v1/admin/me';
const REVOKE = '*/api/v1/admin/me/sessions/revoke-all';

function apiClient(session: AuthSession) {
  return createApiClient({ baseUrl: window.location.origin, fetch: createAuthFetch(session) });
}

/** 依序記下 API 收到的 Token；`accepted` 之外的一律回 401。 */
function meAccepting(accepted: string) {
  const seen: (string | null)[] = [];
  server.use(
    http.get(ME, ({ request }) => {
      const token = request.headers.get('Authorization');
      seen.push(token);
      return token === `Bearer ${accepted}`
        ? HttpResponse.json(fakeStaff())
        : HttpResponse.json({ code: 'UNAUTHENTICATED' }, { status: 401 });
    }),
  );
  return seen;
}

beforeEach(() => {
  window.sessionStorage.clear();
  window.localStorage.clear();
  window.history.replaceState(null, '', '/');
});

describe('登入', () => {
  it('以 PKCE S256 導向 Keycloak，回到原頁，Token 不落地', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login('/accounts/abc?tab=roles');

    const authorize = keycloak.redirects[0]!.searchParams;
    expect(authorize.get('client_id')).toBe('mercato-admin');
    expect(authorize.get('code_challenge_method')).toBe('S256');
    expect(authorize.get('prompt')).toBeNull();
    expect(keycloak.tokenRequests[0]!.get('code_verifier')).toBeTruthy();
    expect(session.getState().status).toBe('authenticated');
    expect(window.location.pathname + window.location.search).toBe('/accounts/abc?tab=roles');
    const stored = JSON.stringify({ ...window.sessionStorage, ...window.localStorage });
    expect(stored).not.toMatch(/access-1|refresh-1|signature/);
  });

  it('網址中的 Email 不保留，也不寫進 sessionStorage', async () => {
    const keycloak = fakeKeycloak();
    window.history.replaceState(null, '', '/accounts?email=a%40example.com&status=ACTIVE#x');
    await keycloak.createSession().start();

    expect(window.location.search).toBe('?status=ACTIVE');
    expect(JSON.stringify({ ...window.sessionStorage })).not.toContain('example.com');
    expect(keycloak.lastRedirect().href).not.toContain('example.com');
  });

  it('重新整理後記憶體沒有 Token，整頁導向 Keycloak', async () => {
    const keycloak = fakeKeycloak();
    await keycloak.login('/roles');
    const reloaded = keycloak.createSession();
    await reloaded.start();

    expect(reloaded.getState().status).toBe('redirecting');
    expect(keycloak.lastRedirect().pathname).toMatch(/\/auth$/);
  });

  it('返回網址的 state 對不上時不自動重試', async () => {
    const keycloak = fakeKeycloak();
    window.history.replaceState(null, '', '/?state=unknown&code=code-1');
    const session = keycloak.createSession();
    await session.start();

    expect(session.getState().status).toBe('login-failed');
    expect(keycloak.redirects).toHaveLength(0);
    expect(window.location.search).toBe('');
  });

  it('// 開頭的路徑不會卡在登入中', async () => {
    const keycloak = fakeKeycloak();
    window.history.replaceState(null, '', `${window.location.origin}//example.com/x`);
    const session = keycloak.createSession();
    await session.start();

    expect(session.getState().status).toBe('redirecting');
    expect(window.location.pathname).toBe('/');
  });

  it.each([
    ['/accounts/abc?tab=1', '/accounts/abc?tab=1'],
    ['/users/a%40b.com', '/'],
    ['/accounts?q=a%40b.com', '/accounts'],
    ['/accounts?EMAIL=abc', '/accounts'],
    ['https://evil.test/x', '/'],
  ])('safeLocation(%s) = %s', (href, expected) => {
    expect(safeLocation(href, window.location.origin)).toBe(expected);
  });
});

describe('換發與重試', () => {
  it('多個請求同時收到 401 只換發一次，各自重試一次', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    const seen = meAccepting('access-2');
    const api = apiClient(session);

    const results = await Promise.all([1, 2, 3].map(() => api.GET('/api/v1/admin/me')));

    expect(results.map((result) => result.response.status)).toEqual([200, 200, 200]);
    expect(keycloak.refreshCount()).toBe(1);
    expect(seen).toHaveLength(6);
  });

  it('換發後仍是 401 就回傳錯誤，不再重試', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    const seen = meAccepting('never');

    const { response } = await apiClient(session).GET('/api/v1/admin/me');

    expect(response.status).toBe(401);
    expect(seen).toHaveLength(2);
    expect(keycloak.refreshCount()).toBe(1);
    expect(session.getState().status).toBe('authenticated');
  });

  it('快到期時先換發再送出', async () => {
    const keycloak = fakeKeycloak();
    keycloak.options.expiresIn = 10;
    const session = await keycloak.login();
    keycloak.options.expiresIn = 270;
    const seen = meAccepting('access-2');

    await apiClient(session).GET('/api/v1/admin/me');

    expect(seen).toEqual(['Bearer access-2']);
  });

  it('提早換發遇到斷線時，沿用還沒過期的 Token', async () => {
    const keycloak = fakeKeycloak();
    keycloak.options.expiresIn = 10;
    const session = await keycloak.login();
    keycloak.options.refreshFailure = 'network';
    const seen = meAccepting('access-1');

    await apiClient(session).GET('/api/v1/admin/me');

    expect(seen).toEqual(['Bearer access-1']);
    expect(session.getState().status).toBe('authenticated');
  });

  it('401 後換發遇到斷線不等於登出', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    keycloak.options.refreshFailure = 'network';
    meAccepting('never');

    await expect(apiClient(session).GET('/api/v1/admin/me')).rejects.toThrow();

    expect(session.getState().status).toBe('authenticated');
    expect(keycloak.redirects).toHaveLength(1);
  });

  it('換發被拒絕時導向登入頁，回到原頁', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login('/audit-logs');
    keycloak.options.refreshFailure = 'invalid_grant';
    meAccepting('never');

    await expect(apiClient(session).GET('/api/v1/admin/me')).rejects.toThrow('SESSION_EXPIRED');
    await waitFor(() => expect(keycloak.redirects).toHaveLength(2));
    await keycloak.returnFromLogin();

    expect(window.location.pathname).toBe('/audit-logs');
  });

  it('寫入請求明確收到 401 才重送，且內容相同', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    const bodies: string[] = [];
    server.use(
      http.post('*/api/v1/admin/iam/roles', async ({ request }) => {
        bodies.push(await request.text());
        return bodies.length === 1
          ? HttpResponse.json({ code: 'UNAUTHENTICATED' }, { status: 401 })
          : new HttpResponse(null, { status: 204 });
      }),
    );

    const response = await createAuthFetch(session)(
      new Request(`${window.location.origin}/api/v1/admin/iam/roles`, {
        method: 'POST',
        body: 'payload',
      }),
    );

    expect(response.status).toBe(204);
    expect(bodies).toEqual(['payload', 'payload']);
  });

  it('寫入請求斷線時不重送', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    let calls = 0;
    server.use(
      http.post(REVOKE, () => {
        calls += 1;
        return HttpResponse.error();
      }),
    );

    await expect(
      apiClient(session).POST('/api/v1/admin/me/sessions/revoke-all'),
    ).rejects.toThrow();

    expect(calls).toBe(1);
    expect(keycloak.refreshCount()).toBe(0);
  });
});

describe('登出', () => {
  it('帶 id_token_hint 經 Keycloak 登出，之後不再送請求', async () => {
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    const seen = meAccepting('access-1');

    await session.logout();

    const logout = keycloak.lastRedirect();
    expect(logout.pathname).toMatch(/\/logout$/);
    expect(logout.searchParams.get('id_token_hint')).toContain('signature');
    expect(logout.searchParams.get('post_logout_redirect_uri')).toBe(`${window.location.origin}/`);
    expect(window.sessionStorage.getItem(LOGOUT_MARKER)).toBe('signed-out');
    await expect(apiClient(session).GET('/api/v1/admin/me')).rejects.toThrow('SESSION_ENDED');
    expect(seen).toHaveLength(0);

    const back = await keycloak.returnFromLogout();
    expect(back.getState()).toEqual({ status: 'signed-out', reason: 'signed-out' });
    expect(window.sessionStorage.getItem(LOGOUT_MARKER)).toBeNull();
    expect(keycloak.redirects).toHaveLength(2);
  });

  it('沒有導回時提示登出可能沒有完成；再登入要求重新驗證', async () => {
    const keycloak = fakeKeycloak();
    await (await keycloak.login()).logout();

    const reopened = keycloak.createSession();
    await reopened.start();
    expect(reopened.getState().status).toBe('logout-incomplete');

    await reopened.login();
    expect(keycloak.lastRedirect().searchParams.get('prompt')).toBe('login');
  });

  it('可以從未完成狀態再次登出', async () => {
    const keycloak = fakeKeycloak();
    await (await keycloak.login()).logout();
    const reopened = keycloak.createSession();
    await reopened.start();

    await reopened.retryLogout();

    expect(keycloak.lastRedirect().searchParams.get('client_id')).toBe('mercato-admin');
    const back = await keycloak.returnFromLogout();
    expect(back.getState().status).toBe('signed-out');
  });
});
