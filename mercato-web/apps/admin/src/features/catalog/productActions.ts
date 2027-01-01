import type { Detail, NewSku, ProductAction, Sku } from './api';
import { statuses, type Specs } from './productForm';

export const labels = {
  add: '新增規格',
  edit: '編輯規格',
  price: '改價',
  publish: '上架',
  unpublish: '下架',
  archive: '封存',
  activate: '恢復可售',
  deactivate: '停售',
};
export const money = (minor: number) => 'NT$' + (minor / 100).toLocaleString('zh-TW');
export const activeCount = (p: Detail) => p.skus.filter((s) => s.status === 'ACTIVE').length;
export const writable = (p: Detail) => Object.hasOwn(statuses, p.status) && p.status !== 'ARCHIVED';
export const knownSku = (s: Sku) => s.status === 'ACTIVE' || s.status === 'INACTIVE';
export function addBlocked(p: Detail) {
  if (p.skus.length >= 100) return '已達 100 個規格上限（含停售）。';
  if (p.skus.length === 1 && !p.skus[0]!.attributes.length)
    return '請先編輯現有規格並加上屬性，才能新增第二個規格。';
}
export function initialSpecs(p: Detail, action: ProductAction): Specs {
  const sku = action.sku;
  const names = (sku ?? p.skus[0])?.attributes.map((a) => a.name) ?? [];
  return {
    names,
    rows: [
      {
        skuCode: sku?.skuCode ?? '',
        imageUrl: sku?.imageUrl ?? '',
        values: names.map((_, i) => sku?.attributes[i]?.value ?? ''),
        price: action.kind === 'edit' ? String(action.sku.priceMinor / 100) : '',
        status: sku?.status ?? 'ACTIVE',
      },
    ],
  };
}
export const messages: Record<string, string> = {
  SKU_SPEC_NAMES_MISMATCH: '屬性名稱必須和這個商品的其他規格相同。',
  SKU_SPEC_DUPLICATE: '這個商品已有相同的規格，可能是停售中的規格。',
  NO_ACTIVE_SKU: '至少需要一個可售規格才能上架。',
  PRIMARY_IMAGE_REQUIRED: '請先設定主圖再上架。',
  LAST_ACTIVE_SKU:
    '這是上架中商品的最後一個可售規格，不能停售。請先讓其他規格恢復可售，或先下架商品。',
};
export function success(action: ProductAction, result: Detail, input: NewSku) {
  const updated = result.skus.find((s) => s.skuId === action.sku?.skuId);
  const message =
    action.kind === 'price' && updated
      ? updated.skuCode + ' 的售價已改為 ' + money(updated.priceMinor) + '。'
      : action.kind === 'add'
        ? '已新增規格 ' +
          (result.skus.find((s) => s.skuCode.toLowerCase() === input.skuCode.toLowerCase())
            ?.skuCode ?? input.skuCode) +
          '。'
        : action.kind === 'edit'
          ? '已儲存。'
          : '已' + labels[action.kind] + '。';
  return message + '商品頁與結帳立即生效，搜尋結果約數秒後更新。';
}

export function compareAction(
  original: Detail,
  latest: Detail,
  action: ProductAction,
  input: NewSku,
) {
  const { kind, sku } = action;
  const current = latest.skus.find((s) =>
    kind === 'add'
      ? s.skuCode.toLowerCase() === input.skuCode.toLowerCase()
      : s.skuId === sku?.skuId,
  );
  const rows: { label: string; current: string; input: string }[] = [];
  function difference(label: string, now: string, wanted: string) {
    if (now !== wanted) rows.push({ label, current: now, input: wanted });
  }
  let applicable = writable(latest) && (!sku || (!!current && knownSku(current)));
  let matched = false;
  let description = '';
  if (kind === 'add' || kind === 'edit') {
    if (kind === 'add') applicable = applicable && !current && !addBlocked(latest);
    difference('貨號', current?.skuCode ?? '', input.skuCode);
    const attrs = current?.attributes ?? [];
    for (let i = 0; i < Math.max(attrs.length, input.attributes.length); i++) {
      difference('屬性名稱 ' + (i + 1), attrs[i]?.name ?? '', input.attributes[i]?.name ?? '');
      difference('屬性值 ' + (i + 1), attrs[i]?.value ?? '', input.attributes[i]?.value ?? '');
    }
    difference('規格圖網址', current?.imageUrl ?? '', input.imageUrl ?? '');
    if (kind === 'add') {
      difference('售價', current ? money(current.priceMinor) : '', money(input.priceMinor));
      difference(
        '規格狀態',
        current ? skuLabel(current) : '',
        input.status === 'ACTIVE' ? '可售' : '停售',
      );
    }
    matched = !!current && !rows.length;
  } else if (kind === 'price') {
    if (current) {
      if (current.priceMinor !== sku.priceMinor)
        description = '售價已由 ' + money(sku.priceMinor) + ' 改為 ' + money(current.priceMinor);
      difference('售價', money(current.priceMinor), money(input.priceMinor));
      matched = !rows.length;
    }
  } else {
    const target = {
      publish: 'ACTIVE',
      unpublish: 'INACTIVE',
      archive: 'ARCHIVED',
      activate: 'ACTIVE',
      deactivate: 'INACTIVE',
    } as const;
    const status = sku ? current?.status : latest.status;
    matched = status === target[kind];
    applicable = applicable && !matched && (kind !== 'unpublish' || latest.status === 'ACTIVE');
    difference(
      '商品狀態',
      statuses[latest.status] ?? latest.status,
      sku ? statuses[original.status] : statuses[target[kind]],
    );
    difference('名稱', latest.title, original.title);
    difference('可售規格數', String(activeCount(latest)), String(activeCount(original)));
    if (current) difference('規格狀態', skuLabel(current), kind === 'activate' ? '可售' : '停售');
    description =
      '開啟時：' +
      original.title +
      '（' +
      statuses[original.status] +
      '），可售規格數：' +
      activeCount(original) +
      '。目前商品：' +
      latest.title +
      '（' +
      (statuses[latest.status] ?? latest.status) +
      '），可售規格數：' +
      activeCount(latest) +
      (current ? '，規格狀態：' + skuLabel(current) : '');
  }
  if (kind === 'add' && current && !matched) description = '商品已有這個貨號，請確認規格內容。';
  if (sku && !current) description = '找不到這個規格。';
  else if (latest.status === 'ARCHIVED' && !matched) description = '這個商品已封存。';
  else if (kind === 'add' && !current && addBlocked(latest)) description = addBlocked(latest)!;
  return { rows, applicable, matched, description, current };
}
function skuLabel(sku: Sku) {
  return sku.status === 'ACTIVE' ? '可售' : sku.status === 'INACTIVE' ? '停售' : sku.status;
}
