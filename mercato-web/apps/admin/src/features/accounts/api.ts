import type { ApiClient, components } from '@mercato/api-client';
import { useInfiniteQuery, useQuery } from '@tanstack/react-query';

import { useApi } from '../../api/context';
import { ApiError } from '../../shared/apiError';

export type AccountSummary = components['schemas']['AccountSummary'];
export type AccountDetail = components['schemas']['AccountDetail'];
export type AccountStatus = components['schemas']['AccountStatus'];
export type RealmType = components['schemas']['RealmType'];
export type KeycloakSync = components['schemas']['KeycloakSync'];
export type RoleAssignment = components['schemas']['RoleAssignment'];
export type Role = components['schemas']['Role'];
type FieldError = components['schemas']['FieldError'];

export interface AccountFilter {
  realmType: RealmType;
  status?: AccountStatus;
  email?: string;
}

/**
 * API 回了錯誤。欄位錯誤只保留 `field` 與 `code`，其他內容（`detail`、回應本文）不保留。
 * 沒有收到回應時丟出的是一般 `Error`，共用訊息會顯示「連線中斷」。
 */
export class AccountError extends ApiError {
  readonly fieldErrors: Pick<FieldError, 'field' | 'code'>[];

  constructor(response: Response, body: unknown) {
    const problem = parseProblem(body);
    super(response, problem);
    const errors = problem.details?.errors;
    this.fieldErrors = Array.isArray(errors)
      ? errors.map(({ field, code }) => ({ field, code }))
      : [];
  }
}

/** 代理或閘道的錯誤頁不是 ProblemDetail，這時沒有 `code`。 */
function parseProblem(body: unknown): { details?: { errors?: FieldError[] } } {
  if (typeof body === 'string') {
    try {
      body = JSON.parse(body);
    } catch {
      return {};
    }
  }
  return typeof body === 'object' && body ? body : {};
}

export function errorCode(error: unknown): string | undefined {
  return error instanceof ApiError ? error.code : undefined;
}

/** 寫入後不知道伺服器有沒有完成：沒有收到回應，或閘道回了不帶 `code` 的 5xx。 */
export function isUnconfirmed(error: unknown): boolean {
  return !(error instanceof ApiError) || (!error.code && (error.status ?? 0) >= 500);
}

const DENIED_CODES = ['UNAUTHENTICATED', 'FORBIDDEN', 'ACCOUNT_NOT_ACTIVE', 'NOT_FOUND'];

/**
 * 不能再顯示已讀到資料的失敗（401、403、404）。
 * 其他失敗（連線中斷、429、500、503）是暫時的，保留原資料。
 */
export function isDenied(error: unknown): boolean {
  return DENIED_CODES.includes(errorCode(error) ?? '');
}

type Result = { data?: unknown; error?: unknown; response: Response };

async function unwrap<T>(
  request: () => Promise<Result & { data?: T }>,
  signal: AbortSignal,
): Promise<T> {
  let result: Result & { data?: T };
  try {
    result = await request();
  } catch (error) {
    // 取消的請求交回給 TanStack Query 處理。
    if (signal.aborted) {
      throw error;
    }
    // 刻意不帶 `cause`：原始例外可能含請求網址（Email 在查詢參數）。
    // eslint-disable-next-line preserve-caught-error
    throw new Error('NETWORK');
  }
  if (result.data !== undefined) {
    return result.data;
  }
  throw new AccountError(result.response, result.error);
}

/** 寫入請求逾時後視為無法確認；不自動重送（ADR-0013）。 */
const WRITE_TIMEOUT_MS = 30_000;

/** 只有指定的狀態碼算成功。 */
export async function write<T>(
  expected: number[],
  request: (signal: AbortSignal) => Promise<Result & { data?: T }>,
): Promise<T> {
  let result: Result & { data?: T };
  try {
    result = await request(AbortSignal.timeout(WRITE_TIMEOUT_MS));
  } catch {
    throw new Error('NETWORK');
  }
  if (expected.includes(result.response.status)) {
    return result.data as T;
  }
  throw new AccountError(result.response, result.error);
}

function listAccounts(api: ApiClient, filter: AccountFilter, cursor: string, signal: AbortSignal) {
  return unwrap(
    () =>
      api.GET('/api/v1/admin/iam/accounts', {
        params: { query: { ...filter, cursor: cursor || undefined } },
        signal,
      }),
    signal,
  );
}

export function accountListKey(filter: AccountFilter) {
  return ['accounts', 'list', filter] as const;
}

export function useAccountList(filter: AccountFilter) {
  const api = useApi();
  return useInfiniteQuery({
    queryKey: accountListKey(filter),
    queryFn: ({ pageParam, signal }) => listAccounts(api, filter, pageParam, signal),
    initialPageParam: '',
    getNextPageParam: (page) => (page.hasMore ? (page.nextCursor ?? undefined) : undefined),
  });
}

export const accountListsKey = ['accounts', 'list'] as const;

export function accountDetailKey(accountId: string) {
  return ['accounts', 'detail', accountId] as const;
}

/** 可指派的內部角色；讀完所有分頁。P2 的預留角色不顯示。 */
export function useStaffRoles() {
  const api = useApi();
  return useQuery({
    queryKey: ['accounts', 'staff-roles'],
    queryFn: async ({ signal }) => {
      const roles: Role[] = [];
      let cursor: string | undefined;
      do {
        const page = await unwrap(
          () =>
            api.GET('/api/v1/admin/iam/roles', {
              params: { query: { size: 100, cursor } },
              signal,
            }),
          signal,
        );
        roles.push(...page.items);
        cursor = page.hasMore ? (page.nextCursor ?? undefined) : undefined;
      } while (cursor);
      return roles.filter((role) => role.realmType === 'STAFF' && role.scopeType === 'PLATFORM');
    },
  });
}

export function useAccountDetail(accountId: string) {
  const api = useApi();
  return useQuery({
    queryKey: accountDetailKey(accountId),
    queryFn: ({ signal }) =>
      unwrap(
        () =>
          api.GET('/api/v1/admin/iam/accounts/{accountId}', {
            params: { path: { accountId } },
            signal,
          }),
        signal,
      ),
  });
}
