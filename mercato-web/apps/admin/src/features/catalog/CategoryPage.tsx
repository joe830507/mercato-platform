import { Alert, Button, Group, Paper, Skeleton, Stack, Text, Title } from '@mantine/core';
import { useState } from 'react';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ErrorPage } from '../../shared/ErrorPage';
import { CatalogError, useCategories, type Action, type Category } from './api';
import { CategoryDialog } from './CategoryDialog';
import { ViewProducts } from './ViewProducts';

export function CategoryPage() {
  const staff = useCurrentStaff();
  const writable = staff.status === 'ready' && staff.can('catalog:category:write');
  const query = useCategories();
  const [action, setAction] = useState<Action>();
  const [notice, setNotice] = useState<{ message: string; warning?: boolean }>();
  const children = new Map<string | null, Category[]>();
  for (const category of query.data ?? []) {
    const siblings = children.get(category.parentId) ?? [];
    siblings.push(category);
    children.set(category.parentId, siblings);
  }

  function open(next: Action) {
    if (next.kind === 'delete' && children.has(next.category.categoryId)) {
      setNotice({ message: '請先刪除底下的子分類。', warning: true });
      return;
    }
    setNotice(undefined);
    setAction(next);
  }

  function tree(parent: string | null, depth: number): React.ReactNode {
    return children.get(parent)?.map((category) => {
      const id = category.categoryId;
      return (
        <div key={id}>
          <Group justify="space-between" pl={depth * 28} py="xs">
            <Text fw={depth === 0 ? 600 : 400} style={{ overflowWrap: 'anywhere', flex: 1 }}>
              {category.name}
            </Text>
            <Group gap="xs">
              {!children.has(id) && <ViewProducts category={category} />}
              {writable && (
                <>
                  {depth < 2 && (
                    <Button variant="light" onClick={() => open({ kind: 'create', category })}>
                      新增子分類
                    </Button>
                  )}
                  <Button variant="default" onClick={() => open({ kind: 'rename', category })}>
                    更名
                  </Button>
                  <Button
                    variant="subtle"
                    color="red"
                    onClick={() => open({ kind: 'delete', category })}
                  >
                    刪除
                  </Button>
                </>
              )}
            </Group>
          </Group>
          {tree(id, depth + 1)}
        </div>
      );
    });
  }

  if (query.error instanceof CatalogError && query.error.status === 403) {
    return (
      <ErrorPage title="你沒有權限檢視這個頁面。">
        <ApiErrorAlert error={query.error} message="" />
      </ErrorPage>
    );
  }
  return (
    <Stack>
      <Group justify="space-between">
        <Title order={2}>{pages.categories.title}（最多 3 層）</Title>
        {writable && query.isSuccess && (
          <Button onClick={() => open({ kind: 'create' })}>新增根分類</Button>
        )}
      </Group>
      {notice && <Alert color={notice.warning ? 'orange' : 'green'}>{notice.message}</Alert>}
      {query.isPending && [0, 1, 2].map((i) => <Skeleton key={i} ml={i * 28} height={40} />)}
      {!action && query.isError && (
        <LoadErrorAlert
          title="無法載入分類。"
          error={query.error}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      )}
      {query.isSuccess &&
        (query.data.length ? (
          <Paper withBorder p="md">
            {tree(null, 0)}
          </Paper>
        ) : (
          <Text>還沒有分類。</Text>
        ))}
      {action && (
        <CategoryDialog
          action={action}
          writable={writable}
          reload={async () => (await query.refetch({ throwOnError: true })).data ?? []}
          close={(message) => {
            setAction(undefined);
            if (message) {
              setNotice({ message });
              void query.refetch();
            }
          }}
        />
      )}
    </Stack>
  );
}
