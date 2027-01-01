import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import { validateCategory } from './categoryValidation';

const list = '/api/v1/products/categories';
const categories = '/api/v1/admin/catalog/categories';
const products = '/api/v1/admin/catalog/products';
const unavailable = '服務暫時無法使用，請稍後再試。';
const write = 'catalog:category:write';
const productRead = 'catalog:product:read';
const root = { categoryId: 'a', name: '家電', parentId: null, version: 2 };
const product = {
  productId: 'p',
  title: '耳機',
  categoryId: 'a',
  status: 'ACTIVE',
  brand: 'Nova',
  primaryImageUrl: 'https://example.org/a.png',
  skuCount: 4,
  minPriceMinor: 129000,
  maxPriceMinor: 159000,
};

function open(path = '/categories', permissions = [write]) {
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ permissions })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
  return userEvent.setup();
}

function problem(status: number, code: string, errors?: { field: string; code: string }[]) {
  return HttpResponse.json(
    { code, detail: 'private detail', correlationId: 'trace-1', details: { errors } },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

const button = (name: string) => screen.findByRole('button', { name });
const change = (label: RegExp, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
afterEach(() => vi.restoreAllMocks());

describe('後台權限', () => {
  it.each(['/categories', '/products', '/products/new', '/products/p'])(
    '%s 缺少必要權限不送請求',
    (path) => {
      const fetch = vi.spyOn(globalThis, 'fetch');
      open(path, ['catalog:product:write']);
      expect(screen.getByText('你沒有權限檢視這個頁面。')).toBeVisible();
      expect(screen.queryByText('商品管理')).toBeNull();
      expect(screen.queryByText('分類管理')).toBeNull();
      expect(fetch).not.toHaveBeenCalled();
    },
  );

  it('只有分類寫入權限可進入分類管理，但看不到查看商品', async () => {
    server.use(http.get(list, () => HttpResponse.json([root])));
    open();
    await screen.findByText('家電');
    expect(screen.getByText('分類管理')).toBeVisible();
    expect(await button('更名')).toBeVisible();
    expect(screen.queryByText('查看商品')).toBeNull();
  });

  it('有商品讀取權限時查看商品只帶分類', async () => {
    let params: URLSearchParams | undefined;
    server.use(
      http.get(list, () => HttpResponse.json([root])),
      http.get(products, ({ request }) => {
        params = new URL(request.url).searchParams;
        return HttpResponse.json({ items: [], hasMore: false });
      }),
    );
    const user = open('/categories', [write, productRead]);
    await screen.findByText('家電');
    await user.click(screen.getByText('查看商品'));
    await screen.findByText('找不到符合條件的商品。');
    expect(params?.toString()).toBe('categoryId=a');
    expect(screen.queryByText('建立商品')).toBeNull();
  });
});

describe('分類', () => {
  it('以去除空白後的 Unicode 字元數檢查', () => {
    expect(validateCategory('  ' + '🌳'.repeat(100), '🌳'.repeat(500))).toEqual({});
    expect(validateCategory('🌳'.repeat(101), '🌳'.repeat(501))).toEqual({
      name: '名稱最多 100 字。',
      reason: '原因不可超過 500 個字元。',
    });
  });

  it('最多三層，有子分類時不開刪除確認框', async () => {
    server.use(
      http.get(list, () =>
        HttpResponse.json([
          root,
          { ...root, categoryId: 'b', parentId: 'a', name: '影音' },
          { ...root, categoryId: 'c', parentId: 'b', name: '喇叭' },
        ]),
      ),
    );
    const user = open();
    await screen.findByText('喇叭');
    expect(screen.getAllByText('新增子分類')).toHaveLength(2);
    expect(screen.queryByText('查看商品')).toBeNull();
    await user.click(screen.getAllByText('刪除')[0]!);
    expect(screen.getByText('請先刪除底下的子分類。')).toBeVisible();
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('驗證、未儲存離開提示與選填原因', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
    const bodies: unknown[] = [];
    server.use(
      http.get(list, () => HttpResponse.json([root])),
      http.post(categories, async ({ request }) => {
        bodies.push(await request.json());
        return HttpResponse.json(root, { status: 201 });
      }),
    );
    const user = open();
    await user.click(await button('新增子分類'));
    change(/原因/, '短');
    await user.click(await button('新增'));
    expect(screen.getByText('請輸入分類名稱。')).toBeVisible();
    expect(screen.getByText('原因至少需要 5 個字元。')).toBeVisible();
    expect(bodies).toHaveLength(0);
    change(/名稱/, ' 耳機 ');
    change(/原因/, '   ');
    await user.click(await button('取消'));
    expect(confirm).toHaveBeenCalledOnce();
    expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(false);
    await user.click(await button('新增'));
    await screen.findByText('分類已新增。');
    expect(bodies).toEqual([{ name: '耳機', parentId: 'a' }]);
  });

  it('未知欄位錯誤碼保留輸入與編號，無 errors 顯示整體訊息', async () => {
    let calls = 0;
    server.use(
      http.get(list, () => HttpResponse.json([])),
      http.post(categories, () =>
        problem(
          400,
          'INVALID_REQUEST',
          ++calls === 1 ? [{ field: 'name', code: 'FUTURE' }] : undefined,
        ),
      ),
    );
    const user = open();
    await user.click(await button('新增根分類'));
    change(/名稱/, '耳機');
    await user.click(await button('新增'));
    await screen.findByText('請檢查分類名稱。');
    expect(screen.getByText('錯誤編號：trace-1')).toBeVisible();
    expect(screen.queryByText('private detail')).toBeNull();
    await user.click(await button('新增'));
    await screen.findByText('輸入內容有誤，請檢查後再試。');
    expect(screen.getByDisplayValue('耳機')).toBeVisible();
  });

  it.each([
    ['斷線', () => HttpResponse.error()],
    ['版本衝突', () => problem(409, 'VERSION_CONFLICT')],
  ] as const)('更名%s後重讀同名，只能直接關閉', async (_, fail) => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
    let writes = 0;
    server.use(
      http.get(list, () =>
        HttpResponse.json([writes ? { ...root, name: '新家電', version: 3 } : root]),
      ),
      http.put(categories + '/a', () => {
        writes++;
        return fail();
      }),
    );
    const user = open();
    await user.click(await button('更名'));
    change(/名稱/, ' 新家電 ');
    change(/原因/, '修改分類名稱');
    await user.click(await button('儲存'));
    await screen.findByText('分類名稱已經是「新家電」，不需要再送出。');
    expect(screen.queryByText('用我的內容再送一次')).toBeNull();
    expect(screen.queryByText('分類已被更新')).toBeNull();
    await user.click(await button('關閉'));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(confirm).not.toHaveBeenCalled();
    expect(writes).toBe(1);
  });

  it('分類讀取 503 未附錯誤碼仍顯示服務訊息', async () => {
    server.use(http.get(list, () => new HttpResponse(null, { status: 503 })));
    open();
    await screen.findByText(unavailable);
  });

  it('分類寫入 503 保留輸入與錯誤編號', async () => {
    server.use(
      http.get(list, () => HttpResponse.json([])),
      http.post(categories, () => problem(503, 'SERVICE_UNAVAILABLE')),
    );
    const user = open();
    await user.click(await button('新增根分類'));
    change(/名稱/, '家電');
    await user.click(await button('新增'));
    await screen.findByText(unavailable);
    expect(screen.getByDisplayValue('家電')).toBeVisible();
    expect(screen.getByText('錯誤編號：trace-1')).toBeVisible();
  });

  it('衝突重讀失敗不可送，重試成功後由使用者明確採用新版本', async () => {
    let reads = 0;
    const bodies: unknown[] = [];
    server.use(
      http.get(list, () => {
        if (++reads === 2) return problem(503, 'SERVICE_UNAVAILABLE');
        return HttpResponse.json([
          reads === 1 ? root : { ...root, name: '別人的名稱', version: 7 },
        ]);
      }),
      http.put(categories + '/a', async ({ request }) => {
        bodies.push(await request.json());
        return bodies.length === 1
          ? problem(409, 'VERSION_CONFLICT')
          : HttpResponse.json({ ...root, version: 8 });
      }),
    );
    const user = open();
    await user.click(await button('更名'));
    change(/名稱/, '我的名稱');
    change(/原因/, ' 修改分類名稱 ');
    await user.click(await button('儲存'));
    await screen.findByText(unavailable);
    expect(screen.queryByText('用我的內容再送一次')).toBeNull();
    await user.click(await button('重試'));
    const retry = await button('用我的內容再送一次');
    expect(screen.getByRole('cell', { name: '別人的名稱' })).toBeVisible();
    expect(bodies).toHaveLength(1);
    await user.click(retry);
    await screen.findByText('分類已更名，用分類名稱搜尋的結果約數秒後更新。');
    expect(bodies).toEqual(
      [2, 7].map((expectedVersion) => ({
        expectedVersion,
        name: '我的名稱',
        reason: '修改分類名稱',
      })),
    );
  });

  it('刪除帶 expectedVersion，204 後重讀', async () => {
    let version: string | null = null;
    server.use(
      http.get(list, () => HttpResponse.json(version ? [] : [root])),
      http.delete(categories + '/a', ({ request }) => {
        version = new URL(request.url).searchParams.get('expectedVersion');
        return new HttpResponse(null, { status: 204 });
      }),
    );
    const user = open();
    await user.click(await button('刪除'));
    await user.click(await button('確認刪除'));
    await screen.findByText('還沒有分類。');
    expect(version).toBe('2');
  });
});

describe('寫入失敗', () => {
  it('更名時權限不足保留輸入，取消仍須確認', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
    server.use(
      http.get(list, () => HttpResponse.json([root])),
      http.put(categories + '/a', () => problem(403, 'FORBIDDEN')),
    );
    const user = open();
    await user.click(await button('更名'));
    change(/名稱/, '新名稱');
    await user.click(await button('儲存'));
    await screen.findByText('你沒有權限執行這個操作。');
    await user.click(await button('取消'));
    expect(confirm).toHaveBeenCalledOnce();
    expect(screen.getByDisplayValue('新名稱')).toBeVisible();
  });

  it('新增斷線只重讀，不能直接重送', async () => {
    let reads = 0;
    let writes = 0;
    server.use(
      http.get(list, () => HttpResponse.json(++reads === 1 ? [] : [root])),
      http.post(categories, () => {
        writes++;
        return HttpResponse.error();
      }),
    );
    const user = open();
    await user.click(await button('新增根分類'));
    change(/名稱/, root.name);
    await user.click(await button('新增'));
    await screen.findByText('已重新載入，請先確認分類是否已新增。');
    expect(reads).toBe(2);
    expect(writes).toBe(1);
    expect(screen.queryByRole('button', { name: '新增' })).toBeNull();
  });

  it('收到同名衝突時在名稱欄提示', async () => {
    server.use(
      http.get(list, () => HttpResponse.json([])),
      http.post(categories, () => problem(409, 'CATEGORY_NAME_EXISTS')),
    );
    const user = open();
    await user.click(await button('新增根分類'));
    change(/名稱/, root.name);
    await user.click(await button('新增'));
    await screen.findByText('同一層已有相同名稱的分類。');
    expect(screen.getByDisplayValue(root.name)).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByText('錯誤編號：trace-1')).toBeVisible();
  });
});

describe('商品', () => {
  it('後端拒絕時顯示整頁權限訊息與錯誤編號', async () => {
    server.use(
      http.get(list, () => HttpResponse.json([])),
      http.get(products, () => problem(403, 'FORBIDDEN')),
    );
    open('/products', [productRead]);
    await screen.findByText('你沒有權限檢視這個頁面。');
    expect(screen.getByText('錯誤編號：trace-1')).toBeVisible();
    expect(screen.queryByLabelText('完整貨號')).toBeNull();
  });

  it('可追加商品，分類失敗時仍能看價格、詳情', async () => {
    server.use(
      http.get(list, () => problem(500, 'INTERNAL_ERROR')),
      http.get(products, ({ request }) =>
        new URL(request.url).searchParams.has('cursor')
          ? HttpResponse.json({
              items: [
                {
                  ...product,
                  title: '喇叭',
                  productId: 'q',
                  brand: null,
                  maxPriceMinor: 129000,
                },
              ],
              hasMore: false,
            })
          : HttpResponse.json({ items: [product], hasMore: true, nextCursor: 'next' }),
      ),
    );
    const user = open('/products', [productRead]);
    await user.click(await button('載入更多'));
    await screen.findByText('NT$1,290');
    expect(screen.getAllByText('—')).toHaveLength(2);
    expect(screen.getByText('耳機')).toBeVisible();
    server.use(http.get(products + '/q', () => problem(404, 'NOT_FOUND')));
    await user.click(screen.getByText('喇叭'));
    await screen.findByText('找不到這個商品。');
  });

  it('呈現價格和圖片，驗證完整貨號，依條件從第一頁查詢', async () => {
    const queries: URLSearchParams[] = [];
    server.use(
      http.get(list, () => HttpResponse.json([root])),
      http.get(products, ({ request }) => {
        queries.push(new URL(request.url).searchParams);
        return HttpResponse.json({ items: [product], hasMore: false });
      }),
    );
    const user = open('/products', [productRead, 'catalog:product:write']);
    await screen.findByText('NT$1,290 – NT$1,590');
    expect(screen.getByText('上架中', { selector: 'td' })).toBeVisible();
    const img = screen.getByAltText('耳機');
    expect(img).toHaveAttribute('referrerpolicy', 'no-referrer');
    fireEvent.error(img);
    expect(img.getAttribute('src')).toMatch(/^data:/);
    change(/完整貨號/, 'a'.repeat(65));
    await user.click(await button('查詢'));
    expect(screen.getByText(/貨號只能/)).toBeVisible();
    expect(queries).toHaveLength(1);
    change(/完整貨號/, ' sku.1-A_2 ');
    await user.selectOptions(screen.getByLabelText('狀態'), 'ARCHIVED');
    await user.selectOptions(screen.getByLabelText('分類'), 'a');
    await user.click(await button('查詢'));
    await waitFor(() => expect(queries).toHaveLength(2));
    expect(Object.fromEntries(queries[1]!)).toEqual({
      categoryId: 'a',
      status: 'ARCHIVED',
      skuCode: 'sku.1-A_2',
    });
    await user.click(screen.getByText('建立商品'));
    await screen.findByText('建立草稿');
  });

  it('下一頁失敗保留原列，游標無效只重讀一次', async () => {
    const cursors: (string | null)[] = [];
    server.use(
      http.get(list, () => HttpResponse.json([root])),
      http.get(products, ({ request }) => {
        cursors.push(new URL(request.url).searchParams.get('cursor'));
        if (cursors.length === 2) return problem(503, 'SERVICE_UNAVAILABLE');
        if (cursors.length === 3) return problem(400, 'INVALID_REQUEST');
        return HttpResponse.json({
          items: [{ ...product, status: 'FUTURE', minPriceMinor: null, maxPriceMinor: null }],
          hasMore: cursors.length === 1,
          nextCursor: 'next',
        });
      }),
    );
    const user = open('/products', [productRead]);
    await user.click(await button('載入更多'));
    await screen.findByText('無法載入商品清單。');
    expect(screen.getByText(unavailable)).toBeVisible();
    expect(screen.getByText('FUTURE')).toBeVisible();
    expect(screen.getByText('—')).toBeVisible();
    expect(screen.queryByRole('link', { name: '耳機' })).toBeNull();
    await user.click(await button('重試'));
    await waitFor(() => expect(cursors).toEqual([null, 'next', 'next', null]));
    expect(screen.queryByText('載入更多')).toBeNull();
  });
});
