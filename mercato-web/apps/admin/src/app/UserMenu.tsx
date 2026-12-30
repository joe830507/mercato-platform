import { Button, Group, Menu, Modal, Stack, Text } from '@mantine/core';
import { useMutation } from '@tanstack/react-query';
import { useState } from 'react';

import { useApi } from '../api/context';
import { useAuth } from '../auth/authContext';
import { ApiError, errorMessage } from '../shared/apiError';
import { ApiErrorAlert } from '../shared/ApiErrorAlert';

const REVOKE_TIMEOUT_MS = 30_000;

function revokeFailureMessage(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '無法確認是否已登出所有裝置，請再試一次。';
  }
  if (error.code === 'RATE_LIMITED' || error.code === 'FORBIDDEN') {
    return errorMessage(error);
  }
  return '無法登出所有裝置，其他裝置可能仍在登入中。請再試一次。';
}

/** 右上角使用者選單：「登出」與「登出所有裝置」。 */
export function UserMenu({ name, canRevoke }: { name: string; canRevoke: boolean }) {
  const api = useApi();
  const { logout } = useAuth();
  const [confirming, setConfirming] = useState(false);
  const revoke = useMutation({
    mutationFn: async () => {
      const { response, error } = await api.POST('/api/v1/admin/me/sessions/revoke-all', {
        signal: AbortSignal.timeout(REVOKE_TIMEOUT_MS),
        parseAs: 'text',
      });
      // 只有 202 代表已記錄撤銷。
      if (response.status !== 202) {
        throw new ApiError(response, parseJson(error));
      }
    },
    onSuccess: () => logout('signed-out-all'),
  });
  const busy = revoke.isPending || revoke.isSuccess;

  function close() {
    setConfirming(false);
    revoke.reset();
  }

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <Button variant="subtle">{name}</Button>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item onClick={() => void logout()}>登出</Menu.Item>
          {canRevoke && <Menu.Item onClick={() => setConfirming(true)}>登出所有裝置</Menu.Item>}
        </Menu.Dropdown>
      </Menu>
      <Modal
        opened={confirming}
        onClose={close}
        title="登出所有裝置？"
        closeOnClickOutside={!busy}
        closeOnEscape={!busy}
        withCloseButton={false}
      >
        <Stack>
          <Text>這個裝置會立刻登出；其他裝置最長約 5 分鐘後失效。</Text>
          {revoke.isError && (
            <ApiErrorAlert error={revoke.error} message={revokeFailureMessage(revoke.error)} />
          )}
          <Group justify="flex-end">
            <Button variant="default" onClick={close} disabled={busy}>
              取消
            </Button>
            <Button color="red" onClick={() => revoke.mutate()} disabled={busy}>
              登出所有裝置
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}

function parseJson(body: unknown): unknown {
  if (typeof body !== 'string') {
    return body;
  }
  try {
    return JSON.parse(body);
  } catch {
    return undefined;
  }
}
