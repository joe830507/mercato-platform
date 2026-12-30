import { MantineProvider } from '@mantine/core';
import { createApiClient } from '@mercato/api-client';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { createMemoryRouter } from 'react-router';
import { RouterProvider } from 'react-router/dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { ApiProvider } from '../api/ApiProvider';
import { routes } from '../app/routes';
import { theme } from '../app/theme';
import { fakeKeycloak } from '../test/fakeKeycloak';
import { fakeStaff } from '../test/fakeStaff';
import { server } from '../test/server';
import { ApiCurrentStaffProvider } from './ApiCurrentStaffProvider';
import { createAuthFetch } from './authFetch';
import { AuthGate } from './AuthGate';
import { createAuthSession, type AuthSession } from './session';

const ME = '*/api/v1/admin/me';
const REVOKE = '*/api/v1/admin/me/sessions/revoke-all';
const ACCOUNTS = '*/api/v1/admin/iam/accounts';

function show(session: AuthSession) {
  const router = createMemoryRouter(routes, { initialEntries: ['/accounts'] });
  const client = createApiClient({
    baseUrl: window.location.origin,
    fetch: createAuthFetch(session),
  });
  // env="test" 關掉轉場，jsdom 才看得到選單與對話框。
  const view = render(
    <MantineProvider theme={theme} env="test">
      <AuthGate session={session}>
        <ApiProvider client={client}>
          <ApiCurrentStaffProvider>
            <RouterProvider router={router} />
          </ApiCurrentStaffProvider>
        </ApiProvider>
      </AuthGate>
    </MantineProvider>,
  );
  return { client, view };
}

const problem = (status: number, code: string) =>
  HttpResponse.json({ code, correlationId: 'corr-1' }, { status });

/** 登入後開啟後台，等導覽列載入完成。 */
async function openApp() {
  const keycloak = fakeKeycloak();
  const session = await keycloak.login();
  const app = show(session);
  await screen.findByRole('heading', { name: '帳號管理' });
  return { keycloak, session, ...app };
}

async function revokeAll() {
  await userEvent.click(screen.getByRole('button', { name: '測試管理員' }));
  await userEvent.click(await screen.findByRole('menuitem', { name: '登出所有裝置' }));
  const dialog = await screen.findByRole('dialog');
  expect(dialog).toHaveTextContent('其他裝置最長約 5 分鐘後失效');
  await userEvent.click(within(dialog).getByRole('button', { name: '登出所有裝置' }));
  return dialog;
}

beforeEach(() => {
  window.sessionStorage.clear();
  window.history.replaceState(null, '', '/');
  server.use(http.get(ME, () => HttpResponse.json(fakeStaff()), { once: true }));
});

/** 登出後回到後台，確認顯示指定訊息與「登入」按鈕，且沒有自動跳轉。 */
async function expectSignedOut(
  keycloak: ReturnType<typeof fakeKeycloak>,
  view: ReturnType<typeof render>,
  message: string,
) {
  await waitFor(() => expect(keycloak.lastRedirect().pathname).toMatch(/\/logout$/));
  const redirects = keycloak.redirects.length;
  view.unmount();
  show(await keycloak.returnFromLogout());
  expect(screen.getByRole('heading', { name: message })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '登入' })).toBeInTheDocument();
  expect(keycloak.redirects).toHaveLength(redirects);
}

describe('使用者選單', () => {
  it('登出後顯示「已登出。」', async () => {
    const { keycloak, view } = await openApp();

    await userEvent.click(screen.getByRole('button', { name: '測試管理員' }));
    await userEvent.click(await screen.findByRole('menuitem', { name: '登出' }));

    await expectSignedOut(keycloak, view, '已登出。');
  });

  it('登出所有裝置收到 202 後登出目前裝置', async () => {
    const { keycloak, view } = await openApp();
    server.use(http.post(REVOKE, () => new HttpResponse(null, { status: 202 })));

    await revokeAll();

    await expectSignedOut(keycloak, view, '已登出所有裝置，請重新登入。');
  });

  it.each([
    [() => problem(404, 'NOT_FOUND'), '無法登出所有裝置，其他裝置可能仍在登入中。請再試一次。'],
    [() => problem(503, 'SERVICE_UNAVAILABLE'), '無法登出所有裝置，其他裝置可能仍在登入中。請再試一次。'],
    [() => problem(429, 'RATE_LIMITED'), '操作太頻繁，請稍後再試。'],
    [() => HttpResponse.error(), '無法確認是否已登出所有裝置，請再試一次。'],
  ])('登出所有裝置失敗時保留登入 (%#)', async (respond, message) => {
    const { keycloak, session } = await openApp();
    server.use(http.post(REVOKE, respond));

    const dialog = await revokeAll();

    expect(await within(dialog).findByText(message)).toBeInTheDocument();
    expect(session.getState().status).toBe('authenticated');
    expect(keycloak.redirects).toHaveLength(1);
  });

  it('登入已失效時說明其他裝置尚未登出', async () => {
    const { keycloak, view } = await openApp();
    keycloak.options.refreshFailure = 'invalid_grant';
    server.use(http.post(REVOKE, () => problem(401, 'UNAUTHENTICATED')));

    await revokeAll();

    await expectSignedOut(keycloak, view, '登入已逾時，其他裝置尚未登出。請登入後再試一次。');
  });
});

describe('Keycloak 沒有回應', () => {
  it('10 秒後顯示無法使用與重試，而不是停在前往登入頁', async () => {
    server.use(
      http.get(
        'http://silent.test/realms/mercato-staff/.well-known/openid-configuration',
        () => new Promise<never>(() => {}),
      ),
    );
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      show(createAuthSession({ authority: 'http://silent.test/realms/mercato-staff' }));
      await act(() => vi.advanceTimersByTimeAsync(9_000));
      expect(screen.getByText('前往登入頁…')).toBeInTheDocument();

      await act(() => vi.advanceTimersByTimeAsync(1_000));
      await vi.waitFor(() =>
        expect(
          screen.getByRole('heading', { name: '登入服務暫時無法使用，請稍後再試。' }),
        ).toBeInTheDocument(),
      );
      expect(screen.getByRole('button', { name: '重試' })).toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('權限錯誤', () => {
  it('ACCOUNT_NOT_ACTIVE 會登出並顯示整頁訊息', async () => {
    const { keycloak, view, client } = await openApp();
    server.use(http.get(ACCOUNTS, () => problem(403, 'ACCOUNT_NOT_ACTIVE')));

    await client.GET('/api/v1/admin/iam/accounts', { params: { query: { realmType: 'STAFF' } } });

    await expectSignedOut(keycloak, view, '這個帳號目前無法使用，請聯絡管理員。');
    expect(keycloak.refreshCount()).toBe(0);
  });

  it('FORBIDDEN 保留登入並重讀權限', async () => {
    const { session, client } = await openApp();
    server.use(
      http.get(ACCOUNTS, () => problem(403, 'FORBIDDEN')),
      http.get(ME, () => HttpResponse.json(fakeStaff({ permissions: ['iam:role:read'] }))),
    );

    await client.GET('/api/v1/admin/iam/accounts', { params: { query: { realmType: 'STAFF' } } });

    expect(await screen.findByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: '帳號管理' })).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: '角色權限' })).toBeInTheDocument();
    expect(session.getState().status).toBe('authenticated');
  });

  it.each([
    [503, 'SERVICE_UNAVAILABLE', '登入服務暫時無法使用，請稍後再試。'],
    [403, 'FORBIDDEN', '你的帳號尚未取得後台權限，請聯絡管理員。'],
  ])('讀取權限回 %i 時不導向登入頁', async (status, code, message) => {
    server.resetHandlers();
    const keycloak = fakeKeycloak();
    const session = await keycloak.login();
    server.use(http.get(ME, () => problem(status, code)));

    show(session);

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '登出' })).toBeInTheDocument();
    expect(keycloak.redirects).toHaveLength(1);
  });
});
