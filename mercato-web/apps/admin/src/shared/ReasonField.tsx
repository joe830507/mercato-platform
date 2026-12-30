import { TextInput, type TextInputProps } from '@mantine/core';
import type { ClipboardEvent } from 'react';

import { REASON_MAX, reasonLength } from './reason';

/**
 * 共用的單行「變更原因」欄位，搭配 `reasonSchema`（React Hook Form 用 `Controller`）。
 * 刻意不設 `maxLength`：它以 UTF-16 計算，還會無聲截斷貼上的內容。
 */
export function ReasonField({
  value,
  onChange,
  ...props
}: Omit<TextInputProps, 'value' | 'onChange' | 'maxLength'> & {
  value: string;
  onChange: (value: string) => void;
}) {
  // 單行輸入框會直接丟掉貼上的換行，改成轉為空白。
  function paste(event: ClipboardEvent<HTMLInputElement>) {
    const text = event.clipboardData.getData('text');
    if (!/[\r\n]/.test(text) || props.readOnly) {
      return;
    }
    event.preventDefault();
    const { selectionStart, selectionEnd } = event.currentTarget;
    const start = selectionStart ?? value.length;
    onChange(
      value.slice(0, start) +
        text.replace(/\r\n|\r|\n/g, ' ') +
        value.slice(selectionEnd ?? start),
    );
  }

  return (
    <TextInput
      label="原因"
      required
      {...props}
      description={`${reasonLength(value)} / ${REASON_MAX}`}
      value={value}
      onChange={(event) => onChange(event.currentTarget.value)}
      onPaste={paste}
    />
  );
}
