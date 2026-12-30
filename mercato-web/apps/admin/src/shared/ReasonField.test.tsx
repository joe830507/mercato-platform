import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { describe, expect, it } from 'vitest';

import { AppProviders } from '../app/AppProviders';
import { reasonLength, reasonSchema } from './reason';
import { ReasonField } from './ReasonField';

describe('變更原因', () => {
  it.each([
    ['', false],
    ['     ', false],
    ['  一二三四  ', false],
    ['一二三四五', true],
    ['😀'.repeat(4), false],
    ['😀'.repeat(500), true],
    ['字'.repeat(501), false],
    ['前半段\u0000後半段', false],
  ])('%j 是否通過：%s', (value, valid) => {
    expect(reasonSchema.safeParse(value).success).toBe(valid);
  });

  it.each([
    ['   ', '請填寫原因。'],
    ['一二三四', '原因至少需要 5 個字元。'],
    ['字'.repeat(501), '原因不可超過 500 個字元。'],
  ])('錯誤訊息 (%#)', (value, message) => {
    expect(reasonSchema.safeParse(value).error?.issues[0]?.message).toBe(message);
  });

  it('去除前後空白，以 code point 計數', () => {
    expect(reasonLength('  a😀  ')).toBe(2);
    expect(reasonSchema.parse('  一二三四五  ')).toBe('一二三四五');
  });

  it('顯示計數，貼上的換行轉為空白，不截斷', async () => {
    function Controlled() {
      const [value, setValue] = useState('');
      return <ReasonField value={value} onChange={setValue} />;
    }
    render(
      <AppProviders>
        <Controlled />
      </AppProviders>,
    );
    const input = screen.getByRole('textbox', { name: '原因' });

    await userEvent.type(input, ' 離職😀 ');
    expect(screen.getByText('3 / 500')).toBeInTheDocument();
    expect(input).not.toHaveAttribute('maxlength');

    await userEvent.clear(input);
    fireEvent.paste(input, { clipboardData: { getData: () => '第一行\r\n第二行' } });
    expect(input).toHaveValue('第一行 第二行');
  });
});
