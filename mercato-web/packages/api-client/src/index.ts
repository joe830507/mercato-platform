import createClient, { type ClientOptions } from 'openapi-fetch';
import type { components, paths } from './generated/iam';

export type { components, paths };

/** API 型別一律由產生檔取得，不在此手寫。 */
export type Me = components['schemas']['Me'];
export type Problem = components['schemas']['Problem'];

/** 路徑本身已含 `/api/v1/...`，預設不加 baseUrl，走同網域相對路徑。 */
export function createApiClient(options: ClientOptions = {}) {
  return createClient<paths>(options);
}

export type ApiClient = ReturnType<typeof createApiClient>;
