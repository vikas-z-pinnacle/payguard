import { useTranslation } from 'react-i18next';
import { formatCount, formatMoney, formatPercent, formatTime } from '../../shared/format/format';
import { Card, EmptyState, ErrorBoundary, Kpi, StatusBadge } from '../../shared/ui/ui';
import { rollingTotals, useLiveFeed } from './useLiveFeed';

export default function LiveFeedPage() {
  const { t } = useTranslation();
  const { frames, alerts, status } = useLiveFeed();
  const totals = rollingTotals(frames, 60);
  const latest = frames.at(-1);
  return (
    <div className="space-y-4">
      <div className="flex items-center gap-3">
        <h1 className="text-lg font-semibold">{t('live.title')}</h1>
        <span role="status" aria-live="polite" className="flex items-center gap-1 text-sm">
          <span className={`h-2 w-2 rounded-full ${status === 'live' ? 'bg-emerald-500' : 'bg-amber-500'}`} aria-hidden />
          {t(`live.${status === 'live' ? 'connected' : status}`)}
        </span>
      </div>
      <ErrorBoundary label={t('live.lastMinute')}>
        <Card title={t('live.lastMinute')}>
          <dl className="grid grid-cols-2 gap-3 md:grid-cols-4">
            <Kpi label={t('overview.attempts')} value={formatCount(totals.attempts)} />
            <Kpi label={t('overview.approvalRate')} value={formatPercent(totals.attempts ? totals.approved / totals.attempts : null)} />
            <Kpi label={t('overview.fraudDeclined')} value={formatCount(totals.fraudDeclined)} />
            <Kpi label={t('overview.captured')} value={formatMoney(totals.captured, totals.currency)} />
          </dl>
        </Card>
      </ErrorBoundary>
      <div className="grid gap-4 lg:grid-cols-3">
        <div className="lg:col-span-2">
          <Card title={t('live.sample')}>
            {latest?.sampled && <p className="mb-2 text-xs text-slate-500">{t('live.sampled', { count: latest.counters.attempts })}</p>}
            {!latest || latest.sample.length === 0 ? (
              <EmptyState>{t('common.none')}</EmptyState>
            ) : (
              <table className="w-full text-sm">
                <tbody>
                  {latest.sample.map((row) => (
                    <tr key={row.payment_id} className="border-t border-slate-100 dark:border-slate-800">
                      <td className="py-1 font-mono text-xs">{row.payment_id}</td>
                      <td><StatusBadge status={row.status} /></td>
                      <td className="text-right tabular-nums">{formatMoney(row.amount, row.currency)}</td>
                      <td className="text-right tabular-nums">{row.fraud_score}</td>
                      <td className="text-right text-xs text-slate-500">{formatTime(row.created_at)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </Card>
        </div>
        <Card title={t('live.alerts')}>
          {alerts.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
          <ul aria-live="assertive" className="space-y-2">
            {alerts.map((a) => (
              <li key={`${a.payment_id}-${a.decided_at}`} className="flex items-center justify-between gap-2 text-sm">
                <span className="truncate font-mono text-xs">{a.payment_id}</span>
                <StatusBadge status={a.decision} />
                <span className="tabular-nums">{a.score}</span>
                <span className="tabular-nums">{formatMoney(a.amount, a.currency)}</span>
              </li>
            ))}
          </ul>
        </Card>
      </div>
    </div>
  );
}
