/**
 * 把網址整理成可以放進網址列與登入往返狀態的相對路徑。
 * Email 不可出現在網址列（ADR-0013）：帶 `email` 參數或含 `@` 的值一律移除，片段不保留。
 */
export function safeLocation(href: string, origin: string): string {
  try {
    const url = new URL(href, origin);
    if (url.origin !== origin || decodeURIComponent(url.pathname).includes('@')) {
      return '/';
    }
    const unsafe = [...url.searchParams]
      .filter(([key, value]) => key.toLowerCase() === 'email' || `${key}=${value}`.includes('@'))
      .map(([key]) => key);
    unsafe.forEach((key) => url.searchParams.delete(key));
    return url.pathname + url.search;
  } catch {
    return '/';
  }
}
