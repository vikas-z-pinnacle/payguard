import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';

// English is the source language; other locales are added as resource bundles (amounts and dates
// are formatted with Intl, so only strings live here).
export const resources = {
  en: {
    translation: {
      app: { title: 'PayGuard', signOut: 'Sign out', platform: 'All merchants (platform)', merchant: 'Merchant', merchantIdPlaceholder: 'Merchant ID' },
      nav: { overview: 'Overview', live: 'Live', transactions: 'Transactions', settings: 'Settings', developers: 'Developers', reviews: 'Reviews' },
      common: {
        loading: 'Loading…', unexpectedError: 'Something went wrong. Please retry.', requestId: 'request id', copy: 'Copy', copied: 'Copied',
        secretOnce: 'Copy this secret now. For your security it will not be shown again.', cancel: 'Cancel', save: 'Save', create: 'Create',
        close: 'Close', confirm: 'Confirm', loadMore: 'Load more', none: 'Nothing here yet.',
      },
      overview: {
        range: 'Time range', attempts: 'Attempts', approvalRate: 'Approval rate', captured: 'Captured', refunded: 'Refunded',
        averageTicket: 'Average ticket', fraudDeclined: 'Fraud declined', unscored: 'Decided by fallback', asOf: 'Data as of {{time}}',
        series: 'Volume and approval rate', breakdown: 'Breakdown', alerts: 'Fraud alerts',
        dims: { ip_country: 'Country', card_brand: 'Card brand', device_type: 'Device', decline_code: 'Decline reason' },
      },
      live: {
        title: 'Live feed', connecting: 'Connecting…', connected: 'Live', reconnecting: 'Reconnecting…', lastMinute: 'Last 60 seconds',
        sample: 'Recent transactions', sampled: 'Showing a sample of {{count}}', alerts: 'Fraud alerts',
      },
      transactions: { title: 'Transactions', status: 'Status', minScore: 'Minimum fraud score', all: 'All', payment: 'Payment', amount: 'Amount', score: 'Fraud score', created: 'Created', country: 'Country' },
      settings: {
        title: 'Settings', displayName: 'Display name', fraudPolicy: 'Fraud policy', fallbackMode: 'When fraud scoring is unavailable',
        fallbackThreshold: 'Approve up to (minor units)', reviewScore: 'Review at score', declineScore: 'Decline at score',
        modes: { threshold: 'Approve small payments only', allow_all: 'Approve all', decline_all: 'Decline all' },
        saved: 'Settings saved.', conflict: 'Someone else changed these settings. Reload to see the latest version, then reapply your change.', reload: 'Reload',
      },
      developers: {
        apiKeys: 'API keys', newKey: 'New API key', mode: 'Mode', scopes: 'Scopes', description: 'Description', revoke: 'Revoke',
        revokeConfirm: 'Revoke {{key}}? Requests signed with it will fail within seconds.', secret: 'Secret',
        webhooks: 'Webhook endpoints', newEndpoint: 'New endpoint', url: 'URL', events: 'Events', rotate: 'Rotate secret', disable: 'Disable', enable: 'Enable',
        delete: 'Delete', deliveries: 'Deliveries', resend: 'Resend', signingSecret: 'Signing secret', allEvents: 'All events (*)',
      },
      reviews: { title: 'Fraud review queue', approve: 'Approve', reject: 'Reject', note: 'Note (required)', decided: 'Decision recorded.', merchant: 'Merchant' },
    },
  },
} as const;

void i18n.use(initReactI18next).init({
  resources,
  lng: 'en',
  fallbackLng: 'en',
  interpolation: { escapeValue: false }, // React escapes
});

export default i18n;
