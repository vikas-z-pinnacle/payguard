import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { type FormEvent, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from '../../shared/api/client';
import { type CreatedWebhookEndpoint, type Page, WEBHOOK_EVENT_TYPES, type WebhookDelivery, type WebhookEndpoint } from '../../shared/api/types';
import { formatDateTime } from '../../shared/format/format';
import { useScopeParams } from '../../shared/session/session';
import { Button, Card, EmptyState, ErrorMessage, Field, inputClass, Modal, SecretReveal, Spinner, StatusBadge } from '../../shared/ui/ui';

const BASE = '/dashboard/v1/merchant/webhook-endpoints';

export function WebhooksPanel() {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const queryClient = useQueryClient();
  const endpoints = useQuery({ queryKey: ['webhooks', scope], queryFn: () => api<WebhookEndpoint[]>(BASE, { query: scope }) });
  const [creating, setCreating] = useState(false);
  const [secret, setSecret] = useState<{ title: string; value: string } | null>(null);
  const [deliveriesFor, setDeliveriesFor] = useState<WebhookEndpoint | null>(null);
  const refresh = () => void queryClient.invalidateQueries({ queryKey: ['webhooks'] });

  const create = useMutation({
    mutationFn: (body: { url: string; enabled_events: string[] }) => api<CreatedWebhookEndpoint>(BASE, { method: 'POST', query: scope, body }),
    onSuccess: (ep) => {
      setCreating(false);
      setSecret({ title: ep.url, value: ep.signing_secret });
      refresh();
    },
  });
  const rotate = useMutation({
    mutationFn: (ep: WebhookEndpoint) =>
      api<{ signing_secret: string }>(`${BASE}/${ep.endpoint_id}/rotate-secret`, { method: 'POST', query: scope, body: { overlap_hours: 24 } }),
    onSuccess: (r, ep) => setSecret({ title: ep.url, value: r.signing_secret }),
  });
  const toggle = useMutation({
    mutationFn: (ep: WebhookEndpoint) => api<WebhookEndpoint>(`${BASE}/${ep.endpoint_id}`, {
      method: 'PATCH', query: scope, contentType: 'application/merge-patch+json',
      body: { status: ep.status === 'enabled' ? 'disabled' : 'enabled' },
    }),
    onSuccess: refresh,
  });
  const remove = useMutation({
    mutationFn: (ep: WebhookEndpoint) => api<void>(`${BASE}/${ep.endpoint_id}`, { method: 'DELETE', query: scope }),
    onSuccess: refresh,
  });
  const actionError = rotate.error ?? toggle.error ?? remove.error;

  return (
    <Card title={t('developers.webhooks')} actions={<Button variant="primary" onClick={() => setCreating(true)}>{t('developers.newEndpoint')}</Button>}>
      {endpoints.isPending && <Spinner />}
      {endpoints.error && <ErrorMessage error={endpoints.error} />}
      {actionError ? <ErrorMessage error={actionError} /> : null}
      {endpoints.data?.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
      <ul className="divide-y divide-slate-100 dark:divide-slate-800">
        {endpoints.data?.map((ep) => (
          <li key={ep.endpoint_id} className="flex flex-wrap items-center gap-2 py-2 text-sm">
            <span className="min-w-0 flex-1 truncate font-mono text-xs">{ep.url}</span>
            <StatusBadge status={ep.status} />
            <span className="text-xs text-slate-500">{ep.enabled_events.join(', ')}</span>
            <Button onClick={() => setDeliveriesFor(ep)}>{t('developers.deliveries')}</Button>
            <Button onClick={() => rotate.mutate(ep)}>{t('developers.rotate')}</Button>
            <Button onClick={() => toggle.mutate(ep)}>{ep.status === 'enabled' ? t('developers.disable') : t('developers.enable')}</Button>
            <Button variant="danger" onClick={() => remove.mutate(ep)}>{t('developers.delete')}</Button>
          </li>
        ))}
      </ul>

      <Modal open={creating} onOpenChange={setCreating} title={t('developers.newEndpoint')}>
        <CreateEndpointForm pending={create.isPending} error={create.error} onSubmit={(b) => create.mutate(b)} />
      </Modal>
      <Modal open={secret !== null} onOpenChange={(o) => !o && setSecret(null)} title={secret?.title ?? ''}>
        {secret && <SecretReveal label={t('developers.signingSecret')} secret={secret.value} />}
        <Button className="mt-4" onClick={() => setSecret(null)}>{t('common.close')}</Button>
      </Modal>
      <Modal open={deliveriesFor !== null} onOpenChange={(o) => !o && setDeliveriesFor(null)} title={`${t('developers.deliveries')}: ${deliveriesFor?.url ?? ''}`}>
        {deliveriesFor && <DeliveriesLog endpoint={deliveriesFor} />}
      </Modal>
    </Card>
  );
}

function CreateEndpointForm({ pending, error, onSubmit }: { pending: boolean; error: unknown; onSubmit: (b: { url: string; enabled_events: string[] }) => void }) {
  const { t } = useTranslation();
  const [url, setUrl] = useState('https://');
  const [all, setAll] = useState(true);
  const [events, setEvents] = useState<string[]>([]);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    onSubmit({ url, enabled_events: all ? ['*'] : events });
  };
  return (
    <form onSubmit={submit} className="space-y-3">
      <Field label={t('developers.url')} htmlFor="endpoint-url" hint="https only; public host names">
        <input id="endpoint-url" type="url" pattern="https://.*" required className={inputClass} value={url} onChange={(e) => setUrl(e.target.value)} />
      </Field>
      <label className="flex items-center gap-2 text-sm">
        <input type="checkbox" checked={all} onChange={(e) => setAll(e.target.checked)} /> {t('developers.allEvents')}
      </label>
      {!all && (
        <fieldset className="grid grid-cols-2 gap-1">
          <legend className="text-sm font-medium">{t('developers.events')}</legend>
          {WEBHOOK_EVENT_TYPES.map((type) => (
            <label key={type} className="flex items-center gap-1 text-xs">
              <input type="checkbox" checked={events.includes(type)}
                     onChange={(e) => setEvents(e.target.checked ? [...events, type] : events.filter((x) => x !== type))} />
              {type}
            </label>
          ))}
        </fieldset>
      )}
      {error ? <ErrorMessage error={error} /> : null}
      <Button type="submit" variant="primary" disabled={pending || (!all && events.length === 0)}>{t('common.create')}</Button>
    </form>
  );
}

function DeliveriesLog({ endpoint }: { endpoint: WebhookEndpoint }) {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const queryClient = useQueryClient();
  const deliveries = useQuery({
    queryKey: ['deliveries', endpoint.endpoint_id, scope],
    queryFn: () => api<Page<WebhookDelivery>>(`${BASE}/${endpoint.endpoint_id}/deliveries`, { query: scope }),
  });
  const resend = useMutation({
    mutationFn: (d: WebhookDelivery) => api<void>(`${BASE}/${endpoint.endpoint_id}/deliveries/${d.delivery_id}/resend`, { method: 'POST', query: scope }),
    onSuccess: () => void queryClient.invalidateQueries({ queryKey: ['deliveries', endpoint.endpoint_id] }),
  });
  if (deliveries.isPending) return <Spinner />;
  if (deliveries.error) return <ErrorMessage error={deliveries.error} />;
  if (deliveries.data.data.length === 0) return <EmptyState>{t('common.none')}</EmptyState>;
  return (
    <div className="max-h-96 overflow-auto">
      {resend.error ? <ErrorMessage error={resend.error} /> : null}
      <table className="w-full text-xs">
        <tbody>
          {deliveries.data.data.map((d) => (
            <tr key={d.delivery_id} className="border-t border-slate-100">
              <td className="py-1">{d.event_type}</td>
              <td><StatusBadge status={d.status} /></td>
              <td>{d.last_http_status ?? d.last_error_code ?? '—'}</td>
              <td>#{d.attempt_count}</td>
              <td>{formatDateTime(d.created_at)}</td>
              <td className="text-right">
                {d.status !== 'succeeded' && <Button onClick={() => resend.mutate(d)}>{t('developers.resend')}</Button>}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
