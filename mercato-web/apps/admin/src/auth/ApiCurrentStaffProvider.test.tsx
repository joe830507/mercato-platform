import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { act, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';

import { fakeStaff } from '../test/fakeStaff';
import { renderApp } from '../test/renderApp';
import { server } from '../test/server';
import { ApiCurrentStaffProvider } from './ApiCurrentStaffProvider';
import { useCurrentStaff } from './currentStaff';

function open() {
  let queryClient: QueryClient | undefined;
  function CaptureQueryClient() {
    queryClient = useQueryClient();
    return null;
  }
  renderApp('/accounts', (children) => (
    <ApiCurrentStaffProvider>
      <CaptureQueryClient />
      {children}
    </ApiCurrentStaffProvider>
  ));
  return { queryClient: () => queryClient! };
}

describe('ApiCurrentStaffProvider', () => {
  it('依 /api/v1/admin/me 的 permissions 開放頁面，不看角色名稱', async () => {
    server.use(
      http.get('*/api/v1/admin/me', () =>
        HttpResponse.json(fakeStaff({ roles: [], permissions: ['iam:account:read'] })),
      ),
    );
    open();
    expect(await screen.findByRole('heading', { name: '帳號管理' })).toBeInTheDocument();
  });

  it('讀取失敗時不開放頁面，重試成功後恢復', async () => {
    server.use(
      http.get(
        '*/api/v1/admin/me',
        () => HttpResponse.json({ code: 'SERVICE_UNAVAILABLE' }, { status: 503 }),
        { once: true },
      ),
      http.get('*/api/v1/admin/me', () => HttpResponse.json(fakeStaff())),
    );
    open();

    expect(await screen.findByText('無法載入你的權限。')).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: '帳號管理' })).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: '重試' }));
    expect(await screen.findByRole('heading', { name: '帳號管理' })).toBeInTheDocument();
  });

  it('已載入後重讀失敗時，保留目前頁面與上次的權限', async () => {
    server.use(
      http.get('*/api/v1/admin/me', () => HttpResponse.json(fakeStaff()), { once: true }),
      http.get('*/api/v1/admin/me', () =>
        HttpResponse.json({ code: 'SERVICE_UNAVAILABLE' }, { status: 503 }),
      ),
    );
    const { queryClient } = open();
    const heading = await screen.findByRole('heading', { name: '帳號管理' });

    await act(async () => {
      await queryClient().refetchQueries({ queryKey: ['admin', 'me'] });
      // TanStack Query 以 setTimeout(0) 通知訂閱者；等它重新渲染完再斷言。
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(queryClient().getQueryState(['admin', 'me'])?.status).toBe('error');
    // 同一個節點仍在，代表頁面沒有被卸載過。
    expect(heading).toBeInTheDocument();
    expect(screen.queryByText('無法載入你的權限。')).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: '角色權限' })).toBeInTheDocument();
  });

  it('refetch() 重讀 /admin/me 並更新權限', async () => {
    server.use(
      http.get('*/api/v1/admin/me', () => HttpResponse.json(fakeStaff()), { once: true }),
      http.get('*/api/v1/admin/me', () =>
        HttpResponse.json(fakeStaff({ permissions: ['iam:role:read'] })),
      ),
    );
    function Refetch() {
      const current = useCurrentStaff();
      return current.status === 'ready' && <button onClick={current.refetch}>重讀權限</button>;
    }
    renderApp('/accounts', (children) => (
      <ApiCurrentStaffProvider>
        <Refetch />
        {children}
      </ApiCurrentStaffProvider>
    ));

    await userEvent.click(await screen.findByRole('button', { name: '重讀權限' }));

    expect(await screen.findByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
  });

  it('重讀收到 403 FORBIDDEN 時不沿用舊權限，之後斷線也一樣', async () => {
    server.use(
      http.get('*/api/v1/admin/me', () => HttpResponse.json(fakeStaff()), { once: true }),
      http.get('*/api/v1/admin/me', () => HttpResponse.json({ code: 'FORBIDDEN' }, { status: 403 }), {
        once: true,
      }),
      http.get('*/api/v1/admin/me', () => HttpResponse.error()),
    );
    const { queryClient } = open();
    await screen.findByRole('heading', { name: '帳號管理' });
    const reread = () =>
      act(async () => {
        await queryClient().refetchQueries({ queryKey: ['admin', 'me'] });
        await new Promise((resolve) => setTimeout(resolve, 0));
      });

    for (let attempt = 0; attempt < 2; attempt += 1) {
      await reread();
      expect(screen.getByText('你的帳號尚未取得後台權限，請聯絡管理員。')).toBeInTheDocument();
      expect(screen.queryByRole('heading', { name: '帳號管理' })).not.toBeInTheDocument();
      expect(screen.queryByRole('link', { name: '角色權限' })).not.toBeInTheDocument();
    }
  });
});
