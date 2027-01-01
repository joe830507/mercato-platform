import { Alert, Anchor, Button, Group, Skeleton, Stack, Table, Text, Title } from '@mantine/core';
import { useState } from 'react';
import { Link, useLocation, useParams } from 'react-router';

import { pages } from '../../app/pages';
import { RequirePermission } from '../../app/RequirePermission';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ErrorPage } from '../../shared/ErrorPage';
import { CatalogError, useCategories, useProduct, type Detail } from './api';
import { ProductEditor } from './ProductEditor';
import { ProductImage } from './ProductImage';
import { categoryOptions, statuses } from './productForm';

function Back() {
  return (
    <Anchor component={Link} to={pages.products.path}>
      返回商品清單
    </Anchor>
  );
}

export function ProductCreatePage() {
  const staff = useCurrentStaff();
  // 進入時檢查寫入權限。途中失去寫入權限時保留表單供複製，外層仍守衛讀取權限。
  const [admitted] = useState(
    () => staff.status === 'ready' && staff.can(...pages.productCreate.permissions),
  );
  return (
    <RequirePermission
      permissions={admitted ? pages.products.permissions : pages.productCreate.permissions}
    >
      <Stack>
        <Back />
        <Title order={2}>建立商品</Title>
        <ProductEditor />
      </Stack>
    </RequirePermission>
  );
}

export function ProductDetailPage() {
  const { productId } = useParams();
  return <ProductDetail key={productId} id={productId!} />;
}

function ProductDetail({ id }: { id: string }) {
  const { state } = useLocation();
  const query = useProduct(id, !!state?.created);
  const [notice, setNotice] = useState<string>();
  const [created, setCreated] = useState(!!state?.created);
  const [original, setOriginal] = useState<Detail>();
  const staff = useCurrentStaff();
  const error = query.error;
  if (error instanceof CatalogError && error.status === 403)
    return (
      <ErrorPage title="你沒有權限檢視這個頁面。">
        <ApiErrorAlert error={error} message="" />
      </ErrorPage>
    );
  if (original)
    return (
      <Stack>
        <Back />
        <Title order={2}>{original.status === 'ARCHIVED' ? '更改分類' : '編輯基本資料'}</Title>
        <ProductEditor
          editing={{
            original,
            close: (message) => {
              setCreated(false);
              setNotice(message);
              setOriginal(undefined);
            },
            reload: async () => {
              const result = await query.refetch({ throwOnError: true });
              return result.data!;
            },
          }}
        />
      </Stack>
    );
  if (error instanceof CatalogError && error.status === 404)
    return (
      <ErrorPage title="找不到這個商品。">
        <ApiErrorAlert error={error} message="" />
        <Back />
      </ErrorPage>
    );
  if (error)
    return (
      <Stack>
        <Back />
        <LoadErrorAlert
          title="無法載入商品。"
          error={error}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      </Stack>
    );
  const product = query.data;
  if (!product) return <Skeleton height={240} aria-label="載入商品中" />;
  const known = Object.hasOwn(statuses, product.status);
  const archived = product.status === 'ARCHIVED';
  const saleable = product.skus.some((s) => s.status === 'ACTIVE');
  const primary = product.images.some((i) => i.primary);
  return (
    <Stack style={{ overflowWrap: 'anywhere' }}>
      <Back />
      {created && product.status === 'DRAFT' && (
        <Alert color="green">商品已建立為草稿，買家還看不到。</Alert>
      )}
      {notice && <Alert color="green">{notice}</Alert>}
      <Group>
        <Title order={2}>{product.title}</Title>
        <Text>
          狀態：{known ? statuses[product.status] : product.status}
          {archived && '（不可恢復）'}
        </Text>
      </Group>
      {archived && <Alert>已封存的商品只能更改分類。</Alert>}
      {['DRAFT', 'INACTIVE'].includes(product.status) && (!saleable || !primary) && (
        <Alert>
          上架前需要：{saleable ? '☑' : '☐'} 至少一個可售規格 {primary ? '☑' : '☐'} 主圖
        </Alert>
      )}
      <Group justify="space-between">
        <Title order={3}>基本資料</Title>
        {known && staff.status === 'ready' && staff.can(...pages.productCreate.permissions) && (
          <Button onClick={() => setOriginal(product)}>{archived ? '更改分類' : '編輯'}</Button>
        )}
      </Group>
      <Text>品牌：{product.brand || '—'}</Text>
      <CategoryPath id={product.categoryId} />
      <Text style={{ whiteSpace: 'pre-wrap' }}>描述：{product.description || '—'}</Text>
      <Group>
        圖片
        {product.images.length ? (
          product.images.map(({ url, primary }, i) => (
            <Stack gap="xs" key={i + url}>
              <ProductImage alt={product.title} url={url} />
              {primary ? '主圖' : '圖' + (i + 1)}
            </Stack>
          ))
        ) : (
          <ProductImage alt={product.title} />
        )}
      </Group>
      <Group c="dimmed">
        建立時間：{new Date(product.createdAt).toLocaleString('zh-TW')} 更新時間：
        {new Date(product.updatedAt).toLocaleString('zh-TW')} 最近上架時間：
        {product.listedAt ? new Date(product.listedAt).toLocaleString('zh-TW') : '—'}
      </Group>
      <Title order={3}>規格（{product.skus.length} / 100）</Title>
      {!product.skus.length ? (
        <Text>還沒有規格。至少要有一個可售規格才能上架。</Text>
      ) : (
        <Table.ScrollContainer minWidth={540}>
          <Table>
            <Table.Thead>
              <Table.Tr>
                {['貨號', '規格', '售價', '狀態'].map((label) => (
                  <Table.Th key={label}>{label}</Table.Th>
                ))}
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {product.skus.map((s) => (
                <Table.Tr key={s.skuId}>
                  <Table.Td>{s.skuCode}</Table.Td>
                  <Table.Td>
                    <Group>
                      <ProductImage
                        key={s.imageUrl}
                        alt={[product.title, s.specName].filter(Boolean).join(' / ')}
                        url={s.imageUrl}
                      />
                      {s.specName}
                    </Group>
                  </Table.Td>
                  <Table.Td>NT${(s.priceMinor / 100).toLocaleString('zh-TW')}</Table.Td>
                  <Table.Td>
                    {s.status === 'ACTIVE' ? '可售' : s.status === 'INACTIVE' ? '停售' : s.status}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>
      )}
    </Stack>
  );
}

function CategoryPath({ id }: { id: string }) {
  const categories = useCategories();
  if (categories.error)
    return (
      <LoadErrorAlert
        title="無法載入分類。"
        error={categories.error}
        retrying={categories.isFetching}
        onRetry={() => void categories.refetch()}
      />
    );
  return (
    <Text>
      分類：
      {categories.isPending
        ? '載入中…'
        : (categoryOptions(categories.data).find((c) => c.id === id)?.label ?? '—')}
    </Text>
  );
}
