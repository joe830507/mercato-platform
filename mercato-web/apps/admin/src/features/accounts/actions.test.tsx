import { onlineManager } from '@tanstack/react-query';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';

import { server } from '../../test/server';
import type { AccountDetail } from './api';
import {
  assignment,
  DETAIL,
  detail,
  open,
  problem,
  rolePage,
  ROLES,
  SUPER_ROLE,
} from './testing';

const ACTION = '*/api/v1/admin/iam/accounts/:accountId/:action';
const REVOKE = '*/api/v1/admin/iam/accounts/:accountId/roles/:assignmentId/revoke';

const ACTION_BUTTONS = [
  '指派角色',
  '移除 OPS_ADMIN',
  '重寄設定信',
  '停用帳號',
  '重新啟用帳號',
  '停權帳號',
  '解除停權',
  '解除登入鎖定',
];

function reconnect() {
  act(() => {
    onlineManager.setOnline(false);
    onlineManager.setOnline(true);
  });
}

/** 詳情端點回目前的 `state.account`。 */
function serveDetail(overrides: Partial<AccountDetail> = {}) {
  const state = { account: detail(overrides), reads: 0 };
  server.use(
    http.get(DETAIL, () => {
      state.reads += 1;
      return HttpResponse.json(state.account);
    }),
  );
  return state;
}

/** 記下寫入請求。 */
function capture(url: string, respond: (action: string) => Response) {
  const requests: { action: string; body: unknown }[] = [];
  server.use(
    http.post(url, async ({ request }) => {
      const action = new URL(request.url).pathname.split('/').at(-1)!;
      requests.push({ action, body: await request.json() });
      return respond(action);
    }),
  );
  return requests;
}

async function start(overrides: Partial<AccountDetail> = {}, staff = {}) {
  const state = serveDetail(overrides);
  const user = userEvent.setup();
  open('/accounts/acc-1', staff);
  await screen.findByRole('heading', { name: '王小明' });
  return { state, user };
}

async function openDialog(user: ReturnType<typeof userEvent.setup>, button: string) {
  await user.click(screen.getByRole('button', { name: button }));
  return screen.findByRole('dialog');
}

async function fillReason(user: ReturnType<typeof userEvent.setup>, text = '依工單申請處理') {
  const dialog = screen.getByRole('dialog');
  await user.type(within(dialog).getByRole('textbox', { name: /原因/ }), text);
}

function visibleButtons() {
  return ACTION_BUTTONS.filter((name) => screen.queryByRole('button', { name }) !== null);
}

describe('可用的操作', () => {
  it.each<[string, Partial<AccountDetail>, string[]]>([
    [
      '使用中的員工',
      {},
      ['指派角色', '移除 OPS_ADMIN', '重寄設定信', '停用帳號', '解除登入鎖定'],
    ],
    ['已停用的員工', { status: 'DISABLED' }, ['指派角色', '移除 OPS_ADMIN', '重新啟用帳號']],
    [
      '使用中的買家',
      { realmType: 'BUYER', roleAssignments: [] },
      ['停權帳號', '解除登入鎖定'],
    ],
    ['已停權的買家', { realmType: 'BUYER', status: 'SUSPENDED', roleAssignments: [] }, ['解除停權']],
    ['自己', { accountId: 'acc-self' }, ['重寄設定信', '解除登入鎖定']],
  ])('%s', async (_name, overrides, expected) => {
    await start(overrides);

    expect(visibleButtons()).toEqual(expected);
  });

  it('只看權限點，不看角色名稱', async () => {
    await start({}, { roles: ['SUPER_ADMIN'], permissions: ['iam:account:read'] });
    expect(visibleButtons()).toEqual([]);
    cleanup();

    await start({}, { roles: [], permissions: ['iam:account:read', 'iam:account:disable'] });
    expect(visibleButtons()).toEqual(['停用帳號']);
  });
});

describe('帳號狀態與鎖定', () => {
  it.each<[string, Partial<AccountDetail>, string, string, string, Partial<AccountDetail>]>([
    ['停用帳號', {}, '確認停用', 'disable', '已停用 王小明。', { status: 'DISABLED' }],
    ['重新啟用帳號', { status: 'DISABLED' }, '確認啟用', 'enable', '已重新啟用。', {}],
    [
      '停權帳號',
      { realmType: 'BUYER' },
      '確認停權',
      'suspend',
      '已停權這個買家。',
      { realmType: 'BUYER', status: 'SUSPENDED' },
    ],
    [
      '解除停權',
      { realmType: 'BUYER', status: 'SUSPENDED' },
      '確認解除停權',
      'unsuspend',
      '已解除停權。',
      { realmType: 'BUYER' },
    ],
  ])('%s', async (button, before, confirm, path, message, after) => {
    const { state, user } = await start(before);
    const requests = capture(ACTION, () => {
      state.account = detail(after);
      return HttpResponse.json(state.account);
    });

    await openDialog(user, button);
    await fillReason(user, '  依工單申請處理  ');
    await user.click(screen.getByRole('button', { name: confirm }));

    expect(await screen.findByRole('status')).toHaveTextContent(message);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(requests).toEqual([{ action: path, body: { reason: '依工單申請處理' } }]);
  });

  it.each([
    ['重寄設定信', '重寄', 'setup-email', '已安排處理；對方若已完成設定，不會收到信。'],
    ['解除登入鎖定', '解除鎖定', 'unlock', '已安排解除登入鎖定。'],
  ])('%s：202 後顯示已安排', async (button, confirm, path, message) => {
    const { user } = await start();
    const requests = capture(ACTION, () => new HttpResponse(null, { status: 202 }));

    await openDialog(user, button);
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: confirm }));

    expect(await screen.findByRole('status')).toHaveTextContent(message);
    expect(requests.map((r) => r.action)).toEqual([path]);
  });

  it('停用 SUPER_ADMIN 前後都提醒確認其他管理員', async () => {
    const { user } = await start({
      roleAssignments: [assignment('SUPER_ADMIN', SUPER_ROLE)],
    });
    capture(ACTION, () =>
      HttpResponse.json({
        ...detail({ status: 'DISABLED' }),
        warnings: ['CHECK_REMAINING_SUPER_ADMIN_LOGIN'],
      }),
    );

    const dialog = await openDialog(user, '停用帳號');
    expect(dialog).toHaveTextContent('請先確認另一位 SUPER_ADMIN 能實際登入');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認停用' }));

    expect(await screen.findByRole('status')).toHaveTextContent(
      '請立即確認其他 SUPER_ADMIN 能正常登入。',
    );
  });

  it('原因不符合規則時不送出，焦點移到欄位', async () => {
    const { user } = await start();

    await openDialog(user, '停用帳號');
    await user.click(screen.getByRole('button', { name: '確認停用' }));
    const input = screen.getByRole('textbox', { name: /原因/ });
    expect(screen.getByText('請填寫原因。')).toBeInTheDocument();
    expect(input).toHaveFocus();

    await user.type(input, '四個字元');
    expect(screen.getByText('原因至少需要 5 個字元。')).toBeInTheDocument();
    await user.type(input, '夠');
    expect(screen.queryByText('原因至少需要 5 個字元。')).not.toBeInTheDocument();
  });

  it.each([
    [409, 'LAST_SUPER_ADMIN', '這是最後一位使用中的 SUPER_ADMIN，不能停用。請先指派另一位。'],
    [500, 'INTERNAL_ERROR', '系統發生錯誤，帳號狀態沒有變更。請稍後再試。'],
    [503, 'SERVICE_UNAVAILABLE', '登入服務暫時無法使用，請稍後再試。'],
    [429, 'RATE_LIMITED', '操作太頻繁，請稍後再試。'],
    [403, 'FORBIDDEN', '你沒有權限執行這個操作。'],
  ])('%i %s：保留對話框與原因，只送一次', async (status, code, message) => {
    const { user } = await start();
    const requests = capture(ACTION, () => problem(status, code));

    await openDialog(user, '停用帳號');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認停用' }));

    const dialog = screen.getByRole('dialog');
    expect(await within(dialog).findByText(message)).toBeInTheDocument();
    expect(dialog).toHaveTextContent('錯誤編號：req_test');
    expect(dialog).not.toHaveTextContent('不應顯示的 detail');
    expect(within(dialog).getByRole('textbox', { name: /原因/ })).toHaveValue('依工單申請處理');
    expect(requests).toHaveLength(1);
  });

  it('409 狀態不符時重新讀取，不再提供送出', async () => {
    const { state, user } = await start();
    capture(ACTION, () => {
      state.account = detail({ status: 'DISABLED' });
      return problem(409, 'INVALID_STATUS_TRANSITION');
    });

    await openDialog(user, '解除登入鎖定');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '解除鎖定' }));

    expect(await screen.findByText('這個帳號目前的狀態無法解除鎖定。')).toBeInTheDocument();
    expect(await screen.findByText('目前的狀態或權限無法執行這個操作。')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '解除鎖定' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '關閉' })).toBeEnabled();
  });

  it('送出中停用按鈕與欄位', async () => {
    const { user } = await start();
    let release = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.post(ACTION, async () => {
        await held;
        return new HttpResponse(null, { status: 202 });
      }),
    );

    await openDialog(user, '解除登入鎖定');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '解除鎖定' }));

    expect(screen.getByRole('button', { name: '處理中…' })).toBeDisabled();
    expect(screen.getByRole('button', { name: '取消' })).toBeDisabled();
    expect(screen.getByRole('textbox', { name: /原因/ })).toHaveAttribute('readonly');
    release();
    await screen.findByRole('status');
  });
});

describe('結果無法確認', () => {
  it('斷線後先重讀，不自動重送；恢復連線也不補送', async () => {
    const { state, user } = await start();
    const requests = capture(ACTION, () => HttpResponse.error());

    await openDialog(user, '停用帳號');
    await fillReason(user);
    const reads = state.reads;
    await user.click(screen.getByRole('button', { name: '確認停用' }));

    expect(await screen.findByText('連線中斷，無法確認是否完成。')).toBeInTheDocument();
    await waitFor(() => expect(state.reads).toBeGreaterThan(reads));
    expect(await screen.findByRole('button', { name: '確認停用' })).toBeEnabled();
    reconnect();
    await act(() => new Promise((resolve) => setTimeout(resolve, 20)));
    expect(requests).toHaveLength(1);
  });

  it.each([
    ['停用帳號', '確認停用', {}, { status: 'DISABLED' }, '目前狀態：已停用'],
    ['重新啟用帳號', '確認啟用', { status: 'DISABLED' }, { status: 'ACTIVE' }, '目前狀態：使用中'],
    ['停權帳號', '確認停權', { realmType: 'BUYER' }, { status: 'SUSPENDED' }, '目前狀態：已停權'],
    ['解除停權', '確認解除停權', { realmType: 'BUYER', status: 'SUSPENDED' }, { status: 'ACTIVE' }, '目前狀態：使用中'],
    ['移除 OPS_ADMIN', '確認移除', {}, { roleAssignments: [] }, '目前狀態：沒有 OPS_ADMIN 角色'],
  ] as const)(
    '%s斷線但其實已完成：直接顯示目前狀態',
    async (button, confirm, before, after, message) => {
      const { state, user } = await start(before as Partial<AccountDetail>);
      const requests: string[] = [];
      server.use(
        http.post('*/api/v1/admin/iam/accounts/:accountId/*', ({ request }) => {
          requests.push(request.url);
          state.account = detail({ ...before, ...after } as Partial<AccountDetail>);
          return HttpResponse.error();
        }),
      );

      await openDialog(user, button);
      await fillReason(user);
      await user.click(screen.getByRole('button', { name: confirm }));

      expect(await screen.findByRole('status')).toHaveTextContent(message);
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      expect(screen.queryByText(/無法確認是否完成/)).not.toBeInTheDocument();
      expect(requests).toHaveLength(1);
    },
  );

  it('指派角色斷線但其實已完成：直接顯示目前狀態', async () => {
    const { state, user } = await start();
    server.use(http.get(ROLES, () => rolePage()));
    const requests = capture('*/api/v1/admin/iam/accounts/:accountId/roles', () => {
      state.account = detail({
        roleAssignments: [assignment(), assignment('SUPER_ADMIN', SUPER_ROLE, '11')],
      });
      return HttpResponse.error();
    });

    const dialog = await openDialog(user, '指派角色');
    await within(dialog).findByRole('option', { name: /SUPER_ADMIN/ });
    await user.selectOptions(screen.getByRole('combobox', { name: '選擇角色' }), SUPER_ROLE);
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認指派' }));

    expect(await screen.findByRole('status')).toHaveTextContent('目前狀態：已具有 SUPER_ADMIN 角色');
    expect(requests).toHaveLength(1);
  });

  it('重讀失敗後手動重新載入，發現已完成也顯示目前狀態', async () => {
    const { user } = await start();
    capture(ACTION, () => HttpResponse.error());
    server.use(http.get(DETAIL, () => problem(503, 'SERVICE_UNAVAILABLE')));

    await openDialog(user, '停用帳號');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認停用' }));
    const reload = await screen.findByRole('button', { name: '重新載入' });

    server.use(http.get(DETAIL, () => HttpResponse.json(detail({ status: 'DISABLED' }))));
    await user.click(reload);

    expect(await screen.findByRole('status')).toHaveTextContent('目前狀態：已停用');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('重讀也失敗時，載入成功前不提供送出', async () => {
    const { user } = await start();
    capture(ACTION, () => new HttpResponse('<html>', { status: 504 }));
    server.use(http.get(DETAIL, () => problem(503, 'SERVICE_UNAVAILABLE')));

    await openDialog(user, '停用帳號');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認停用' }));

    expect(await screen.findByRole('button', { name: '重新載入' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '確認停用' })).not.toBeInTheDocument();
    expect(screen.getByText('alice@example.com', { selector: 'td' })).toBeInTheDocument();

    server.use(http.get(DETAIL, () => HttpResponse.json(detail())));
    await user.click(screen.getByRole('button', { name: '重新載入' }));

    expect(await screen.findByRole('button', { name: '確認停用' })).toBeEnabled();
    expect(screen.getByRole('textbox', { name: /原因/ })).toHaveValue('依工單申請處理');
  });

  it('背景重讀失敗時保留對話框與填到一半的原因', async () => {
    const { user } = await start();
    await openDialog(user, '停用帳號');
    await fillReason(user, '填到一半');
    server.use(http.get(DETAIL, () => problem(503, 'SERVICE_UNAVAILABLE')));

    reconnect();

    expect(await screen.findByText('無法載入帳號詳情。')).toBeInTheDocument();
    expect(screen.getByRole('textbox', { name: /原因/ })).toHaveValue('填到一半');
  });
});

describe('角色', () => {
  it('指派角色：只列內部角色，選 SUPER_ADMIN 時提醒', async () => {
    const { state, user } = await start();
    const added = assignment('SUPER_ADMIN', SUPER_ROLE, '11');
    server.use(http.get(ROLES, () => rolePage()));
    const requests = capture('*/api/v1/admin/iam/accounts/:accountId/roles', () => {
      state.account = detail({ roleAssignments: [assignment(), added] });
      return HttpResponse.json(added, { status: 201 });
    });

    const dialog = await openDialog(user, '指派角色');
    await within(dialog).findByRole('option', { name: /SUPER_ADMIN/ });
    expect(within(dialog).queryByRole('option', { name: /BUYER/ })).not.toBeInTheDocument();
    expect(within(dialog).getByRole('option', { name: /OPS_ADMIN.*已指派/ })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '確認指派' }));
    expect(screen.getByText('請選擇角色。')).toBeInTheDocument();
    expect(requests).toHaveLength(0);

    await user.selectOptions(screen.getByRole('combobox', { name: '選擇角色' }), SUPER_ROLE);
    expect(dialog).toHaveTextContent('將授予 王小明 的最高權限。');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認指派' }));

    expect(await screen.findByRole('status')).toHaveTextContent('已指派角色。');
    expect(screen.getByRole('button', { name: '移除 SUPER_ADMIN' })).toBeInTheDocument();
    expect(requests[0]?.body).toEqual({
      roleId: SUPER_ROLE,
      scopeType: 'PLATFORM',
      scopeId: null,
      reason: '依工單申請處理',
    });
  });

  it('移除最後一個角色前提示，確認後清空', async () => {
    const { state, user } = await start({
      roleAssignments: [assignment('SUPER_ADMIN', SUPER_ROLE)],
    });
    const requests = capture(REVOKE, () => {
      state.account = detail({ roleAssignments: [] });
      return HttpResponse.json({
        assignmentId: assignment().assignmentId,
        accountId: 'acc-1',
      });
    });

    const dialog = await openDialog(user, '移除 SUPER_ADMIN');
    expect(dialog).toHaveTextContent('移除 王小明 的最後一個角色？');
    expect(dialog).toHaveTextContent('將無法使用後台功能');
    expect(dialog).toHaveTextContent('將移除 王小明 的最高權限。');
    expect(dialog).toHaveTextContent('請先確認另一位 SUPER_ADMIN 能實際登入');
    expect(requests).toHaveLength(0);

    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認移除' }));

    expect(await screen.findByText('這個帳號沒有任何角色。')).toBeInTheDocument();
  });

  it('指派已不存在時重新載入', async () => {
    const { state, user } = await start();
    capture(REVOKE, () => {
      state.account = detail({ roleAssignments: [] });
      return problem(404, 'NOT_FOUND');
    });

    await openDialog(user, '移除 OPS_ADMIN');
    await fillReason(user);
    await user.click(screen.getByRole('button', { name: '確認移除' }));

    expect(await screen.findByRole('status')).toHaveTextContent(
      '角色指派狀態已更新，已為你重新載入。',
    );
    expect(await screen.findByText('這個帳號沒有任何角色。')).toBeInTheDocument();
  });

  it('角色清單讀取失敗時可重試', async () => {
    const { user } = await start();
    server.use(http.get(ROLES, () => problem(500, 'INTERNAL_ERROR')));

    await openDialog(user, '指派角色');
    expect(await screen.findByText('無法載入角色清單。')).toBeInTheDocument();

    server.use(http.get(ROLES, () => rolePage()));
    await user.click(screen.getByRole('button', { name: '重試' }));

    expect(await screen.findByRole('option', { name: /SUPER_ADMIN/ })).toBeInTheDocument();
  });
});
