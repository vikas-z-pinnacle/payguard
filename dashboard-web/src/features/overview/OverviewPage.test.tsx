import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { formatMoneyCompact } from '../../shared/format/format';
import { timeseries } from '../../test/fixtures';
import { expectAccessible, renderPage } from '../../test/render';
import { problem, server } from '../../test/server';
import OverviewPage, { seriesOption } from './OverviewPage';

describe('Overview', () => {
  it('shows headline figures formatted for the currency', async () => {
    const { container } = renderPage(<OverviewPage />);
    expect(await screen.findByText('1,250')).toBeInTheDocument();
    expect(screen.getByText('88%')).toBeInTheDocument();
    expect(screen.getByText(formatMoneyCompact(12_345_600, 'INR'))).toBeInTheDocument(); // e.g. ₹1.2L (en-IN) or ₹123.5K (en-US)
    expect(await screen.findByRole('img', { name: /3 hour buckets/ })).toBeInTheDocument();
    expect(await screen.findByText('pay_0193a1b200007000800000000000a003')).toBeInTheDocument();
    await expectAccessible(container);
  });

  it('isolates a failing widget: the chart errors, the rest of the page still works', async () => {
    server.use(http.get('/dashboard/v1/analytics/timeseries', () => problem(503, 'analytics_busy', 'Analytics is busy; retry shortly.')));
    renderPage(<OverviewPage />);
    const chartCard = await screen.findByRole('region', { name: 'Volume and approval rate' });
    expect(await within(chartCard).findByRole('alert')).toHaveTextContent('Analytics is busy');
    expect(await screen.findByText('1,250')).toBeInTheDocument();
  });

  it('switches the range and breakdown dimension, asking the server for the right data', async () => {
    const requests: URL[] = [];
    server.use(http.get('/dashboard/v1/analytics/breakdown', ({ request }) => {
      requests.push(new URL(request.url));
      return HttpResponse.json({ dimension: 'card_brand', rows: [{ key: 'visa', attempts: 5, approved: 5, approval_rate: 1, captured_amount: 1 }],
        other: { key: 'other', attempts: 0, approved: 0, approval_rate: 0, captured_amount: 0 } });
    }));
    renderPage(<OverviewPage />);
    await userEvent.click(screen.getByRole('button', { name: '7d' }));
    await userEvent.click(await screen.findByRole('tab', { name: 'Card brand' }));
    expect(await screen.findByText('visa')).toBeInTheDocument();
    const last = requests.at(-1)!;
    expect(last.searchParams.get('dimension')).toBe('card_brand');
    const days = (Date.parse(last.searchParams.get('to')!) - Date.parse(last.searchParams.get('from')!)) / 86_400_000;
    expect(days).toBe(7);
  });

  it('keeps gaps as gaps in the chart (null = no data, not zero)', () => {
    const option = seriesOption(timeseries) as { series: { data: [string, number | null][] }[] };
    expect(option.series[1]!.data[2]).toEqual(['2026-12-05T10:00:00Z', null]);
  });
});
