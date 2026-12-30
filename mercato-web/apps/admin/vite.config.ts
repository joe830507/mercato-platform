import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// Keycloak 的 mercato-admin client 只登記 5173，埠被占用時直接失敗，不可自動換埠。
const server = {
  port: 5173,
  strictPort: true,
  proxy: { '/api': 'http://localhost:8080' },
};

export default defineConfig({
  plugins: [react()],
  server,
  preview: server,
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    restoreMocks: true,
  },
});
