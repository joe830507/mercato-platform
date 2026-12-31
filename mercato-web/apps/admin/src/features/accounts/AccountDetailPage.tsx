import { Alert, Anchor, Button, Group, List, Skeleton, Stack, Table, Text, Title } from '@mantine/core';
import { useState, type ReactNode } from 'react';
import { Link, useParams } from 'react-router';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ActionDialog } from './ActionDialog';
import { isAvailable, type AccountAction } from './actions';
import { isDenied, useAccountDetail, type AccountDetail } from './api';
import { keycloakSyncLabels, realmLabels, statusLabels } from './format';

export function AccountDetailPage() {
  const { accountId = '' } = useParams();
  const query = useAccountDetail(accountId);
  // 暫時性的重讀失敗保留畫面上的資料（之後的表單內容才不會跟著消失）。
  const account = isDenied(query.error) ? undefined : query.data;
  const listPath =
    account?.realmType === 'BUYER' ? `${pages.accounts.path}?realmType=BUYER` : pages.accounts.path;

  return (
    <Stack>
      <Anchor component={Link} to={listPath}>
        返回{pages.accounts.title}
      </Anchor>
      <Title order={2}>{pages.accountDetail.title}</Title>
      {query.isPending && (
        <Stack gap="xs" role="status" aria-label="載入中">
          <Skeleton height={32} />
          <Skeleton height={96} />
        </Stack>
      )}
      {query.isError && (
        <LoadErrorAlert
          title="無法載入帳號詳情。"
          notFoundMessage="找不到這個帳號。"
          error={query.error}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      )}
      {account && (
        // 換帳號時重置訊息與對話框。
        <AccountView
          key={account.accountId}
          account={account}
          reload={async () => {
            const result = await query.refetch();
            return result.isSuccess ? result.data : undefined;
          }}
        />
      )}
    </Stack>
  );
}

function AccountView({
  account,
  reload,
}: {
  account: AccountDetail;
  reload: () => Promise<AccountDetail | undefined>;
}) {
  const current = useCurrentStaff();
  const can = current.status === 'ready' ? current.can : () => false;
  const selfId = current.status === 'ready' ? current.staff.accountId : undefined;
  const [action, setAction] = useState<AccountAction>();
  const [notice, setNotice] = useState<string>();

  const available = (next: AccountAction) => isAvailable(next, account, can, selfId);
  function open(next: AccountAction) {
    setNotice(undefined);
    setAction(next);
  }
  const actionButton = (kind: Exclude<AccountAction['kind'], 'revoke'>, label: string) =>
    available({ kind }) && (
      <Button variant="default" onClick={() => open({ kind })}>
        {label}
      </Button>
    );

  const fields = [
    ['Email', account.email ?? '—'],
    ['身分', realmLabels[account.realmType] ?? account.realmType],
    ['狀態', statusLabels[account.status] ?? account.status],
    [
      'Keycloak 同步狀態',
      `${keycloakSyncLabels[account.keycloakSync] ?? '未知'}（${account.keycloakSync}）`,
    ],
  ] as const;

  return (
    <Stack>
      {notice && (
        <Alert color="green" role="status">
          {notice}
        </Alert>
      )}
      <Title order={3}>{account.displayName ?? '（未設定姓名）'}</Title>
      <Table variant="vertical" withTableBorder>
        <Table.Tbody>
          {fields.map(([label, value]) => (
            <Table.Tr key={label}>
              <Table.Th w={200}>{label}</Table.Th>
              <Table.Td>{value}</Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      {account.keycloakSync === 'DELAYED' && (
        <Text size="sm">帳號狀態已於後端即時生效，不需重複操作。</Text>
      )}
      {account.realmType === 'STAFF' && (
        <Stack gap="xs" align="flex-start">
          <Title order={4}>角色</Title>
          {account.accountId === selfId && can('iam:role:manage') && (
            <Text size="sm">你不能修改自己的角色。請由其他 SUPER_ADMIN 處理。</Text>
          )}
          {account.roleAssignments.length === 0 ? (
            <Text>這個帳號沒有任何角色。</Text>
          ) : (
            <List>
              {account.roleAssignments.map((assignment) => (
                <List.Item key={assignment.assignmentId}>
                  <Group gap="xs">
                    <Text>{assignment.roleCode}</Text>
                    <Text size="sm" c="dimmed">
                      授權範圍：
                      {assignment.scopeType === 'PLATFORM'
                        ? '全平台（PLATFORM）'
                        : `${assignment.scopeType} ${assignment.scopeId ?? ''}`}
                    </Text>
                    {available({ kind: 'revoke', assignment }) && (
                      <Button
                        variant="default"
                        size="compact-sm"
                        aria-label={`移除 ${assignment.roleCode}`}
                        onClick={() => open({ kind: 'revoke', assignment })}
                      >
                        移除
                      </Button>
                    )}
                  </Group>
                </List.Item>
              ))}
            </List>
          )}
          {actionButton('assign', '指派角色')}
        </Stack>
      )}
      {available({ kind: 'setup' }) && (
        <ActionSection title="首次設定" description="對方未收到或連結失效時，可重新寄發設定信。">
          {actionButton('setup', '重寄設定信')}
        </ActionSection>
      )}
      {(['disable', 'enable', 'suspend', 'unsuspend'] as const).some((kind) =>
        available({ kind }),
      ) && (
        <ActionSection title="帳號狀態">
          {actionButton('disable', '停用帳號')}
          {actionButton('enable', '重新啟用帳號')}
          {actionButton('suspend', '停權帳號')}
          {actionButton('unsuspend', '解除停權')}
        </ActionSection>
      )}
      {available({ kind: 'unlock' }) && (
        <ActionSection title="登入鎖定" description="連續輸入錯誤被暫時鎖定時，可以提前解除。">
          {actionButton('unlock', '解除登入鎖定')}
        </ActionSection>
      )}
      {action && (
        <ActionDialog
          action={action}
          account={account}
          can={can}
          selfId={selfId}
          reload={reload}
          onClose={() => setAction(undefined)}
          onDone={(message) => {
            setAction(undefined);
            setNotice(message);
          }}
        />
      )}
    </Stack>
  );
}

function ActionSection({
  title,
  description,
  children,
}: {
  title: string;
  description?: string;
  children: ReactNode;
}) {
  return (
    <Stack gap="xs" align="flex-start">
      <Title order={4}>{title}</Title>
      {description && <Text size="sm">{description}</Text>}
      {children}
    </Stack>
  );
}
