/**
 * 路由總表。`permissions` 全部具備才顯示；後端仍是唯一的權限判斷者。
 * 網址只放帳號 ID 等識別碼，不可放 Email（ADR-0013）。
 */
export const pages = {
  products: { path: '/products', title: '商品管理', nav: true, permissions: ['catalog:product:read'] },
  productCreate: {
    path: '/products/new',
    title: '建立商品',
    nav: false,
    permissions: ['catalog:product:read', 'catalog:product:write'],
  },
  productDetail: {
    path: '/products/:productId',
    title: '商品詳情',
    nav: false,
    permissions: ['catalog:product:read'],
  },
  categories: {
    path: '/categories',
    title: '分類管理',
    nav: true,
    permissions: ['catalog:category:write'],
  },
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

export const productPublishPermission = 'catalog:product:publish';
