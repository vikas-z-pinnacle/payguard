import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from '../../shared/api/client';
import type { Page, TransactionRow } from '../../shared/api/types';
import { formatDateTime, formatMoney } from '../../shared/format/format';
import { useScopeParams } from '../../shared/session/session';
import { Button, Card, EmptyState, ErrorMessage, Field, inputClass, Modal, Spinner } from '../../shared/ui/ui';

type Decision = { payment: TransactionRow; decision: 'approve' | 'reject' };

/** Ops review queue, oldest first (closest to the 24 h auto-reject). */
export default function ReviewsPage() {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const queryClient = useQueryClient();
  const queue = useQuery({ queryKey: ['reviews', scope], queryFn: () => api<Page<TransactionRow>>('/dashboard/v1/reviews', { query: scope }) });
  const [pending, setPending] = useState<Decision | null>(null);
  const [note, setNote] = useState('');
  const [done, setDone] = useState(false);

  const decide = useMutation({
    mutationFn: (d: Decision) => api<TransactionRow>(`/dashboard/v1/reviews/${encodeURIComponent(d.payment.payment_id)}/decision`, {
      method: 'POST', body: { decision: d.decision, note },
    }),
    onSuccess: () => {
      setPending(null);
      setNote('');
      setDone(true);
      void queryClient.invalidateQueries({ queryKey: ['reviews'] });
    },
  });

  return (
    <div className="space-y-4">
      <h1 className="text-lg font-semibold">{t('reviews.title')}</h1>
      {done && <p role="status" className="text-sm text-emerald-700">{t('reviews.decided')}</p>}
      <Card>
        {queue.isPending && <Spinner />}
        {queue.error && <ErrorMessage error={queue.error} />}
        {queue.data?.data.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
        {queue.data && queue.data.data.length > 0 && (
          <table className="w-full text-sm">
            <thead>
              <tr className="text-left text-xs text-slate-500">
                <th className="py-1">{t('transactions.payment')}</th><th>{t('reviews.merchant')}</th><th>{t('transactions.amount')}</th>
                <th>{t('transactions.score')}</th><th>{t('transactions.created')}</th><th><span className="sr-only">Actions</span></th>
              </tr>
            </thead>
            <tbody>
              {queue.data.data.map((p) => (
                <tr key={p.payment_id} className="border-t border-slate-100 dark:border-slate-800">
                  <td className="py-1 font-mono text-xs">{p.payment_id}</td>
                  <td className="font-mono text-xs">{p.merchant_id.slice(0, 8)}</td>
                  <td className="tabular-nums">{formatMoney(p.amount, p.currency)}</td>
                  <td className="tabular-nums">{p.fraud_score}</td>
                  <td className="text-xs">{formatDateTime(p.created_at)}</td>
                  <td className="space-x-2 text-right">
                    <Button variant="primary" onClick={() => setPending({ payment: p, decision: 'approve' })}>{t('reviews.approve')}</Button>
                    <Button variant="danger" onClick={() => setPending({ payment: p, decision: 'reject' })}>{t('reviews.reject')}</Button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
      <Modal open={pending !== null} onOpenChange={(o) => !o && setPending(null)}
             title={pending ? `${t(`reviews.${pending.decision}`)}: ${pending.payment.payment_id}` : ''}>
        <form onSubmit={(e) => { e.preventDefault(); if (pending) decide.mutate(pending); }} className="space-y-3">
          <Field label={t('reviews.note')} htmlFor="review-note">
            <textarea id="review-note" className={inputClass} required minLength={5} maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} />
          </Field>
          {decide.error ? <ErrorMessage error={decide.error} /> : null}
          <div className="flex justify-end gap-2">
            <Button onClick={() => setPending(null)}>{t('common.cancel')}</Button>
            <Button type="submit" variant={pending?.decision === 'reject' ? 'danger' : 'primary'} disabled={decide.isPending || note.trim().length < 5}>
              {t('common.confirm')}
            </Button>
          </div>
        </form>
      </Modal>
    </div>
  );
}
