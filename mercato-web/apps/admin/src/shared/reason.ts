import { z } from 'zod';

export const REASON_MIN = 5;
export const REASON_MAX = 500;

/** 去除前後空白後的 Unicode code point 數；`value.length` 是 UTF-16，不可使用。 */
export function reasonLength(value: string): number {
  return Array.from(value.trim()).length;
}

/** 表單用的「變更原因」規則（UI Spec 2.4）；解析結果已去除前後空白，可直接送出。 */
export const reasonSchema = z
  .string()
  .transform((value) => value.trim())
  .superRefine((value, context) => {
    const length = reasonLength(value);
    const message =
      length === 0
        ? '請填寫原因。'
        : /\p{Cc}/u.test(value)
          ? '原因不可包含控制字元。'
          : length < REASON_MIN
            ? `原因至少需要 ${REASON_MIN} 個字元。`
            : length > REASON_MAX
              ? `原因不可超過 ${REASON_MAX} 個字元。`
              : undefined;
    if (message) {
      context.addIssue({ code: 'custom', message });
    }
  });
