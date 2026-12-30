import { http, HttpResponse } from 'msw';
import type { INavigator } from 'oidc-client-ts';

import { createAuthSession, type AuthSession } from '../auth/session';
import { server } from './server';

export const AUTHORITY = 'http://keycloak.test/realms/mercato-staff';
const PROTOCOL = `${AUTHORITY}/protocol/openid-connect`;

const encode = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url');

/** 模擬 Keycloak 的 discovery 與 token 端點，並記下所有整頁導向。 */
export function fakeKeycloak() {
  const redirects: URL[] = [];
  const tokenRequests: URLSearchParams[] = [];
  const options = {
    expiresIn: 270,
    /** 換發時回傳的失敗方式。 */
    refreshFailure: undefined as 'invalid_grant' | 'network' | undefined,
  };
  let issued = 0;

  const navigator: INavigator = {
    prepare: async () => ({
      navigate: async ({ url }) => {
        redirects.push(new URL(url));
        return { url };
      },
      close: () => {},
    }),
    callback: async () => {},
  };

  server.use(
    http.get(`${AUTHORITY}/.well-known/openid-configuration`, () =>
      HttpResponse.json({
        issuer: AUTHORITY,
        authorization_endpoint: `${PROTOCOL}/auth`,
        token_endpoint: `${PROTOCOL}/token`,
        end_session_endpoint: `${PROTOCOL}/logout`,
      }),
    ),
    http.post(`${PROTOCOL}/token`, async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      tokenRequests.push(body);
      if (body.get('grant_type') === 'refresh_token') {
        if (options.refreshFailure === 'network') {
          return HttpResponse.error();
        }
        if (options.refreshFailure === 'invalid_grant') {
          return HttpResponse.json({ error: 'invalid_grant' }, { status: 400 });
        }
      }
      issued += 1;
      const now = Math.floor(Date.now() / 1000);
      return HttpResponse.json({
        token_type: 'Bearer',
        scope: 'openid',
        access_token: `access-${issued}`,
        refresh_token: `refresh-${issued}`,
        id_token: `${encode({ alg: 'none' })}.${encode({
          iss: AUTHORITY,
          aud: 'mercato-admin',
          sub: 'staff-1',
          iat: now,
          exp: now + 270,
        })}.signature`,
        expires_in: options.expiresIn,
      });
    }),
  );

  const createSession = () =>
    createAuthSession({ authority: AUTHORITY, redirectNavigator: navigator });
  const lastRedirect = () => redirects[redirects.length - 1]!;

  return {
    options,
    redirects,
    lastRedirect,
    tokenRequests,
    refreshCount: () =>
      tokenRequests.filter((body) => body.get('grant_type') === 'refresh_token').length,
    createSession,
    /** Keycloak 帶著 `code` 導回；相當於重新載入後的新分頁狀態。 */
    async returnFromLogin(): Promise<AuthSession> {
      const state = lastRedirect().searchParams.get('state')!;
      window.history.replaceState(null, '', `/?state=${state}&code=code-1`);
      const session = createSession();
      await session.start();
      return session;
    },
    async returnFromLogout(): Promise<AuthSession> {
      const state = lastRedirect().searchParams.get('state')!;
      window.history.replaceState(null, '', `/?state=${state}`);
      const session = createSession();
      await session.start();
      return session;
    },
    async login(path = '/'): Promise<AuthSession> {
      window.history.replaceState(null, '', path);
      await createSession().start();
      return this.returnFromLogin();
    },
  };
}
