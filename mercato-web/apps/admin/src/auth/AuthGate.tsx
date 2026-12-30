import { Button, Container, Group, Loader, Stack, Text } from '@mantine/core';
import { useEffect, useSyncExternalStore, type ReactNode } from 'react';

import { ErrorPage } from '../shared/ErrorPage';
import { AuthContext } from './authContext';
import type { AuthSession, SignedOutReason } from './session';

const signedOutMessages: Record<SignedOutReason, string> = {
  'signed-out': '已登出。',
  'signed-out-all': '已登出所有裝置，請重新登入。',
  'account-inactive': '這個帳號目前無法使用，請聯絡管理員。',
  'revoke-expired': '登入已逾時，其他裝置尚未登出。請登入後再試一次。',
};

/** 只有登入中才顯示後台內容；其他狀態顯示後台自己的整頁訊息。 */
export function AuthGate({ session, children }: { session: AuthSession; children: ReactNode }) {
  const state = useSyncExternalStore(session.subscribe, session.getState);

  useEffect(() => {
    void session.start();
  }, [session]);

  const loginButton = <Button onClick={() => void session.login()}>登入</Button>;

  switch (state.status) {
    case 'authenticated':
      return <AuthContext value={session}>{children}</AuthContext>;
    case 'starting':
      return <Progress label="登入中…" />;
    case 'redirecting':
      return <Progress label="前往登入頁…" />;
    case 'signing-out':
      return <Progress label="登出中…" />;
    case 'signed-out':
      return <Screen title={signedOutMessages[state.reason]}>{loginButton}</Screen>;
    case 'logout-incomplete':
      return (
        <Screen title="上次登出可能沒有完成。">
          <Group>
            <Button onClick={() => void session.retryLogout()}>再次登出</Button>
            <Button variant="default" onClick={() => void session.login()}>
              登入
            </Button>
          </Group>
        </Screen>
      );
    case 'login-failed':
      return <Screen title="登入沒有完成。">{loginButton}</Screen>;
    case 'unavailable':
      return (
        <Screen title="登入服務暫時無法使用，請稍後再試。">
          <Button onClick={() => void session.login()}>重試</Button>
        </Screen>
      );
  }
}

function Screen({ title, children }: { title: string; children: ReactNode }) {
  return (
    <Container size="sm" py="xl">
      <ErrorPage title={title}>{children}</ErrorPage>
    </Container>
  );
}

function Progress({ label }: { label: string }) {
  return (
    <Stack align="center" py="xl" role="status">
      <Loader />
      <Text>{label}</Text>
    </Stack>
  );
}
