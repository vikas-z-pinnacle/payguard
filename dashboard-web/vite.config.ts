import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// The dashboard is served on the gateway's origin in every environment (cookies are SameSite=Strict).
// In development, Vite proxies the BFF paths to a locally running api-gateway.
const gateway = process.env.PAYGUARD_GATEWAY_URL ?? 'http://localhost:8080';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/dashboard/v1': { target: gateway, changeOrigin: false },
      '/oauth2': { target: gateway, changeOrigin: false },
      '/login': { target: gateway, changeOrigin: false },
      '/logout': { target: gateway, changeOrigin: false },
    },
  },
  build: {
    sourcemap: true,
    target: 'es2022',
    // The tree-shaken ECharts chunk (~535 kB, ~180 kB gzip) is the largest and is loaded by chart routes only.
    chunkSizeWarningLimit: 600,
    rollupOptions: {
      output: {
        // ECharts is large; keep it in its own chunk, loaded only by chart routes.
        manualChunks: { echarts: ['echarts/core', 'echarts/charts', 'echarts/components', 'echarts/renderers'] },
      },
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
    include: ['src/**/*.test.{ts,tsx}'],
  },
});
