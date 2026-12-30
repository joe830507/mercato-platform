import { setupServer } from 'msw/node';

/** 各測試用 `server.use(...)` 加上需要的回應；沒有預設 handler。 */
export const server = setupServer();
