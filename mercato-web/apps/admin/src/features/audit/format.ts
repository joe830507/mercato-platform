import type { AuditLog, AuditOutcome } from './api';

export const outcomeLabels: Record<AuditOutcome, string> = {
  SUCCESS: '成功',
  DENIED: '拒絕',
  FAILED: '失敗',
};

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** 表格用的縮寫；展開列顯示完整值。非 UUID 的值原樣顯示。 */
export function shortId(id: string): string {
  return UUID.test(id) ? `${id.slice(0, 8)}…` : id;
}

/**
 * 操作者是否可能有帳號詳情頁。`actorId` 也可能是 `SYSTEM`、`unknown`、舊紀錄的使用者名稱，
 * 或 Keycloak 管理者的 ID；這些連過去必然是 `404`，不做連結。
 * 仍可能查無帳號（例如尚未建立主檔的買家），由詳情頁的 `404` 處理。
 */
export function hasAccountPage(log: Pick<AuditLog, 'actorId' | 'actorRole' | 'actorRealm'>) {
  return (
    UUID.test(log.actorId) &&
    log.actorRole !== 'KEYCLOAK_ADMIN' &&
    (log.actorRealm === 'mercato-staff' || log.actorRealm === 'mercato-buyer')
  );
}

/** 本地時間 `YYYY-MM-DD HH:mm:ss`。 */
export function formatTime(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return value;
  }
  const pad = (part: number) => String(part).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}
