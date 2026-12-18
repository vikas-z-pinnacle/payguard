import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { lazy, Suspense, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { createBrowserRouter, Navigate, NavLink, Outlet, RouterProvider, type RouteObject } from 'react-router-dom';
import { ApiError, request } from './shared/api/client';
import type { Me } from './shared/api/types';
import { hasRole, isOps, useMe, useScopeStore } from './shared/session/session';
import { Button, ErrorBoundary, ErrorMessage, inputClass, Spinner } from './shared/ui/ui';

// Code-split per route (ADR-0020): ECharts ships only with Overview.
const OverviewPage = lazy(() => import('./features/overview/OverviewPage'));
const LiveFeedPage = lazy(() => import('./features/live-feed/LiveFeedPage'));
const TransactionsPage = lazy(() => import('./features/transactions/TransactionsPage'));
const SettingsPage = lazy(() => import('./features/settings/SettingsPage'));
const DevelopersPage = lazy(() => import('./features/developers/DevelopersPage'));
const ReviewsPage = lazy(() => import('./features/reviews/ReviewsPage'));

export function createQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: 15_000,
        refetchOnWindowFocus: false,
        // Retry transient failures, never client errors (4xx are answers, not glitches).
        retry: (count, error) => !(error instanceof ApiError && error.status < 500) && count < 2,
      },
    },
  });
}

function page(element: React.ReactNode, label: string) {
  return (
    <ErrorBoundary label={label}>
      <Suspense fallback={<Spinner />}>{element}</Suspense>
    </ErrorBoundary>
  );
}

export const routes: RouteObject[] = [
  {
    path: '/',
    element: <Shell />,
    children: [
      { index: true, element: <Navigate to="/overview" replace /> },
      { path: 'overview', element: page(<OverviewPage />, 'Overview') },
      { path: 'live', element: page(<LiveFeedPage />, 'Live feed') },
      { path: 'transactions', element: page(<TransactionsPage />, 'Transactions') },
      { path: 'settings', element: page(<SettingsPage />, 'Settings') },
      { path: 'developers', element: page(<DevelopersPage />, 'Developers') },
      { path: 'reviews', element: page(<ReviewsPage />, 'Reviews') },
      { path: '*', element: <Navigate to="/overview" replace /> },
    ],
  },
];

export default function App({ queryClient = createQueryClient() }: { queryClient?: QueryClient }) {
  const [router] = useState(() => createBrowserRouter(routes));
  return (
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>
  );
}

/** Layout: waits for the session (a 401 redirects to login in the API client), then shows nav + page. */
export function Shell() {
  const me = useMe();
  // A 401 has already started the login navigation: keep the spinner rather than flash "Sign in to continue".
  const redirecting = me.error instanceof ApiError && me.error.status === 401;
  if (me.isPending || redirecting) return <div className="p-6"><Spinner /></div>;
  if (me.error) return <div className="p-6"><ErrorMessage error={me.error} /></div>;
  return <Layout me={me.data} />;
}

function Layout({ me }: { me: Me }) {
  const { t } = useTranslation();
  const ops = isOps(me);
  const links: { to: string; label: string; show: boolean }[] = [
    { to: '/overview', label: t('nav.overview'), show: true },
    { to: '/live', label: t('nav.live'), show: true },
    { to: '/transactions', label: t('nav.transactions'), show: true },
    { to: '/settings', label: t('nav.settings'), show: !ops || hasRole(me, 'PLATFORM_ADMIN', 'OPS_ANALYST') },
    { to: '/developers', label: t('nav.developers'), show: hasRole(me, 'MERCHANT_ADMIN', 'MERCHANT_DEVELOPER') || ops },
    { to: '/reviews', label: t('nav.reviews'), show: ops },
  ];
  return (
    <div className="min-h-screen">
      <header className="border-b border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900">
        <div className="mx-auto flex max-w-7xl items-center gap-4 px-4 py-2">
          <span className="font-semibold text-brand-600">{t('app.title')}</span>
          <nav aria-label="Main" className="flex gap-1">
            {links.filter((l) => l.show).map((l) => (
              <NavLink key={l.to} to={l.to}
                       className={({ isActive }) => `rounded px-2 py-1 text-sm ${isActive ? 'bg-brand-50 text-brand-700' : 'text-slate-600 hover:text-slate-900 dark:text-slate-300'}`}>
                {l.label}
              </NavLink>
            ))}
          </nav>
          <div className="ml-auto flex items-center gap-3">
            <ScopePicker me={me} />
            <span className="text-sm text-slate-500">{me.name}</span>
            <SignOut />
          </div>
        </div>
      </header>
      <main className="mx-auto max-w-7xl p-4">
        <Outlet />
      </main>
    </div>
  );
}

/** Merchant users with several memberships pick one; ops pick a merchant id or stay platform-wide. */
function ScopePicker({ me }: { me: Me }) {
  const { t } = useTranslation();
  const { merchantId, setMerchantId } = useScopeStore();
  const ops = isOps(me);
  const firstMerchant = me.merchants[0]?.merchant_id;
  useEffect(() => {
    if (!ops && !merchantId && firstMerchant) setMerchantId(firstMerchant);
  }, [ops, merchantId, firstMerchant, setMerchantId]);
  const [draft, setDraft] = useState(merchantId ?? '');

  if (ops) {
    return (
      <form className="flex items-center gap-1" onSubmit={(e) => { e.preventDefault(); setMerchantId(draft.trim() || undefined); }}>
        <label htmlFor="scope-merchant" className="sr-only">{t('app.merchant')}</label>
        <input id="scope-merchant" className={`${inputClass} w-72 font-mono text-xs`} placeholder={t('app.merchantIdPlaceholder')}
               value={draft} onChange={(e) => setDraft(e.target.value)} pattern="[0-9a-fA-F-]{36}" />
        <Button type="submit">OK</Button>
        {merchantId && <Button onClick={() => { setDraft(''); setMerchantId(undefined); }}>{t('app.platform')}</Button>}
      </form>
    );
  }
  if (me.merchants.length <= 1) return <span className="text-sm">{me.merchants[0]?.display_name}</span>;
  return (
    <label className="text-sm">
      <span className="sr-only">{t('app.merchant')}</span>
      <select className={`${inputClass} w-auto`} value={merchantId ?? ''} onChange={(e) => setMerchantId(e.target.value)}>
        {me.merchants.map((m) => <option key={m.merchant_id} value={m.merchant_id}>{m.display_name}</option>)}
      </select>
    </label>
  );
}

function SignOut() {
  const { t } = useTranslation();
  return (
    <Button onClick={async () => {
      // The gateway ends its session and, when it knows the IdP's end-session endpoint, returns it:
      // going there ends the Keycloak session too, otherwise the next login is silent (SSO).
      let next = '/';
      try {
        const { data } = await request<{ logout_url?: string } | undefined>('/logout', { method: 'POST' });
        if (data?.logout_url) next = data.logout_url;
      } finally {
        window.location.assign(next);
      }
    }}>
      {t('app.signOut')}
    </Button>
  );
}
