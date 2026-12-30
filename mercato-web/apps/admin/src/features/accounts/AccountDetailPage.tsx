import { Anchor, Group, List, Skeleton, Stack, Table, Text, Title } from '@mantine/core';
import { Link, useParams } from 'react-router';

import { pages } from '../../app/pages';
import { isDenied, useAccountDetail, type AccountApiError, type AccountDetail } from './api';
import { keycloakSyncLabels, realmLabels, statusLabels } from './format';
import { LoadError } from './LoadError';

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
        <LoadError
          title="無法載入帳號詳情。"
          notFoundMessage="找不到這個帳號。"
          error={query.error as AccountApiError}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      )}
      {account && <AccountView account={account} />}
    </Stack>
  );
}

function AccountView({ account }: { account: AccountDetail }) {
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
        <Stack gap="xs">
          <Title order={4}>角色</Title>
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
                  </Group>
                </List.Item>
              ))}
            </List>
          )}
        </Stack>
      )}
    </Stack>
  );
}
