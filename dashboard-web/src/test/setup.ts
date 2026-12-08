import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterAll, afterEach, beforeAll, vi } from 'vitest';
import '../i18n';
import { setUnauthorizedHandler } from '../shared/api/client';
import { useScopeStore } from '../shared/session/session';
import { server } from './server';

// jsdom has no canvas: charts are rendered by a stub (layout and accessibility are what we test).
vi.mock('../shared/charts/echartsCore', () => ({ init: () => ({ setOption: () => undefined, resize: () => undefined, dispose: () => undefined }) }));

class ResizeObserverStub {
  observe() {}
  unobserve() {}
  disconnect() {}
}
globalThis.ResizeObserver = globalThis.ResizeObserver ?? (ResizeObserverStub as unknown as typeof ResizeObserver);

export const unauthorized = vi.fn();
setUnauthorizedHandler(unauthorized);

beforeAll(() => server.listen({ onUnhandledRequest: 'error' }));
afterEach(() => {
  cleanup();
  server.resetHandlers();
  unauthorized.mockReset();
  useScopeStore.setState({ merchantId: undefined });
  document.cookie = 'PG_CSRF=; expires=Thu, 01 Jan 1970 00:00:00 GMT';
});
afterAll(() => server.close());
