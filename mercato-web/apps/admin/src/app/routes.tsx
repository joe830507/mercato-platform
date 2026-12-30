import type { RouteObject } from 'react-router';

import { AccountCreatePage } from '../features/accounts/AccountCreatePage';
import { AccountDetailPage } from '../features/accounts/AccountDetailPage';
import { AccountListPage } from '../features/accounts/AccountListPage';
import { AuditLogPage } from '../features/audit/AuditLogPage';
import { RoleCreatePage } from '../features/roles/RoleCreatePage';
import { RoleMatrixPage } from '../features/roles/RoleMatrixPage';
import { AppLayout } from './AppLayout';
import { HomePage } from './HomePage';
import { NotFoundPage } from './NotFoundPage';
import { pages } from './pages';
import { RequirePermission } from './RequirePermission';
import { RouteErrorPage } from './RouteErrorPage';

const elements = {
  accounts: <AccountListPage />,
  accountCreate: <AccountCreatePage />,
  accountDetail: <AccountDetailPage />,
  roles: <RoleMatrixPage />,
  roleCreate: <RoleCreatePage />,
  auditLogs: <AuditLogPage />,
};

export const routes: RouteObject[] = [
  {
    element: <AppLayout />,
    errorElement: <RouteErrorPage />,
    children: [
      { index: true, element: <HomePage /> },
      ...Object.entries(pages).map(([key, page]) => ({
        path: page.path,
        element: (
          <RequirePermission permissions={page.permissions}>
            {elements[key as keyof typeof pages]}
          </RequirePermission>
        ),
      })),
      { path: '*', element: <NotFoundPage /> },
    ],
  },
];
