import { Anchor, Button, Checkbox, Group, Stack, Text, TextInput, Title } from '@mantine/core';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router';

import { pages } from '../../app/pages';
import { useApi } from '../../api/context';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert } from '../../shared/ApiErrorAlert';
import { reasonSchema } from '../../shared/reason';
import { ReasonField } from '../../shared/ReasonField';
import {
  accountListsKey,
  AccountError,
  errorCode,
  isDenied,
  isUnconfirmed,
  useStaffRoles,
  write,
} from './api';
import { LoadError } from './LoadError';
import { failureMessage } from './messages';
import { handOffSearchEmail } from './searchHandoff';
import { displayNameError, emailError, reasonError } from './validation';

type Field = 'email' | 'displayName' | 'roles' | 'reason';

const FIELDS: Field[] = ['email', 'displayName', 'roles', 'reason'];

const serverFieldMessages: Record<Field, string> = {
  email: 'Email 格式不正確。',
  displayName: '姓名不符合規則。',
  roles: '角色選擇有誤，請重新選擇。',
  reason: '原因不符合規則。',
};

export function AccountCreatePage() {
  const api = useApi();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const current = useCurrentStaff();
  const canSearch = current.status === 'ready' && current.can(...pages.accounts.permissions);
  const roleQuery = useStaffRoles();
  const roles = isDenied(roleQuery.error) ? [] : (roleQuery.data ?? []);

  const [email, setEmail] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [roleIds, setRoleIds] = useState<string[]>([]);
  const [reason, setReason] = useState('');
  const [touched, setTouched] = useState<Partial<Record<Field, boolean>>>({});
  const [submitted, setSubmitted] = useState(false);
  const baseId = useId();
  const formRef = useRef<HTMLFormElement>(null);

  const mutation = useMutation({
    mutationFn: (body: { email: string; displayName?: string; reason: string }) =>
      write([201], (signal) =>
        api.POST('/api/v1/admin/iam/staff-accounts', {
          body: {
            ...body,
            roles: roleIds.map((roleId) => ({ roleId, scopeType: 'PLATFORM' as const, scopeId: null })),
          },
          signal,
        }),
      ),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: accountListsKey }),
  });
  const { error } = mutation;
  const busy = mutation.isPending;
  const exists = errorCode(error) === 'ACCOUNT_ALREADY_EXISTS';
  const unconfirmed = error !== null && isUnconfirmed(error);

  const serverFields = new Set(
    error instanceof AccountError
      ? error.fieldErrors.flatMap(({ field }) => FIELDS.filter((name) => field.startsWith(name)))
      : [],
  );
  if (exists) {
    serverFields.add('email');
  }

  const localErrors: Record<Field, string | undefined> = {
    email: emailError(email),
    displayName: displayNameError(displayName),
    roles: roleIds.length === 0 ? '請至少選一個角色。' : undefined,
    reason: reasonError(reason),
  };

  function shown(field: Field): string | undefined {
    const local = submitted || touched[field] ? localErrors[field] : undefined;
    if (local) {
      return local;
    }
    if (field === 'email' && exists) {
      return '這個 Email 已有內部帳號。';
    }
    return serverFields.has(field) ? serverFieldMessages[field] : undefined;
  }

  function focusFirst(invalid: (field: Field) => boolean) {
    const field = FIELDS.find(invalid);
    if (field) {
      formRef.current?.querySelector<HTMLElement>(`[data-field="${field}"]`)?.focus();
    }
  }

  // 後端指出欄位錯誤時，把焦點移到第一個。
  useEffect(() => {
    if (error) {
      focusFirst((field) => serverFields.has(field));
    }
    // 只在收到新的錯誤時移動焦點。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [error]);

  /** 修改欄位後，上一次的後端錯誤不再適用。 */
  function edited() {
    if (mutation.isError) {
      mutation.reset();
    }
  }

  /** 從未輸入過的空白欄位，離開時先不提示（UI Spec 2.1）。 */
  function blur(field: Field, value: string) {
    if (value) {
      setTouched((previous) => ({ ...previous, [field]: true }));
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (busy) {
      return;
    }
    setSubmitted(true);
    const parsedReason = reasonSchema.safeParse(reason);
    if (FIELDS.some((field) => localErrors[field]) || !parsedReason.success) {
      focusFirst((field) => Boolean(localErrors[field]));
      return;
    }
    mutation.mutate({
      email: email.trim(),
      displayName: displayName.trim() || undefined,
      reason: parsedReason.data,
    });
  }

  function searchAccount() {
    handOffSearchEmail(email.trim());
    void navigate(pages.accounts.path);
  }

  const back = (
    <Anchor component={Link} to={pages.accounts.path}>
      返回{pages.accounts.title}
    </Anchor>
  );

  if (mutation.isSuccess) {
    const account = mutation.data;
    return (
      <Stack align="flex-start">
        {back}
        <Title order={2}>帳號已建立：{account.email}</Title>
        <Text>
          設定信會寄到這個 Email，連結 12 小時內有效。對方完成設定密碼與綁定 MFA 後才能登入。
          沒有收到時，可在帳號詳情重寄設定信。
        </Text>
        {canSearch && (
          <Button component={Link} to={`/accounts/${encodeURIComponent(account.accountId)}`}>
            查看帳號
          </Button>
        )}
      </Stack>
    );
  }

  const rolesErrorId = `${baseId}-roles`;
  const formMessage = () => {
    if (unconfirmed) {
      return '連線中斷，無法確認帳號是否已建立。請先搜尋這個 Email；如果已經建立，請在帳號詳情確認設定信是否需要重寄。';
    }
    return failureMessage(error, { SERVICE_UNAVAILABLE: '帳號沒有建立，請稍後再試。' });
  };
  // 已顯示在欄位上的錯誤不重複放在表單上。
  const showFormError = error !== null && serverFields.size === 0;

  return (
    <Stack align="flex-start">
      {back}
      <Title order={2}>{pages.accountCreate.title}</Title>
      <form noValidate onSubmit={submit} ref={formRef}>
        <Stack align="stretch" maw={480}>
          {showFormError && <ApiErrorAlert error={error} message={formMessage()} />}
          {unconfirmed && canSearch && (
            <Button variant="default" onClick={searchAccount}>
              搜尋這個帳號
            </Button>
          )}
          {/* 欄位刻意不設 `name`：即使表單被原生送出，Email 也不會出現在網址上。 */}
          <TextInput
            data-field="email"
            label="Email"
            type="email"
            required
            autoComplete="off"
            value={email}
            readOnly={busy}
            error={shown('email')}
            onChange={(event) => {
              setEmail(event.currentTarget.value);
              edited();
            }}
            onBlur={() => blur('email', email)}
          />
          {exists && canSearch && (
            <Button variant="default" onClick={searchAccount}>
              搜尋這個帳號
            </Button>
          )}
          <TextInput
            data-field="displayName"
            label="姓名"
            autoComplete="off"
            value={displayName}
            readOnly={busy}
            error={shown('displayName')}
            onChange={(event) => {
              setDisplayName(event.currentTarget.value);
              edited();
            }}
            onBlur={() => blur('displayName', displayName)}
          />
          {roleQuery.isError && (
            <LoadError
              title="無法載入角色清單。"
              error={roleQuery.error}
              retrying={roleQuery.isFetching}
              onRetry={() => void roleQuery.refetch()}
            />
          )}
          <Checkbox.Group
            label="角色（至少選一個）"
            withAsterisk
            value={roleIds}
            error={shown('roles')}
            errorProps={{ id: rolesErrorId }}
            onChange={(value) => {
              setRoleIds(value);
              edited();
            }}
          >
            <Stack gap="xs" mt="xs">
              {roleQuery.isPending && <Text role="status">載入中</Text>}
              {roles.map((role, index) => (
                <Checkbox
                  key={role.roleId}
                  data-field={index === 0 ? 'roles' : undefined}
                  value={role.roleId}
                  label={role.roleCode}
                  description={role.displayName}
                  disabled={busy}
                  aria-describedby={shown('roles') ? rolesErrorId : undefined}
                />
              ))}
            </Stack>
          </Checkbox.Group>
          {/* 只用於顯示提醒，不拿來決定功能是否可用。 */}
          {roles.some((r) => r.roleCode === 'SUPER_ADMIN' && roleIds.includes(r.roleId)) && (
            <Text size="sm">這個帳號將能管理所有帳號與角色。</Text>
          )}
          <Text size="sm">授權範圍：全平台（PLATFORM）</Text>
          <ReasonField
            data-field="reason"
            value={reason}
            readOnly={busy}
            error={shown('reason')}
            onChange={(value) => {
              setReason(value);
              edited();
            }}
            onBlur={() => blur('reason', reason)}
          />
          <Text size="sm">建立後會寄出設定信，由本人設定密碼並綁定 MFA。</Text>
          <Group justify="flex-end">
            <Button
              variant="default"
              disabled={busy}
              onClick={() => void navigate(pages.accounts.path)}
            >
              取消
            </Button>
            <Button type="submit" disabled={busy}>
              {busy ? '處理中…' : '建立帳號'}
            </Button>
          </Group>
        </Stack>
      </form>
    </Stack>
  );
}
