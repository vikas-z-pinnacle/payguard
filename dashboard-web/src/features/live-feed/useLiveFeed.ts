import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { withQuery } from '../../shared/api/client';
import type { FraudAlert, LiveFrame } from '../../shared/api/types';
import { useScopeParams } from '../../shared/session/session';

export type LiveStatus = 'connecting' | 'live' | 'reconnecting';

/** 500 ms frames: keep two minutes for the rolling counters. */
const MAX_FRAMES = 240;
const MAX_ALERTS = 50;

/**
 * The SSE live feed (ADR-0012). The browser's EventSource reconnects by itself; after a
 * reconnect the REST analytics are refetched (the stream is at-most-once, REST fills the gap).
 * Frames are rendered, not individual events, so 1,000 payments/s never means 1,000 renders/s.
 */
export function useLiveFeed() {
  const scope = useScopeParams();
  const queryClient = useQueryClient();
  const [frames, setFrames] = useState<LiveFrame[]>([]);
  const [alerts, setAlerts] = useState<FraudAlert[]>([]);
  const [status, setStatus] = useState<LiveStatus>('connecting');
  const everOpened = useRef(false);

  useEffect(() => {
    setFrames([]);
    setAlerts([]);
    everOpened.current = false;
    setStatus('connecting');
    const source = new EventSource(withQuery('/dashboard/v1/analytics/live', scope), { withCredentials: true });
    source.onopen = () => {
      if (everOpened.current) void queryClient.invalidateQueries({ queryKey: ['analytics'] });
      everOpened.current = true;
      setStatus('live');
    };
    source.onerror = () => setStatus('reconnecting');
    source.addEventListener('frame', (e) => {
      const frame = JSON.parse((e as MessageEvent<string>).data) as LiveFrame;
      setFrames((prev) => {
        const next = prev.length >= MAX_FRAMES ? prev.slice(prev.length - MAX_FRAMES + 1) : prev.slice();
        next.push(frame);
        return next;
      });
    });
    source.addEventListener('fraud_alert', (e) => {
      const alert = JSON.parse((e as MessageEvent<string>).data) as FraudAlert;
      setAlerts((prev) => [alert, ...prev].slice(0, MAX_ALERTS));
    });
    return () => source.close();
  }, [scope.merchant_id, queryClient]); // eslint-disable-line react-hooks/exhaustive-deps

  return { frames, alerts, status };
}

/** Sums the counters of frames within the last {@code seconds}. */
export function rollingTotals(frames: LiveFrame[], seconds: number) {
  const last = frames.at(-1);
  if (!last) return { attempts: 0, approved: 0, declined: 0, fraudDeclined: 0, captured: 0, currency: 'INR' };
  const cutoff = new Date(last.window_end).getTime() - seconds * 1000;
  let attempts = 0, approved = 0, declined = 0, fraudDeclined = 0, captured = 0;
  for (const f of frames) {
    if (new Date(f.window_end).getTime() <= cutoff) continue;
    attempts += f.counters.attempts;
    approved += f.counters.approved;
    declined += f.counters.declined;
    fraudDeclined += f.counters.fraud_declined;
    if (f.counters.currency === last.counters.currency) captured += f.counters.captured_amount;
  }
  return { attempts, approved, declined, fraudDeclined, captured, currency: last.counters.currency };
}
