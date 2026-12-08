import { useQuery } from '@tanstack/react-query';
import { api } from '../../shared/api/client';
import type { Breakdown, FraudAlert, Metric, Summary, Timeseries } from '../../shared/api/types';
import { rangeFor, type RangeKey } from '../../shared/format/format';
import { useScopeParams } from '../../shared/session/session';

export function useSummary(range: RangeKey) {
  const scope = useScopeParams();
  return useQuery({
    queryKey: ['analytics', 'summary', scope, range],
    queryFn: () => api<Summary>('/dashboard/v1/analytics/summary', { query: { ...scope, ...rangeFor(range) } }),
    refetchInterval: 30_000,
  });
}

/** maxPoints = chart pixel width: the server never returns more points than can be drawn (ADR-0020). */
export function useTimeseries(range: RangeKey, metrics: Metric[], maxPoints: number) {
  const scope = useScopeParams();
  return useQuery({
    queryKey: ['analytics', 'timeseries', scope, range, metrics, maxPoints],
    queryFn: () => api<Timeseries>('/dashboard/v1/analytics/timeseries', {
      query: { ...scope, ...rangeFor(range), metrics, max_points: Math.max(10, Math.min(2000, Math.round(maxPoints))) },
    }),
    refetchInterval: 30_000,
  });
}

export function useBreakdown(range: RangeKey, dimension: string) {
  const scope = useScopeParams();
  return useQuery({
    queryKey: ['analytics', 'breakdown', scope, range, dimension],
    queryFn: () => api<Breakdown>('/dashboard/v1/analytics/breakdown', { query: { ...scope, ...rangeFor(range), dimension, limit: 8 } }),
  });
}

export function useFraudAlerts() {
  const scope = useScopeParams();
  return useQuery({
    queryKey: ['analytics', 'fraud-alerts', scope],
    queryFn: () => api<FraudAlert[]>('/dashboard/v1/analytics/fraud-alerts', {
      query: { ...scope, since: new Date(Date.now() - 86_400_000).toISOString(), limit: 20 },
    }),
    refetchInterval: 30_000,
  });
}
