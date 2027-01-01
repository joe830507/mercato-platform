import {
  Anchor,
  Button,
  Group,
  NativeSelect,
  Skeleton,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { Link, useSearchParams } from 'react-router';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ErrorPage } from '../../shared/ErrorPage';
import {
  CatalogError,
  productKey,
  useCategories,
  useProducts,
  type Filters,
  type Product,
} from './api';

const statuses = { DRAFT: '草稿', ACTIVE: '上架中', INACTIVE: '已下架', ARCHIVED: '已封存' };
const validSku = (value = '') => /^[A-Za-z0-9._-]{0,64}$/.test(value.trim());
const skuMessage = '貨號只能使用英文、數字、點、底線與連字號，最多 64 字。';
const placeholder =
  'data:image/svg+xml,' +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48"><rect width="48" height="48" rx="5" fill="#edf2f7"/><path d="M6 38L19 20L26 28L32 23L42 38Z" fill="#94a3b8"/><circle cx="32" cy="13" r="4" fill="#94a3b8"/></svg>',
  );

function Thumbnail({ product }: { product: Product }) {
  const [failed, setFailed] = useState(false);
  const src = failed ? null : product.primaryImageUrl;
  return (
    <img
      width={48}
      height={48}
      style={{ objectFit: 'cover' }}
      alt={product.title}
      referrerPolicy="no-referrer"
      src={src || placeholder}
      onError={src ? () => setFailed(true) : undefined}
    />
  );
}

function price({ minPriceMinor: min, maxPriceMinor: max }: Product) {
  if (min === null || max === null) return '—';
  const twd = (value: number) => 'NT$' + (value / 100).toLocaleString('zh-TW');
  return min === max ? twd(min) : twd(min) + ' – ' + twd(max);
}

export function ProductListPage() {
  const [params] = useSearchParams();
  const categoryId = params.get('categoryId') || undefined;
  return <ProductList key={categoryId} initial={{ categoryId }} />;
}

function ProductList({ initial }: { initial: Filters }) {
  const staff = useCurrentStaff();
  const client = useQueryClient();
  const [draft, setDraft] = useState(initial);
  const [filters, setFilters] = useState(initial);
  const [invalid, setInvalid] = useState(false);
  const categories = useCategories();
  const names = new Map(categories.data?.map((c) => [c.categoryId, c.name]));
  const query = useProducts(filters);
  const error = query.error;
  const badRequest = error instanceof CatalogError && error.code === 'INVALID_REQUEST';
  const badSku = badRequest && error.fields.some((e) => e.field === 'skuCode');
  const resetCursor = query.isFetchNextPageError && badRequest && !badSku;
  const products = query.data?.pages.flatMap((page) => page.items) ?? [];
  const filtered = Boolean(filters.status || filters.categoryId || filters.skuCode);

  useEffect(() => {
    // 重設後若第一頁仍回 400，不再重讀。
    if (resetCursor) void client.resetQueries({ queryKey: productKey(filters), exact: true });
  }, [client, filters, resetCursor]);

  function search(values: Filters) {
    const skuCode = values.skuCode?.trim() || undefined;
    if (!validSku(skuCode)) {
      setInvalid(true);
      return;
    }
    setInvalid(false);
    const next = { ...values, skuCode };
    void client.resetQueries({ queryKey: productKey(next), exact: true });
    setFilters(next);
  }

  if (error instanceof CatalogError && error.status === 403) {
    return (
      <ErrorPage title="你沒有權限檢視這個頁面。">
        <ApiErrorAlert error={error} message="" />
      </ErrorPage>
    );
  }

  return (
    <Stack>
      <Group justify="space-between">
        <Title order={2}>{pages.products.title}</Title>
        {staff.status === 'ready' && staff.can(...pages.productCreate.permissions) && (
          <Button component={Link} to={pages.productCreate.path}>
            建立商品
          </Button>
        )}
      </Group>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          search(draft);
        }}
      >
        <Group align="flex-end">
          <NativeSelect
            label="狀態"
            value={draft.status ?? ''}
            onChange={(e) =>
              setDraft({
                ...draft,
                status: (e.currentTarget.value as Product['status']) || undefined,
              })
            }
          >
            <option value="">全部</option>
            {Object.entries(statuses).map(([code, label]) => (
              <option key={code} value={code}>
                {label}
              </option>
            ))}
          </NativeSelect>
          <NativeSelect
            label="分類"
            value={draft.categoryId ?? ''}
            onChange={(e) => setDraft({ ...draft, categoryId: e.currentTarget.value || undefined })}
          >
            <option value="">全部</option>
            {draft.categoryId && !names.has(draft.categoryId) && (
              <option value={draft.categoryId}>—</option>
            )}
            {categories.data?.map((c) => (
              <option key={c.categoryId} value={c.categoryId}>
                {c.name}
              </option>
            ))}
          </NativeSelect>
          <TextInput
            label="完整貨號"
            value={draft.skuCode ?? ''}
            onBlur={() => setInvalid(!validSku(draft.skuCode))}
            error={
              invalid || (badSku && draft.skuCode?.trim() === filters.skuCode)
                ? skuMessage
                : undefined
            }
            onChange={(e) => {
              if (invalid) setInvalid(!validSku(e.currentTarget.value));
              setDraft({ ...draft, skuCode: e.currentTarget.value });
            }}
          />
          <Button type="submit" disabled={query.isFetching}>
            查詢
          </Button>
        </Group>
      </form>
      {categories.isError && (
        <LoadErrorAlert
          title="無法載入分類。"
          error={categories.error}
          retrying={categories.isFetching}
          onRetry={() => void categories.refetch()}
        />
      )}
      {products.length > 0 && (
        <Table.ScrollContainer minWidth={680}>
          <Table verticalSpacing="sm">
            <Table.Thead>
              <Table.Tr>
                {['名稱 / 品牌', '分類', '狀態', 'SKU', '價格'].map((label) => (
                  <Table.Th key={label}>{label}</Table.Th>
                ))}
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {products.map((p) => (
                <Table.Tr key={p.productId}>
                  <Table.Td>
                    <Group wrap="nowrap">
                      <Thumbnail key={p.primaryImageUrl} product={p} />
                      <div>
                        {Object.hasOwn(statuses, p.status) ? (
                          <Anchor
                            component={Link}
                            to={pages.products.path + '/' + encodeURIComponent(p.productId)}
                          >
                            {p.title}
                          </Anchor>
                        ) : (
                          p.title
                        )}
                        {p.brand && (
                          <Text size="sm" c="dimmed">
                            {p.brand}
                          </Text>
                        )}
                      </div>
                    </Group>
                  </Table.Td>
                  <Table.Td>{categories.isError ? '—' : (names.get(p.categoryId) ?? '—')}</Table.Td>
                  <Table.Td>
                    {Object.hasOwn(statuses, p.status) ? statuses[p.status] : p.status}
                  </Table.Td>
                  <Table.Td>{p.skuCount}</Table.Td>
                  <Table.Td>{price(p)}</Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      )}
      {query.isFetching && [1, 2, 3].map((i) => <Skeleton key={i} height={48} />)}
      {query.isSuccess &&
        !products.length &&
        (filtered ? (
          <Group>
            找不到符合條件的商品。
            <Button
              variant="default"
              onClick={() => {
                setDraft({});
                search({});
              }}
            >
              清除條件
            </Button>
          </Group>
        ) : (
          <Text>還沒有商品。</Text>
        ))}
      {error &&
        !resetCursor &&
        (badSku ? (
          <ApiErrorAlert error={error} message="" />
        ) : (
          <LoadErrorAlert
            title="無法載入商品清單。"
            error={error}
            retrying={query.isFetching}
            onRetry={() =>
              void (query.isFetchNextPageError ? query.fetchNextPage() : query.refetch())
            }
          />
        ))}
      {query.hasNextPage && !error && (
        <Button
          variant="default"
          disabled={query.isFetching}
          onClick={() => void query.fetchNextPage()}
        >
          載入更多
        </Button>
      )}
    </Stack>
  );
}
