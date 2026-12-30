import { onlineManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';

import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import type { AuditLog } from './api';
import { hasAccountPage } from './format';

const URL_PATTERN = '*/api/v1/admin/audit-logs';
const ACTOR = '3c4d5e6f-1a2b-4c3d-8e9f-a0b1c2d3e4f5';

function log(overrides: Partial<AuditLog> = {}): AuditLog {
  return {
    auditId: '019403f0-8a1c-7b2e-9c44-0000000b0001',
    actorId: ACTOR,
    actorRole: 'SUPER_ADMIN',
    actorRealm: 'mercato-staff',
    action: 'ACCOUNT_DISABLE',
    resourceType: 'account',
    resourceId: '0a9d8c7b-6e5f-4a3b-8c2d-1e0f9a8b7c6d',
    outcome: 'SUCCESS',
    beforeState: { status: 'ACTIVE' },
    afterState: { status: 'DISABLED' },
    reason: '依工單申請處理',
    metadata: { ticket: 'T-1' },
    correlationId: 'req_row',
    traceId: null,
    source: 'MERCATO',
    occurredAt: null,
    createdAt: '2026-12-29T03:10:00Z',
    ...overrides,
  };
}

const second = () =>
  log({ auditId: '019403f0-8a1c-7b2e-9c44-0000000b0002', action: 'ACCOUNT_ENABLE' });

function page(items: AuditLog[], nextCursor: string | null = null) {
  return HttpResponse.json({ items, nextCursor, hasMore: nextCursor !== null });
}

function problem(status: number, code: string, errors: { field: string; code: string }[] = []) {
  return HttpResponse.json(
    {
      type: 'about:blank',
      title: 'error',
      status,
      detail: '不應顯示的 detail',
      code,
      correlationId: 'req_test',
      details: { errors },
    },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

/** 記錄每個請求的查詢參數。 */
function capture(respond: (query: URLSearchParams, count: number) => Response | Promise<Response>) {
  const queries: URLSearchParams[] = [];
  server.use(
    http.get(URL_PATTERN, ({ request }) => {
      const query = new URL(request.url).searchParams;
      queries.push(query);
      return respond(query, queries.length);
    }),
  );
  return queries;
}

function open(permissions?: string[]) {
  renderApp('/audit-logs', (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff(permissions ? { permissions } : {})}>
      {children}
    </FakeCurrentStaffProvider>
  ));
}

function reconnect() {
  act(() => {
    onlineManager.setOnline(false);
    onlineManager.setOnline(true);
  });
}

function gate() {
  let release = () => {};
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  return { held, release: () => release() };
}

const actorLink = () => screen.queryByRole('link', { name: `檢視操作者 ${ACTOR}` });

describe('UI-A06 審計紀錄查詢', () => {
  it('第一次不帶條件查詢，展開後顯示異動前後與補充資料', async () => {
    const queries = capture(() => page([log()]));
    open();
    const user = userEvent.setup();

    expect(await screen.findByText('ACCOUNT_DISABLE')).toBeInTheDocument();
    expect([...queries[0]!.keys()]).toEqual([]);
    expect(screen.getByText('登入紀錄可能稍後才顯示。')).toBeInTheDocument();
    expect(screen.queryByText(/"DISABLED"/)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /^展開/ }));
    expect(screen.getByText(/"status": "ACTIVE"/)).toBeInTheDocument();
    expect(screen.getByText(/"status": "DISABLED"/)).toBeInTheDocument();
    expect(screen.getByText(/"ticket": "T-1"/)).toBeInTheDocument();
    expect(screen.getByText('依工單申請處理')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /^收合/ }));
    expect(screen.queryByText('依工單申請處理')).not.toBeInTheDocument();
  });

  it('送出條件：時間轉為含時區的 ISO 8601，可清除', async () => {
    const queries = capture(() => page([]));
    open();
    const user = userEvent.setup();
    await screen.findByText('目前沒有審計紀錄。');

    await user.type(screen.getByLabelText('操作者 ID'), `  ${ACTOR} `);
    await user.type(screen.getByLabelText('資源類型'), 'account');
    await user.type(screen.getByLabelText('資源 ID'), 'res-1');
    await user.selectOptions(screen.getByLabelText('結果'), '拒絕');
    fireEvent.change(screen.getByLabelText('起始時間（含）'), {
      target: { value: '2026-12-29T08:00' },
    });
    fireEvent.change(screen.getByLabelText('結束時間（不含）'), {
      target: { value: '2026-12-30T08:00' },
    });
    await user.click(screen.getByRole('button', { name: '查詢' }));

    await screen.findByText('找不到符合條件的紀錄。');
    expect(Object.fromEntries(queries[1]!)).toEqual({
      actorId: ACTOR,
      resourceType: 'account',
      resourceId: 'res-1',
      outcome: 'DENIED',
      from: new Date('2026-12-29T08:00').toISOString(),
      to: new Date('2026-12-30T08:00').toISOString(),
    });

    await user.click(screen.getAllByRole('button', { name: '清除條件' })[0]!);
    await screen.findByText('目前沒有審計紀錄。');
    expect([...queries[2]!.keys()]).toEqual([]);
    expect(screen.getByLabelText('操作者 ID')).toHaveValue('');
  });

  it('欄位不合規則時不送出', async () => {
    const queries = capture(() => page([]));
    open();
    const user = userEvent.setup();
    await screen.findByText('目前沒有審計紀錄。');

    fireEvent.change(screen.getByLabelText('資源類型'), { target: { value: 'x'.repeat(65) } });
    fireEvent.change(screen.getByLabelText('起始時間（含）'), {
      target: { value: '2026-12-29T08:00' },
    });
    fireEvent.change(screen.getByLabelText('結束時間（不含）'), {
      target: { value: '2026-12-29T08:00' },
    });
    await user.click(screen.getByRole('button', { name: '查詢' }));

    expect(screen.getByText('不可超過 64 個字元。')).toBeInTheDocument();
    expect(screen.getByText('結束時間要晚於起始時間。')).toBeInTheDocument();
    expect(queries).toHaveLength(1);
  });

  it('400 指出的欄位顯示在該欄位，且不提供重試', async () => {
    capture(() => problem(400, 'INVALID_REQUEST', [{ field: 'actorId', code: 'x' }]));
    open();

    expect(await screen.findByText('輸入內容有誤，請檢查後再試。')).toBeInTheDocument();
    expect(screen.getByText('格式或長度不符。')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '重試' })).not.toBeInTheDocument();
    expect(screen.queryByText('不應顯示的 detail')).not.toBeInTheDocument();
  });

  it('用游標載入更多，失敗時保留已載入資料，重試中停用按鈕', async () => {
    const hold = gate();
    const queries = capture(async (query, count) => {
      if (!query.get('cursor')) {
        return page([log()], 'cursor-2');
      }
      if (count === 2) {
        return problem(429, 'RATE_LIMITED');
      }
      await hold.held;
      return page([second()]);
    });
    open();
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: '載入更多' }));
    expect(await screen.findByText('操作太頻繁，請稍後再試。')).toBeInTheDocument();
    expect(screen.getByText('錯誤編號：req_test')).toBeInTheDocument();
    expect(screen.getByText('ACCOUNT_DISABLE')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '重試' }));
    expect(within(screen.getByRole('alert')).getByRole('button')).toBeDisabled();

    hold.release();
    expect(await screen.findByText('ACCOUNT_ENABLE')).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '載入更多' })).not.toBeInTheDocument();
    expect(queries.map((query) => query.get('cursor'))).toEqual([null, 'cursor-2', 'cursor-2']);
  });

  it.each([
    ['503', () => problem(503, 'SERVICE_UNAVAILABLE'), '登入服務暫時無法使用，請稍後再試。'],
    ['500', () => problem(500, 'INTERNAL_ERROR'), '系統發生錯誤，請稍後再試。'],
    ['沒有 code 的 429', () => new HttpResponse('busy', { status: 429 }), '操作太頻繁，請稍後再試。'],
    ['斷線', () => HttpResponse.error(), '連線中斷，請稍後再試。'],
  ])('重讀遇到 %s 保留資料', async (_name, failure, message) => {
    capture((_query, count) => (count === 1 ? page([log()]) : failure()));
    open();
    await screen.findByText('ACCOUNT_DISABLE');

    reconnect();

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.getByText('ACCOUNT_DISABLE')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '重試' })).toBeEnabled();
  });

  it.each([
    [401, 'UNAUTHENTICATED', '登入已逾時，請重新登入。'],
    [403, 'FORBIDDEN', '你沒有權限檢視這個頁面。'],
    [404, 'NOT_FOUND', '找不到這筆資料，可能已被移除。'],
  ])('重讀遇到 %i 清掉資料', async (status, code, message) => {
    capture((_query, count) => (count === 1 ? page([log()]) : problem(status, code)));
    open();
    await screen.findByText('ACCOUNT_DISABLE');

    reconnect();

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.queryByText('ACCOUNT_DISABLE')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '重試' })).not.toBeInTheDocument();
  });

  it('沒有 audit:log:read 時不顯示頁面與選單，也不發請求', async () => {
    const queries = capture(() => page([log()]));
    open(['iam:account:read']);

    expect(await screen.findByText('你沒有權限檢視這個頁面。')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: '審計紀錄' })).not.toBeInTheDocument();
    expect(queries).toHaveLength(0);
  });

  it('點操作者 ID 前往帳號詳情', async () => {
    capture(() => page([log()]));
    open();

    await waitFor(() =>
      expect(actorLink()).toHaveAttribute('href', `/accounts/${ACTOR}`),
    );
  });

  it('沒有 iam:account:read 時操作者 ID 不做連結', async () => {
    capture(() => page([log()]));
    open(['audit:log:read']);
    await screen.findByText('ACCOUNT_DISABLE');

    expect(actorLink()).not.toBeInTheDocument();
    cleanup();
  });
});

describe('hasAccountPage', () => {
  it.each([
    [{}, true],
    [{ actorRealm: 'mercato-buyer', actorRole: 'NONE' }, true],
    [{ actorId: 'SYSTEM', actorRole: 'SYSTEM', actorRealm: 'SYSTEM' }, false],
    [{ actorId: 'unknown', actorRealm: 'unknown' }, false],
    [{ actorId: 'admin' }, false],
    [{ actorRole: 'KEYCLOAK_ADMIN' }, false],
    [{ actorRealm: 'master' }, false],
  ])('%j → %s', (overrides, expected) => {
    expect(hasAccountPage(log(overrides))).toBe(expected);
  });
});
