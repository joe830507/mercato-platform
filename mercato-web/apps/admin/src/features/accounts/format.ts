import type { AccountStatus, KeycloakSync, RealmType } from './api';

export const realmLabels: Record<RealmType, string> = { STAFF: '內部人員', BUYER: '買家' };

export const statusLabels: Record<AccountStatus, string> = {
  ACTIVE: '使用中',
  SUSPENDED: '已停權',
  DISABLED: '已停用',
  DEACTIVATED: '已註銷',
};

export const keycloakSyncLabels: Record<KeycloakSync, string> = {
  SYNCED: '已同步',
  PENDING: '同步中',
  DELAYED: '同步延遲（背景持續重試中）',
};

/**
 * 清單用的遮罩：保留第一個字元與網域。只是避免旁人看到畫面，不是資安控制（UI Spec Q-11）。
 */
export function maskEmail(email: string | null): string {
  if (!email) {
    return '—';
  }
  const at = email.lastIndexOf('@');
  const first = Array.from(at < 0 ? email : email.slice(0, at))[0] ?? '';
  return `${first}***${at < 0 ? '' : email.slice(at)}`;
}
