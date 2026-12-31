/**
 * 路由總表。`permissions` 全部具備才顯示；後端仍是唯一的權限判斷者。
 * 網址只放帳號 ID 等識別碼，不可放 Email（ADR-0013）。
 */
export const pages = {
  accounts: { path: '/accounts', title: '帳號管理', nav: true, permissions: ['iam:account:read'] },
  accountCreate: {
    path: '/accounts/new',
    title: '建立內部帳號',
    nav: false,
    permissions: ['iam:account:create', 'iam:role:read', 'iam:role:manage'],
  },
  accountDetail: {
    path: '/accounts/:accountId',
    title: '帳號詳情',
    nav: false,
    permissions: ['iam:account:read'],
  },
  roles: { path: '/roles', title: '角色權限', nav: true, permissions: ['iam:role:read'] },
  roleCreate: {
    path: '/roles/new',
    title: '新增角色',
    nav: false,
    permissions: ['iam:role:read', 'iam:role:manage'],
  },
  auditLogs: { path: '/audit-logs', title: '審計紀錄', nav: true, permissions: ['audit:log:read'] },
} satisfies Record<
  string,
  { path: string; title: string; nav: boolean; permissions: string[] }
>;
