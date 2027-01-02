import type { Me } from '@mercato/api-client';

/** 預設給齊後台畫面用到的權限，可用參數覆寫。 */
export function fakeStaff(overrides: Partial<Me> = {}): Me {
  return {
    accountId: '00000000-0000-4000-8000-000000000001',
    displayName: '測試管理員',
    realm: 'mercato-staff',
    roles: ['SUPER_ADMIN'],
    permissions: [
      'iam:self:read',
      'iam:self:revoke_sessions',
      'iam:account:read',
      'iam:account:create',
      'iam:account:disable',
      'iam:account:suspend',
      'iam:account:unlock',
      'iam:role:read',
      'iam:role:manage',
      'audit:log:read',
      'payment:refund:manual_settle',
    ],
    ...overrides,
  };
}
