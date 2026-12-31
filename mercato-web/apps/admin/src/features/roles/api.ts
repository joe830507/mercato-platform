import type { components } from '@mercato/api-client';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';

import { useApi } from '../../api/context';
import { ApiError } from '../../shared/apiError';

export type Role = components['schemas']['Role'];
export type Permission = components['schemas']['Permission'];
type CreateRoleRequest = components['schemas']['CreateRoleRequest'];
type ReplaceRequest = components['schemas']['ReplaceRolePermissionsRequest'];
type Problem = components['schemas']['Problem'];

/** `fields` 只留出錯的欄位路徑，不帶 `detail` 或使用者輸入。 */
export class RoleApiError extends ApiError {
  readonly fields: string[];

  constructor(response: Response, body: unknown) {
    super(response, body);
    const problem = body as Partial<Problem> | undefined;
    this.fields = problem?.details?.errors?.map((item) => item.field) ?? [];
  }
}

/** 不能再顯示已讀到資料的失敗；其他失敗（斷線、429、5xx）是暫時的，保留原資料。 */
export function isDenied(error: Error | null): boolean {
  return ['UNAUTHENTICATED', 'FORBIDDEN', 'ACCOUNT_NOT_ACTIVE', 'NOT_FOUND'].includes(
    (error as ApiError | null)?.code ?? '',
  );
}

async function unwrap<T>(
  request: Promise<{ data?: T; error?: unknown; response: Response }>,
): Promise<T> {
  const { data, error, response } = await request;
  if (data !== undefined) {
    return data;
  }
  throw new RoleApiError(response, error);
}

interface Page<T> {
  items: T[];
  nextCursor: string | null;
  hasMore: boolean;
}

async function readAll<T>(read: (cursor: string | undefined) => Promise<Page<T>>): Promise<T[]> {
  const items: T[] = [];
  let cursor: string | undefined;
  do {
    const page = await read(cursor);
    items.push(...page.items);
    cursor = page.hasMore ? (page.nextCursor ?? undefined) : undefined;
  } while (cursor);
  return items;
}

/** 寫入請求逾時後與斷線相同：無法確認是否完成，不自動重送（ADR-0013）。 */
const WRITE_TIMEOUT_MS = 30_000;

const rolesKey = ['roles', 'list'];

export function useRoles() {
  const api = useApi();
  return useQuery({
    queryKey: rolesKey,
    queryFn: ({ signal }) =>
      readAll((cursor) =>
        unwrap(api.GET('/api/v1/admin/iam/roles', { params: { query: { cursor } }, signal })),
      ),
  });
}

export function usePermissions() {
  const api = useApi();
  return useQuery({
    queryKey: ['roles', 'permissions'],
    queryFn: ({ signal }) =>
      readAll((cursor) =>
        unwrap(api.GET('/api/v1/admin/iam/permissions', { params: { query: { cursor } }, signal })),
      ),
  });
}

/** 寫入後不論成敗都重讀，畫面以後端的最新狀態為準。 */
export function useReplacePermissions(roleId: string) {
  const api = useApi();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (body: ReplaceRequest) =>
      unwrap(
        api.PUT('/api/v1/admin/iam/roles/{roleId}/permissions', {
          params: { path: { roleId } },
          body,
          signal: AbortSignal.timeout(WRITE_TIMEOUT_MS),
        }),
      ),
    onSuccess: (role) =>
      queryClient.setQueryData<Role[]>(rolesKey, (roles) =>
        roles?.map((item) => (item.roleId === role.roleId ? role : item)),
      ),
    onSettled: () => void queryClient.invalidateQueries({ queryKey: ['roles'] }),
  });
}

export function useCreateRole() {
  const api = useApi();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (body: CreateRoleRequest) =>
      unwrap(
        api.POST('/api/v1/admin/iam/roles', {
          body,
          signal: AbortSignal.timeout(WRITE_TIMEOUT_MS),
        }),
      ),
    onSuccess: (role) =>
      queryClient.setQueryData<Role[]>(rolesKey, (roles) => roles && [...roles, role]),
    onSettled: () => void queryClient.invalidateQueries({ queryKey: ['roles'] }),
  });
}
