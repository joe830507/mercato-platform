import type { ApiClient, components, Problem } from '@mercato/api-client';
import { useInfiniteQuery, useQuery } from '@tanstack/react-query';

import { useApi } from '../../api/context';

export type AccountSummary = components['schemas']['AccountSummary'];
export type AccountDetail = components['schemas']['AccountDetail'];
export type AccountStatus = components['schemas']['AccountStatus'];
export type RealmType = components['schemas']['RealmType'];
export type KeycloakSync = components['schemas']['KeycloakSync'];
type FieldError = components['schemas']['FieldError'];

export interface AccountFilter {
  realmType: RealmType;
  status?: AccountStatus;
  email?: string;
}

/**
 * 讀取失敗。只保留判斷與顯示需要的欄位，不帶原始例外、請求網址或 `detail`，
 * 避免 Email 隨錯誤物件進入日誌或錯誤回報。
 */
export class AccountApiError extends Error {
  readonly code: string | undefined;
  readonly correlationId: string | undefined;
  readonly fieldErrors: FieldError[];

  /** `problem` 為 `null` 代表沒有收到回應（連線中斷或逾時）。 */
  constructor(problem: Partial<Problem> | null) {
    super(problem ? (problem.code ?? 'UNKNOWN') : 'NETWORK');
    this.name = 'AccountApiError';
    this.code = problem ? problem.code : 'NETWORK';
    this.correlationId = problem?.correlationId;
    this.fieldErrors = problem?.details?.errors ?? [];
  }
}

const DENIED_CODES = ['UNAUTHENTICATED', 'FORBIDDEN', 'ACCOUNT_NOT_ACTIVE', 'NOT_FOUND'];

/**
 * 不能再顯示已讀到資料的失敗（401、403、404）。
 * 其他失敗（連線中斷、429、500、503）是暫時的，保留原資料。
 */
export function isDenied(error: Error | null): boolean {
  return DENIED_CODES.includes((error as AccountApiError | null)?.code ?? '');
}

async function unwrap<T>(
  request: () => Promise<{ data?: T; error?: unknown }>,
  signal: AbortSignal,
): Promise<T> {
  let result: { data?: T; error?: unknown };
  try {
    result = await request();
  } catch (error) {
    // 取消的請求交回給 TanStack Query 處理。
    if (signal.aborted) {
      throw error;
    }
    throw new AccountApiError(null);
  }
  if (result.data !== undefined) {
    return result.data;
  }
  // 代理或閘道的錯誤頁不是 ProblemDetail，這時沒有 `code`。
  const { error } = result;
  throw new AccountApiError(typeof error === 'object' && error ? (error as Problem) : {});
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

export function useAccountDetail(accountId: string) {
  const api = useApi();
  return useQuery({
    queryKey: ['accounts', 'detail', accountId],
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
