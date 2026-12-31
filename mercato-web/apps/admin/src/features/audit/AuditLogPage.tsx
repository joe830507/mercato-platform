import { Button, Group, Skeleton, Stack, Text, Title } from '@mantine/core';
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';

import { pages } from '../../app/pages';
import { LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ErrorPage } from '../../shared/ErrorPage';
import { auditLogsKey, isDenied, useAuditLogs, type AuditApiError, type AuditFilter } from './api';
import { AuditFilterForm } from './AuditFilterForm';
import { AuditLogTable } from './AuditLogTable';

export function AuditLogPage() {
  const queryClient = useQueryClient();
  const [search, setSearch] = useState<{ filter: AuditFilter; version: number }>({
    filter: {},
    version: 0,
  });
  const [formVersion, setFormVersion] = useState(0);
  const query = useAuditLogs(search.filter);

  const error = query.error as AuditApiError | null;
  const denied = isDenied(error);
  const logs = query.data?.pages.flatMap((page) => page.items) ?? [];
  const filtered = Object.values(search.filter).some(Boolean);

  function runSearch(filter: AuditFilter) {
    // 條件相同時也要從第一頁重新讀取。
    void queryClient.resetQueries({ queryKey: auditLogsKey(filter), exact: true });
    setSearch((previous) => ({ filter, version: previous.version + 1 }));
  }

  function clearSearch() {
    setFormVersion((version) => version + 1);
    runSearch({});
  }

  if (error?.status === 403 && error.code !== 'ACCOUNT_NOT_ACTIVE') {
    return (
      <ErrorPage title="你沒有權限檢視這個頁面。">
        {error.correlationId && <Text size="sm">錯誤編號：{error.correlationId}</Text>}
      </ErrorPage>
    );
  }

  return (
    <Stack>
      <Title order={2}>{pages.auditLogs.title}</Title>
      <Text size="sm" c="dimmed">
        登入紀錄可能稍後才顯示。
      </Text>
      <AuditFilterForm
        key={formVersion}
        loading={query.isFetching && !query.isFetchingNextPage}
        serverFields={error?.fields ?? []}
        onSearch={runSearch}
        onClear={clearSearch}
      />
      {error && (
        <LoadErrorAlert
          title="無法載入審計紀錄。"
          error={error}
          retrying={query.isFetching}
          onRetry={() =>
            void (query.isFetchNextPageError ? query.fetchNextPage() : query.refetch())
          }
        />
      )}
      {query.isPending && (
        <Stack gap="xs" role="status" aria-label="載入中">
          {[0, 1, 2, 3].map((row) => (
            <Skeleton key={row} height={28} />
          ))}
        </Stack>
      )}
      {!denied && query.data && logs.length === 0 && (
        <Group>
          {filtered ? (
            <>
              <Text>找不到符合條件的紀錄。</Text>
              <Button variant="default" onClick={clearSearch}>
                清除條件
              </Button>
            </>
          ) : (
            <Text>目前沒有審計紀錄。</Text>
          )}
        </Group>
      )}
      {!denied && logs.length > 0 && <AuditLogTable key={search.version} logs={logs} />}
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
