import { Alert, Button, Group, Modal, NativeSelect, Stack, Text } from '@mantine/core';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type FormEvent } from 'react';

import { useApi } from '../../api/context';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { reasonSchema } from '../../shared/reason';
import { ReasonField } from '../../shared/ReasonField';
import { isAvailable, performAction, type AccountAction, type ActionResult, type Can } from './actions';
import {
  actionErrors,
  actionText,
  assignWarning,
  completedState,
  successMessage,
} from './actionText';
import {
  accountDetailKey,
  accountListsKey,
  AccountError,
  errorCode,
  isUnconfirmed,
  useStaffRoles,
  type AccountDetail,
} from './api';
import { failureMessage } from './messages';
import { reasonError } from './validation';

/** 這些失敗代表畫面上的資料可能過期，要重新讀取。 */
const STALE_CODES = ['INVALID_STATUS_TRANSITION', 'LAST_SUPER_ADMIN', 'NOT_FOUND'];

export function ActionDialog({
  action,
  account,
  can,
  selfId,
  onClose,
  onDone,
  reload,
}: {
  action: AccountAction;
  account: AccountDetail;
  can: Can;
  selfId: string | undefined;
  onClose: () => void;
  onDone: (message: string) => void;
  /** 重新讀取帳號詳情；失敗時回傳 `undefined`。 */
  reload: () => Promise<AccountDetail | undefined>;
}) {
  const api = useApi();
  const queryClient = useQueryClient();
  const reasonId = useId();
  const roleInputId = useId();
  const [reason, setReason] = useState('');
  const [roleId, setRoleId] = useState('');
  const [touched, setTouched] = useState(false);
  const [submitted, setSubmitted] = useState(false);
  /** 無法確認上次是否完成；重新讀取成功前不提供再次送出。 */
  const [unverified, setUnverified] = useState(false);
  const [reloading, setReloading] = useState(false);
  // 開啟時的文字固定下來，避免操作中資料更新而換掉標題。
  const [text] = useState(() => actionText(action, account));

  // 重讀途中可能已關閉對話框，這時不可關掉之後開的另一個。
  const open = useRef(false);
  useEffect(() => {
    open.current = true;
    return () => {
      open.current = false;
    };
  }, []);

  /** 重讀後若操作其實已完成，直接顯示目前狀態，不讓人以為失敗。 */
  async function verify(roleId: string) {
    setReloading(true);
    const latest = await reload();
    if (!open.current) {
      return;
    }
    setReloading(false);
    setUnverified(!latest);
    const state = latest && completedState(action, latest, roleId);
    if (state) {
      void queryClient.invalidateQueries({ queryKey: accountListsKey });
      onDone(state);
    }
  }

  const mutation = useMutation({
    mutationFn: (input: { reason: string; roleId: string }) =>
      performAction(api, account.accountId, action, input),
    onSuccess: async (result) => {
      await applyResult(result);
      onDone(successMessage(action, account, result));
    },
    onError: (error, input) => {
      if (action.kind === 'revoke' && errorCode(error) === 'NOT_FOUND') {
        void reload();
        onDone('角色指派狀態已更新，已為你重新載入。');
      } else if (isUnconfirmed(error)) {
        setUnverified(true);
        void verify(input.roleId);
      } else if (STALE_CODES.includes(errorCode(error) ?? '')) {
        void reload();
      }
    },
  });

  /** 先用回應更新畫面，再於背景重讀。 */
  async function applyResult(result: ActionResult) {
    const key = accountDetailKey(account.accountId);
    // 進行中的舊讀取不可蓋掉新結果。
    await queryClient.cancelQueries({ queryKey: key });
    queryClient.setQueryData<AccountDetail>(key, (current) => {
      if (!current) {
        return current;
      }
      if (result.type === 'account') {
        const next = { ...result.account };
        delete next.warnings;
        return next;
      }
      if (result.type === 'assigned') {
        const others = current.roleAssignments.filter(
          (a) => a.assignmentId !== result.assignment.assignmentId,
        );
        return { ...current, roleAssignments: [...others, result.assignment] };
      }
      if (result.type === 'revoked') {
        return {
          ...current,
          roleAssignments: current.roleAssignments.filter(
            (a) => a.assignmentId !== result.response.assignmentId,
          ),
        };
      }
      return current;
    });
    void queryClient.invalidateQueries({ queryKey: key });
    void queryClient.invalidateQueries({ queryKey: accountListsKey });
  }

  const busy = mutation.isPending || mutation.isSuccess;
  const available = busy || isAvailable(action, account, can, selfId);
  const needsRole = action.kind === 'assign';
  const serverReasonError =
    mutation.error instanceof AccountError &&
    mutation.error.fieldErrors.some((e) => e.field === 'reason');
  const shownReasonError =
    (submitted || touched ? reasonError(reason) : undefined) ??
    (serverReasonError ? '原因不符合規則。' : undefined);
  const roleError = submitted && needsRole && !roleId ? '請選擇角色。' : undefined;

  function submit(event: FormEvent) {
    event.preventDefault();
    if (busy || unverified) {
      return;
    }
    setSubmitted(true);
    if (needsRole && !roleId) {
      document.getElementById(roleInputId)?.focus();
      return;
    }
    const parsed = reasonSchema.safeParse(reason);
    if (!parsed.success) {
      document.getElementById(reasonId)?.focus();
      return;
    }
    mutation.mutate({ reason: parsed.data, roleId });
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={text.title}
      closeOnClickOutside={!busy}
      closeOnEscape={!busy}
      withCloseButton={false}
    >
      <form noValidate onSubmit={submit}>
        <Stack>
          {text.lines.map((line) => (
            <Text key={line} size="sm">
              {line}
            </Text>
          ))}
          {needsRole && (
            <RoleSelect
              id={roleInputId}
              account={account}
              value={roleId}
              error={roleError}
              disabled={busy}
              onChange={setRoleId}
            />
          )}
          <ReasonField
            id={reasonId}
            label={text.reasonLabel}
            value={reason}
            readOnly={busy}
            error={shownReasonError}
            onChange={(value) => {
              setReason(value);
              if (serverReasonError) {
                mutation.reset();
              }
            }}
            onBlur={() => reason && setTouched(true)}
          />
          <Text size="sm" c="dimmed">
            請勿填寫密碼或其他敏感資料。
          </Text>
          {mutation.isError && (
            <ApiErrorAlert
              error={mutation.error}
              message={failureMessage(
                isUnconfirmed(mutation.error) ? new Error('NETWORK') : mutation.error,
                actionErrors(action),
              )}
            />
          )}
          {unverified && !reloading && (
            <Alert color="yellow">
              <Stack align="flex-start" gap="xs">
                <Text size="sm">無法重新載入最新狀態，載入成功後才能再次送出。</Text>
                <Button variant="default" onClick={() => void verify(roleId)}>
                  重新載入
                </Button>
              </Stack>
            </Alert>
          )}
          {!available && <Text size="sm">目前的狀態或權限無法執行這個操作。</Text>}
          <Group justify="flex-end">
            <Button variant="default" onClick={onClose} disabled={busy}>
              {available ? '取消' : '關閉'}
            </Button>
            {available && (!unverified || reloading) && (
              <Button type="submit" disabled={busy || reloading}>
                {busy || reloading ? '處理中…' : text.confirm}
              </Button>
            )}
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}

function RoleSelect({
  id,
  account,
  value,
  error,
  disabled,
  onChange,
}: {
  id: string;
  account: AccountDetail;
  value: string;
  error: string | undefined;
  disabled: boolean;
  onChange: (roleId: string) => void;
}) {
  const query = useStaffRoles();
  const roles = query.data ?? [];
  const assigned = new Set(account.roleAssignments.map((a) => a.roleId));
  const warning = assignWarning(
    roles.find((role) => role.roleId === value)?.roleCode,
    account.displayName ?? '這個帳號',
  );

  return (
    <Stack gap="xs">
      {query.isError && (
        <LoadErrorAlert
          title="無法載入角色清單。"
          error={query.error}
          retrying={query.isFetching}
          onRetry={() => void query.refetch()}
        />
      )}
      <NativeSelect
        id={id}
        label="選擇角色"
        value={value}
        error={error}
        disabled={disabled}
        data={[
          { value: '', label: query.isPending ? '載入中' : '請選擇' },
          ...roles.map((role) => ({
            value: role.roleId,
            label: `${role.roleCode} － ${role.displayName}${assigned.has(role.roleId) ? '（已指派）' : ''}`,
          })),
        ]}
        onChange={(event) => onChange(event.currentTarget.value)}
      />
      <Text size="sm">授權範圍：全平台（PLATFORM）</Text>
      {warning && <Text size="sm">{warning}</Text>}
    </Stack>
  );
}
