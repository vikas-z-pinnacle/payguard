import * as Tabs from '@radix-ui/react-tabs';
import type { EChartsCoreOption } from 'echarts/core';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { Timeseries } from '../../shared/api/types';
import { EChart } from '../../shared/charts/EChart';
import { formatCount, formatMoney, formatMoneyCompact, formatPercent, formatTime, type RangeKey } from '../../shared/format/format';
import { Card, EmptyState, ErrorBoundary, ErrorMessage, Kpi, Spinner, StatusBadge } from '../../shared/ui/ui';
import { useBreakdown, useFraudAlerts, useSummary, useTimeseries } from './api';

const RANGES: RangeKey[] = ['1h', '24h', '7d', '30d'];
const DIMENSIONS = ['ip_country', 'card_brand', 'device_type', 'decline_code'] as const;

export default function OverviewPage() {
  const { t } = useTranslation();
  const [range, setRange] = useState<RangeKey>('24h');
  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-lg font-semibold">{t('nav.overview')}</h1>
        <div role="group" aria-label={t('overview.range')} className="flex gap-1">
          {RANGES.map((r) => (
            <button
              key={r}
              type="button"
              aria-pressed={range === r}
              onClick={() => setRange(r)}
              className={`rounded px-2 py-1 text-sm ${range === r ? 'bg-brand-600 text-white' : 'bg-white text-slate-700 dark:bg-slate-800 dark:text-slate-200'}`}
            >
              {r}
            </button>
          ))}
        </div>
      </div>
      <ErrorBoundary label={t('overview.attempts')}>
        <SummaryTiles range={range} />
      </ErrorBoundary>
      <div className="grid gap-4 lg:grid-cols-3">
        <div className="lg:col-span-2">
          <ErrorBoundary label={t('overview.series')}>
            <SeriesCard range={range} />
          </ErrorBoundary>
        </div>
        <ErrorBoundary label={t('overview.alerts')}>
          <AlertsCard />
        </ErrorBoundary>
      </div>
      <ErrorBoundary label={t('overview.breakdown')}>
        <BreakdownCard range={range} />
      </ErrorBoundary>
    </div>
  );
}

function SummaryTiles({ range }: { range: RangeKey }) {
  const { t } = useTranslation();
  const { data, error, isPending } = useSummary(range);
  if (isPending) return <Spinner />;
  if (error) return <ErrorMessage error={error} />;
  return (
    <Card>
      <dl className="grid grid-cols-2 gap-3 md:grid-cols-4 lg:grid-cols-7">
        <Kpi label={t('overview.attempts')} value={formatCount(data.attempts)} />
        <Kpi label={t('overview.approvalRate')} value={formatPercent(data.approval_rate)} />
        <Kpi label={t('overview.captured')} value={formatMoneyCompact(data.captured_amount, data.currency)} />
        <Kpi label={t('overview.refunded')} value={formatMoneyCompact(data.refunded_amount, data.currency)} />
        <Kpi label={t('overview.averageTicket')} value={formatMoney(data.average_ticket, data.currency)} />
        <Kpi label={t('overview.fraudDeclined')} value={formatCount(data.fraud_declined)} />
        <Kpi label={t('overview.unscored')} value={formatCount(data.unscored)} />
      </dl>
      <p className="mt-2 text-xs text-slate-500">{t('overview.asOf', { time: formatTime(data.as_of) })}</p>
    </Card>
  );
}

export function seriesOption(ts: Timeseries): EChartsCoreOption {
  return {
    animation: false,
    tooltip: { trigger: 'axis' },
    legend: { data: ['Attempts', 'Approval rate'] },
    grid: { left: 48, right: 48, top: 32, bottom: 32 },
    xAxis: { type: 'time' },
    yAxis: [{ type: 'value', name: 'Attempts' }, { type: 'value', name: 'Approval', min: 0, max: 1, axisLabel: { formatter: (v: number) => `${Math.round(v * 100)}%` } }],
    series: [
      { name: 'Attempts', type: 'bar', large: true, sampling: 'lttb', data: ts.timestamps.map((t, i) => [t, ts.series.attempts?.[i] ?? null]) },
      { name: 'Approval rate', type: 'line', yAxisIndex: 1, showSymbol: false, sampling: 'lttb', connectNulls: false,
        data: ts.timestamps.map((t, i) => [t, ts.series.approval_rate?.[i] ?? null]) },
    ],
  };
}

function SeriesCard({ range }: { range: RangeKey }) {
  const { t } = useTranslation();
  const { data, error, isPending } = useTimeseries(range, ['attempts', 'approval_rate'], 600);
  const option = useMemo(() => (data ? seriesOption(data) : undefined), [data]);
  return (
    <Card title={t('overview.series')}>
      {isPending && <Spinner />}
      {error && <ErrorMessage error={error} />}
      {option && data && (
        <EChart option={option} label={`${t('overview.series')}: ${data.timestamps.length} ${data.bucket} buckets`} />
      )}
    </Card>
  );
}

function AlertsCard() {
  const { t } = useTranslation();
  const { data, error, isPending } = useFraudAlerts();
  return (
    <Card title={t('overview.alerts')}>
      {isPending && <Spinner />}
      {error && <ErrorMessage error={error} />}
      {data && data.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
      <ul className="max-h-72 space-y-2 overflow-auto">
        {data?.map((a) => (
          <li key={a.payment_id} className="flex items-center justify-between gap-2 text-sm">
            <span className="truncate font-mono text-xs">{a.payment_id}</span>
            <span className="tabular-nums">{formatMoney(a.amount, a.currency)}</span>
            <StatusBadge status={a.decision} />
            <span className="w-8 text-right tabular-nums" aria-label={`score ${a.score}`}>{a.score}</span>
          </li>
        ))}
      </ul>
    </Card>
  );
}

function BreakdownCard({ range }: { range: RangeKey }) {
  const { t } = useTranslation();
  const [dimension, setDimension] = useState<string>('ip_country');
  const { data, error, isPending } = useBreakdown(range, dimension);
  const max = Math.max(1, ...(data?.rows.map((r) => r.attempts) ?? [1]));
  return (
    <Card title={t('overview.breakdown')}>
      <Tabs.Root value={dimension} onValueChange={setDimension}>
        <Tabs.List aria-label={t('overview.breakdown')} className="mb-3 flex gap-2">
          {DIMENSIONS.map((d) => (
            <Tabs.Trigger key={d} value={d} className="rounded px-2 py-1 text-sm data-[state=active]:bg-brand-100 data-[state=active]:text-brand-700">
              {t(`overview.dims.${d}`)}
            </Tabs.Trigger>
          ))}
        </Tabs.List>
        {DIMENSIONS.map((d) => (
          <Tabs.Content key={d} value={d}>
            {isPending && <Spinner />}
            {error && <ErrorMessage error={error} />}
            {data && (
              <table className="w-full text-sm">
                <thead>
                  <tr className="text-left text-xs text-slate-500">
                    <th className="py-1">{t(`overview.dims.${d}`)}</th>
                    <th>{t('overview.attempts')}</th>
                    <th>{t('overview.approvalRate')}</th>
                  </tr>
                </thead>
                <tbody>
                  {[...data.rows, ...(data.other.attempts > 0 ? [data.other] : [])].map((row) => (
                    <tr key={row.key} className="border-t border-slate-100 dark:border-slate-800">
                      <td className="py-1">{row.key}</td>
                      <td className="w-1/2">
                        <div className="flex items-center gap-2">
                          <div className="h-2 rounded bg-brand-500" style={{ width: `${(row.attempts / max) * 100}%` }} aria-hidden />
                          <span className="tabular-nums">{formatCount(row.attempts)}</span>
                        </div>
                      </td>
                      <td className="tabular-nums">{formatPercent(row.approval_rate)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </Tabs.Content>
        ))}
      </Tabs.Root>
    </Card>
  );
}
