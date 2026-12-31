import type { AccountAction, ActionResult } from './actions';
import type { AccountDetail } from './api';
import { statusLabels } from './format';

/** 只用於顯示提醒文字，不拿來決定功能是否可用。 */
const SUPER_ADMIN = 'SUPER_ADMIN';

const CHECK_SUPER_ADMIN =
  '請先確認另一位 SUPER_ADMIN 能實際登入，否則可能沒有人能管理系統。';

export interface ActionText {
  title: string;
  confirm: string;
  lines: string[];
  reasonLabel: string;
}

/** 選到最高權限角色時的提醒（UI-A03）。 */
export function assignWarning(roleCode: string | undefined, name: string): string | undefined {
  return roleCode === SUPER_ADMIN ? `將授予 ${name} 的最高權限。` : undefined;
}

export function actionText(action: AccountAction, account: AccountDetail): ActionText {
  const name = account.displayName ?? '這個帳號';
  const email = account.email ? [account.email] : [];
  const text = (title: string, confirm: string, ...lines: string[]): ActionText => ({
    title,
    confirm,
    lines,
    reasonLabel: '原因',
  });

  switch (action.kind) {
    case 'setup':
      return text(`重寄設定信給 ${name}？`, '重寄', '新的連結 1 小時內有效。');
    case 'disable':
      return text(
        `停用 ${name}？`,
        '確認停用',
        ...email,
        '停用後，對方立即登出且無法登入；之後可由管理員重新啟用。',
        ...(account.roleAssignments.some((a) => a.roleCode === SUPER_ADMIN)
          ? [CHECK_SUPER_ADMIN]
          : []),
      );
    case 'enable':
      return text(
        `重新啟用 ${name}？`,
        '確認啟用',
        '對方可以再次登入，原本的角色不變。',
        '已登出的裝置需要重新登入。',
      );
    case 'suspend':
      return text(
        `停權 ${account.email ?? name}？`,
        '確認停權',
        '停權後，對方立即登出，且不能登入、加入購物車或下單。',
        '進行中的訂單【不會】自動取消，會照常履約；需要取消時由平台營運個別處理。',
      );
    case 'unsuspend':
      return text(
        `解除 ${account.email ?? name} 的停權？`,
        '確認解除停權',
        '對方可以再次登入；停權前登入的裝置，最長 5 分鐘內可能仍可使用，之後需要重新登入。',
      );
    case 'unlock':
      return text(
        `解除 ${name} 的登入鎖定？`,
        '解除鎖定',
        '只解除連續輸入錯誤造成的 15 分鐘鎖定，不影響停用或停權狀態。',
      );
    case 'assign':
      return { ...text(`指派角色給 ${name}`, '確認指派'), reasonLabel: '變更原因' };
    case 'revoke': {
      const { roleCode, assignmentId } = action.assignment;
      const last = account.roleAssignments.every((a) => a.assignmentId === assignmentId);
      return {
        ...text(
          last ? `移除 ${name} 的最後一個角色？` : `移除 ${name} 的 ${roleCode} 角色？`,
          '確認移除',
          ...(last
            ? ['移除後這個帳號沒有任何角色，將無法使用後台功能，直到重新指派角色。']
            : []),
          ...(roleCode === SUPER_ADMIN ? [`將移除 ${name} 的最高權限。`, CHECK_SUPER_ADMIN] : []),
        ),
        reasonLabel: '變更原因',
      };
    }
  }
}

export function successMessage(
  action: AccountAction,
  account: AccountDetail,
  result: ActionResult,
): string {
  const name = account.displayName ?? '這個帳號';
  const message = {
    setup: '已安排處理；對方若已完成設定，不會收到信。',
    disable: `已停用 ${name}。`,
    enable: '已重新啟用。',
    suspend: '已停權這個買家。',
    unsuspend: '已解除停權。',
    unlock: '已安排解除登入鎖定。',
    assign: '已指派角色。',
    revoke: '已移除角色。',
  }[action.kind];
  const warnings =
    result.type === 'account'
      ? result.account.warnings
      : result.type === 'revoked'
        ? result.response.warnings
        : undefined;
  return warnings?.includes('CHECK_REMAINING_SUPER_ADMIN_LOGIN')
    ? `${message}請立即確認其他 SUPER_ADMIN 能正常登入。`
    : message;
}

/**
 * 結果無法確認、重讀後發現目標狀態已達成時的訊息；未達成回傳 `undefined`。
 * 重寄設定信與解除鎖定沒有可比對的狀態。
 */
export function completedState(
  action: AccountAction,
  latest: AccountDetail,
  roleId: string,
): string | undefined {
  const status = (expected: AccountDetail['status']) =>
    latest.status === expected ? `目前狀態：${statusLabels[expected]}` : undefined;
  switch (action.kind) {
    case 'disable':
      return status('DISABLED');
    case 'suspend':
      return status('SUSPENDED');
    case 'enable':
    case 'unsuspend':
      return status('ACTIVE');
    case 'assign': {
      const assigned = latest.roleAssignments.find((a) => a.roleId === roleId);
      return assigned && `目前狀態：已具有 ${assigned.roleCode} 角色`;
    }
    case 'revoke': {
      const { assignmentId, roleCode } = action.assignment;
      return latest.roleAssignments.some((a) => a.assignmentId === assignmentId)
        ? undefined
        : `目前狀態：沒有 ${roleCode} 角色`;
    }
    case 'setup':
    case 'unlock':
      return undefined;
  }
}

/** 各操作專屬的錯誤文案（UI-A03、UI-A05）。 */
export function actionErrors(action: AccountAction): Record<string, string> {
  const statusChange = ['disable', 'enable', 'suspend', 'unsuspend'].includes(action.kind);
  return {
    NOT_FOUND: '找不到這個帳號。',
    INVALID_STATUS_TRANSITION:
      action.kind === 'unlock'
        ? '這個帳號目前的狀態無法解除鎖定。'
        : '這個帳號目前的狀態無法執行這個操作。',
    LAST_SUPER_ADMIN:
      action.kind === 'revoke'
        ? '這是最後一位使用中的 SUPER_ADMIN，不能移除這個角色。請先指派另一位。'
        : '這是最後一位使用中的 SUPER_ADMIN，不能停用。請先指派另一位。',
    SELF_ROLE_CHANGE_FORBIDDEN: '你不能修改自己的角色。',
    ...(statusChange && { INTERNAL_ERROR: '系統發生錯誤，帳號狀態沒有變更。請稍後再試。' }),
  };
}
