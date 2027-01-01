import type { ApiClient, Catalog, CatalogOperations } from '@mercato/api-client';
import { useInfiniteQuery, useQuery } from '@tanstack/react-query';

import { useApi } from '../../api/context';
import { ApiError } from '../../shared/apiError';

export type Category = Catalog['schemas']['Category'];
export type Product = Catalog['schemas']['AdminProductSummary'];
export type Filters = Pick<
  NonNullable<CatalogOperations['listAdminProducts']['parameters']['query']>,
  'skuCode' | 'status' | 'categoryId'
>;

export class CatalogError extends ApiError {
  override readonly displayMessage =
    this.status === 503 ? '服務暫時無法使用，請稍後再試。' : undefined;
  readonly fields: Pick<Catalog['schemas']['FieldError'], 'field' | 'code'>[];

  constructor(response: Response, body: unknown) {
    if (typeof body === 'string') {
      try {
        body = JSON.parse(body);
      } catch {
        body = undefined;
      }
    }
    super(response, body);
    const errors = (body as Catalog['schemas']['Problem'] | undefined)?.details?.errors;
    this.fields = Array.isArray(errors) ? errors.map(({ field, code }) => ({ field, code })) : [];
  }
}

function unwrap<T>(result: { data?: T; response: Response; error?: unknown }): T {
  if (result.data !== undefined) return result.data;
  throw new CatalogError(result.response, result.error);
}

export function useCategories() {
  const api = useApi();
  return useQuery({
    queryKey: ['catalog', 'categories'],
    queryFn: async ({ signal }) => unwrap(await api.GET('/api/v1/products/categories', { signal })),
  });
}

export const productKey = (filters: Filters) => ['catalog', 'products', filters];

export function useProducts(filters: Filters) {
  const api = useApi();
  return useInfiniteQuery({
    queryKey: productKey(filters),
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam, signal }) =>
      unwrap(
        await api.GET('/api/v1/admin/catalog/products', {
          params: { query: { ...filters, cursor: pageParam } },
          signal,
        }),
      ),
    getNextPageParam: (page) => (page.hasMore ? page.nextCursor : undefined),
  });
}

export type Action =
  | { kind: 'create'; category?: Category }
  | { kind: 'rename' | 'delete'; category: Category };

export async function saveCategory(api: ApiClient, action: Action, name: string, reason: string) {
  const signal = AbortSignal.timeout(30_000);
  const body = { name: name.trim(), ...(reason.trim() && { reason: reason.trim() }) };
  if (action.kind === 'create') {
    unwrap(
      await api.POST('/api/v1/admin/catalog/categories', {
        body: { ...body, parentId: action.category?.categoryId ?? null },
        signal,
      }),
    );
    return '分類已新增。';
  }
  const path = { categoryId: action.category.categoryId };
  const expectedVersion = action.category.version;
  const endpoint = '/api/v1/admin/catalog/categories/{categoryId}';
  if (action.kind === 'delete') {
    const result = await api.DELETE(endpoint, {
      params: { path, query: { expectedVersion } },
      signal,
    });
    if (result.response.status !== 204) throw new CatalogError(result.response, result.error);
    return '分類已刪除。';
  }
  const saved = unwrap(
    await api.PUT(endpoint, {
      params: { path },
      body: { ...body, expectedVersion },
      signal,
    }),
  );
  return saved.version === expectedVersion
    ? '內容沒有變更。'
    : '分類已更名，用分類名稱搜尋的結果約數秒後更新。';
}

export type Detail = Catalog['schemas']['AdminProduct'];
export type Basics = Omit<Catalog['schemas']['UpdateProductRequest'], 'expectedVersion' | 'reason'>;
export type NewSku = Catalog['schemas']['NewSku'];
const productPath = '/api/v1/admin/catalog/products/{productId}';
export const detailKey = (id: string) => ['catalog', 'product', id];

export function useProduct(productId: string, created: boolean) {
  const api = useApi();
  return useQuery({
    queryKey: detailKey(productId),
    queryFn: async ({ signal }) =>
      unwrap(
        await api.GET(productPath, {
          params: { path: { productId } },
          signal: AbortSignal.any([signal, AbortSignal.timeout(30_000)]),
        }),
      ),
    // 建立後導向詳情時直接顯示 POST 回應。之後的重新連線仍可重讀。
    staleTime: created ? 1000 : 0,
  });
}

export async function createProduct(
  api: ApiClient,
  body: Catalog['schemas']['CreateProductRequest'],
) {
  return unwrap(
    await api.POST('/api/v1/admin/catalog/products', {
      body,
      signal: AbortSignal.timeout(30_000),
    }),
  );
}

export async function updateProduct(
  api: ApiClient,
  productId: string,
  body: Catalog['schemas']['UpdateProductRequest'],
) {
  return unwrap(
    await api.PUT(productPath, {
      params: { path: { productId } },
      body,
      signal: AbortSignal.timeout(30_000),
    }),
  );
}
