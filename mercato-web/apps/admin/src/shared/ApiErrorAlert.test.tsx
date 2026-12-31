import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';

import { ApiErrorAlert, LoadErrorAlert } from './ApiErrorAlert';
import { ApiError, readErrorMessage } from './apiError';

const show = (node: React.ReactNode) => render(<MantineProvider>{node}</MantineProvider>);
const failure = (status: number, code?: string) =>
  new ApiError(new Response(null, { status }), { code, correlationId: 'req_1' });

describe('ApiErrorAlert', () => {
  it('顯示標題，重讀中停用重試按鈕', async () => {
    const onRetry = vi.fn();
    show(<ApiErrorAlert title="無法載入。" error={failure(503)} retrying onRetry={onRetry} />);

    expect(screen.getByRole('alert', { name: '無法載入。' })).toHaveTextContent('錯誤編號：req_1');
    const button = screen.getByRole('button', { name: '處理中…' });
    expect(button).toBeDisabled();
    await userEvent.click(button);
    expect(onRetry).not.toHaveBeenCalled();
  });

  it.each([
    [new Error('NETWORK'), '連線中斷，請稍後再試。'],
    [failure(500, 'INTERNAL_ERROR'), '系統發生錯誤，請稍後再試。'],
    [failure(429), '操作太頻繁，請稍後再試。'],
    [failure(401, 'UNAUTHENTICATED'), '登入已逾時，請重新登入。'],
  ])('讀取失敗不提寫入結果（%#）', (error, message) => {
    expect(readErrorMessage(error)).toBe(message);
  });

  it.each([
    [400, false],
    [401, false],
    [403, false],
    [404, false],
    [429, true],
    [503, true],
  ])('讀取遇到 %i 是否可重試：%s', (status, retryable) => {
    show(
      <LoadErrorAlert title="無法載入。" error={failure(status)} retrying={false} onRetry={vi.fn()} />,
    );
    expect(screen.queryByRole('button', { name: '重試' }) !== null).toBe(retryable);
  });
});
