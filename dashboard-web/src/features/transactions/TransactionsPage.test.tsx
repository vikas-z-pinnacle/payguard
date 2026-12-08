import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it, onTestFinished, vi } from 'vitest';
import { transactionsPage1 } from '../../test/fixtures';
import { renderPage } from '../../test/render';
import { server } from '../../test/server';
import TransactionsPage from './TransactionsPage';

describe('Transactions', () => {
  it('virtualises rows: only a window of 100 rows is in the DOM', async () => {
    renderPage(<TransactionsPage />);
    expect(await screen.findByText(transactionsPage1.data[0]!.payment_id)).toBeInTheDocument();
    const rendered = screen.getAllByRole('row').length - 1; // minus header
    expect(rendered).toBeGreaterThan(5);
    expect(rendered).toBeLessThan(100);
  });

  it('follows next_cursor when scrolled near the end', async () => {
    // jsdom has no layout: give the scroll container a real size so the virtualiser keeps rendering rows.
    const rect = vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(DOMRect.fromRect({ width: 1000, height: 600 }));
    const height = vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(600);
    onTestFinished(() => { rect.mockRestore(); height.mockRestore(); });
    const cursors: (string | null)[] = [];
    server.use(http.get('/dashboard/v1/analytics/transactions', ({ request }) => {
      const cursor = new URL(request.url).searchParams.get('cursor');
      cursors.push(cursor);
      return HttpResponse.json(cursor === 'c2' ? { data: [], next_cursor: null } : transactionsPage1);
    }));
    renderPage(<TransactionsPage />);
    const region = await screen.findByRole('region', { name: 'Transactions' });
    region.scrollTop = 100 * 36;
    fireEvent.scroll(region);
    await waitFor(() => expect(cursors).toContain('c2'));
  });

  it('passes filters to the server', async () => {
    const seen: URLSearchParams[] = [];
    server.use(http.get('/dashboard/v1/analytics/transactions', ({ request }) => {
      seen.push(new URL(request.url).searchParams);
      return HttpResponse.json({ data: [], next_cursor: null });
    }));
    renderPage(<TransactionsPage />);
    await userEvent.selectOptions(await screen.findByLabelText('Status'), 'declined');
    await userEvent.type(screen.getByLabelText('Minimum fraud score'), '80');
    await waitFor(() => expect(seen.at(-1)?.get('min_fraud_score')).toBe('80'));
    expect(seen.at(-1)?.get('status')).toBe('declined');
    expect(await screen.findByText('Nothing here yet.')).toBeInTheDocument();
  });
});
