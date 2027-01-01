import { Button, Group, Modal, Stack, Table, Text, TextInput } from '@mantine/core';
import { useEffect, useState } from 'react';
import { useBlocker } from 'react-router';

import { useApi } from '../../api/context';
import { ApiErrorAlert } from '../../shared/ApiErrorAlert';
import { ReasonField } from '../../shared/ReasonField';
import { reasonLength } from '../../shared/reason';
import { CatalogError, saveCategory, type Action, type Category } from './api';
import { categoryErrors, validateCategory } from './categoryValidation';
import { ViewProducts } from './ViewProducts';

type Recovery =
  | { state: 'loading' }
  | { state: 'failed'; error: unknown }
  | { state: 'closed'; message: string }
  | { state: 'matched'; name: string }
  | { state: 'compare'; latest: Category };

const leaveMessage = '有尚未儲存的變更，確定要放棄嗎？';

function useUnsavedChanges(dirty: boolean) {
  useBlocker(() => dirty && !window.confirm(leaveMessage));
  useEffect(() => {
    if (!dirty) return;
    function warn(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = true;
    }
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);
}

export function CategoryDialog({
  action,
  reload,
  close,
}: {
  action: Action;
  reload: () => Promise<Category[]>;
  close: (success?: string) => void;
}) {
  const api = useApi();
  const { kind, category } = action;
  const deleting = kind === 'delete';
  const original = kind === 'rename' ? action.category.name : '';
  const [name, setName] = useState(original);
  const [reason, setReason] = useState('');
  const [touched, setTouched] = useState({ name: false, reason: false });
  const [snapshot, setSnapshot] = useState(action);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>();
  const [recovery, setRecovery] = useState<Recovery>();
  const compare = recovery?.state === 'compare';
  const matched = recovery?.state === 'matched';
  const dirty = !matched && (name !== original || reason !== '');
  useUnsavedChanges(dirty);
  const local = validateCategory(name, reason);
  const server = categoryErrors(error, deleting);
  const code = error instanceof CatalogError ? error.code : undefined;
  const title = deleting
    ? '刪除「' + category.name + '」？'
    : kind === 'rename'
      ? '更名「' + category.name + '」'
      : category
        ? '在「' + category.name + '」底下新增分類'
        : '新增根分類';

  function cancel() {
    if (!pending && (!dirty || window.confirm(leaveMessage))) close();
  }

  async function refresh(failure: unknown) {
    setRecovery({ state: 'loading' });
    try {
      const rows = await reload();
      const latest = rows.find((row) => row.categoryId === category?.categoryId);
      if (kind === 'create') {
        setRecovery({
          state: 'closed',
          message:
            failure instanceof CatalogError && failure.status === 400
              ? '無法在這裡新增分類，已重新載入。'
              : '已重新載入，請先確認分類是否已新增。',
        });
      } else if (!latest || (failure instanceof CatalogError && failure.code === 'NOT_FOUND')) {
        setRecovery({ state: 'closed', message: '這個分類已不存在，已重新載入。' });
      } else if (kind === 'rename' && latest.name === name.trim()) {
        setRecovery({ state: 'matched', name: latest.name });
      } else if (deleting && rows.some((row) => row.parentId === latest.categoryId)) {
        setRecovery({ state: 'closed', message: '請先刪除底下的子分類。' });
      } else {
        setRecovery({ state: 'compare', latest });
      }
    } catch (readError) {
      setRecovery({ state: 'failed', error: readError });
    }
  }

  async function submit() {
    if (pending || (recovery && recovery.state !== 'compare')) return;
    setTouched({ name: true, reason: true });
    if (!deleting && (local.name || local.reason)) return;
    // 只有使用者確認比較內容後才改用最新版本，背景查詢不影響開啟時的快照。
    const target =
      recovery?.state === 'compare' && kind !== 'create'
        ? { kind, category: recovery.latest }
        : snapshot;
    setSnapshot(target);
    setPending(true);
    setError(undefined);
    setRecovery(undefined);
    try {
      close(await saveCategory(api, target, name, reason));
    } catch (failure) {
      setError(failure);
      if (
        !(failure instanceof CatalogError) ||
        (!failure.code && failure.status !== 503 && (failure.status ?? 0) >= 500) ||
        failure.code === 'VERSION_CONFLICT' ||
        failure.code === 'NOT_FOUND' ||
        (kind === 'create' && failure.fields.some((e) => e.field === 'parentId'))
      ) {
        await refresh(failure);
      }
    } finally {
      setPending(false);
    }
  }

  if (matched) {
    return (
      <Modal opened onClose={cancel} title={title} withCloseButton={false}>
        <Stack>
          <Text>分類名稱已經是「{recovery.name}」，不需要再送出。</Text>
          <Group justify="flex-end">
            <Button onClick={cancel}>關閉</Button>
          </Group>
        </Stack>
      </Modal>
    );
  }

  return (
    <Modal opened onClose={cancel} title={title} withCloseButton={!pending}>
      <form
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          if (!compare) void submit();
        }}
      >
        <Stack>
          {Boolean(error) && (
            <ApiErrorAlert
              error={error}
              title={code === 'VERSION_CONFLICT' ? '分類已被更新' : undefined}
              message={
                code === 'VERSION_CONFLICT'
                  ? '其他人剛修改了這個分類，你的變更還沒有儲存。請確認最新內容後再決定是否送出。'
                  : recovery?.state === 'closed' && error instanceof CatalogError
                    ? ''
                    : server.message
              }
            />
          )}
          {code === 'CATEGORY_HAS_PRODUCTS' && category && <ViewProducts category={category} />}
          {deleting ? (
            <Text>刪除後無法復原。</Text>
          ) : (
            <>
              <TextInput
                label="名稱"
                required
                value={name}
                description={reasonLength(name) + ' / 100'}
                readOnly={pending || recovery?.state === 'loading'}
                error={server.name ?? (touched.name && local.name)}
                onBlur={() => setTouched((t) => ({ ...t, name: true }))}
                onChange={(e) => {
                  setName(e.currentTarget.value);
                  if (!recovery) setError(undefined);
                }}
              />
              <ReasonField
                label="原因（選填）"
                required={false}
                value={reason}
                readOnly={pending || recovery?.state === 'loading'}
                error={server.reason ?? (touched.reason && local.reason)}
                onBlur={() => setTouched((t) => ({ ...t, reason: true }))}
                onChange={(value) => {
                  setReason(value);
                  if (!recovery) setError(undefined);
                }}
              />
              <Text size="sm" c="dimmed">
                請勿填寫個人資料。
              </Text>
            </>
          )}
          {recovery?.state === 'loading' && <Text>正在載入最新內容…</Text>}
          {recovery?.state === 'failed' && (
            <ApiErrorAlert
              error={recovery.error}
              message="無法載入最新內容。"
              onRetry={() => void refresh(error)}
            />
          )}
          {recovery?.state === 'closed' && <Text>{recovery.message}</Text>}
          {compare && (
            <Table style={{ overflowWrap: 'anywhere', tableLayout: 'fixed' }}>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>欄位</Table.Th>
                  <Table.Th>目前的內容</Table.Th>
                  <Table.Th>你輸入的內容</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                <Table.Tr>
                  <Table.Td>名稱</Table.Td>
                  <Table.Td>{recovery.latest.name}</Table.Td>
                  <Table.Td>{deleting ? '刪除「' + category.name + '」' : name.trim()}</Table.Td>
                </Table.Tr>
              </Table.Tbody>
            </Table>
          )}
          <Group justify="flex-end">
            <Button variant="default" disabled={pending} onClick={cancel}>
              {compare ? '放棄我的變更' : recovery ? '關閉' : '取消'}
            </Button>
            {(!recovery || compare) && (
              <Button
                type={compare ? 'button' : 'submit'}
                onClick={compare ? () => void submit() : undefined}
                loading={pending}
                color={deleting ? 'red' : undefined}
              >
                {compare
                  ? '用我的內容再送一次'
                  : deleting
                    ? '確認刪除'
                    : kind === 'create'
                      ? '新增'
                      : '儲存'}
              </Button>
            )}
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
