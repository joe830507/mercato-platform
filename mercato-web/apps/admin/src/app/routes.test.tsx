import { screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { FakeCurrentStaffProvider } from '../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../test/fakeStaff';
import { renderApp } from '../test/renderApp';

function open(path: string, permissions?: string[]) {
  const staff = fakeStaff(permissions && { permissions });
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={staff}>{children}</FakeCurrentStaffProvider>
  ));
}

describe('路由與權限', () => {
  it.each([
    ['/accounts', '帳號管理'],
    ['/accounts/new', '建立內部帳號'],
    ['/accounts/abc', '帳號詳情'],
    ['/roles', '角色權限'],
    ['/roles/new', '新增角色'],
    ['/audit-logs', '審計紀錄'],
  ])('%s 顯示%s', (path, title) => {
    open(path);
    expect(screen.getByRole('heading', { name: title })).toBeInTheDocument();
  });

  it('沒有權限時不顯示頁面，選單只列可用功能', () => {
    open('/roles', ['iam:account:read']);

    expect(screen.getByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: '角色權限' })).not.toBeInTheDocument();

    const menu = within(screen.getByRole('navigation'));
    expect(menu.getByRole('link', { name: '帳號管理' })).toBeInTheDocument();
    expect(menu.queryByRole('link', { name: '角色權限' })).not.toBeInTheDocument();
  });

  it('需要多個權限的頁面缺一不可', () => {
    open('/accounts/new', ['iam:account:create']);
    expect(screen.getByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
  });

  it('建立內部帳號需要讀取角色清單的權限', () => {
    open('/accounts/new', ['iam:account:create', 'iam:role:manage']);
    expect(screen.getByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
  });
});
