import { reasonLength, reasonSchema } from '../../shared/reason';
import { CatalogError } from './api';

export function validateCategory(name: string, reason: string) {
  const length = reasonLength(name);
  const parsed = reasonSchema.safeParse(reason);
  return {
    name: !length ? '請輸入分類名稱。' : length > 100 ? '名稱最多 100 字。' : undefined,
    reason: reason.trim() && !parsed.success ? parsed.error.issues[0]?.message : undefined,
  };
}

export function categoryErrors(error: unknown, deleting: boolean) {
  if (!(error instanceof CatalogError)) return {};
  const code = (field: string) => error.fields.find((e) => e.field === field)?.code;
  const name = code('name');
  const reason = code('reason');
  if (error.code === 'CATEGORY_NAME_EXISTS')
    return { name: '同一層已有相同名稱的分類。', message: '' };
  if (error.code === 'CATEGORY_HAS_CHILDREN') return { message: '請先刪除底下的子分類。' };
  if (error.code === 'CATEGORY_HAS_PRODUCTS')
    return {
      message: deleting
        ? '這個分類底下有商品（含草稿、已下架或已封存），不能刪除。請先把商品移到其他分類。'
        : '這個分類底下有商品，不能新增子分類。請先把商品移到其他分類。',
    };
  if (error.status !== 400) return {};
  if (!name && !reason) return { message: '輸入內容有誤，請檢查後再試。' };
  return {
    name: !name
      ? undefined
      : name === 'REQUIRED' || name === 'TOO_SHORT'
        ? '請輸入分類名稱。'
        : name === 'TOO_LONG'
          ? '名稱最多 100 字。'
          : '請檢查分類名稱。',
    reason: !reason
      ? undefined
      : reason === 'TOO_SHORT'
        ? '原因至少需要 5 個字元。'
        : reason === 'TOO_LONG'
          ? '原因不可超過 500 個字元。'
          : '請檢查原因。',
    message: '',
  };
}
