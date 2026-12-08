import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import axe from 'axe-core';
import type { ReactElement } from 'react';
import { MemoryRouter, useRoutes } from 'react-router-dom';
import { routes } from '../App';
import { useScopeStore } from '../shared/session/session';

function testClient() {
  return new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } });
}

export function renderPage(ui: ReactElement, { merchantId }: { merchantId?: string } = {}) {
  useScopeStore.setState({ merchantId });
  const client = testClient();
  return { client, ...render(<QueryClientProvider client={client}><MemoryRouter>{ui}</MemoryRouter></QueryClientProvider>) };
}

function AppRoutes() {
  return useRoutes(routes);
}

/**
 * The whole app (shell + lazy routes) at a URL. Uses the same route table through a plain
 * MemoryRouter: data routers build fetch Requests with jsdom's AbortSignal, which Node's fetch rejects.
 */
export function renderApp(path: string) {
  const client = testClient();
  return render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>);
}

/** axe-core accessibility check (color contrast needs real rendering, so it runs in Playwright only). */
export async function expectAccessible(container: Element) {
  const results = await axe.run(container, { rules: { 'color-contrast': { enabled: false }, region: { enabled: false } } });
  const violations = results.violations.map((v) => `${v.id}: ${v.help} (${v.nodes.map((n) => n.target.join(' ')).join(', ')})`);
  if (violations.length > 0) throw new Error(`Accessibility violations:\n${violations.join('\n')}`);
}
