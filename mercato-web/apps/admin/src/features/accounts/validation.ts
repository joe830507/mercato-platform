import { reasonSchema } from '../../shared/reason';

/** 回傳錯誤訊息；符合規則時為 `undefined`。 */
export function reasonError(value: string): string | undefined {
  return reasonSchema.safeParse(value).error?.issues[0]?.message;
}

const length = (value: string) => Array.from(value.trim()).length;

export function emailError(value: string): string | undefined {
  if (!value.trim()) {
    return '請輸入 Email。';
  }
  // 只擋明顯的格式錯誤，其餘由後端判斷。
  if (length(value) > 256 || !/^[^\s@]+@[^\s@]+$/.test(value.trim())) {
    return 'Email 格式不正確。';
  }
  return undefined;
}

export function displayNameError(value: string): string | undefined {
  return length(value) > 128 ? '姓名不可超過 128 個字元。' : undefined;
}
