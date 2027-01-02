import { onlineManager } from '@tanstack/react-query';
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it, vi } from 'vitest';

import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import type { Permission, Role } from './api';

const ROLES = '*/api/v1/admin/iam/roles';
const PERMISSIONS = '*/api/v1/admin/iam/permissions';
const REPLACE = '*/api/v1/admin/iam/roles/:roleId/permissions';

const permissions: Permission[] = [
  { permissionCode: 'order:read', description: '檢視訂單', reserved: false },
  { permissionCode: 'order:ship', description: '訂單出貨', reserved: false },
  { permissionCode: 'payment:own:read', description: '查詢自己的付款', reserved: false },
  { permissionCode: 'payment:refund:manual_settle', description: '人工結案退款', reserved: true },
  { permissionCode: 'iam:role:manage', description: '管理角色', reserved: true },
];

function role(overrides: Partial<Role> = {}): Role {
  return {
    roleId: 'role-ops',
    roleCode: 'OPS_ADMIN',
    displayName: '平台營運',
    realmType: 'STAFF',
    scopeType: 'PLATFORM',
    system: false,
    permissionCodes: ['order:read'],
    version: 3,
    ...overrides,
  };
}

const superAdmin = role({
  roleId: 'role-super',
  roleCode: 'SUPER_ADMIN',
  displayName: '超級管理員',
  system: true,
  permissionCodes: ['order:read', 'order:ship', 'iam:role:manage', 'payment:refund:manual_settle'],
});
const clerk = role({ roleId: 'role-clerk', roleCode: 'CLERK', displayName: '出貨人員' });

function page<T>(items: T[], nextCursor: string | null = null) {
  return HttpResponse.json({ items, nextCursor, hasMore: nextCursor !== null });
}

function problem(status: number, code: string, details: object = {}) {
  return HttpResponse.json(
    { title: 'error', status, code, detail: '不應顯示的 detail', correlationId: 'req_t', details },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

/** 兩個清單端點；`state.roles` 可在測試中途改掉。 */
function serve(initial: Role[] = [superAdmin, role(), clerk]) {
  const state = { roles: initial, reads: 0 };
  server.use(
    http.get(ROLES, () => {
      state.reads += 1;
      return page(state.roles);
    }),
    http.get(PERMISSIONS, () => page(permissions)),
  );
  return state;
}

/** 記錄寫入的本文。 */
function captureWrite(
  method: 'put' | 'post',
  url: string,
  respond: (body: Record<string, unknown>) => Response | Promise<Response>,
) {
  const bodies: Record<string, unknown>[] = [];
  server.use(
    http[method](url, async ({ request }) => {
      const body = (await request.json()) as Record<string, unknown>;
      bodies.push(body);
      return respond(body);
    }),
  );
  return bodies;
}

function open(path = '/roles', staff = fakeStaff()) {
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={staff}>{children}</FakeCurrentStaffProvider>
  ));
  return userEvent.setup();
}

const box = (name: string) => screen.getByRole('checkbox', { name });
const saveButton = () => screen.getByRole('button', { name: '儲存權限變更' });
const reasonInput = () => screen.getByRole('textbox', { name: '變更原因' });

async function editAndSave(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:ship' }));
  await user.type(reasonInput(), '出貨需要權限');
  await user.click(saveButton());
}

function reconnect() {
  act(() => {
    onlineManager.setOnline(false);
    onlineManager.setOnline(true);
  });
}

/** 讓寫入的 30 秒上限改由測試觸發。 */
function controlTimeout() {
  const controller = new AbortController();
  const timeout = vi.spyOn(AbortSignal, 'timeout').mockReturnValue(controller.signal);
  return {
    timeout,
    expire: () => act(() => controller.abort(new DOMException('timeout', 'TimeoutError'))),
  };
}

const never = () => new Promise<Response>(() => {});

describe('角色權限矩陣', () => {
  it('儲存超過 30 秒視為無法確認：重新載入、保留原因、不重送', async () => {
    const state = serve();
    const bodies = captureWrite('put', REPLACE, never);
    const { timeout, expire } = controlTimeout();
    const user = open();
    await editAndSave(user);
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(timeout).toHaveBeenCalledWith(30_000);
    const reads = state.reads;

    expire();

    expect(await screen.findByText('連線中斷，無法確認是否完成。')).toBeInTheDocument();
    await waitFor(() => expect(state.reads).toBeGreaterThan(reads));
    expect(reasonInput()).toHaveValue('出貨需要權限');
    expect(box('OPS_ADMIN order:ship')).toBeChecked();
    expect(bodies).toHaveLength(1);
  });

  it('讀完所有分頁；保留權限與系統角色不可勾選', async () => {
    server.use(
      http.get(ROLES, ({ request }) =>
        new URL(request.url).searchParams.get('cursor') === 'next'
          ? page([role()])
          : page([superAdmin], 'next'),
      ),
      http.get(PERMISSIONS, () => page(permissions)),
    );
    const user = open();

    expect(await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:read' })).toBeChecked();
    expect(box('OPS_ADMIN order:ship')).toBeEnabled();
    expect(box('OPS_ADMIN iam:role:manage')).toBeDisabled();
    expect(box('OPS_ADMIN payment:own:read')).toBeDisabled();
    expect(box('OPS_ADMIN payment:refund:manual_settle')).toBeDisabled();
    expect(box('SUPER_ADMIN order:read')).toBeDisabled();

    await user.selectOptions(screen.getByRole('combobox', { name: '編輯角色' }), 'role-super');
    expect(box('SUPER_ADMIN order:ship')).toBeDisabled();
    expect(screen.queryByRole('button', { name: '儲存權限變更' })).not.toBeInTheDocument();
  });

  it.each([
    ['自己持有的角色', fakeStaff({ roles: ['OPS_ADMIN'] }), '你具有 OPS_ADMIN 角色'],
    ['沒有管理權限', fakeStaff({ permissions: ['iam:role:read'] }), '你沒有權限修改角色權限。'],
  ])('%s時唯讀', async (_, staff, text) => {
    serve();
    open('/roles?role=role-ops', staff);

    expect(await screen.findByText(text, { exact: false })).toBeInTheDocument();
    expect(box('OPS_ADMIN order:ship')).toBeDisabled();
    expect(screen.queryByRole('button', { name: '儲存權限變更' })).not.toBeInTheDocument();
  });

  it('沒有異動不送出；儲存帶 expectedVersion 與去除空白的原因', async () => {
    const state = serve();
    const bodies = captureWrite('put', REPLACE, (body) => {
      const saved = role({ permissionCodes: body.permissionCodes as string[], version: 4 });
      state.roles = [superAdmin, saved, clerk];
      return HttpResponse.json(saved);
    });
    const user = open();
    await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:ship' });

    await user.click(saveButton());
    expect(screen.getByText('權限沒有變更。')).toBeInTheDocument();

    await user.click(box('OPS_ADMIN order:ship'));
    await user.click(saveButton());
    expect(await screen.findByText('請填寫原因。')).toBeInTheDocument();
    expect(bodies).toHaveLength(0);

    await user.type(reasonInput(), '  出貨需要權限  ');
    await user.click(saveButton());
    expect(await screen.findByText('OPS_ADMIN 的權限已更新。')).toBeInTheDocument();
    expect(bodies).toEqual([
      {
        permissionCodes: ['order:read', 'order:ship'],
        expectedVersion: 3,
        reason: '出貨需要權限',
      },
    ]);
    expect(box('OPS_ADMIN order:ship')).toBeChecked();
    expect(reasonInput()).toHaveValue('');
  });

  it('版本衝突：重新載入、保留原因、列出原本的變更，不自動重送', async () => {
    const state = serve();
    const bodies = captureWrite('put', REPLACE, () => {
      state.roles = [superAdmin, role({ permissionCodes: [], version: 4 }), clerk];
      return problem(409, 'VERSION_CONFLICT');
    });
    const user = open();
    await editAndSave(user);

    expect(await screen.findByText('這個角色的內容已經更新')).toBeInTheDocument();
    expect(screen.getByText('這個角色剛被其他人更新。請確認最新內容後再儲存。')).toBeInTheDocument();
    expect(screen.getByText('+ order:ship')).toBeInTheDocument();
    expect(screen.getByText('目前的設定：（沒有權限）')).toBeInTheDocument();
    expect(box('OPS_ADMIN order:ship')).not.toBeChecked();
    expect(reasonInput()).toHaveValue('出貨需要權限');
    expect(bodies).toHaveLength(1);

    // 重新勾選後以新版本送出。
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(box('OPS_ADMIN order:ship'));
    await user.click(saveButton());
    await waitFor(() => expect(bodies).toHaveLength(2));
    expect(bodies[1]).toMatchObject({ expectedVersion: 4, permissionCodes: ['order:ship'] });
  });

  it.each([
    [403, 'SELF_ROLE_CHANGE_FORBIDDEN', '你不能修改自己所屬角色的權限。'],
    [409, 'SYSTEM_ROLE_IMMUTABLE', '系統角色的權限不能修改。'],
    [409, 'RESERVED_PERMISSION', '保留權限只能屬於 SUPER_ADMIN。'],
    [500, 'INTERNAL_ERROR', '系統發生錯誤，變更未完成。請稍後再試。'],
  ])('%i %s 顯示對應訊息且只送一次', async (status, code, message) => {
    serve();
    const bodies = captureWrite('put', REPLACE, () => problem(status, code));
    const user = open();
    await editAndSave(user);

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.getByText('錯誤編號：req_t')).toBeInTheDocument();
    expect(screen.queryByText('不應顯示的 detail')).not.toBeInTheDocument();
    expect(bodies).toHaveLength(1);
  });

  it('送出中停用按鈕；斷線保留勾選與原因', async () => {
    serve();
    let drop = () => {};
    const held = new Promise<void>((resolve) => {
      drop = resolve;
    });
    const bodies = captureWrite('put', REPLACE, async () => {
      await held;
      return HttpResponse.error();
    });
    const user = open();
    await editAndSave(user);

    expect(await screen.findByRole('button', { name: '儲存中…' })).toBeDisabled();
    expect(screen.getByRole('button', { name: '還原' })).toBeDisabled();
    expect(box('OPS_ADMIN order:ship')).toBeDisabled();

    drop();
    expect(await screen.findByText('連線中斷，無法確認是否完成。')).toBeInTheDocument();
    expect(box('OPS_ADMIN order:ship')).toBeChecked();
    expect(reasonInput()).toHaveValue('出貨需要權限');
    expect(bodies).toHaveLength(1);
  });

  it.each([429, 503])('背景重讀 %i 時保留勾選與原因', async (status) => {
    serve();
    const user = open();
    await user.click(await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:ship' }));
    await user.type(reasonInput(), '出貨需要權限');

    server.use(
      http.get(ROLES, () =>
        problem(status, status === 429 ? 'RATE_LIMITED' : 'SERVICE_UNAVAILABLE'),
      ),
    );
    reconnect();

    expect(await screen.findByText('無法載入角色清單。')).toBeInTheDocument();
    expect(box('OPS_ADMIN order:ship')).toBeChecked();
    expect(reasonInput()).toHaveValue('出貨需要權限');
  });

  it('重讀到別人改過的版本時，不把舊的勾選套上去', async () => {
    const state = serve();
    const user = open();
    await user.click(await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:ship' }));

    state.roles = [superAdmin, role({ permissionCodes: [], version: 4 }), clerk];
    reconnect();

    expect(await screen.findByText('這個角色的內容已經更新')).toBeInTheDocument();
    expect(box('OPS_ADMIN order:ship')).not.toBeChecked();
  });

  it('有未儲存的變更時，切換角色前先詢問', async () => {
    serve();
    const user = open();
    await user.click(await screen.findByRole('checkbox', { name: 'OPS_ADMIN order:ship' }));
    const select = screen.getByRole('combobox', { name: '編輯角色' });

    await user.selectOptions(select, 'role-clerk');
    await user.click(await screen.findByRole('button', { name: '繼續編輯' }));
    expect(box('OPS_ADMIN order:ship')).toBeChecked();

    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    await user.selectOptions(select, 'role-clerk');
    await user.click(await screen.findByRole('button', { name: '放棄變更' }));
    expect(await screen.findByRole('checkbox', { name: 'CLERK order:ship' })).not.toBeChecked();
  });
});

describe('新增角色', () => {
  async function fill(user: ReturnType<typeof userEvent.setup>) {
    await user.click(await screen.findByRole('checkbox', { name: 'order:ship' }));
    await user.type(screen.getByRole('textbox', { name: '角色代碼' }), 'PACKER');
    await user.type(screen.getByRole('textbox', { name: '角色名稱' }), ' 包裝人員 ');
    await user.type(screen.getByRole('textbox', { name: '原因' }), '新增包裝角色');
  }
  const submit = () => screen.getByRole('button', { name: '建立角色' });

  it('前端檢查必填與禁用名稱；保留權限不可勾選', async () => {
    serve();
    const user = open('/roles/new');
    await screen.findByRole('checkbox', { name: 'order:ship' });
    expect(box('iam:role:manage')).toBeDisabled();
    expect(box('payment:own:read')).toBeDisabled();
    expect(box('payment:refund:manual_settle')).toBeDisabled();

    await user.click(submit());
    expect(await screen.findByText('請至少選一個權限點。')).toBeInTheDocument();
    expect(screen.getByText('請填寫原因。')).toBeInTheDocument();
    expect(screen.getAllByText('請填寫這個欄位。')).toHaveLength(2);

    await user.type(screen.getByRole('textbox', { name: '角色代碼' }), 'ADMIN');
    expect(
      await screen.findByText('角色代碼格式不符，或是不可使用的名稱。'),
    ).toBeInTheDocument();
  });

  it('建立後回矩陣並選中新角色', async () => {
    const state = serve();
    const bodies = captureWrite('post', ROLES, () => {
      const created = role({
        roleId: 'role-new',
        roleCode: 'PACKER',
        displayName: '包裝人員',
        permissionCodes: ['order:ship'],
        version: 1,
      });
      state.roles = [...state.roles, created];
      return HttpResponse.json(created, { status: 201 });
    });
    const user = open('/roles/new');
    await fill(user);
    await user.click(submit());

    expect(await screen.findByText('角色已建立。')).toBeInTheDocument();
    expect(await screen.findByRole('checkbox', { name: 'PACKER order:ship' })).toBeChecked();
    // 開始編輯後收掉建立成功的訊息。
    await user.click(box('PACKER order:read'));
    expect(screen.queryByText('角色已建立。')).not.toBeInTheDocument();
    expect(bodies).toEqual([
      {
        roleCode: 'PACKER',
        displayName: '包裝人員',
        permissionCodes: ['order:ship'],
        reason: '新增包裝角色',
      },
    ]);
  });

  it.each([
    [409, 'ROLE_CODE_EXISTS', {}, '這個角色代碼已被使用。'],
    [409, 'RESERVED_PERMISSION', {}, '保留權限只能屬於 SUPER_ADMIN。'],
    [400, 'INVALID_REQUEST', { errors: [{ field: 'displayName' }] }, '角色名稱格式不符。'],
  ])('%i %s 保留表單並顯示訊息', async (status, code, details, message) => {
    serve();
    const bodies = captureWrite('post', ROLES, () => problem(status, code, details));
    const user = open('/roles/new');
    await fill(user);
    await user.click(submit());

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.getByRole('textbox', { name: '角色代碼' })).toHaveValue('PACKER');
    expect(box('order:ship')).toBeChecked();
    expect(bodies).toHaveLength(1);
  });

  it('建立超過 30 秒視為無法確認：重新載入、保留表單、不重送', async () => {
    let reads = 0;
    server.use(
      http.get(PERMISSIONS, () => {
        reads += 1;
        return page(permissions);
      }),
    );
    const bodies = captureWrite('post', ROLES, never);
    const { timeout, expire } = controlTimeout();
    const user = open('/roles/new');
    await fill(user);
    await user.click(submit());
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(timeout).toHaveBeenCalledWith(30_000);
    expect(reads).toBe(1);

    expire();

    expect(
      await screen.findByText('連線中斷，無法確認角色是否已建立。請先回角色清單查看。'),
    ).toBeInTheDocument();
    await waitFor(() => expect(reads).toBe(2));
    expect(screen.getByRole('textbox', { name: '原因' })).toHaveValue('新增包裝角色');
    expect(box('order:ship')).toBeChecked();
    expect(bodies).toHaveLength(1);
  });

  it('斷線時說明無法確認是否建立，不自動重送', async () => {
    serve();
    const bodies = captureWrite('post', ROLES, () => HttpResponse.error());
    const user = open('/roles/new');
    await fill(user);
    await user.click(submit());

    expect(
      await screen.findByText('連線中斷，無法確認角色是否已建立。請先回角色清單查看。'),
    ).toBeInTheDocument();
    reconnect();
    expect(bodies).toHaveLength(1);
  });

  it('權限清單重讀失敗時保留填到一半的表單', async () => {
    serve();
    const user = open('/roles/new');
    await fill(user);

    server.use(http.get(PERMISSIONS, () => problem(503, 'SERVICE_UNAVAILABLE')));
    reconnect();

    const alert = (await screen.findByText('無法載入權限清單。')).closest('[role="alert"]');
    expect(within(alert as HTMLElement).getByRole('button', { name: '重試' })).toBeEnabled();
    expect(box('order:ship')).toBeChecked();
    expect(screen.getByRole('textbox', { name: '角色代碼' })).toHaveValue('PACKER');
  });

  it('沒有權限清單時不可送出', async () => {
    server.use(http.get(PERMISSIONS, () => page([])));
    open('/roles/new');

    expect(await screen.findByText('無法載入權限清單。')).toBeInTheDocument();
    expect(submit()).toBeDisabled();
  });
});
