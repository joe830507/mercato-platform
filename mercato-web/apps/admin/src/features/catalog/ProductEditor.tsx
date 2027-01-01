import { Alert, Anchor, Button, Group, Stack, Table, Text } from '@mantine/core';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { Link, useBeforeUnload, useBlocker, useNavigate } from 'react-router';

import { useApi } from '../../api/context';
import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import {
  CatalogError,
  createProduct,
  detailKey,
  updateProduct,
  useCategories,
  type Basics,
  type Detail,
} from './api';
import {
  basics,
  categoryOptions,
  fieldErrors,
  normalize,
  statuses,
  toSkus,
  validate,
  type Errors,
  type Specs,
} from './productForm';
import { ProductFields, SpecFields } from './ProductFields';

const leave = '有未儲存的變更，確定要離開嗎？';
const archivedMessage = '這個商品已封存，只能更改分類。';

function differences(latest: Detail, mine: Basics, options: ReturnType<typeof categoryOptions>) {
  const labels = {
    title: '名稱',
    brand: '品牌',
    description: '描述',
    categoryId: '分類',
    images: '圖片',
  };
  function format(data: Basics, key: keyof Basics) {
    if (key === 'categoryId')
      return (
        (options.find((c) => c.id === data.categoryId)?.label ?? '—') + ' (' + data.categoryId + ')'
      );
    if (key === 'images')
      return data.images
        .map(({ primary, url }, i) => i + 1 + '. ' + (primary ? '（主圖）' : '') + url)
        .join('\n');
    return data[key];
  }
  return (Object.keys(labels) as (keyof Basics)[])
    .map((key) => ({ label: labels[key], current: format(latest, key), input: format(mine, key) }))
    .filter((row) => row.current !== row.input);
}

function Comparison({
  rows,
  conflict,
}: {
  rows: ReturnType<typeof differences>;
  conflict: 'version' | 'network' | 'archived';
}) {
  if (!rows.length) {
    if (conflict === 'network') return <Text>目前的內容與你輸入的相同，不需要再送一次。</Text>;
    if (conflict === 'version')
      return <Text>你要修改的欄位沒有被改動，商品的其他內容已更新。</Text>;
    return null;
  }
  return (
    <Table style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>欄位</Table.Th>
          <Table.Th>目前的內容</Table.Th>
          <Table.Th>你輸入的內容</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {rows.map(({ label, current, input }) => (
          <Table.Tr key={label}>
            <Table.Th>{label}</Table.Th>
            <Table.Td>{current || '—'}</Table.Td>
            <Table.Td>{input || '—'}</Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  );
}

type Editing = {
  original: Detail;
  close: (notice?: string) => void;
  reload: () => Promise<Detail>;
};
export function ProductEditor({ editing }: { editing?: Editing }) {
  const api = useApi();
  const client = useQueryClient();
  const navigate = useNavigate();
  const staff = useCurrentStaff();
  const canWrite = staff.status === 'ready' && staff.can(...pages.productCreate.permissions);
  const categories = useCategories();
  const options = categoryOptions(categories.data ?? []);
  const original = editing?.original;
  const archived = original?.status === 'ARCHIVED';
  const [data, setData] = useState(() => basics(original));
  const [specs, setSpecs] = useState<Specs>({ names: [], rows: [] });
  const [errors, setErrors] = useState<Errors>({});
  const [failure, setFailure] = useState<unknown>();
  const [pending, setPending] = useState(false);
  const [conflict, setConflict] = useState<'version' | 'network' | 'archived'>();
  const [latest, setLatest] = useState<Detail>();
  const [readError, setReadError] = useState<unknown>();
  const form = useRef<HTMLFormElement>(null);
  const saved = useRef(false);
  const dirty = !!(
    specs.names.length ||
    specs.rows.length ||
    JSON.stringify(data) !== JSON.stringify(basics(original))
  );
  useBlocker(() => !saved.current && dirty && !window.confirm(leave));
  useBeforeUnload((e) => {
    if (!saved.current && dirty) {
      e.preventDefault();
      e.returnValue = true;
    }
  });
  useEffect(() => {
    if (pending) return;
    const key = Object.keys(errors)[0];
    if (!key) return;
    const input = form.current?.elements.namedItem(key.endsWith(']') ? key + '.skuCode' : key);
    if (input instanceof HTMLElement) input.focus();
  }, [errors, pending]);

  const ready = categories.isSuccess && options.length > 0 && canWrite;
  const mine = archived ? data : normalize(data);
  const rows = latest
    ? differences(
        latest,
        archived ? { ...basics(latest), categoryId: data.categoryId } : mine,
        options,
      )
    : [];
  const matched = conflict === 'network' && !!latest && !rows.length;
  const locked =
    matched ||
    conflict === 'archived' ||
    (latest &&
      (!Object.hasOwn(statuses, latest.status) || (!archived && latest.status === 'ARCHIVED')));
  const uncertain = !!failure && !(failure instanceof CatalogError);
  const lookup =
    !editing &&
    (uncertain || (failure instanceof CatalogError && failure.code === 'SKU_CODE_EXISTS'));
  async function refresh() {
    if (!editing) return;
    setPending(true);
    setLatest(undefined);
    setReadError(undefined);
    try {
      setLatest(await editing.reload());
    } catch (error) {
      setReadError(error);
    } finally {
      setPending(false);
    }
  }

  async function submit(base = original) {
    if (pending || !ready || (conflict && (!latest || locked))) return;
    const body = archived && base ? { ...basics(base), categoryId: data.categoryId } : mine;
    const invalid = validate(body, specs, base);
    if (!options.some((c) => c.id === data.categoryId && (c.leaf || c.id === base?.categoryId)))
      invalid.categoryId = '請選擇最下層的分類。';
    setErrors(invalid);
    if (Object.keys(invalid).length) return;
    setPending(true);
    setFailure(undefined);
    try {
      const result = base
        ? await updateProduct(api, base.productId, {
            ...body,
            expectedVersion: base.version,
          })
        : await createProduct(api, { ...body, skus: toSkus(specs) });
      const key = detailKey(result.productId);
      await client.cancelQueries({ queryKey: key });
      client.setQueryData(key, result);
      void client.invalidateQueries({ queryKey: ['catalog', 'products'] });
      saved.current = true;
      if (editing)
        editing.close(
          result.version === base?.version
            ? '內容沒有變更。'
            : '已儲存。商品頁與結帳立即生效，搜尋結果約數秒後更新。',
        );
      else
        void navigate(pages.products.path + '/' + encodeURIComponent(result.productId), {
          replace: true,
          state: { created: true },
        });
    } catch (error) {
      setFailure(error);
      const code = error instanceof CatalogError ? error.code : undefined;
      if (
        editing &&
        (!(error instanceof CatalogError) ||
          code === 'VERSION_CONFLICT' ||
          code === 'INVALID_STATUS_TRANSITION')
      ) {
        setConflict(
          code === 'VERSION_CONFLICT'
            ? 'version'
            : code === 'INVALID_STATUS_TRANSITION'
              ? 'archived'
              : 'network',
        );
        await refresh();
      } else if (error instanceof CatalogError) {
        const fields = fieldErrors(
          error,
          !!data.images.length || specs.rows.some((row) => !!row.imageUrl),
        );
        setErrors(fields);
        if (fields.categoryId) {
          setData({ ...data, categoryId: '' });
          await categories.refetch();
        }
      }
    } finally {
      setPending(false);
    }
  }

  function clearErrors() {
    setErrors({});
    setFailure(undefined);
  }
  return (
    <form
      ref={form}
      onSubmit={(e) => {
        e.preventDefault();
        if (!conflict) void submit();
      }}
    >
      <Stack>
        {categories.isError && (
          <LoadErrorAlert
            title="無法載入分類。"
            error={categories.error}
            retrying={categories.isFetching}
            onRetry={() => void categories.refetch()}
          />
        )}
        {categories.isSuccess && !options.length && (
          <Alert>
            還沒有分類，請先建立分類。
            {staff.status === 'ready' && staff.can(...pages.categories.permissions) && (
              <Anchor component={Link} to={pages.categories.path}>
                分類管理
              </Anchor>
            )}
          </Alert>
        )}
        <fieldset
          disabled={pending || !canWrite || !!locked}
          style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}
        >
          <Stack>
            <ProductFields
              data={data}
              change={(value) => {
                setData(value);
                clearErrors();
              }}
              errors={errors}
              options={options}
              current={latest?.categoryId ?? original?.categoryId}
              archived={archived}
              loading={categories.isPending}
            />
            {!editing && (
              <SpecFields
                title={data.title}
                specs={specs}
                errors={errors}
                change={(value) => {
                  setSpecs(value);
                  clearErrors();
                }}
              />
            )}
          </Stack>
        </fieldset>
        {!!failure && (
          <ApiErrorAlert
            error={failure}
            message={
              uncertain && !editing
                ? specs.rows.length
                  ? '無法確認是否已建立，請先用貨號查詢。'
                  : '請先到商品清單查看最新的草稿。'
                : conflict === 'archived'
                  ? archivedMessage
                  : (conflict === 'version' &&
                        failure instanceof CatalogError &&
                        failure.code === 'VERSION_CONFLICT') ||
                      Object.keys(errors).length
                    ? ''
                    : undefined
            }
          />
        )}
        {lookup && (
          <Group>
            {specs.rows.length ? (
              specs.rows.map(({ skuCode }, i) => (
                <Anchor
                  key={i}
                  component={Link}
                  to={pages.products.path + '?' + new URLSearchParams({ skuCode: skuCode.trim() })}
                >
                  查詢貨號{specs.rows.length > 1 ? ' ' + skuCode : ''}
                </Anchor>
              ))
            ) : (
              <Anchor component={Link} to={pages.products.path}>
                商品清單
              </Anchor>
            )}
          </Group>
        )}
        {conflict && editing ? (
          <Alert
            color="orange"
            title={conflict === 'network' ? '無法確認是否已儲存' : '商品已被更新'}
          >
            <Stack>
              {conflict === 'version' && (
                <Text>
                  其他人剛修改了這個商品，你的變更還沒有儲存。請確認最新內容後再決定是否送出。
                </Text>
              )}
              {!!readError && (
                <ApiErrorAlert
                  title="無法載入最新內容。"
                  error={readError}
                  onRetry={() => void refresh()}
                />
              )}
              {pending && <Text>處理中…</Text>}
              {latest && (
                <>
                  {!archived && latest.status === 'ARCHIVED' && conflict !== 'archived' && (
                    <Text>{archivedMessage}</Text>
                  )}
                  <Comparison rows={rows} conflict={conflict} />
                </>
              )}
              <Group>
                <Button variant="default" disabled={pending} onClick={() => editing.close()}>
                  {locked ? '關閉' : '放棄我的變更'}
                </Button>
                {latest && !locked && canWrite && (
                  <Button disabled={pending || !ready} onClick={() => void submit(latest)}>
                    用我的內容再送一次
                  </Button>
                )}
              </Group>
            </Stack>
          </Alert>
        ) : (
          <Group justify="end">
            <Button
              variant="default"
              disabled={pending}
              onClick={() => {
                if (!editing) void navigate(pages.products.path);
                else if (!dirty || window.confirm(leave)) editing.close();
              }}
            >
              取消
            </Button>
            {canWrite && (
              <Button type="submit" loading={pending} disabled={!ready}>
                {editing ? '儲存' : '建立草稿'}
              </Button>
            )}
          </Group>
        )}
      </Stack>
    </form>
  );
}
