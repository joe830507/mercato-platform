import { Anchor, Button, Group, Skeleton, Stack, Table, Tabs, Text, Title } from '@mantine/core';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { Link, useSearchParams } from 'react-router';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { AccountSearchForm, type SearchValues } from './AccountSearchForm';
import {
  accountListKey,
  AccountError,
  isDenied,
  useAccountList,
  type AccountFilter,
  type AccountSummary,
  type RealmType,
} from './api';
import { maskEmail, realmLabels, statusLabels } from './format';
import { clearSearchEmail, peekSearchEmail } from './searchHandoff';

export function AccountListPage() {
  // 網址只放分頁（`realmType`），從詳情返回時可回到同一分頁。
  const [searchParams, setSearchParams] = useSearchParams();
  const realmType: RealmType = searchParams.get('realmType') === 'BUYER' ? 'BUYER' : 'STAFF';

  const current = useCurrentStaff();
  const canCreate =
    current.status === 'ready' && current.can(...pages.accountCreate.permissions);

  return (
    <Stack>
      <Group justify="space-between">
        <Title order={2}>{pages.accounts.title}</Title>
        {realmType === 'STAFF' && canCreate && (
          <Button component={Link} to={pages.accountCreate.path}>
            {pages.accountCreate.title}
          </Button>
        )}
      </Group>
      <Tabs
        value={realmType}
        onChange={(value) => value && setSearchParams({ realmType: value })}
      >
        <Tabs.List>
          <Tabs.Tab value="STAFF">{realmLabels.STAFF}</Tabs.Tab>
          <Tabs.Tab value="BUYER">{realmLabels.BUYER}</Tabs.Tab>
        </Tabs.List>
      </Tabs>
      {/* 切換分頁時清掉搜尋條件：兩邊的狀態選項不同。 */}
      <AccountList key={realmType} realmType={realmType} />
    </Stack>
  );
}

function AccountList({ realmType }: { realmType: RealmType }) {
  const queryClient = useQueryClient();
  // 從「建立內部帳號」帶來的 Email，只用一次。
  const [search, setSearch] = useState<SearchValues>(() => ({
    email: realmType === 'STAFF' ? peekSearchEmail() : undefined,
  }));
  useEffect(clearSearchEmail, []);
  const [formVersion, setFormVersion] = useState(0);
  const filter: AccountFilter = { realmType, ...search };
  const query = useAccountList(filter);

  const error = query.error;
  const denied = isDenied(error);
  // 下一頁的錯誤顯示在表格下方，其他錯誤顯示在上方。
  const listError = query.isFetchNextPageError && !denied ? null : error;
  const accounts = query.data?.pages.flatMap((page) => page.items) ?? [];
  const filtered = Boolean(search.email || search.status);

  function runSearch(values: SearchValues) {
    // 條件相同時也要從第一頁重新讀取。
    void queryClient.resetQueries({
      queryKey: accountListKey({ realmType, ...values }),
      exact: true,
    });
    setSearch(values);
  }

  function clearSearch() {
    setFormVersion((version) => version + 1);
    runSearch({});
  }

  return (
    <Stack>
      <AccountSearchForm
        key={formVersion}
        realmType={realmType}
        initialEmail={search.email}
        loading={query.isFetching && !query.isFetchingNextPage}
        serverEmailError={
          listError instanceof AccountError &&
          listError.fieldErrors.some((item) => item.field === 'email')
            ? 'Email 格式或長度不符。'
            : undefined
        }
        onSearch={runSearch}
      />
      {query.isPending && (
        <Stack gap="xs" role="status" aria-label="載入中">
          {[0, 1, 2, 3].map((row) => (
            <Skeleton key={row} height={28} />
          ))}
        </Stack>
      )}
      {listError && (
        <LoadErrorAlert
          title="無法載入帳號清單。"
          error={listError}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      )}
      {!denied && query.data && accounts.length === 0 && (
        <Group>
          {filtered ? (
            <>
              <Text>找不到符合條件的帳號。</Text>
              <Button variant="default" onClick={clearSearch}>
                清除條件
              </Button>
            </>
          ) : (
            <Text>目前沒有{realmLabels[realmType]}帳號。</Text>
          )}
        </Group>
      )}
      {!denied && accounts.length > 0 && <AccountTable accounts={accounts} />}
      {!denied && query.isFetchNextPageError && error && (
        <LoadErrorAlert
          title="無法載入更多帳號。"
          error={error}
          retrying={query.isFetching}
          onRetry={() => void query.fetchNextPage()}
        />
      )}
      {!denied && query.hasNextPage && (
        <Group justify="center">
          <Button
            variant="default"
            disabled={query.isFetching}
            onClick={() => void query.fetchNextPage()}
          >
            {query.isFetchingNextPage ? '處理中…' : '載入更多'}
          </Button>
        </Group>
      )}
    </Stack>
  );
}

function AccountTable({
  accounts,
}: {
  accounts: AccountSummary[];
}) {
  const current = useCurrentStaff();
  const selfId = current.status === 'ready' ? current.staff.accountId : undefined;

  return (
    <Table>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>姓名</Table.Th>
          <Table.Th>Email</Table.Th>
          <Table.Th>狀態</Table.Th>
          <Table.Th>操作</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {accounts.map((account) => (
          <Table.Tr key={account.accountId}>
            <Table.Td>
              {account.displayName ?? '—'}
              {account.accountId === selfId && '（你）'}
            </Table.Td>
            <Table.Td>{maskEmail(account.email)}</Table.Td>
            <Table.Td>{statusLabels[account.status] ?? account.status}</Table.Td>
            <Table.Td>
              <Anchor
                component={Link}
                to={`/accounts/${encodeURIComponent(account.accountId)}`}
                aria-label={`檢視 ${account.displayName ?? account.accountId}`}
              >
                檢視
              </Anchor>
            </Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  );
}
