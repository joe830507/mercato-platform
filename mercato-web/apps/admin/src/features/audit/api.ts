import type { ApiClient, components, Problem } from '@mercato/api-client';
import { useInfiniteQuery } from '@tanstack/react-query';

import { useApi } from '../../api/context';
import { ApiError } from '../../shared/apiError';

export type AuditLog = components['schemas']['AuditLog'];
export type AuditOutcome = components['schemas']['AuditOutcome'];

/** 查詢條件。只放在記憶體與 API 查詢參數，不寫入瀏覽器網址列（UI Spec 2.3）。 */
export interface AuditFilter {
  actorId?: string;
  resourceType?: string;
  resourceId?: string;
  outcome?: AuditOutcome;
  from?: string;
  to?: string;
}

/** 在共用的 `ApiError` 上只多留 `400` 指出的欄位名稱。 */
export class AuditApiError extends ApiError {
  readonly fields: string[];

  constructor(response?: Response, body?: unknown) {
    super(response, body);
    const problem = body as Partial<Problem> | undefined;
    this.fields = problem?.details?.errors?.map((item) => item.field) ?? [];
  }
}

/** `401`、`403`、`404`：不能再顯示已讀到的資料。其他失敗是暫時的，保留原資料。 */
export function isDenied(error: AuditApiError | null): boolean {
  return [401, 403, 404].includes(error?.status ?? 0);
}

async function listAuditLogs(
  api: ApiClient,
  filter: AuditFilter,
  cursor: string,
  signal: AbortSignal,
) {
  let result;
  try {
    result = await api.GET('/api/v1/admin/audit-logs', {
      params: { query: { ...filter, cursor: cursor || undefined } },
      signal,
    });
  } catch (error) {
    // 取消的請求交回給 TanStack Query 處理。原始例外含請求網址，不往外傳。
    if (signal.aborted) {
      throw error;
    }
    throw new AuditApiError(undefined, { code: 'NETWORK' });
  }
  if (result.data !== undefined) {
    return result.data;
  }
  throw new AuditApiError(result.response, result.error);
}

export function auditLogsKey(filter: AuditFilter) {
  return ['audit', filter] as const;
}

export function useAuditLogs(filter: AuditFilter) {
  const api = useApi();
  return useInfiniteQuery({
    queryKey: auditLogsKey(filter),
    queryFn: ({ pageParam, signal }) => listAuditLogs(api, filter, pageParam, signal),
    initialPageParam: '',
    getNextPageParam: (page) => (page.hasMore ? (page.nextCursor ?? undefined) : undefined),
  });
}
