import { onlineManager } from '@tanstack/react-query';
import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import { basics, normalize, validate, type Specs } from './productForm';
import type { Detail } from './api';

const categories = '/api/v1/products/categories';
const products = '/api/v1/admin/catalog/products';
const detail = products + '/p';
const read = 'catalog:product:read',
  write = 'catalog:product:write';
const root = { name: '家電', categoryId: 'root', parentId: null, version: 1 };
const leaf = { name: '耳機', categoryId: 'leaf', parentId: 'root', version: 1 };
const product: Detail = {
  productId: 'p',
  sellerId: 's',
  title: 'Nova',
  description: '<b>測試</b>\n下一行',
  brand: '星',
  categoryId: 'leaf',
  images: [],
  skus: [],
  status: 'DRAFT',
  version: 2,
  listedAt: null,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-02T00:00:00Z',
};
const image = { url: 'https://example.org/a', primary: true };
const retry = '用我的內容再送一次';
const problem = (code: string, status = 409, field?: string) =>
  HttpResponse.json(
    {
      code,
      correlationId: 'trace',
      details: { errors: field ? [{ field, code: 'INVALID_VALUE' }] : [] },
    },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
function open(path = '/products/p', permissions = [read, write]) {
  renderApp(path, (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ permissions })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
}
const click = (label: string) => fireEvent.click(screen.getByText(label));
const change = (label: RegExp, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
async function draft() {
  open('/products/new');
  await screen.findByText('家電 > 耳機');
  change(/名稱/, ' Nova ');
  change(/分類/, 'leaf');
}
async function edit() {
  open();
  fireEvent.click(await screen.findByText('編輯'));
  await screen.findByText('家電 > 耳機');
}
beforeEach(() => {
  server.use(
    http.get(categories, () => HttpResponse.json([root, leaf])),
    http.get(detail, () => HttpResponse.json(product)),
  );
});
afterEach(() => vi.restoreAllMocks());

it('只有讀取權限不可直連建立頁，也不發請求', () => {
  const fetch = vi.spyOn(globalThis, 'fetch');
  open('/products/new', [read]);
  expect(screen.getByText('你沒有權限檢視這個頁面。')).toBeVisible();
  expect(fetch).not.toHaveBeenCalled();
});
it('詳情唯讀，保留純文字、路徑與上架提醒', async () => {
  open('/products/p', [read]);
  await screen.findByText('分類：家電 > 耳機');
  expect(screen.queryByText('編輯')).toBeNull();
  expect(screen.getByText(/<b>測試/)).toHaveStyle({ whiteSpace: 'pre-wrap' });
  expect(screen.getByText(/上架前需要/)).toBeVisible();
  expect(screen.getByText(/最近上架時間：—/)).toBeVisible();
  expect(screen.getByAltText('Nova').getAttribute('src')).toMatch(/^data:/);
});
it('不認得商品狀態時只顯示代碼', async () => {
  server.use(http.get(detail, () => HttpResponse.json({ ...product, status: 'UNKNOWN' })));
  open();
  await screen.findByText('狀態：UNKNOWN');
  expect(screen.queryByText('編輯')).toBeNull();
});
it('分類載入失敗可重試，沒有分類不能送出', async () => {
  server.use(
    http.get(categories, () => HttpResponse.error(), { once: true }),
    http.get(categories, () => HttpResponse.json([])),
  );
  open('/products/new', [read, write, 'catalog:category:write']);
  fireEvent.click(await screen.findByText('重試'));
  await screen.findByText('還沒有分類，請先建立分類。');
  expect(screen.getByRole('button', { name: '建立草稿' })).toBeDisabled();
  expect(screen.getAllByText('分類管理')).toHaveLength(2);
});
it('建立草稿含圖片與規格，轉詳情直接使用完整回應', async () => {
  const get = vi.fn(() => HttpResponse.json(product));
  let body: unknown;
  server.use(
    http.get(detail, get),
    http.post(products, async ({ request }) => {
      body = await request.json();
      return HttpResponse.json(
        {
          ...product,
          images: [image],
          skus: [
            {
              skuId: 'sku',
              skuCode: 'A',
              specName: '黑',
              attributes: [{ name: '顏色', value: '黑' }],
              currency: 'TWD',
              priceVersion: 1,
              createdAt: product.createdAt,
              updatedAt: product.updatedAt,
              priceMinor: 129000,
              status: 'INACTIVE',
              imageUrl: image.url,
            } satisfies Detail['skus'][number],
          ],
        },
        { status: 201 },
      );
    }),
  );
  await draft();
  expect(screen.getByText('家電', { selector: 'option' })).toBeDisabled();
  click('新增圖片');
  change(/圖片網址 1/, image.url);
  expect(screen.getByLabelText('主圖')).toBeChecked();
  click('新增圖片');
  change(/圖片網址 2/, 'https://example.org/b');
  fireEvent.click(screen.getAllByText('下移')[0]!);
  expect(screen.getByLabelText(/圖片網址 2/)).toHaveValue(image.url);
  fireEvent.click(screen.getAllByText('移除')[0]!);
  click('新增屬性');
  change(/屬性名稱/, '顏色');
  click('新增規格');
  change(/貨號/, 'A');
  change(/顏色/, '黑');
  change(/售價/, '1290');
  click('可售');
  click('建立草稿');
  await screen.findByText('商品已建立為草稿，買家還看不到。');
  expect(body).toEqual({
    title: 'Nova',
    description: '',
    brand: null,
    categoryId: 'leaf',
    images: [image],
    skus: [
      {
        skuCode: 'A',
        priceMinor: 129000,
        currency: 'TWD',
        status: 'INACTIVE',
        attributes: [{ name: '顏色', value: '黑' }],
        imageUrl: null,
      },
    ],
  });
  expect(get).not.toHaveBeenCalled();
  expect(screen.getByText('NT$1,290')).toBeVisible();
  expect(screen.getByText('停售')).toBeVisible();
  const img = screen.getByAltText('Nova / 黑');
  expect(img).toHaveAttribute('referrerpolicy', 'no-referrer');
  fireEvent.error(img);
  fireEvent.error(img);
  expect(img.getAttribute('src')).toMatch(/^data:/);
});
it('字數、控制字元、價格邊界與重複組合', () => {
  const data = normalize({ ...basics(product), title: ' 😀'.trim().repeat(200) + ' ' });
  const row = {
    skuCode: 'A',
    values: ['黑'],
    price: '100000000',
    status: 'ACTIVE' as const,
    imageUrl: '',
  };
  const specs: Specs = { names: ['顏色'], rows: [row] };
  expect(validate(data, specs)).toEqual({});
  for (const price of ['0', '1.2', '1e3', '100000001', '-1', ' 1'])
    expect(
      validate(data, { ...specs, rows: [{ ...row, price }] })['skus[0].priceMinor'],
    ).toBeTruthy();
  expect(validate({ ...data, title: 'a\tb' }, specs).title).toBeTruthy();
  expect(
    validate(
      { ...data, title: data.title + '多', images: [{ ...image, url: 'http://x' }] },
      { ...specs, rows: [row, { ...row, skuCode: 'a' }] },
    ),
  ).toMatchObject({
    title: expect.any(String),
    'images[0].url': expect.any(String),
    'skus[1].skuCode': '貨號重複。',
    'skus[1]': '有兩個規格的屬性完全相同。',
  });
});
it('SKU 衝突依 field 定位，沒有 field 時不猜測，貨號可查詢', async () => {
  let calls = 0;
  server.use(
    http.post(products, () =>
      problem('SKU_CODE_EXISTS', 409, ++calls === 1 ? 'skus[0].skuCode' : undefined),
    ),
  );
  await draft();
  click('新增規格');
  change(/貨號/, 'A');
  change(/售價/, '1');
  click('建立草稿');
  await screen.findByText(/貨號已被使用/);
  expect(screen.getByLabelText(/貨號/)).toHaveFocus();
  expect(screen.getByText('查詢貨號')).toHaveAttribute('href', '/products?skuCode=A');
  click('建立草稿');
  await waitFor(() =>
    expect(screen.getByLabelText(/貨號/)).not.toHaveAttribute('aria-invalid', 'true'),
  );
  expect(screen.getByText(/貨號已被使用/)).toBeVisible();
});
it('建立斷線保留輸入且不自動重送，離頁與重新整理有提示', async () => {
  const post = vi.fn(() => HttpResponse.error());
  server.use(http.post(products, post));
  await draft();
  click('建立草稿');
  await screen.findByText('請先到商品清單查看最新的草稿。');
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
  click('取消');
  expect(confirm).toHaveBeenCalledOnce();
  expect(screen.getByLabelText(/名稱/)).toHaveValue(' Nova ');
  expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(false);
  expect(post).toHaveBeenCalledOnce();
});
it('編輯保留原非葉分類，完整取代，版本相同顯示無變更', async () => {
  let body: unknown;
  const current: Detail = { ...product, categoryId: 'root' };
  server.use(
    http.get(detail, () => HttpResponse.json(current)),
    http.put(detail, async ({ request }) => {
      body = await request.json();
      return HttpResponse.json(current);
    }),
  );
  await edit();
  expect(screen.getByText('家電（目前的分類）')).toBeEnabled();
  click('儲存');
  await screen.findByText('內容沒有變更。');
  expect(body).toEqual({ ...basics(current), expectedVersion: 2 });
});
it('封存只可修改分類，其餘照原值送回', async () => {
  const current: Detail = {
    ...product,
    categoryId: 'root',
    status: 'ARCHIVED',
    description: ' 原文 ',
    images: [image],
  };
  let body: unknown;
  server.use(
    http.get(detail, () => HttpResponse.json(current)),
    http.put(detail, async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({ ...current, categoryId: 'leaf', version: 3 });
    }),
  );
  open();
  fireEvent.click(await screen.findByText('更改分類'));
  await screen.findByText('家電 > 耳機');
  expect(screen.queryByLabelText(/名稱/)).toBeNull();
  change(/分類/, 'leaf');
  click('儲存');
  await screen.findByText(/搜尋結果約數秒後更新/);
  expect(body).toEqual({ ...basics(current), categoryId: 'leaf', expectedVersion: 2 });
});
it('上架中不可清除既有主圖，取消與導覽都要確認', async () => {
  server.use(
    http.get(detail, () => HttpResponse.json({ ...product, status: 'ACTIVE', images: [image] })),
  );
  await edit();
  click('移除');
  click('儲存');
  await screen.findByText(/上架中的商品必須有主圖/);
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
  click('返回商品清單');
  click('取消');
  expect(confirm).toHaveBeenCalledTimes(2);
  expect(screen.getByText('儲存')).toBeVisible();
});
it('編輯途中 403 保留輸入', async () => {
  server.use(http.put(detail, () => problem('FORBIDDEN', 403)));
  await edit();
  change(/名稱/, '我的');
  click('儲存');
  await screen.findByText('你沒有權限執行這個操作。');
  expect(screen.getByLabelText(/名稱/)).toHaveValue('我的');
});
it('衝突重讀失敗先禁止重送，顯示全部差異，連續衝突只用確認過的版本', async () => {
  const bodies: unknown[] = [];
  const current: Detail = {
    ...product,
    version: 4,
    title: '他人',
    brand: '別人的品牌',
    description: '另一段',
    images: [image],
    categoryId: 'root',
  };
  await edit();
  server.use(
    http.get(detail, () => HttpResponse.error(), { once: true }),
    http.get(detail, () => HttpResponse.json(current)),
    http.put(detail, async ({ request }) => {
      bodies.push(await request.json());
      return problem('VERSION_CONFLICT');
    }),
  );
  change(/名稱/, '我的');
  change(/品牌/, '');
  click('儲存');
  await screen.findByText('無法載入最新內容。');
  expect(screen.queryByText(retry)).toBeNull();
  click('重試');
  await screen.findByText('別人的品牌');
  expect(screen.getByText('另一段')).toBeVisible();
  expect(screen.getByText(/（主圖）https/)).toBeVisible();
  expect(screen.getByText('家電 (root)')).toBeVisible();
  expect(screen.getByLabelText(/名稱/)).toHaveValue('我的');
  expect(bodies).toHaveLength(1);
  server.use(
    http.get(detail, () => HttpResponse.json({ ...current, status: 'ARCHIVED', version: 5 })),
  );
  click(retry);
  await screen.findByText('這個商品已封存，只能更改分類。');
  expect(screen.queryByText(retry)).toBeNull();
  expect(bodies).toEqual(
    [2, 4].map((expectedVersion) => ({
      ...basics(product),
      title: '我的',
      brand: null,
      expectedVersion,
    })),
  );
  click('關閉');
  await screen.findByText('更改分類');
});
it.each(['Nova', '新名稱'])('寫入斷線後重讀與輸入相同，只能關閉（%s）', async (title) => {
  await edit();
  const put = vi.fn(() => HttpResponse.error());
  server.use(
    http.get(detail, () => HttpResponse.json({ ...product, title, version: 3 })),
    http.put(detail, put),
  );
  change(/名稱/, title);
  click('儲存');
  await screen.findByText('目前的內容與你輸入的相同，不需要再送一次。');
  expect(screen.queryByText(retry)).toBeNull();
  expect(screen.queryByText('放棄我的變更')).toBeNull();
  expect(screen.queryByText(/你要修改的欄位沒有被改動/)).toBeNull();
  click('關閉');
  await screen.findByRole('heading', { name: title });
  expect(put).toHaveBeenCalledOnce();
});

it('版本衝突但基本資料無差異，仍可選擇重送', async () => {
  await edit();
  server.use(
    http.get(detail, () => HttpResponse.json({ ...product, version: 3 })),
    http.put(detail, () => problem('VERSION_CONFLICT')),
  );
  click('儲存');
  await screen.findByText('你要修改的欄位沒有被改動，商品的其他內容已更新。');
  expect(screen.getByText(retry)).toBeVisible();
});

it('歷史紀錄仍有建立標記時，已上架商品不顯示草稿提示', async () => {
  server.use(http.get(detail, () => HttpResponse.json({ ...product, status: 'ACTIVE' })));
  renderApp({ pathname: '/products/p', state: { created: true } }, (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ permissions: [read] })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
  await screen.findByText('狀態：上架中');
  expect(screen.queryByText('商品已建立為草稿，買家還看不到。')).toBeNull();
});

it('只有屬性名稱時提醒但不阻擋建立，新增規格後隱藏提醒', async () => {
  await draft();
  click('新增屬性');
  change(/屬性名稱/, '顏色');
  expect(screen.getByText(/請先新增規格或移除屬性/)).toBeVisible();
  click('新增規格');
  expect(screen.queryByText(/請先新增規格或移除屬性/)).toBeNull();
  click('移除');
  server.use(http.post(products, () => HttpResponse.json(product, { status: 201 })));
  click('建立草稿');
  await screen.findByText('商品已建立為草稿，買家還看不到。');
});

it('寫入斷線重讀有差異，手動重送後以回應更新下一次版本', async () => {
  const versions: number[] = [];
  await edit();
  server.use(
    http.get(detail, () => HttpResponse.json({ ...product, title: '其他名稱', version: 3 })),
    http.put(detail, async ({ request }) => {
      const { expectedVersion } = (await request.json()) as { expectedVersion: number };
      versions.push(expectedVersion);
      return versions.length === 1
        ? HttpResponse.error()
        : HttpResponse.json({ ...product, version: 4 });
    }),
  );
  click('儲存');
  await screen.findByText('其他名稱');
  expect(screen.getByText('Nova')).toBeVisible();
  expect(versions).toEqual([2]);
  click(retry);
  await screen.findByText(/搜尋結果約數秒後更新/);
  click('編輯');
  await screen.findByText('家電 > 耳機');
  click('儲存');
  await screen.findByText('內容沒有變更。');
  expect(versions).toEqual([2, 3, 4]);
});

it('背景重讀不改寫編輯中的內容與版本', async () => {
  await edit();
  const get = vi.fn(() => HttpResponse.json({ ...product, title: '他人', version: 9 }));
  let body: unknown;
  server.use(
    http.get(detail, get),
    http.put(detail, async ({ request }) => {
      body = await request.json();
      return problem('VERSION_CONFLICT');
    }),
  );
  change(/名稱/, '我的');
  await act(async () => {
    onlineManager.setOnline(false);
    onlineManager.setOnline(true);
  });
  await waitFor(() => expect(get).toHaveBeenCalledOnce());
  expect(screen.getByLabelText(/名稱/)).toHaveValue('我的');
  click('儲存');
  await screen.findByText('他人');
  expect(body).toEqual({ ...basics(product), title: '我的', expectedVersion: 2 });
  click('放棄我的變更');
  await screen.findByRole('heading', { name: '他人' });
});

it.each([
  ['CATEGORY_NOT_LEAF', 409, '這個分類底下已有子分類，請改選最下層的分類。'],
  ['INVALID_REQUEST', 400, '這個分類已不存在，請重新選擇。'],
] as const)('分類失效 %s 重新載入並保留其他輸入', async (code, status, message) => {
  await draft();
  const reload = vi.fn(() => HttpResponse.json([root]));
  server.use(
    http.get(categories, reload),
    http.post(products, () => problem(code, status, 'categoryId')),
  );
  click('建立草稿');
  await screen.findByText(message);
  await waitFor(() => expect(reload).toHaveBeenCalledOnce());
  expect(screen.getByLabelText(/分類/)).toHaveValue('');
  expect(screen.getByLabelText(/名稱/)).toHaveValue(' Nova ');
});

it('後端圖片錯誤依欄位定位，允許中文網域直接預覽', async () => {
  server.use(http.post(products, () => problem('INVALID_REQUEST', 400, 'images[0].url')));
  await draft();
  click('新增圖片');
  change(/圖片網址 1/, 'https://示例.example/a');
  click('建立草稿');
  await screen.findByText('圖片網址不符合規定，請使用公開的 https 網址。');
  expect(screen.getByLabelText(/圖片網址 1/)).toHaveFocus();
});

it('商品讀取失敗重試後，原本沒有圖片的上架商品可編輯', async () => {
  server.use(
    http.get(detail, () => problem('SERVICE_UNAVAILABLE', 503), { once: true }),
    http.get(detail, () => HttpResponse.json({ ...product, status: 'ACTIVE' })),
    http.put(detail, () => HttpResponse.json({ ...product, status: 'ACTIVE', version: 3 })),
  );
  open();
  await screen.findByText('無法載入商品。');
  expect(screen.queryByText('編輯')).toBeNull();
  click('重試');
  fireEvent.click(await screen.findByText('編輯'));
  await screen.findByText('家電 > 耳機');
  change(/品牌/, '新品牌');
  click('儲存');
  await screen.findByText(/搜尋結果約數秒後更新/);
});
