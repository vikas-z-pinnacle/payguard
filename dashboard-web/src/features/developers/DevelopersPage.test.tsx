import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { apiKeys, endpoints } from '../../test/fixtures';
import { expectAccessible, renderPage } from '../../test/render';
import { server } from '../../test/server';
import DevelopersPage from './DevelopersPage';

describe('Developers', () => {
  it('creates an API key and shows its secret exactly once', async () => {
    let created = false;
    server.use(
      http.post('/dashboard/v1/merchant/api-keys', async ({ request }) => {
        expect(await request.json()).toEqual({ mode: 'test', scopes: ['read', 'payments:write'], description: 'checkout' });
        created = true;
        return HttpResponse.json({ ...apiKeys[0], key_id: 'pk_test_NewNewNewNewNewNewNewNewNe', secret: 'sk_shown_once', secret_hint: 'once' },
          { status: 201 });
      }),
      http.get('/dashboard/v1/merchant/api-keys', () =>
        HttpResponse.json(created ? [...apiKeys, { ...apiKeys[0], key_id: 'pk_test_NewNewNewNewNewNewNewNewNe', secret_hint: 'once' }] : apiKeys)),
    );
    const { container } = renderPage(<DevelopersPage />);
    await screen.findByText(/pk_test_AbCdEfGhIjKlMnOpQrStUvWx/);
    await expectAccessible(container);

    await userEvent.click(screen.getByRole('button', { name: 'New API key' }));
    const dialog = await screen.findByRole('dialog');
    await userEvent.click(within(dialog).getByLabelText('payments:write'));
    await userEvent.type(within(dialog).getByLabelText('Description'), 'checkout');
    await userEvent.click(within(dialog).getByRole('button', { name: 'Create' }));

    const reveal = await screen.findByRole('dialog', { name: 'pk_test_NewNewNewNewNewNewNewNewNe' });
    expect(within(reveal).getByDisplayValue('sk_shown_once')).toBeInTheDocument();
    expect(within(reveal).getByText(/will not be shown again/)).toBeInTheDocument();
    await userEvent.click(within(reveal).getByRole('button', { name: 'Close' }));
    expect(screen.queryByDisplayValue('sk_shown_once')).not.toBeInTheDocument();
    expect(await screen.findByText(/pk_test_NewNewNewNewNewNewNewNewNe/)).toBeInTheDocument();
  });

  it('revokes only after confirmation', async () => {
    let revoked = false;
    server.use(http.post('/dashboard/v1/merchant/api-keys/:id/revoke', ({ params }) => {
      revoked = params.id === apiKeys[0]!.key_id;
      return HttpResponse.json({ ...apiKeys[0], status: 'revoked' });
    }));
    renderPage(<DevelopersPage />);
    await userEvent.click(await screen.findByRole('button', { name: 'Revoke' }));
    const dialog = await screen.findByRole('dialog');
    expect(dialog).toHaveTextContent('Requests signed with it will fail within seconds');
    expect(revoked).toBe(false);
    await userEvent.click(within(dialog).getByRole('button', { name: 'Revoke' }));
    await screen.findByText(/pk_test_AbCdEfGhIjKlMnOpQrStUvWx/);
    expect(revoked).toBe(true);
  });

  it('creates a webhook endpoint for selected events and lets the merchant resend a failed delivery', async () => {
    let resent = '';
    server.use(
      http.post('/dashboard/v1/merchant/webhook-endpoints', async ({ request }) => {
        expect(await request.json()).toEqual({ url: 'https://hooks.acme.example/new', enabled_events: ['payment.captured'] });
        return HttpResponse.json({ ...endpoints[0], url: 'https://hooks.acme.example/new', signing_secret: 'whsec_once' }, { status: 201 });
      }),
      http.post('/dashboard/v1/merchant/webhook-endpoints/:id/deliveries/:delivery/resend', ({ params }) => {
        resent = String(params.delivery);
        return new HttpResponse(null, { status: 202 });
      }),
    );
    renderPage(<DevelopersPage />);
    await userEvent.click(await screen.findByRole('button', { name: 'New endpoint' }));
    const dialog = await screen.findByRole('dialog');
    const url = within(dialog).getByLabelText('URL');
    await userEvent.clear(url);
    await userEvent.type(url, 'https://hooks.acme.example/new');
    await userEvent.click(within(dialog).getByLabelText('All events (*)'));
    await userEvent.click(within(dialog).getByLabelText('payment.captured'));
    await userEvent.click(within(dialog).getByRole('button', { name: 'Create' }));
    expect(await screen.findByDisplayValue('whsec_once')).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: 'Close' }));

    await userEvent.click(screen.getByRole('button', { name: 'Deliveries' }));
    const log = await screen.findByRole('dialog');
    expect(await within(log).findByText('exhausted')).toBeInTheDocument();
    await userEvent.click(within(log).getByRole('button', { name: 'Resend' }));
    await expect.poll(() => resent).toBe('0193a1b2-0000-7000-8000-00000000d001');
  });
});
