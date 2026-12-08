import { useInfiniteQuery } from '@tanstack/react-query';
import { type ColumnDef, flexRender, getCoreRowModel, useReactTable } from '@tanstack/react-table';
import { useVirtualizer } from '@tanstack/react-virtual';
import { useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from '../../shared/api/client';
import type { Page, TransactionRow } from '../../shared/api/types';
import { formatDateTime, formatMoney, rangeFor } from '../../shared/format/format';
import { useScopeParams } from '../../shared/session/session';
import { Card, EmptyState, ErrorMessage, inputClass, Spinner, StatusBadge } from '../../shared/ui/ui';

const STATUSES = ['', 'authorized', 'captured', 'partially_refunded', 'refunded', 'declined', 'failed', 'requires_review', 'canceled'];
const ROW_HEIGHT = 36;

/** Cursor-paginated, virtualised (TanStack Table + Virtual): thousands of rows render as ~20 DOM rows. */
export default function TransactionsPage() {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const [status, setStatus] = useState('');
  const [minScore, setMinScore] = useState('');
  const range = useMemo(() => rangeFor('30d'), []);

  const query = useInfiniteQuery({
    queryKey: ['analytics', 'transactions', scope, status, minScore],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) => api<Page<TransactionRow>>('/dashboard/v1/analytics/transactions', {
      query: { ...scope, ...range, status: status || undefined, min_fraud_score: minScore || undefined, limit: 100, cursor: pageParam },
    }),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  });
  const rows = useMemo(() => query.data?.pages.flatMap((p) => p.data) ?? [], [query.data]);

  const columns = useMemo<ColumnDef<TransactionRow>[]>(() => [
    { header: t('transactions.payment'), accessorKey: 'payment_id', cell: (c) => <span className="font-mono text-xs">{c.getValue<string>()}</span> },
    { header: t('transactions.status'), accessorKey: 'status', cell: (c) => <StatusBadge status={c.getValue<string>()} /> },
    { header: t('transactions.amount'), id: 'amount', cell: (c) => formatMoney(c.row.original.amount, c.row.original.currency) },
    { header: t('transactions.score'), accessorKey: 'fraud_score' },
    { header: t('transactions.country'), accessorKey: 'ip_country' },
    { header: t('transactions.created'), accessorKey: 'created_at', cell: (c) => formatDateTime(c.getValue<string>()) },
  ], [t]);
  const table = useReactTable({ data: rows, columns, getCoreRowModel: getCoreRowModel() });

  const scroller = useRef<HTMLDivElement>(null);
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scroller.current,
    estimateSize: () => ROW_HEIGHT,
    overscan: 10,
    initialRect: { width: 1000, height: 600 },
  });
  const items = virtualizer.getVirtualItems();
  const lastIndex = items.at(-1)?.index ?? -1;

  // Fetch the next page as the user nears the end.
  useEffect(() => {
    if (lastIndex >= rows.length - 20 && query.hasNextPage && !query.isFetchingNextPage) void query.fetchNextPage();
  }, [lastIndex, rows.length, query]);

  return (
    <div className="space-y-4">
      <h1 className="text-lg font-semibold">{t('transactions.title')}</h1>
      <Card>
        <div className="mb-3 flex flex-wrap gap-3">
          <label className="text-sm">
            {t('transactions.status')}{' '}
            <select className={`${inputClass} w-auto`} value={status} onChange={(e) => setStatus(e.target.value)}>
              {STATUSES.map((s) => <option key={s} value={s}>{s ? s.replace(/_/g, ' ') : t('transactions.all')}</option>)}
            </select>
          </label>
          <label className="text-sm">
            {t('transactions.minScore')}{' '}
            <input type="number" min={0} max={100} className={`${inputClass} w-24`} value={minScore} onChange={(e) => setMinScore(e.target.value)} />
          </label>
        </div>
        {query.isPending && <Spinner />}
        {query.error && <ErrorMessage error={query.error} />}
        {query.isSuccess && rows.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
        {rows.length > 0 && (
          <div ref={scroller} className="h-[600px] overflow-auto" role="region" aria-label={t('transactions.title')} tabIndex={0}>
            <table className="w-full text-sm" aria-rowcount={rows.length}>
              <thead className="sticky top-0 bg-white dark:bg-slate-900">
                {table.getHeaderGroups().map((hg) => (
                  <tr key={hg.id} className="text-left text-xs text-slate-500">
                    {hg.headers.map((h) => <th key={h.id} className="py-2">{flexRender(h.column.columnDef.header, h.getContext())}</th>)}
                  </tr>
                ))}
              </thead>
              <tbody style={{ height: virtualizer.getTotalSize(), position: 'relative' }}>
                {items.map((v) => {
                  const row = table.getRowModel().rows[v.index];
                  if (!row) return null;
                  return (
                    <tr key={row.id} aria-rowindex={v.index + 1} className="absolute left-0 flex w-full border-t border-slate-100 dark:border-slate-800"
                        style={{ height: ROW_HEIGHT, transform: `translateY(${v.start}px)` }}>
                      {row.getVisibleCells().map((cell) => (
                        <td key={cell.id} className="flex flex-1 items-center">{flexRender(cell.column.columnDef.cell, cell.getContext())}</td>
                      ))}
                    </tr>
                  );
                })}
              </tbody>
            </table>
            {query.isFetchingNextPage && <Spinner />}
          </div>
        )}
      </Card>
    </div>
  );
}
