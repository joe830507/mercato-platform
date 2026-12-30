/**
 * 把要搜尋的 Email 帶到帳號清單。只放在記憶體：
 * 網址列與瀏覽器歷史紀錄（含 router 的 `state`）都不可出現 Email（UI Spec 2.3）。
 */
let pending: string | undefined;

export function handOffSearchEmail(email: string) {
  pending = email;
}

export function peekSearchEmail(): string | undefined {
  return pending;
}

export function clearSearchEmail() {
  pending = undefined;
}
