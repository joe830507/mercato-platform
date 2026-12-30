import { onlineManager } from '@tanstack/react-query';
import { act, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it, vi } from 'vitest';

import { server } from '../../test/server';
import {
  CREATE,
  detail,
  LIST,
  open,
  OPS_ROLE,
  page,
  problem,
  rolePage,
  ROLES,
  summary,
  SUPER_ROLE,
} from './testing';

const EMAIL = 'ops@example.com';

async function start() {
  server.use(http.get(ROLES, () => rolePage()));
  const user = userEvent.setup();
  open('/accounts/new');
  await screen.findByRole('checkbox', { name: 'OPS_ADMIN' });
  return user;
}

const emailInput = () => screen.getByRole('textbox', { name: /^Email/ });
const reasonInput = () => screen.getByRole('textbox', { name: /原因/ });

async function fill(user: ReturnType<typeof userEvent.setup>) {
  await user.type(emailInput(), `  ${EMAIL} `);
  await user.type(screen.getByRole('textbox', { name: '姓名' }), '測試營運員');
  await user.click(screen.getByRole('checkbox', { name: 'OPS_ADMIN' }));
  await user.type(reasonInput(), '新進營運人員到職');
}

const submit = (user: ReturnType<typeof userEvent.setup>) =>
  user.click(screen.getByRole('button', { name: '建立帳號' }));

function capture(respond: () => Response) {
  const bodies: unknown[] = [];
  server.use(
    http.post(CREATE, async ({ request }) => {
      bodies.push(await request.json());
      return respond();
    }),
  );
  return bodies;
}

describe('UI-A02 建立內部帳號', () => {
  it('清單的內部人員分頁有入口', async () => {
    server.use(http.get(LIST, () => page([])));
    open('/accounts');
    const user = userEvent.setup();

    expect(await screen.findByRole('link', { name: '建立內部帳號' })).toHaveAttribute(
      'href',
      '/accounts/new',
    );
    await user.click(screen.getByRole('tab', { name: '買家' }));
    expect(screen.queryByRole('link', { name: '建立內部帳號' })).not.toBeInTheDocument();
  });

  it('未填就送出：顯示所有欄位錯誤，焦點移到第一個', async () => {
    const user = await start();
    const bodies = capture(() => HttpResponse.json(detail(), { status: 201 }));

    await submit(user);

    expect(screen.getByText('請輸入 Email。')).toBeInTheDocument();
    expect(screen.getByText('請至少選一個角色。')).toBeInTheDocument();
    expect(screen.getByText('請填寫原因。')).toBeInTheDocument();
    expect(emailInput()).toHaveFocus();
    expect(bodies).toHaveLength(0);
  });

  it('沒輸入過的欄位離開時不提示，輸入過的才檢查', async () => {
    const user = await start();

    await user.click(emailInput());
    await user.tab();
    expect(screen.queryByText('請輸入 Email。')).not.toBeInTheDocument();

    await user.type(emailInput(), 'abc');
    await user.tab();
    expect(screen.getByText('Email 格式不正確。')).toBeInTheDocument();
    await user.type(emailInput(), '@example.com');
    expect(screen.queryByText('Email 格式不正確。')).not.toBeInTheDocument();
  });

  it('勾選 SUPER_ADMIN 時提醒', async () => {
    const user = await start();

    await user.click(screen.getByRole('checkbox', { name: 'SUPER_ADMIN' }));

    expect(screen.getByText('這個帳號將能管理所有帳號與角色。')).toBeInTheDocument();
    expect(screen.queryByRole('checkbox', { name: 'BUYER' })).not.toBeInTheDocument();
  });

  it('建立成功後可查看帳號，Email 不進網址與日誌', async () => {
    const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map((level) =>
      vi.spyOn(console, level),
    );
    const user = await start();
    const bodies = capture(() =>
      HttpResponse.json(detail({ accountId: 'acc-new', email: EMAIL }), { status: 201 }),
    );

    await fill(user);
    await user.click(screen.getByRole('checkbox', { name: 'SUPER_ADMIN' }));
    await submit(user);

    expect(
      await screen.findByRole('heading', { name: `帳號已建立：${EMAIL}` }),
    ).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '查看帳號' })).toHaveAttribute(
      'href',
      '/accounts/acc-new',
    );
    expect(bodies).toEqual([
      {
        email: EMAIL,
        displayName: '測試營運員',
        roles: [OPS_ROLE, SUPER_ROLE].map((roleId) => ({
          roleId,
          scopeType: 'PLATFORM',
          scopeId: null,
        })),
        reason: '新進營運人員到職',
      },
    ]);
    expect(window.location.href).not.toContain('example.com');
    expect(JSON.stringify(logs.flatMap((spy) => spy.mock.calls))).not.toContain(EMAIL);
  });

  it('Email 已存在：欄位提示，搜尋時用記憶體帶入清單', async () => {
    const user = await start();
    capture(() => problem(409, 'ACCOUNT_ALREADY_EXISTS'));
    const queries: URLSearchParams[] = [];
    server.use(
      http.get(LIST, ({ request }) => {
        queries.push(new URL(request.url).searchParams);
        return page([summary({ email: EMAIL })]);
      }),
    );

    await fill(user);
    await submit(user);

    expect(await screen.findByText('這個 Email 已有內部帳號。')).toBeInTheDocument();
    expect(emailInput()).toHaveFocus();
    await user.click(screen.getByRole('button', { name: '搜尋這個帳號' }));

    expect(await screen.findByLabelText('完整 Email 搜尋')).toHaveValue(EMAIL);
    await waitFor(() => expect(queries[0]?.get('email')).toBe(EMAIL));
    expect(window.location.href).not.toContain('example.com');
    expect(JSON.stringify(window.history.state)).not.toContain(EMAIL);
  });

  it('400 的欄位錯誤顯示在欄位上', async () => {
    const user = await start();
    capture(() =>
      problem(400, 'INVALID_REQUEST', {
        errors: [{ field: 'displayName', code: 'TOO_LONG', reason: 'x' }],
      }),
    );

    await fill(user);
    await submit(user);

    expect(await screen.findByText('姓名不符合規則。')).toBeInTheDocument();
    expect(screen.getByRole('textbox', { name: '姓名' })).toHaveFocus();
  });

  it('503 保留輸入', async () => {
    const user = await start();
    capture(() => problem(503, 'SERVICE_UNAVAILABLE'));

    await fill(user);
    await submit(user);

    expect(await screen.findByText('帳號沒有建立，請稍後再試。')).toBeInTheDocument();
    expect(screen.getByText('錯誤編號：req_test')).toBeInTheDocument();
    expect(reasonInput()).toHaveValue('新進營運人員到職');
    expect(screen.getByRole('checkbox', { name: 'OPS_ADMIN' })).toBeChecked();
  });

  it('連線中斷時不自動重送', async () => {
    const user = await start();
    const bodies = capture(() => HttpResponse.error());

    await fill(user);
    await submit(user);

    expect(await screen.findByText(/無法確認帳號是否已建立/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '搜尋這個帳號' })).toBeInTheDocument();
    act(() => {
      onlineManager.setOnline(false);
      onlineManager.setOnline(true);
    });
    await act(() => new Promise((resolve) => setTimeout(resolve, 20)));
    expect(bodies).toHaveLength(1);
  });

  it('角色清單重讀失敗時保留已填內容', async () => {
    const user = await start();
    await fill(user);
    server.use(http.get(ROLES, () => problem(503, 'SERVICE_UNAVAILABLE')));

    act(() => {
      onlineManager.setOnline(false);
      onlineManager.setOnline(true);
    });

    expect(await screen.findByText('無法載入角色清單。')).toBeInTheDocument();
    expect(screen.getByRole('checkbox', { name: 'OPS_ADMIN' })).toBeChecked();
    expect(reasonInput()).toHaveValue('新進營運人員到職');
  });
});
