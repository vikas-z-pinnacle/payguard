import { act, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { alerts, frame, MERCHANT_ID } from '../../test/fixtures';
import { renderPage } from '../../test/render';
import LiveFeedPage from './LiveFeedPage';
import { rollingTotals } from './useLiveFeed';

/** Minimal EventSource double: the test pushes server events. */
class FakeEventSource {
  static instances: FakeEventSource[] = [];
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  closed = false;
  private listeners = new Map<string, ((e: MessageEvent<string>) => void)[]>();

  constructor(readonly url: string, readonly init?: EventSourceInit) {
    FakeEventSource.instances.push(this);
  }

  addEventListener(type: string, fn: (e: MessageEvent<string>) => void) {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), fn]);
  }

  emit(type: string, data: unknown) {
    for (const fn of this.listeners.get(type) ?? []) fn(new MessageEvent(type, { data: JSON.stringify(data) }));
  }

  close() {
    this.closed = true;
  }
}

describe('Live feed', () => {
  const original = globalThis.EventSource;
  beforeEach(() => {
    FakeEventSource.instances = [];
    globalThis.EventSource = FakeEventSource as unknown as typeof EventSource;
  });
  afterEach(() => {
    globalThis.EventSource = original;
  });

  it('opens one stream for the selected merchant and renders frames and immediate alerts', async () => {
    renderPage(<LiveFeedPage />, { merchantId: MERCHANT_ID });
    const source = FakeEventSource.instances[0]!;
    expect(source.url).toBe(`/dashboard/v1/analytics/live?merchant_id=${MERCHANT_ID}`);
    expect(source.init).toEqual({ withCredentials: true });

    act(() => {
      source.onopen?.();
      source.emit('frame', frame(10, '2026-12-05T10:00:00.500Z'));
      source.emit('frame', frame(70, '2026-12-05T10:00:01.000Z'));
      source.emit('fraud_alert', alerts[0]);
    });
    expect(screen.getByRole('status')).toHaveTextContent('Live');
    expect(screen.getByText('80')).toBeInTheDocument();                 // attempts in the last 60 s
    expect(screen.getByText('Showing a sample of 70')).toBeInTheDocument();
    expect(screen.getByText('pay_0193a1b200007000800000000000a003')).toBeInTheDocument();
  });

  it('shows reconnecting and closes the stream on unmount', () => {
    const { unmount } = renderPage(<LiveFeedPage />);
    const source = FakeEventSource.instances[0]!;
    act(() => source.onerror?.());
    expect(screen.getByRole('status')).toHaveTextContent('Reconnecting');
    unmount();
    expect(source.closed).toBe(true);
  });

  it('sums only frames inside the window and only the latest currency', () => {
    const frames = [frame(5, '2026-12-05T09:58:00.000Z'), frame(3, '2026-12-05T10:00:00.000Z'), frame(2, '2026-12-05T10:00:30.000Z')];
    expect(rollingTotals(frames, 60)).toMatchObject({ attempts: 5, captured: 5000, currency: 'INR' });
  });
});
