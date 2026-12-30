import { onlineManager } from '@tanstack/react-query';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it, vi } from 'vitest';

import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import type { AccountDetail, AccountSummary } from './api';
import { maskEmail } from './format';

const LIST = '*/api/v1/admin/iam/accounts';
const DETAIL = '*/api/v1/admin/iam/accounts/:accountId';

function summary(overrides: Partial<AccountSummary> = {}): AccountSummary {
  return {
    accountId: 'acc-1',
    realmType: 'STAFF',
    status: 'ACTIVE',
    displayName: '王小明',
    email: 'alice@example.com',
    createdAt: '2026-12-29T03:00:00Z',
    updatedAt: '2026-12-29T03:00:00Z',
    ...overrides,
  };
}

function detail(overrides: Partial<AccountDetail> = {}): AccountDetail {
  return {
    ...summary(),
    roleAssignments: [
      {
        assignmentId: '019403f0-8a1c-7b2e-9c44-000000000010',
        roleId: '019403f0-8a1c-7b2e-9c44-000000000002',
        roleCode: 'OPS_ADMIN',
        scopeType: 'PLATFORM',
        scopeId: null,
        createdAt: '2026-12-29T03:00:00Z',
      },
    ],
    version: 1,
    keycloakSync: 'SYNCED',
    ...overrides,
  };
}

function page(items: AccountSummary[], nextCursor: string | null = null) {
  return HttpResponse.json({ items, nextCursor, hasMore: nextCursor !== null });
}

function problem(status: number, code: string) {
  return HttpResponse.json(
    {
      type: 'about:blank',
      title: 'error',
      status,
      detail: '不應顯示的 detail',
      code,
      correlationId: 'req_test',
      details: {},
    },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

function open(path: string) {
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ accountId: 'acc-self' })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
}

/** 記錄清單請求的查詢參數。 */
function captureList(respond: (query: URLSearchParams) => Response) {
  const queries: URLSearchParams[] = [];
  server.use(
    http.get(LIST, ({ request }) => {
      const query = new URL(request.url).searchParams;
      queries.push(query);
      return respond(query);
    }),
  );
  return queries;
}

/** 模擬斷線再恢復，TanStack Query 會重讀目前的查詢。 */
function reconnect() {
  act(() => {
    onlineManager.setOnline(false);
    onlineManager.setOnline(true);
  });
}

/** 讓端點回 503；之後的請求停住，直到呼叫 `release` 才回應 `recovered`。 */
function failThenHold(url: string, recovered: () => Response) {
  const state = { requests: 0, release: () => {} };
  const held = new Promise<void>((resolve) => {
    state.release = resolve;
  });
  server.use(
    http.get(url, async () => {
      state.requests += 1;
      if (state.requests === 1) {
        return problem(503, 'SERVICE_UNAVAILABLE');
      }
      await held;
      return recovered();
    }),
  );
  return state;
}

/** 斷線恢復後重讀失敗：原資料保留，重試期間按鈕停用且不重送。 */
async function expectKeptWhileRetrying(url: string, kept: string, recovered: () => Response) {
  const state = failThenHold(url, recovered);
  const user = userEvent.setup();
  reconnect();

  expect(await screen.findByText('登入服務暫時無法使用，請稍後再試。')).toBeInTheDocument();
  expect(screen.getByText(kept)).toBeInTheDocument();

  await user.click(screen.getByRole('button', { name: '重試' }));
  const busy = within(screen.getByRole('alert')).getByRole('button', { name: '處理中…' });
  expect(busy).toBeDisabled();
  await user.click(busy);
  expect(screen.getByText(kept)).toBeInTheDocument();

  state.release();
  await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument());
  expect(state.requests).toBe(2);
}

describe('重讀失敗', () => {
  it('清單保留已載入的資料，重試期間停用按鈕', async () => {
    server.use(http.get(LIST, () => page([summary()])));
    open('/accounts');
    await screen.findByText('王小明');

    await expectKeptWhileRetrying(LIST, '王小明', () => page([summary()]));
  });

  it('詳情保留已載入的資料，重試期間停用按鈕', async () => {
    server.use(http.get(DETAIL, () => HttpResponse.json(detail())));
    open('/accounts/acc-1');
    await screen.findByText('alice@example.com');

    await expectKeptWhileRetrying(DETAIL, 'alice@example.com', () => HttpResponse.json(detail()));
  });

  it.each([
    ['清單', '/accounts', LIST, () => page([summary()])],
    ['詳情', '/accounts/acc-1', DETAIL, () => HttpResponse.json(detail())],
  ])('%s收到 401、403、404 時清掉資料', async (_name, path, url, ok) => {
    for (const [status, code] of [
      [401, 'UNAUTHENTICATED'],
      [403, 'FORBIDDEN'],
      [404, 'NOT_FOUND'],
    ] as const) {
      server.use(http.get(url, ok));
      open(path);
      await screen.findByText('王小明', { selector: 'td, h3' });

      server.use(http.get(url, () => problem(status, code)));
      reconnect();

      await screen.findByRole('alert');
      expect(screen.queryByText('王小明')).not.toBeInTheDocument();
      cleanup();
    }
  });
});

describe('maskEmail', () => {
  it.each([
    ['alice@example.com', 'a***@example.com'],
    ['a@example.com', 'a***@example.com'],
    ['😀x@example.com', '😀***@example.com'],
    ['not-an-email', 'n***'],
    [null, '—'],
    ['', '—'],
  ])('%s → %s', (input, expected) => {
    expect(maskEmail(input)).toBe(expected);
  });
});

describe('UI-A01 帳號清單', () => {
  it('帶 realmType 查詢、遮罩 Email、標示自己', async () => {
    const queries = captureList(() =>
      page([summary(), summary({ accountId: 'acc-self', displayName: '自己', email: null })]),
    );
    open('/accounts');

    expect(await screen.findByText('a***@example.com')).toBeInTheDocument();
    expect(screen.queryByText('alice@example.com')).not.toBeInTheDocument();
    expect(screen.getByRole('cell', { name: '自己（你）' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '檢視 王小明' })).toHaveAttribute(
      'href',
      '/accounts/acc-1',
    );
    expect(queries[0]?.toString()).toBe('realmType=STAFF');
    expect(screen.queryByRole('button', { name: '載入更多' })).not.toBeInTheDocument();
  });

  it('切換到買家分頁時帶 BUYER，狀態選項隨之改變', async () => {
    const queries = captureList(() => page([]));
    const user = userEvent.setup();
    open('/accounts');
    await screen.findByText('目前沒有內部人員帳號。');

    await user.click(screen.getByRole('tab', { name: '買家' }));

    expect(await screen.findByText('目前沒有買家帳號。')).toBeInTheDocument();
    expect(queries.at(-1)?.get('realmType')).toBe('BUYER');
    const status = screen.getByRole('combobox', { name: '狀態' });
    expect(within(status).getByRole('option', { name: '已停權' })).toBeInTheDocument();
    expect(within(status).queryByRole('option', { name: '已停用' })).not.toBeInTheDocument();
  });

  it('Email 去除空白後只送到 API，不寫入網址列與日誌，且可清除條件', async () => {
    const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map((level) =>
      vi.spyOn(console, level),
    );
    const queries = captureList((query) => page(query.has('email') ? [] : [summary()]));
    const user = userEvent.setup();
    open('/accounts');
    await screen.findByText('王小明');

    await user.type(screen.getByLabelText('完整 Email 搜尋'), '  secret@example.com ');
    await user.selectOptions(screen.getByRole('combobox', { name: '狀態' }), '已停用');
    await user.click(screen.getByRole('button', { name: '搜尋' }));

    expect(await screen.findByText('找不到符合條件的帳號。')).toBeInTheDocument();
    expect(queries.at(-1)?.get('email')).toBe('secret@example.com');
    expect(queries.at(-1)?.get('status')).toBe('DISABLED');
    expect(window.location.href).not.toContain('secret');
    expect(JSON.stringify(logs.flatMap((spy) => spy.mock.calls))).not.toContain('secret');

    await user.click(screen.getByRole('button', { name: '清除條件' }));

    expect(await screen.findByText('王小明')).toBeInTheDocument();
    expect(screen.getByLabelText('完整 Email 搜尋')).toHaveValue('');
  });

  it('Email 超過 256 字元時顯示欄位錯誤且不送出', async () => {
    const queries = captureList(() => page([]));
    const user = userEvent.setup();
    open('/accounts');
    await screen.findByText('目前沒有內部人員帳號。');

    const input = screen.getByLabelText('完整 Email 搜尋');
    await user.click(input);
    await user.paste('a'.repeat(257));
    await user.click(screen.getByRole('button', { name: '搜尋' }));

    expect(screen.getByText('Email 不可超過 256 個字元。')).toBeInTheDocument();
    expect(input).toHaveFocus();
    expect(queries).toHaveLength(1);
  });

  it('用游標載入更多；下一頁失敗時保留已讀資料並可重試', async () => {
    let fail = true;
    const queries = captureList((query) => {
      if (!query.has('cursor')) {
        return page([summary()], 'next-1');
      }
      if (fail) {
        fail = false;
        return problem(500, 'INTERNAL_ERROR');
      }
      return page([summary({ accountId: 'acc-2', displayName: '林大華' })]);
    });
    const user = userEvent.setup();
    open('/accounts');

    await user.click(await screen.findByRole('button', { name: '載入更多' }));
    expect(await screen.findByText('無法載入更多帳號。')).toBeInTheDocument();
    expect(screen.getByText('王小明')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '重試' }));
    expect(await screen.findByText('林大華')).toBeInTheDocument();
    expect(queries.at(-1)?.get('cursor')).toBe('next-1');
    expect(screen.queryByRole('button', { name: '載入更多' })).not.toBeInTheDocument();
  });

  it.each([
    [400, 'INVALID_REQUEST', '輸入內容有誤，請檢查後再試。', false],
    [401, 'UNAUTHENTICATED', '登入已逾時，請重新登入。', false],
    [403, 'FORBIDDEN', '你沒有權限執行這個操作。', false],
    [403, 'ACCOUNT_NOT_ACTIVE', '這個帳號目前無法使用，請聯絡管理員。', false],
    [429, 'RATE_LIMITED', '操作太頻繁，請稍後再試。', true],
    [503, 'SERVICE_UNAVAILABLE', '登入服務暫時無法使用，請稍後再試。', true],
  ])('%i %s 依 code 顯示訊息', async (status, code, message, retryable) => {
    server.use(http.get(LIST, () => problem(status, code)));
    open('/accounts');

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.getByText('錯誤編號：req_test')).toBeInTheDocument();
    expect(screen.queryByText('不應顯示的 detail')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '重試' }) !== null).toBe(retryable);
  });

  it('連線中斷後可重試', async () => {
    server.use(http.get(LIST, () => HttpResponse.error()));
    const user = userEvent.setup();
    open('/accounts');
    expect(await screen.findByText('連線中斷，請稍後再試。')).toBeInTheDocument();

    server.use(http.get(LIST, () => page([summary()])));
    await user.click(screen.getByRole('button', { name: '重試' }));

    expect(await screen.findByText('王小明')).toBeInTheDocument();
  });
});

describe('UI-A03 帳號詳情', () => {
  it('顯示完整 Email、角色與延遲同步狀態', async () => {
    server.use(http.get(DETAIL, () => HttpResponse.json(detail({ keycloakSync: 'DELAYED' }))));
    open('/accounts/acc-1');

    expect(await screen.findByRole('heading', { name: '王小明' })).toBeInTheDocument();
    expect(screen.getByText('alice@example.com')).toBeInTheDocument();
    expect(screen.getByText('同步延遲（背景持續重試中）（DELAYED）')).toBeInTheDocument();
    expect(screen.getByText('OPS_ADMIN')).toBeInTheDocument();
  });

  it('買家沒有角色區塊，返回清單時回到買家分頁', async () => {
    server.use(
      http.get(DETAIL, () =>
        HttpResponse.json(
          detail({ realmType: 'BUYER', status: 'SUSPENDED', roleAssignments: [] }),
        ),
      ),
    );
    open('/accounts/acc-1');

    expect(await screen.findByText('已停權')).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: '角色' })).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: '返回帳號管理' })).toHaveAttribute(
      'href',
      '/accounts?realmType=BUYER',
    );
  });

  it('帳號不存在時不提供重試', async () => {
    server.use(http.get(DETAIL, () => problem(404, 'NOT_FOUND')));
    open('/accounts/missing');

    expect(await screen.findByText('找不到這個帳號。')).toBeInTheDocument();
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: '重試' })).not.toBeInTheDocument(),
    );
  });
});
