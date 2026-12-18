import { useQuery } from '@tanstack/react-query';
import { create } from 'zustand';
import { api } from '../api/client';
import type { Me, Role } from '../api/types';

export const OPS_ROLES: Role[] = ['PLATFORM_ADMIN', 'OPS_ANALYST'];

export function isOps(me: Me | undefined): boolean {
  return !!me && me.roles.some((r) => OPS_ROLES.includes(r));
}

export function hasRole(me: Me | undefined, ...roles: Role[]): boolean {
  return !!me && me.roles.some((r) => roles.includes(r));
}

export function useMe() {
  // Default retry policy: a 401 is never retried (the client is already redirecting to login), but a
  // transient 5xx is, e.g. the gateway's membership lookup timing out right after login (503, retryable).
  return useQuery({ queryKey: ['me'], queryFn: () => api<Me>('/dashboard/v1/me'), staleTime: 5 * 60_000 });
}

/**
 * Which merchant the UI is looking at. Merchant users: one of their memberships (the gateway
 * re-checks membership on every request). Ops: a merchant id, or none for platform-wide figures.
 */
interface ScopeState {
  merchantId: string | undefined;
  setMerchantId: (id: string | undefined) => void;
}

export const useScopeStore = create<ScopeState>((set) => ({
  merchantId: undefined,
  setMerchantId: (merchantId) => set({ merchantId }),
}));

/** Query parameters every scoped request carries. */
export function useScopeParams(): { merchant_id?: string } {
  const merchantId = useScopeStore((s) => s.merchantId);
  return merchantId ? { merchant_id: merchantId } : {};
}
