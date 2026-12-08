import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { opsAnalyst, reviewQueue } from './test/fixtures';
import { renderApp } from './test/render';
import { problem, server } from './test/server';
import { unauthorized } from './test/setup';

describe('App shell', () => {
  it('sends signed-out users to the OIDC login', async () => {
    server.use(http.get('/dashboard/v1/me', () => problem(401, 'unauthorized')));
    renderApp('/overview');
    await expect.poll(() => unauthorized.mock.calls.length).toBe(1);
  });

  it('shows merchant navigation, scopes requests to the merchant and hides ops-only pages', async () => {
    const seen: string[] = [];
    server.use(http.get('/dashboard/v1/analytics/summary', ({ request }) => {
      seen.push(new URL(request.url).searchParams.get('merchant_id') ?? 'none');
      return HttpResponse.json({ currency: 'INR', attempts: 1, approved: 1, declined: 0, fraud_declined: 0, approval_rate: 1,
        captured_amount: 0, refunded_amount: 0, average_ticket: 0, unscored: 0, as_of: '2026-12-05T10:00:00Z' });
    }));
    renderApp('/');
    const nav = await screen.findByRole('navigation', { name: 'Main' });
    expect(within(nav).getByRole('link', { name: 'Developers' })).toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'Reviews' })).not.toBeInTheDocument();
    await expect.poll(() => seen.at(-1)).toBe('0193a1b2-0000-7000-8000-0000000000aa');
  });

  it('gives ops the review queue; approving needs a note', async () => {
    server.use(http.get('/dashboard/v1/me', () => HttpResponse.json(opsAnalyst)));
    let decision: unknown;
    server.use(http.post('/dashboard/v1/reviews/:id/decision', async ({ request }) => {
      decision = await request.json();
      return HttpResponse.json({ ...reviewQueue.data[0], status: 'captured' });
    }));
    renderApp('/reviews');
    await userEvent.click(await screen.findByRole('button', { name: 'Approve' }));
    const dialog = await screen.findByRole('dialog');
    const confirm = within(dialog).getByRole('button', { name: 'Confirm' });
    expect(confirm).toBeDisabled();
    await userEvent.type(within(dialog).getByLabelText('Note (required)'), 'customer verified');
    await userEvent.click(confirm);
    expect(await screen.findByText('Decision recorded.')).toBeInTheDocument();
    expect(decision).toEqual({ decision: 'approve', note: 'customer verified' });
  });
});
