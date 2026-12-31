/** 帳號頁測試共用的資料與開頁方式。 */
import type { Me } from '@mercato/api-client';
import { HttpResponse } from 'msw';

import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import type { AccountDetail, AccountSummary } from './api';

export const LIST = '*/api/v1/admin/iam/accounts';
export const DETAIL = '*/api/v1/admin/iam/accounts/:accountId';
export const ROLES = '*/api/v1/admin/iam/roles';
export const CREATE = '*/api/v1/admin/iam/staff-accounts';

export const OPS_ROLE = '019403f0-8a1c-7b2e-9c44-000000000002';
export const SUPER_ROLE = '019403f0-8a1c-7b2e-9c44-000000000001';

export function summary(overrides: Partial<AccountSummary> = {}): AccountSummary {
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

export function assignment(roleCode = 'OPS_ADMIN', roleId = OPS_ROLE, suffix = '10') {
  return {
    assignmentId: `019403f0-8a1c-7b2e-9c44-0000000000${suffix}`,
    roleId,
    roleCode,
    scopeType: 'PLATFORM' as const,
    scopeId: null,
    createdAt: '2026-12-29T03:00:00Z',
  };
}

export function detail(overrides: Partial<AccountDetail> = {}): AccountDetail {
  return {
    ...summary(),
    roleAssignments: [assignment()],
    version: 1,
    keycloakSync: 'SYNCED',
    ...overrides,
  };
}

export function rolePage() {
  const role = (roleId: string, roleCode: string, displayName: string) => ({
    roleId,
    roleCode,
    displayName,
    realmType: 'STAFF',
    scopeType: 'PLATFORM',
    system: false,
    permissionCodes: [],
    version: 1,
  });
  return HttpResponse.json({
    items: [
      role(SUPER_ROLE, 'SUPER_ADMIN', '最高管理員'),
      role(OPS_ROLE, 'OPS_ADMIN', '平台營運'),
      { ...role('buyer-role', 'BUYER', '買家'), realmType: 'BUYER' },
    ],
    nextCursor: null,
    hasMore: false,
  });
}

export function page(items: AccountSummary[], nextCursor: string | null = null) {
  return HttpResponse.json({ items, nextCursor, hasMore: nextCursor !== null });
}

export function problem(status: number, code: string, details: object = {}) {
  return HttpResponse.json(
    {
      type: 'about:blank',
      title: 'error',
      status,
      detail: '不應顯示的 detail',
      code,
      correlationId: 'req_test',
      details,
    },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

export function open(path: string, staff: Partial<Me> = {}) {
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ accountId: 'acc-self', ...staff })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
}
