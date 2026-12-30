import type { ApiClient, components } from '@mercato/api-client';

import { write, type AccountDetail, type RoleAssignment } from './api';

export type AccountAction =
  | { kind: 'setup' | 'disable' | 'enable' | 'suspend' | 'unsuspend' | 'unlock' | 'assign' }
  | { kind: 'revoke'; assignment: RoleAssignment };

export type ActionResult =
  | { type: 'account'; account: components['schemas']['AccountDetailWithWarnings'] }
  | { type: 'assigned'; assignment: RoleAssignment }
  | { type: 'revoked'; response: components['schemas']['RevokeRoleResponse'] }
  | { type: 'accepted' };

export type Can = (...permissions: string[]) => boolean;

/** 依帳號狀態與權限點判斷操作是否可用；後端仍是唯一的權限判斷者。 */
export function isAvailable(
  action: AccountAction,
  account: AccountDetail,
  can: Can,
  selfId: string | undefined,
): boolean {
  const staff = account.realmType === 'STAFF';
  const active = account.status === 'ACTIVE';
  const self = account.accountId === selfId;
  switch (action.kind) {
    case 'setup':
      return staff && active && can('iam:account:create');
    case 'disable':
      // 自己的帳號不提供停用，避免誤操作（UI Spec Q-12）。
      return staff && active && !self && can('iam:account:disable');
    case 'enable':
      return staff && account.status === 'DISABLED' && can('iam:account:disable');
    case 'suspend':
      return !staff && active && can('iam:account:suspend');
    case 'unsuspend':
      return !staff && account.status === 'SUSPENDED' && can('iam:account:suspend');
    case 'unlock':
      return active && can('iam:account:unlock');
    case 'assign':
      // 選項來自角色清單，因此另需 `iam:role:read`。
      return staff && !self && can('iam:role:manage', 'iam:role:read');
    case 'revoke':
      return (
        staff &&
        !self &&
        can('iam:role:manage') &&
        account.roleAssignments.some((a) => a.assignmentId === action.assignment.assignmentId)
      );
  }
}

export async function performAction(
  api: ApiClient,
  accountId: string,
  action: AccountAction,
  { reason, roleId }: { reason: string; roleId: string },
): Promise<ActionResult> {
  const params = { path: { accountId } };
  const body = { reason };

  /** `202` 沒有回應內容。 */
  async function accepted(
    path:
      | '/api/v1/admin/iam/accounts/{accountId}/setup-email'
      | '/api/v1/admin/iam/accounts/{accountId}/unlock',
  ): Promise<ActionResult> {
    await write([202], (signal) => api.POST(path, { params, body, signal, parseAs: 'text' }));
    return { type: 'accepted' };
  }

  async function changeStatus(
    path:
      | '/api/v1/admin/iam/accounts/{accountId}/disable'
      | '/api/v1/admin/iam/accounts/{accountId}/enable'
      | '/api/v1/admin/iam/accounts/{accountId}/suspend'
      | '/api/v1/admin/iam/accounts/{accountId}/unsuspend',
  ): Promise<ActionResult> {
    const account = await write([200], (signal) => api.POST(path, { params, body, signal }));
    return { type: 'account', account };
  }

  switch (action.kind) {
    case 'setup':
      return accepted('/api/v1/admin/iam/accounts/{accountId}/setup-email');
    case 'unlock':
      return accepted('/api/v1/admin/iam/accounts/{accountId}/unlock');
    case 'disable':
    case 'enable':
    case 'suspend':
    case 'unsuspend':
      return changeStatus(`/api/v1/admin/iam/accounts/{accountId}/${action.kind}`);
    case 'assign': {
      // 已經有這個角色時回 `200` 與既有指派，同樣算成功。
      const assignment = await write([200, 201], (signal) =>
        api.POST('/api/v1/admin/iam/accounts/{accountId}/roles', {
          params,
          body: { roleId, scopeType: 'PLATFORM', scopeId: null, reason },
          signal,
        }),
      );
      return { type: 'assigned', assignment };
    }
    case 'revoke': {
      const response = await write([200], (signal) =>
        api.POST('/api/v1/admin/iam/accounts/{accountId}/roles/{assignmentId}/revoke', {
          params: { path: { accountId, assignmentId: action.assignment.assignmentId } },
          body,
          signal,
        }),
      );
      return { type: 'revoked', response };
    }
  }
}
