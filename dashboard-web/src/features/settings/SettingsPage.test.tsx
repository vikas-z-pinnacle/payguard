import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { settings } from '../../test/fixtures';
import { expectAccessible, renderPage } from '../../test/render';
import { problem, server } from '../../test/server';
import SettingsPage from './SettingsPage';

describe('Settings', () => {
  it('saves a merge-patch with If-Match = the version read', async () => {
    let seen: { ifMatch: string | null; contentType: string | null; body: unknown } | undefined;
    server.use(http.patch('/dashboard/v1/merchant/settings', async ({ request }) => {
      seen = { ifMatch: request.headers.get('If-Match'), contentType: request.headers.get('Content-Type'), body: await request.json() };
      return HttpResponse.json({ ...settings, display_name: 'Acme Store', version: '4' });
    }));
    const { container } = renderPage(<SettingsPage />);
    const name = await screen.findByLabelText('Display name');
    await userEvent.clear(name);
    await userEvent.type(name, 'Acme Store');
    await userEvent.selectOptions(screen.getByLabelText('When fraud scoring is unavailable'), 'decline_all');
    await userEvent.click(screen.getByRole('button', { name: 'Save' }));

    expect(await screen.findByText('Settings saved.')).toBeInTheDocument();
    expect(seen?.ifMatch).toBe('"3"');
    expect(seen?.contentType).toBe('application/merge-patch+json');
    expect(seen?.body).toMatchObject({ display_name: 'Acme Store', fraud_policy: { fallback_mode: 'decline_all', review_score: 60 } });
    await expectAccessible(container);
  });

  it('explains a lost update (412) and offers a reload', async () => {
    server.use(http.patch('/dashboard/v1/merchant/settings', () => problem(412, 'version_mismatch')));
    renderPage(<SettingsPage />);
    await userEvent.click(await screen.findByRole('button', { name: 'Save' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Someone else changed these settings');
    expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument();
  });
});
