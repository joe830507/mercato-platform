import { CatalogError, type Basics, type Category, type Detail, type NewSku } from './api';

export const statuses = { DRAFT: '草稿', ACTIVE: '上架中', INACTIVE: '已下架', ARCHIVED: '已封存' };
export const primaryRequired = '上架中的商品必須有主圖。請先指定另一張主圖，或先下架。';
const invalidImage = '圖片網址不符合規定，請使用公開的 https 網址。';
const skuErrors: Record<string, string> = {
  SKU_SPEC_NAMES_MISMATCH: '全部規格必須使用相同的屬性名稱。',
  SKU_SPEC_DUPLICATE: '有兩個規格的屬性完全相同。',
  SKU_CODE_EXISTS: '貨號已被使用。如果剛才送出過同一份資料，商品可能已經建立，請用貨號查詢。',
};

export type Row = Pick<NewSku, 'skuCode' | 'status'> & {
  values: string[];
  price: string;
  imageUrl: string;
};
export type Specs = { names: string[]; rows: Row[] };
export type Errors = Record<string, string>;
export const lengthOf = (text: string) => Array.from(text.trim()).length;
export const validUrl = (url: string) => url.trim().startsWith('https://') && lengthOf(url) <= 2048;

export function categoryOptions(categories: Category[]) {
  const byId = new Map(categories.map((c) => [c.categoryId, c]));
  const parents = new Set(categories.map((c) => c.parentId));
  return categories.map(({ categoryId: id }) => {
    const path: string[] = [];
    let item = byId.get(id);
    while (item && path.length < categories.length) {
      path.unshift(item.name);
      item = item.parentId ? byId.get(item.parentId) : undefined;
    }
    return { id, label: path.join(' > '), leaf: !parents.has(id) };
  });
}

export function basics(product?: Detail): Basics {
  if (!product) return { title: '', description: '', brand: null, categoryId: '', images: [] };
  const { title, description, brand, categoryId, images } = product;
  return { title, description, brand, categoryId, images };
}

export function normalize(data: Basics): Basics {
  return {
    ...data,
    title: data.title.trim(),
    description: data.description.trim(),
    brand: data.brand?.trim() || null,
    images: data.images.map(({ url, primary }) => ({ url: url.trim(), primary })),
  };
}

export function toSkus({ names, rows }: Specs): NewSku[] {
  return rows.map((row) => ({
    skuCode: row.skuCode.trim(),
    status: row.status,
    priceMinor: Number(row.price) * 100,
    currency: 'TWD',
    imageUrl: row.imageUrl.trim() || null,
    attributes: names.map((name, i) => ({ name: name.trim(), value: row.values[i]!.trim() })),
  }));
}

export function validate(data: Basics, { names, rows }: Specs, original?: Detail) {
  const errors: Errors = {};
  if (!data.categoryId) errors.categoryId = '請選擇分類。';
  if (original?.status === 'ARCHIVED') return errors;
  if (!data.title || lengthOf(data.title) > 200 || /\p{Cc}/u.test(data.title))
    errors.title = '名稱須為 1 至 200 字，不可含控制字元。';
  if (lengthOf(data.brand ?? '') > 100) errors.brand = '品牌最多 100 字。';
  if (lengthOf(data.description) > 10000) errors.description = '描述最多 10,000 字。';
  if (
    original?.status === 'ACTIVE' &&
    original.images.some((i) => i.primary) &&
    !data.images.length
  )
    errors.images = primaryRequired;
  if (data.images.length && data.images.filter((i) => i.primary).length !== 1)
    errors.images = '請選擇一張主圖。';
  data.images.forEach(({ url }, i) => {
    if (!validUrl(url)) errors['images[' + i + '].url'] = invalidImage;
  });
  return { ...errors, ...validateSpecs({ names, rows }) };
}
export function validPrice(value: string) {
  return /^\d+$/.test(value) && Number(value) >= 1 && Number(value) <= 100000000;
}
export function validateSpecs({ names, rows }: Specs) {
  const errors: Errors = {};
  const keys = names.map((n) => n.trim());
  keys.forEach((name, i) => {
    if (!name || lengthOf(name) > 30) errors['name' + i] = '屬性名稱須為 1 至 30 字。';
    else if (keys.indexOf(name) !== i) errors['name' + i] = '屬性名稱不可重複。';
  });
  const codes = new Set<string>(),
    combinations = new Set<string>();
  rows.forEach((row, i) => {
    const key = 'skus[' + i + ']';
    const code = row.skuCode.trim();
    if (!/^[A-Za-z0-9._-]{1,64}$/.test(code))
      errors[key + '.skuCode'] = '貨號只能使用英文、數字、點、底線與連字號，限 1 至 64 字。';
    else if (codes.has(code.toLowerCase())) errors[key + '.skuCode'] = '貨號重複。';
    codes.add(code.toLowerCase());
    if (!validPrice(row.price))
      errors[key + '.priceMinor'] = '售價須為 1 至 100,000,000 的整數元。';
    if (row.imageUrl.trim() && !validUrl(row.imageUrl)) errors[key + '.imageUrl'] = invalidImage;
    const values = row.values.map((v) => v.trim());
    values.forEach((value, j) => {
      if (!value || lengthOf(value) > 100)
        errors[key + '.attributes[' + j + '].value'] = '屬性值須為 1 至 100 字。';
    });
    const combo = JSON.stringify(values);
    if (combinations.has(combo)) errors[key] = '有兩個規格的屬性完全相同。';
    combinations.add(combo);
  });
  return errors;
}

export function fieldErrors(error: CatalogError, hasImages: boolean) {
  const fields: Errors = {};
  const skuMessage =
    error.code && Object.hasOwn(skuErrors, error.code) ? skuErrors[error.code] : undefined;
  if (error.code === 'CATEGORY_NOT_LEAF')
    fields.categoryId = '這個分類底下已有子分類，請改選最下層的分類。';
  if (error.code === 'PRIMARY_IMAGE_REQUIRED') fields.images = primaryRequired;
  if (skuMessage) {
    for (const { field } of error.fields) {
      const key = field.match(/^skus\[\d+\]/)?.[0];
      if (key) fields[key] = skuMessage;
    }
    if (!Object.keys(fields).length) fields.skus = skuMessage;
  } else if (error.status === 400) {
    for (const { field } of error.fields) {
      if (field === 'categoryId') fields.categoryId = '這個分類已不存在，請重新選擇。';
      else if (field.startsWith('images')) fields[field.replace(/\]$/, '].url')] = invalidImage;
      else if (field.endsWith('.imageUrl')) fields[field] = invalidImage;
      else fields[field.match(/^skus\[\d+\]/)?.[0] ?? field] = '請檢查此欄位。';
    }
    if (!error.fields.length && hasImages) fields.images = invalidImage;
  }
  return fields;
}
