import { zodResolver } from '@hookform/resolvers/zod';
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Group,
  List,
  Modal,
  NativeSelect,
  Skeleton,
  Stack,
  Table,
  Text,
  Title,
} from '@mantine/core';
import { useEffect, useState, type FormEvent } from 'react';
import { Controller, useForm } from 'react-hook-form';
import { Link, useBlocker, useLocation, useSearchParams } from 'react-router';
import { z } from 'zod';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ApiError, errorMessage } from '../../shared/apiError';
import { reasonSchema } from '../../shared/reason';
import { ReasonField } from '../../shared/ReasonField';
import {
  isDenied,
  usePermissions,
  useReplacePermissions,
  useRoles,
  type Permission,
  type Role,
} from './api';

export function RoleMatrixPage() {
  const current = useCurrentStaff();
  const location = useLocation();
  const roles = useRoles();
  const permissions = usePermissions();
  const roleList = isDenied(roles.error) ? undefined : roles.data;
  const permissionList = isDenied(permissions.error) ? undefined : permissions.data;
  const { notice } = (location.state ?? {}) as { notice?: string };
  /** 開始編輯後收掉該次導覽帶來的訊息。 */
  const [dismissed, setDismissed] = useState<string>();

  if (current.status !== 'ready') {
    return null;
  }

  return (
    <Stack>
      <Group justify="space-between">
        <Title order={2}>{pages.roles.title}</Title>
        {current.can(...pages.roleCreate.permissions) && (
          <Button component={Link} to={pages.roleCreate.path}>
            {pages.roleCreate.title}
          </Button>
        )}
      </Group>
      {notice && dismissed !== location.key && (
        <Alert color="green" role="status">
          {notice}
        </Alert>
      )}
      {(roles.isPending || permissions.isPending) && (
        <Stack gap="xs" role="status" aria-label="載入中">
          <Skeleton height={32} />
          <Skeleton height={240} />
        </Stack>
      )}
      {roles.isError && (
        <LoadErrorAlert
          title="無法載入角色清單。"
          error={roles.error}
          retrying={roles.isFetching}
          onRetry={() => void roles.refetch()}
        />
      )}
      {(permissions.isError || permissionList?.length === 0) && (
        <LoadErrorAlert
          title="無法載入權限清單。"
          error={permissions.error}
          retrying={permissions.isFetching}
          onRetry={() => void permissions.refetch()}
        />
      )}
      {roleList?.length === 0 && <Text>目前沒有任何角色。</Text>}
      {roleList && roleList.length > 0 && permissionList && permissionList.length > 0 && (
        <Matrix
          roles={roleList}
          permissions={permissionList}
          reloading={roles.isFetching || permissions.isFetching}
          onEdit={() => setDismissed(location.key)}
        />
      )}
    </Stack>
  );
}

function Matrix({
  roles,
  permissions,
  reloading,
  onEdit,
}: {
  roles: Role[];
  permissions: Permission[];
  reloading: boolean;
  onEdit: () => void;
}) {
  const [searchParams, setSearchParams] = useSearchParams();
  // 沒指定角色時固定第一次挑到的那個，重讀後清單順序改變也不換掉編輯中的角色。
  const [fallbackId] = useState(() => (roles.find((role) => !role.system) ?? roles[0]!).roleId);
  const wanted = searchParams.get('role') ?? fallbackId;
  const selected = roles.find((role) => role.roleId === wanted) ?? roles[0]!;

  return (
    <Stack>
      <NativeSelect
        label="編輯角色"
        maw={360}
        value={selected.roleId}
        onChange={(event) => setSearchParams({ role: event.currentTarget.value })}
        data={roles.map((role) => ({
          value: role.roleId,
          label: `${role.roleCode}（${role.displayName}）`,
        }))}
      />
      <RoleEditor
        key={selected.roleId}
        role={selected}
        // 系統的員工角色並列顯示供對照。
        references={roles.filter(
          (role) => role.system && role.realmType === 'STAFF' && role.roleId !== selected.roleId,
        )}
        permissions={permissions}
        reloading={reloading}
        onEdit={onEdit}
      />
    </Stack>
  );
}

interface Draft {
  /** 開始修改時看到的版本，儲存時帶回 `expectedVersion`。 */
  version: number;
  base: string[];
  codes: string[];
}

function changes({ base, codes }: Draft) {
  return {
    added: codes.filter((code) => !base.includes(code)),
    removed: base.filter((code) => !codes.includes(code)),
  };
}

const formSchema = z.object({ reason: reasonSchema });

const saveMessages: Record<string, string> = {
  SELF_ROLE_CHANGE_FORBIDDEN: '你不能修改自己所屬角色的權限。',
  SYSTEM_ROLE_IMMUTABLE: '系統角色的權限不能修改。',
  RESERVED_PERMISSION: '保留權限只能屬於 SUPER_ADMIN。',
  VERSION_CONFLICT: '這個角色剛被其他人更新。請確認最新內容後再儲存。',
};

function RoleEditor({
  role,
  references,
  permissions,
  reloading,
  onEdit,
}: {
  role: Role;
  references: Role[];
  permissions: Permission[];
  reloading: boolean;
  onEdit: () => void;
}) {
  const current = useCurrentStaff();
  const mutation = useReplacePermissions(role.roleId);
  const [draft, setDraft] = useState<Draft | null>(null);
  /** 版本衝突後又繼續勾選時，仍要列出原本打算做的變更。 */
  const [abandoned, setAbandoned] = useState<ReturnType<typeof changes> | null>(null);
  const [unchanged, setUnchanged] = useState(false);
  const { control, handleSubmit, reset } = useForm({
    resolver: zodResolver(formSchema),
    mode: 'onTouched',
    defaultValues: { reason: '' },
  });

  const own = current.status === 'ready' && current.staff.roles.includes(role.roleCode);
  const canManage = current.status === 'ready' && current.can('iam:role:manage');
  const readOnly = role.system || own || !canManage;
  // 重讀到新版本後，舊的勾選不可套在新版本上。
  const stale = draft !== null && draft.version !== role.version;
  const active = readOnly || stale ? null : draft;
  const checked = active?.codes ?? role.permissionCodes;
  const diff = active ? changes(active) : null;
  const conflict = readOnly ? null : stale ? changes(draft) : abandoned;
  const busy = mutation.isPending || reloading;
  const dirty = !readOnly && draft !== null;

  const blocker = useBlocker(
    ({ currentLocation, nextLocation }) =>
      dirty &&
      (currentLocation.pathname !== nextLocation.pathname ||
        currentLocation.search !== nextLocation.search),
  );
  useEffect(() => {
    if (!dirty) {
      return;
    }
    const warn = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  function toggle(code: string, on: boolean) {
    const from = active ?? {
      version: role.version,
      base: role.permissionCodes,
      codes: role.permissionCodes,
    };
    if (stale) {
      setAbandoned(changes(draft));
    }
    const codes = on ? [...from.codes, code] : from.codes.filter((item) => item !== code);
    const next = { ...from, codes };
    const { added, removed } = changes(next);
    setDraft(added.length + removed.length > 0 ? next : null);
    setUnchanged(false);
    mutation.reset();
  }

  function clear() {
    setDraft(null);
    setAbandoned(null);
    setUnchanged(false);
    reset();
  }

  const save = handleSubmit(({ reason }) => {
    if (!active || busy) {
      return;
    }
    mutation.mutate(
      { permissionCodes: active.codes, expectedVersion: active.version, reason },
      {
        onSuccess: clear,
        onError: (error) => {
          const { code } = error as Partial<ApiError>;
          if (code === 'RESERVED_PERMISSION') {
            setDraft(null);
          }
          // 持有的角色可能剛被調整。
          if (code === 'SELF_ROLE_CHANGE_FORBIDDEN' && current.status === 'ready') {
            current.refetch();
          }
        },
      },
    );
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    if (!active) {
      setUnchanged(true);
      return;
    }
    void save();
  }

  const errorCode = (mutation.error as Partial<ApiError> | null)?.code ?? '';

  return (
    <form onSubmit={submit} onChange={onEdit} noValidate>
      <Stack>
        <Table.ScrollContainer minWidth={520}>
          <Table withTableBorder withColumnBorders>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>權限點</Table.Th>
                {references.map((reference) => (
                  <Table.Th key={reference.roleId}>{reference.roleCode}（唯讀）</Table.Th>
                ))}
                <Table.Th>
                  {role.roleCode}
                  {readOnly && '（唯讀）'}
                </Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {permissions.map(({ permissionCode, description, reserved }) => (
                <Table.Tr key={permissionCode}>
                  <Table.Td>
                    <Group gap="xs">
                      <Text size="sm" ff="monospace">
                        {permissionCode}
                      </Text>
                      {permissionCode.includes(':own:') && <Badge variant="light">僅買家</Badge>}
                      {reserved && (
                        <Badge variant="light" color="gray">
                          保留
                        </Badge>
                      )}
                    </Group>
                    <Text size="xs" c="dimmed">
                      {description}
                    </Text>
                  </Table.Td>
                  {references.map((reference) => (
                    <Table.Td key={reference.roleId}>
                      <Checkbox
                        aria-label={`${reference.roleCode} ${permissionCode}`}
                        checked={reference.permissionCodes.includes(permissionCode)}
                        disabled
                        readOnly
                      />
                    </Table.Td>
                  ))}
                  <Table.Td>
                    <Checkbox
                      aria-label={`${role.roleCode} ${permissionCode}`}
                      checked={checked.includes(permissionCode)}
                      disabled={
                        readOnly ||
                        reserved ||
                        mutation.isPending ||
                        (permissionCode.includes(':own:') && !checked.includes(permissionCode))
                      }
                      onChange={(event) => toggle(permissionCode, event.currentTarget.checked)}
                    />
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Table.ScrollContainer>

        {own && <Text size="sm">你具有 {role.roleCode} 角色，因此不能修改它的權限。</Text>}
        {!own && role.system && <Text size="sm">系統角色的權限不能修改。</Text>}
        {!own && !role.system && !canManage && <Text size="sm">你沒有權限修改角色權限。</Text>}
        {permissions.some((permission) => permission.reserved) && (
          <Text size="sm">保留權限只能屬於 SUPER_ADMIN，其他角色不可勾選。</Text>
        )}

        {mutation.isSuccess && !draft && (
          <Alert color="green" role="status">
            {role.roleCode} 的權限已更新。
          </Alert>
        )}
        {mutation.isError && (
          <ApiErrorAlert
            error={mutation.error}
            message={saveMessages[errorCode] ?? errorMessage(mutation.error)}
          />
        )}
        {conflict && (
          <Alert color="yellow" title="這個角色的內容已經更新">
            <Stack gap="xs">
              <Text size="sm">目前的設定：{role.permissionCodes.join('、') || '（沒有權限）'}</Text>
              <Text size="sm">你原本要做的變更（不會自動套用）：</Text>
              <ChangeList {...conflict} />
            </Stack>
          </Alert>
        )}

        {!readOnly && (
          <>
            {diff && (
              <Stack gap={4}>
                <Text size="sm">
                  變更摘要：{role.roleCode} 新增 {diff.added.length} 項、移除 {diff.removed.length}{' '}
                  項
                </Text>
                <ChangeList {...diff} />
              </Stack>
            )}
            <Controller
              name="reason"
              control={control}
              render={({ field, fieldState, formState }) => (
                <ReasonField
                  label="變更原因"
                  {...field}
                  readOnly={mutation.isPending}
                  error={
                    (fieldState.isDirty || formState.isSubmitted) && fieldState.error?.message
                  }
                />
              )}
            />
            {unchanged && (
              <Text size="sm" role="alert">
                權限沒有變更。
              </Text>
            )}
            <Group justify="flex-end">
              <Button
                variant="default"
                disabled={busy}
                onClick={() => {
                  clear();
                  mutation.reset();
                }}
              >
                還原
              </Button>
              <Button type="submit" disabled={busy}>
                {mutation.isPending ? '儲存中…' : '儲存權限變更'}
              </Button>
            </Group>
          </>
        )}
      </Stack>
      <Modal
        opened={blocker.state === 'blocked'}
        onClose={() => blocker.reset?.()}
        title="有未儲存的權限變更"
      >
        <Stack>
          <Text size="sm">離開後，尚未儲存的變更會消失。</Text>
          <Group justify="flex-end">
            <Button variant="default" onClick={() => blocker.reset?.()}>
              繼續編輯
            </Button>
            <Button color="red" onClick={() => blocker.proceed?.()}>
              放棄變更
            </Button>
          </Group>
        </Stack>
      </Modal>
    </form>
  );
}

function ChangeList({ added, removed }: { added: string[]; removed: string[] }) {
  return (
    <List size="sm" listStyleType="none">
      {added.map((code) => (
        <List.Item key={code}>+ {code}</List.Item>
      ))}
      {removed.map((code) => (
        <List.Item key={code}>- {code}</List.Item>
      ))}
    </List>
  );
}
