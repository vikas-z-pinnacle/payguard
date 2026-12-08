import { useTranslation } from 'react-i18next';
import { ErrorBoundary } from '../../shared/ui/ui';
import { ApiKeysPanel } from './ApiKeysPage';
import { WebhooksPanel } from './WebhooksPanel';

export default function DevelopersPage() {
  const { t } = useTranslation();
  return (
    <div className="space-y-4">
      <h1 className="text-lg font-semibold">{t('nav.developers')}</h1>
      <ErrorBoundary label={t('developers.apiKeys')}>
        <ApiKeysPanel />
      </ErrorBoundary>
      <ErrorBoundary label={t('developers.webhooks')}>
        <WebhooksPanel />
      </ErrorBoundary>
    </div>
  );
}
