import { onlineManager, useMutation, useQuery } from '@tanstack/react-query';
import { act, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { ApiProvider } from './ApiProvider';

afterEach(() => onlineManager.setOnline(true));

const offline = () => Promise.reject(new TypeError('Failed to fetch'));

/** 恢復連線，並等 TanStack Query 把暫停中的工作（若有）送完。 */
async function reconnect() {
  await act(async () => {
    onlineManager.setOnline(true);
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
}

describe('離線', () => {
  it('寫入立即失敗，恢復連線後不再送出', async () => {
    const send = vi.fn(offline);
    function Write() {
      const mutation = useMutation({ mutationFn: send });
      return <button onClick={() => mutation.mutate()}>{mutation.status}</button>;
    }
    render(
      <ApiProvider>
        <Write />
      </ApiProvider>,
    );
    onlineManager.setOnline(false);

    await userEvent.click(screen.getByRole('button'));

    expect(await screen.findByRole('button', { name: 'error' })).toBeInTheDocument();
    await reconnect();
    expect(send).toHaveBeenCalledTimes(1);
  });

  it('查詢立即顯示失敗，不停在載入中', async () => {
    const send = vi.fn(offline);
    function Read() {
      return <p>{useQuery({ queryKey: ['offline'], queryFn: send }).status}</p>;
    }
    onlineManager.setOnline(false);
    render(
      <ApiProvider>
        <Read />
      </ApiProvider>,
    );

    expect(await screen.findByText('error')).toBeInTheDocument();
    expect(send).toHaveBeenCalledTimes(1);
  });
});
