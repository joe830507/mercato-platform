import { Alert, AppShell, Button, Group, NavLink, Skeleton, Stack, Text } from '@mantine/core';
import { Link, Outlet, useLocation } from 'react-router';

import { useCurrentStaff } from '../auth/currentStaff';
import { pages } from './pages';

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
            <Text size="sm">{current.staff.displayName ?? '（未設定姓名）'}</Text>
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
        {current.status === 'error' && (
          <Alert color="red">
            <Stack align="flex-start">
              <Text>無法載入你的權限。</Text>
              <Button onClick={current.retry}>重試</Button>
            </Stack>
          </Alert>
        )}
        {current.status === 'ready' && <Outlet />}
      </AppShell.Main>
    </AppShell>
  );
}
