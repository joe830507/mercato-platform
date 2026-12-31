import { AppShell, Button, Group, NavLink, Skeleton, Stack, Text } from '@mantine/core';
import { Link, Outlet, useLocation } from 'react-router';

import { useAuth } from '../auth/authContext';
import { useCurrentStaff, type CurrentStaff } from '../auth/currentStaff';
import { ApiErrorAlert } from '../shared/ApiErrorAlert';
import { ApiError, readErrorMessage } from '../shared/apiError';
import { ErrorPage } from '../shared/ErrorPage';
import { pages } from './pages';
import { UserMenu } from './UserMenu';

export function AppLayout() {
  const current = useCurrentStaff();
  const { pathname } = useLocation();

  return (
    <AppShell header={{ height: 56 }} navbar={{ width: 220, breakpoint: 0 }} padding="md">
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between">
          <Text fw={700} component={Link} to="/">
            mercato 後台
          </Text>
          {current.status === 'ready' && (
            <UserMenu
              name={current.staff.displayName ?? '（未設定姓名）'}
              canRevoke={current.can('iam:self:revoke_sessions')}
            />
          )}
        </Group>
      </AppShell.Header>
      <AppShell.Navbar p="xs" aria-label="主選單">
        {/* 讀取中只顯示骨架，不先顯示再收回選單。 */}
        {current.status === 'loading' && <Skeleton height={96} />}
        {current.status === 'ready' &&
          Object.values(pages)
            .filter((page) => page.nav && current.can(...page.permissions))
            .map((page) => (
              <NavLink
                key={page.path}
                component={Link}
                to={page.path}
                label={page.title}
                active={pathname === page.path || pathname.startsWith(`${page.path}/`)}
              />
            ))}
      </AppShell.Navbar>
      <AppShell.Main>
        {current.status === 'loading' && <Skeleton height={160} aria-label="載入中" />}
        {current.status === 'error' && <LoadFailure current={current} />}
        {current.status === 'ready' && <Outlet />}
      </AppShell.Main>
    </AppShell>
  );
}

function LoadFailure({ current }: { current: Extract<CurrentStaff, { status: 'error' }> }) {
  const { logout } = useAuth();
  const logoutButton = (
    <Button variant="default" onClick={() => void logout()}>
      登出
    </Button>
  );

  if (current.error instanceof ApiError && current.error.code === 'FORBIDDEN') {
    return <ErrorPage title="你的帳號尚未取得後台權限，請聯絡管理員。">{logoutButton}</ErrorPage>;
  }
  return (
    <Stack align="flex-start">
      <Text>無法載入你的權限。</Text>
      {current.error !== undefined && (
        <ApiErrorAlert error={current.error} message={readErrorMessage(current.error)} />
      )}
      <Group>
        <Button onClick={current.retry}>重試</Button>
        {logoutButton}
      </Group>
    </Stack>
  );
}
