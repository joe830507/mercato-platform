import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';

import { fakeStaff } from '../test/fakeStaff';
import { renderApp } from '../test/renderApp';
import { server } from '../test/server';
import { ApiCurrentStaffProvider } from './ApiCurrentStaffProvider';

function open() {
  renderApp('/accounts', (children) => (
    <ApiCurrentStaffProvider>{children}</ApiCurrentStaffProvider>
  ));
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
});
