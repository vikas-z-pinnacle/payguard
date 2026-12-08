import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { type FormEvent, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError, api } from '../../shared/api/client';
import type { FallbackMode, MerchantSettings } from '../../shared/api/types';
import { hasRole, useMe, useScopeParams } from '../../shared/session/session';
import { Button, Card, ErrorMessage, Field, inputClass, Spinner } from '../../shared/ui/ui';

type Form = { display_name: string; fallback_mode: FallbackMode; fallback_threshold: string; review_score: string; decline_score: string };

function toForm(s: MerchantSettings): Form {
  return {
    display_name: s.display_name,
    fallback_mode: s.fraud_policy.fallback_mode,
    fallback_threshold: String(s.fraud_policy.fallback_threshold),
    review_score: String(s.fraud_policy.review_score),
    decline_score: String(s.fraud_policy.decline_score),
  };
}

/** Merchant settings with optimistic locking: the PATCH carries If-Match = the version read (412 if it changed). */
export default function SettingsPage() {
  const { t } = useTranslation();
  const scope = useScopeParams();
  const { data: me } = useMe();
  const queryClient = useQueryClient();
  const settings = useQuery({ queryKey: ['settings', scope], queryFn: () => api<MerchantSettings>('/dashboard/v1/merchant/settings', { query: scope }) });
  const [form, setForm] = useState<Form | null>(null);
  const [saved, setSaved] = useState(false);
  const canEdit = hasRole(me, 'MERCHANT_ADMIN', 'PLATFORM_ADMIN');

  useEffect(() => {
    if (settings.data) setForm(toForm(settings.data));
  }, [settings.data]);

  const save = useMutation({
    mutationFn: (f: Form) => api<MerchantSettings>('/dashboard/v1/merchant/settings', {
      method: 'PATCH',
      query: scope,
      contentType: 'application/merge-patch+json',
      headers: { 'If-Match': `"${settings.data?.version ?? ''}"` },
      body: {
        display_name: f.display_name,
        fraud_policy: {
          fallback_mode: f.fallback_mode,
          fallback_threshold: Number(f.fallback_threshold),
          review_score: Number(f.review_score),
          decline_score: Number(f.decline_score),
        },
      },
    }),
    onSuccess: (updated) => {
      queryClient.setQueryData(['settings', scope], updated);
      setSaved(true);
    },
  });

  if (settings.isPending || !form) return <Spinner />;
  if (settings.error) return <ErrorMessage error={settings.error} />;
  const conflict = save.error instanceof ApiError && save.error.status === 412;

  const submit = (e: FormEvent) => {
    e.preventDefault();
    setSaved(false);
    save.mutate(form);
  };
  const set = (k: keyof Form) => (e: { target: { value: string } }) => setForm({ ...form, [k]: e.target.value } as Form);

  return (
    <div className="max-w-2xl space-y-4">
      <h1 className="text-lg font-semibold">{t('settings.title')}</h1>
      <Card>
        <form onSubmit={submit} className="space-y-4" aria-label={t('settings.title')}>
          <Field label={t('settings.displayName')} htmlFor="display_name">
            <input id="display_name" className={inputClass} value={form.display_name} onChange={set('display_name')} disabled={!canEdit} maxLength={100} required />
          </Field>
          <fieldset className="space-y-3" disabled={!canEdit}>
            <legend className="text-sm font-semibold">{t('settings.fraudPolicy')}</legend>
            <Field label={t('settings.fallbackMode')} htmlFor="fallback_mode">
              <select id="fallback_mode" className={inputClass} value={form.fallback_mode} onChange={set('fallback_mode')}>
                {(['threshold', 'allow_all', 'decline_all'] as const).map((m) => <option key={m} value={m}>{t(`settings.modes.${m}`)}</option>)}
              </select>
            </Field>
            {form.fallback_mode === 'threshold' && (
              <Field label={t('settings.fallbackThreshold')} htmlFor="fallback_threshold">
                <input id="fallback_threshold" type="number" min={0} className={inputClass} value={form.fallback_threshold} onChange={set('fallback_threshold')} />
              </Field>
            )}
            <div className="grid grid-cols-2 gap-3">
              <Field label={t('settings.reviewScore')} htmlFor="review_score">
                <input id="review_score" type="number" min={0} max={100} className={inputClass} value={form.review_score} onChange={set('review_score')} />
              </Field>
              <Field label={t('settings.declineScore')} htmlFor="decline_score">
                <input id="decline_score" type="number" min={0} max={100} className={inputClass} value={form.decline_score} onChange={set('decline_score')} />
              </Field>
            </div>
          </fieldset>
          {conflict ? (
            <div role="alert" className="rounded-md bg-amber-50 p-3 text-sm text-amber-900">
              {t('settings.conflict')}{' '}
              <Button onClick={() => { save.reset(); void settings.refetch(); }}>{t('settings.reload')}</Button>
            </div>
          ) : save.error ? <ErrorMessage error={save.error} /> : null}
          {saved && <p role="status" className="text-sm text-emerald-700">{t('settings.saved')}</p>}
          {canEdit && <Button type="submit" variant="primary" disabled={save.isPending}>{t('common.save')}</Button>}
        </form>
      </Card>
    </div>
  );
}
