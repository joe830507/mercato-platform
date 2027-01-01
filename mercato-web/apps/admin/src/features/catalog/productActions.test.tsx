import { fireEvent, screen, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { FakeCurrentStaffProvider } from '../../test/FakeCurrentStaffProvider';
import { fakeStaff } from '../../test/fakeStaff';
import { renderApp } from '../../test/renderApp';
import { server } from '../../test/server';
import type { Detail, Sku } from './api';

const path = '/api/v1/admin/catalog/products/p';
const skuPath = path + '/skus/a';
const read = 'catalog:product:read',
  write = 'catalog:product:write',
  publish = 'catalog:product:publish';
const date = '2026-01-01T00:00:00Z';
const sku: Sku = {
  skuId: 'a',
  skuCode: 'AA',
  attributes: [{ name: '顏色', value: '黑' }],
  specName: '黑',
  priceMinor: 129000,
  currency: 'TWD',
  status: 'ACTIVE',
  imageUrl: null,
  createdAt: date,
  updatedAt: date,
  priceVersion: 1,
};
const product: Detail = {
  productId: 'p',
  sellerId: 's',
  title: 'Nova',
  description: '',
  brand: null,
  categoryId: 'c',
  images: [{ url: 'https://example.org/main', primary: true }],
  skus: [sku],
  status: 'DRAFT',
  version: 2,
  createdAt: date,
  updatedAt: date,
  listedAt: null,
};
const retry = '用我的內容再送一次';
const same = '目前的內容與你輸入的相同，不需要再送一次。';
const problem = (code = 'VERSION_CONFLICT', status = 409) =>
  HttpResponse.json({ code, correlationId: 'trace' }, { status });
let current: Detail;
beforeEach(() => {
  current = product;
  server.use(
    http.get('/api/v1/products/categories', () => HttpResponse.json([])),
    http.get(path, () => HttpResponse.json(current)),
  );
});
afterEach(() => vi.restoreAllMocks());
async function open(permissions = [read, write, publish]) {
  renderApp('/products/p', (children) => (
    <FakeCurrentStaffProvider staff={fakeStaff({ permissions })}>
      {children}
    </FakeCurrentStaffProvider>
  ));
  await screen.findByText('Nova');
}
const button = (name: string) => screen.getByRole('button', { name });
const click = (name: string) => fireEvent.click(button(name));
const change = (label: RegExp, value: string) =>
  fireEvent.change(screen.getByLabelText(label), { target: { value } });
const dialog = () => within(screen.getByRole('dialog'));
const submit = (name: string) => fireEvent.click(dialog().getByRole('button', { name }));
const absent = (name: string) => expect(screen.queryByRole('button', { name })).toBeNull();

it('唯讀使用者看不到任何寫入操作', async () => {
  await open([read]);
  for (const name of ['新增規格', '編輯規格', '改價', '上架', '封存', '停售']) absent(name);
});
it('只有寫入權限可新增但不可發布，固定既有屬性名稱並換算元', async () => {
  current = { ...product, status: 'ACTIVE' };
  let body;
  server.use(
    http.post(path + '/skus', async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({
        ...current,
        version: 3,
        skus: [sku, { ...sku, skuId: 'b', skuCode: 'BB', specName: '白' }],
      });
    }),
  );
  await open([read, write]);
  absent('下架');
  absent('停售');
  click('新增規格');
  absent('新增屬性');
  expect(screen.getByText(/買家會立即看到/)).toBeVisible();
  change(/貨號/, 'BB');
  change(/顏色/, '白');
  change(/售價/, '1.5');
  submit('新增規格');
  expect(screen.getByText(/售價須為/)).toBeVisible();
  change(/售價/, '100000000');
  submit('新增規格');
  await screen.findByText('BB');
  expect(body).toEqual({
    skuCode: 'BB',
    attributes: [{ name: '顏色', value: '白' }],
    priceMinor: 10000000000,
    currency: 'TWD',
    imageUrl: null,
    status: 'ACTIVE',
    expectedVersion: 2,
  });
});
it('單一無屬性規格須先編輯，取消提示且完整 PUT 不含售價和狀態', async () => {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
  current = {
    ...product,
    skus: [{ ...sku, attributes: [], imageUrl: 'https://example.org/old' }],
  };
  let body;
  server.use(
    http.put(skuPath, async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({ ...product, version: 3 });
    }),
  );
  await open();
  expect(screen.getByText(/請先編輯現有規格/)).toBeVisible();
  click('編輯規格');
  click('新增屬性');
  change(/屬性名稱/, '顏色');
  change(/顏色/, '黑');
  change(/規格圖網址/, '');
  click('取消');
  expect(confirm).toHaveBeenCalledWith('有未儲存的變更，確定要離開嗎？');
  click('儲存');
  await screen.findByText('新增規格');
  expect(body).toEqual({
    expectedVersion: 2,
    skuCode: 'AA',
    attributes: sku.attributes,
    imageUrl: null,
  });
});
it('編輯衝突列出未碰過的欄位，封存後無法再送', async () => {
  server.use(
    http.put(skuPath, () => {
      current = {
        ...product,
        version: 3,
        status: 'ARCHIVED',
        skus: [
          {
            ...sku,
            imageUrl: 'https://example.org/new',
            attributes: [{ name: '尺寸', value: '大' }],
          },
        ],
      };
      return problem();
    }),
  );
  await open();
  click('編輯規格');
  change(/貨號/, 'BB');
  click('儲存');
  await screen.findByText('https://example.org/new');
  const table = dialog().getByRole('table');
  for (const text of ['尺寸', '顏色', '大', '黑', 'AA', 'BB'])
    expect(table).toHaveTextContent(text);
  absent(retry);
  click('關閉');
  absent('改價');
});
it('改價驗證整數與 Unicode 原因，重讀失敗後重試，連續衝突均須人工確認', async () => {
  const bodies: unknown[] = [];
  server.use(
    http.post(skuPath + '/price', async ({ request }) => {
      bodies.push(await request.json());
      current = {
        ...product,
        version: 2 + bodies.length,
        skus: [
          {
            ...sku,
            priceMinor: bodies.length === 3 ? 119000 : 129000 + 10000 * bodies.length,
          },
        ],
      };
      if (bodies.length === 1)
        server.use(http.get(path, () => HttpResponse.error(), { once: true }));
      return bodies.length === 3 ? HttpResponse.json(current) : problem();
    }),
  );
  await open();
  click('改價');
  click('確認改價');
  expect(screen.getByText('請輸入新售價。')).toBeVisible();
  change(/新售價/, '1e2');
  change(/原因/, '😀😀😀😀');
  click('確認改價');
  expect(screen.getByText(/請輸入 1 至/)).toBeVisible();
  expect(screen.getByText(/原因至少/)).toBeVisible();
  change(/新售價/, '1190');
  change(/原因/, ' 😀😀😀😀😀 ');
  click('確認改價');
  await screen.findByText('無法載入最新內容。');
  absent(retry);
  click('重試');
  await screen.findByText('售價已由 NT$1,290 改為 NT$1,390');
  expect(bodies).toHaveLength(1);
  click(retry);
  await screen.findByText('售價已由 NT$1,290 改為 NT$1,490');
  click(retry);
  await screen.findByText(/AA 的售價已改為 NT\$1,190/);
  expect(bodies).toEqual(
    [2, 3, 4].map((expectedVersion) => ({
      expectedVersion,
      priceMinor: 119000,
      currency: 'TWD',
      reason: '😀😀😀😀😀',
    })),
  );
});
it.each([true, false])('改價斷線比對重讀結果，相同=%s', async (matched) => {
  const bodies: unknown[] = [];
  server.use(
    http.post(skuPath + '/price', async ({ request }) => {
      bodies.push(await request.json());
      current = {
        ...product,
        version: 3,
        skus: [{ ...sku, priceMinor: matched ? 100 : 200 }],
      };
      return bodies.length === 1 ? HttpResponse.error() : HttpResponse.json(current);
    }),
  );
  await open();
  click('改價');
  change(/新售價/, '1');
  click('確認改價');
  if (matched) {
    await screen.findByText(same);
    absent(retry);
    expect(dialog().queryByRole('table')).toBeNull();
    click('關閉');
  } else {
    await screen.findByText(retry);
    expect(dialog().getByRole('table')).toHaveTextContent('NT$2');
    click(retry);
    await screen.findByText('內容沒有變更。');
  }
  expect(bodies).toEqual(
    (matched ? [2] : [2, 3]).map((expectedVersion) => ({
      expectedVersion,
      priceMinor: 100,
      currency: 'TWD',
    })),
  );
});
it('發布權限可上架、下架、停售、直接恢復及不可逆封存，逐次使用回應版本', async () => {
  const bodies: unknown[] = [];
  for (const [endpoint, status] of [
    ['publish', 'ACTIVE'],
    ['unpublish', 'INACTIVE'],
    ['skus/a/deactivate', 'INACTIVE'],
    ['skus/a/activate', 'INACTIVE'],
    ['archive', 'ARCHIVED'],
  ] as const) {
    server.use(
      http.post(path + '/' + endpoint, async ({ request }) => {
        bodies.push(await request.json());
        current = {
          ...current,
          status,
          version: current.version + 1,
          skus: [{ ...sku, status: endpoint.endsWith('deactivate') ? 'INACTIVE' : 'ACTIVE' }],
        };
        return HttpResponse.json(current);
      }),
    );
  }
  await open([read, publish]);
  absent('改價');
  absent('新增規格');
  click('上架');
  click('確認上架');
  await screen.findByText(/已上架。/);
  click('下架');
  click('確認下架');
  expect(screen.getByText('請填寫原因。')).toBeVisible();
  change(/原因/, '暫時停止銷售');
  click('確認下架');
  await screen.findByText(/已下架。/);
  click('停售');
  click('確認停售');
  await screen.findByText(/已停售。/);
  click('恢復可售');
  await screen.findByText(/已恢復可售。/);
  click('封存');
  expect(screen.getByText(/封存後【無法恢復】/)).toBeVisible();
  change(/原因/, '停止銷售永久封存');
  click('確認封存');
  await screen.findByText(/已封存。/);
  absent('上架');
  absent('封存');
  absent('停售');
  expect(bodies).toEqual([
    { expectedVersion: 2 },
    { expectedVersion: 3, reason: '暫時停止銷售' },
    { expectedVersion: 4 },
    { expectedVersion: 5 },
    { expectedVersion: 6, reason: '停止銷售永久封存' },
  ]);
});

it('新增規格斷線後以貨號確認結果，不再送出', async () => {
  current = { ...product, skus: [] };
  server.use(
    http.post(path + '/skus', () => {
      current = { ...product, version: 3, skus: [{ ...sku, attributes: [] }] };
      return HttpResponse.error();
    }),
  );
  await open();
  click('新增規格');
  change(/貨號/, 'AA');
  change(/售價/, '1290');
  submit('新增規格');
  await screen.findByText(same);
  absent(retry);
  click('關閉');
  expect(screen.getByText('AA')).toBeVisible();
});
it('停售遇到版本衝突，先顯示名稱及可售數，再由後端判定最後一個規格', async () => {
  current = { ...product, status: 'ACTIVE', skus: [sku, { ...sku, skuId: 'b', skuCode: 'BB' }] };
  const bodies: unknown[] = [];
  server.use(
    http.post(skuPath + '/deactivate', async ({ request }) => {
      bodies.push(await request.json());
      current = { ...product, status: 'ACTIVE', title: '新版 Nova', version: 3 };
      return bodies.length === 1 ? problem() : problem('LAST_ACTIVE_SKU');
    }),
  );
  await open();
  fireEvent.click(screen.getAllByRole('button', { name: '停售' })[0]!);
  click('確認停售');
  await screen.findByText(retry);
  expect(dialog().getByRole('table')).toHaveTextContent('新版 Nova');
  expect(dialog().getByRole('table')).toHaveTextContent('可售規格數');
  click(retry);
  await screen.findByText(/最後一個可售規格/);
  expect(bodies).toEqual([{ expectedVersion: 2 }, { expectedVersion: 3 }]);
});
it('封存斷線重讀已封存，只留關閉', async () => {
  server.use(
    http.post(path + '/archive', () => {
      current = { ...product, status: 'ARCHIVED', version: 3 };
      return HttpResponse.error();
    }),
  );
  await open();
  click('封存');
  change(/原因/, '商品永久停產');
  click('確認封存');
  await screen.findByText(same);
  expect(dialog().getAllByRole('button')).toHaveLength(1);
  click('關閉');
  absent('改價');
  absent('新增規格');
  absent('封存');
});
it('寫入收到 FORBIDDEN 保留原因與金額', async () => {
  server.use(http.post(skuPath + '/price', () => problem('FORBIDDEN', 403)));
  await open();
  click('改價');
  change(/新售價/, '100');
  change(/原因/, '調整商品售價');
  click('確認改價');
  await screen.findByText('你沒有權限執行這個操作。');
  expect(screen.getByLabelText(/新售價/)).toHaveValue('100');
  expect(screen.getByLabelText(/原因/)).toHaveValue('調整商品售價');
});

it('貨號重複可前往查詢，錯誤且輸入仍留在表單', async () => {
  server.use(http.put(skuPath, () => problem('SKU_CODE_EXISTS')));
  await open();
  click('編輯規格');
  change(/貨號/, 'BB');
  click('儲存');
  await screen.findByText('這個貨號已被使用。');
  expect(screen.getByText('查詢這個貨號')).toHaveAttribute('href', '/products?skuCode=BB');
  expect(screen.getByLabelText(/貨號/)).toHaveValue('BB');
});
it('下架衝突重讀狀態已改變，只能關閉並保留原因', async () => {
  current = { ...product, status: 'ACTIVE' };
  server.use(
    http.post(path + '/unpublish', () => {
      current = { ...product, status: 'INACTIVE', version: 3 };
      return problem();
    }),
  );
  await open();
  click('下架');
  change(/原因/, '暫停販售檢查');
  click('確認下架');
  await screen.findByText(/目前商品：Nova（已下架）/);
  absent(retry);
  expect(screen.getByLabelText(/原因/)).toHaveValue('暫停販售檢查');
  click('關閉');
  expect(button('上架')).toBeVisible();
});
