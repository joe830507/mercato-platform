import { errorMessage } from '../../shared/apiError';
import { errorCode } from './api';

/** 共用訊息沒有涵蓋的 `code`。 */
const extra: Record<string, string> = {
  UNAUTHENTICATED: '登入已逾時，請重新登入。',
  ACCOUNT_NOT_ACTIVE: '這個帳號目前無法使用，請聯絡管理員。',
};

/** 依 `code` 決定訊息；`overrides` 放各操作的專屬文案。 */
export function failureMessage(
  error: unknown,
  overrides: Record<string, string | undefined> = {},
): string {
  const code = errorCode(error) ?? '';
  return overrides[code] ?? extra[code] ?? errorMessage(error);
}
