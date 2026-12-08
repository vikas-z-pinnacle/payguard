import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { type FormEvent, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from '../../shared/api/client';
import type { ApiKey, CreatedApiKey, Scope } from '../../shared/api/types';
import { formatDateTime } from '../../shared/format/format';
import { hasRole, useMe, useScopeParams } from '../../shared/session/session';
import { Button, Card, EmptyState, ErrorMessage, Field, inputClass, Modal, SecretReveal, Spinner, StatusBadge } from '../../shared/ui/ui';

const SCOPES: Scope[] = ['payments:write', 'refunds:write', 'payouts:write', 'read'];

export function ApiKeysPanel() {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const { data: me } = useMe();
  const queryClient = useQueryClient();
  const keys = useQuery({ queryKey: ['api-keys', scope], queryFn: () => api<ApiKey[]>('/dashboard/v1/merchant/api-keys', { query: scope }) });
  const [creating, setCreating] = useState(false);
  const [created, setCreated] = useState<CreatedApiKey | null>(null);
  const [revoking, setRevoking] = useState<ApiKey | null>(null);
  const canLive = hasRole(me, 'MERCHANT_ADMIN', 'PLATFORM_ADMIN');

  const create = useMutation({
    mutationFn: (body: { mode: 'live' | 'test'; scopes: Scope[]; description?: string }) =>
      api<CreatedApiKey>('/dashboard/v1/merchant/api-keys', { method: 'POST', query: scope, body }),
    onSuccess: (key) => {
      setCreating(false);
      setCreated(key);
      void queryClient.invalidateQueries({ queryKey: ['api-keys'] });
    },
  });
  const revoke = useMutation({
    mutationFn: (keyId: string) => api<ApiKey>(`/dashboard/v1/merchant/api-keys/${encodeURIComponent(keyId)}/revoke`, { method: 'POST', query: scope }),
    onSuccess: () => {
      setRevoking(null);
      void queryClient.invalidateQueries({ queryKey: ['api-keys'] });
    },
  });

  return (
    <Card title={t('developers.apiKeys')} actions={<Button variant="primary" onClick={() => setCreating(true)}>{t('developers.newKey')}</Button>}>
      {keys.isPending && <Spinner />}
      {keys.error && <ErrorMessage error={keys.error} />}
      {keys.data?.length === 0 && <EmptyState>{t('common.none')}</EmptyState>}
      {keys.data && keys.data.length > 0 && (
        <table className="w-full text-sm">
          <thead>
            <tr className="text-left text-xs text-slate-500">
              <th className="py-1">Key</th><th>{t('developers.mode')}</th><th>{t('developers.scopes')}</th><th>Status</th><th>Created</th><th><span className="sr-only">Actions</span></th>
            </tr>
          </thead>
          <tbody>
            {keys.data.map((k) => (
              <tr key={k.key_id} className="border-t border-slate-100 dark:border-slate-800">
                <td className="py-1 font-mono text-xs">{k.key_id} <span className="text-slate-600 dark:text-slate-300">…{k.secret_hint}</span></td>
                <td>{k.mode}</td>
                <td className="text-xs">{k.scopes.join(', ')}</td>
                <td><StatusBadge status={k.status} /></td>
                <td className="text-xs">{formatDateTime(k.created_at)}</td>
                <td className="text-right">
                  {k.status === 'active' && <Button variant="danger" onClick={() => setRevoking(k)}>{t('developers.revoke')}</Button>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      <Modal open={creating} onOpenChange={setCreating} title={t('developers.newKey')}>
        <CreateKeyForm canLive={canLive} pending={create.isPending} error={create.error} onSubmit={(b) => create.mutate(b)} />
      </Modal>
      <Modal open={created !== null} onOpenChange={(o) => !o && setCreated(null)} title={created?.key_id ?? ''}>
        {created && <SecretReveal label={t('developers.secret')} secret={created.secret} />}
        <Button className="mt-4" onClick={() => setCreated(null)}>{t('common.close')}</Button>
      </Modal>
      <Modal open={revoking !== null} onOpenChange={(o) => !o && setRevoking(null)} title={t('developers.revoke')}
             description={t('developers.revokeConfirm', { key: revoking?.key_id ?? '' })}>
        {revoke.error && <ErrorMessage error={revoke.error} />}
        <div className="flex justify-end gap-2">
          <Button onClick={() => setRevoking(null)}>{t('common.cancel')}</Button>
          <Button variant="danger" disabled={revoke.isPending} onClick={() => revoking && revoke.mutate(revoking.key_id)}>{t('developers.revoke')}</Button>
        </div>
      </Modal>
    </Card>
  );
}

function CreateKeyForm({ canLive, pending, error, onSubmit }: {
  canLive: boolean;
  pending: boolean;
  error: unknown;
  onSubmit: (b: { mode: 'live' | 'test'; scopes: Scope[]; description?: string }) => void;
}) {
  const { t } = useTranslation();
  const [mode, setMode] = useState<'live' | 'test'>('test');
  const [scopes, setScopes] = useState<Scope[]>(['read']);
  const [description, setDescription] = useState('');
  const submit = (e: FormEvent) => {
    e.preventDefault();
    onSubmit({ mode, scopes, ...(description ? { description } : {}) });
  };
  return (
    <form onSubmit={submit} className="space-y-3">
      <Field label={t('developers.mode')} htmlFor="key-mode">
        <select id="key-mode" className={inputClass} value={mode} onChange={(e) => setMode(e.target.value as 'live' | 'test')}>
          <option value="test">test</option>
          {canLive && <option value="live">live</option>}
        </select>
      </Field>
      <fieldset>
        <legend className="text-sm font-medium">{t('developers.scopes')}</legend>
        {SCOPES.map((s) => (
          <label key={s} className="mr-3 inline-flex items-center gap-1 text-sm">
            <input type="checkbox" checked={scopes.includes(s)}
                   onChange={(e) => setScopes(e.target.checked ? [...scopes, s] : scopes.filter((x) => x !== s))} />
            {s}
          </label>
        ))}
      </fieldset>
      <Field label={t('developers.description')} htmlFor="key-description">
        <input id="key-description" className={inputClass} value={description} maxLength={200} onChange={(e) => setDescription(e.target.value)} />
      </Field>
      {error ? <ErrorMessage error={error} /> : null}
      <Button type="submit" variant="primary" disabled={pending || scopes.length === 0}>{t('common.create')}</Button>
    </form>
  );
}
