import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { problem, server } from '../test/server';
import { unauthorized } from '../test/setup';
import { ApiError, api, withQuery } from './api/client';
import { currencyExponent, formatMoney, formatPercent, rangeFor } from './format/format';

describe('money formatting (minor units, ISO 4217 exponent)', () => {
  it('uses the currency exponent', () => {
    expect(currencyExponent('INR')).toBe(2);
    expect(currencyExponent('JPY')).toBe(0);
    expect(currencyExponent('BHD')).toBe(3);
    expect(formatMoney(14_999, 'INR', 'en-IN')).toBe('₹149.99');
    expect(formatMoney(1500, 'JPY', 'en-US')).toBe('¥1,500');
    expect(formatMoney(1500, 'BHD', 'en-US')).toContain('1.500');
  });

  it('degrades gracefully', () => {
    expect(formatMoney(100, 'XYZ1', 'en')).toBe('1.00 XYZ1');
    expect(formatPercent(null)).toBe('—');
    expect(formatPercent(0.876, 'en')).toBe('87.6%');
  });

  it('builds ranges ending at the next whole minute', () => {
    const { from, to } = rangeFor('1h', new Date('2026-12-05T10:15:30Z'));
    expect(to).toBe('2026-12-05T10:16:00.000Z');
    expect(from).toBe('2026-12-05T09:16:00.000Z');
  });
});

describe('API client', () => {
  it('sends the CSRF cookie as X-CSRF-Token on state-changing requests only', async () => {
    document.cookie = 'PG_CSRF=csrf-123';
    const seen: Record<string, string | null> = {};
    server.use(
      http.post('/dashboard/v1/merchant/api-keys', ({ request }) => {
        seen.post = request.headers.get('X-CSRF-Token');
        return HttpResponse.json({}, { status: 201 });
      }),
      http.get('/dashboard/v1/merchant/api-keys', ({ request }) => {
        seen.get = request.headers.get('X-CSRF-Token');
        return HttpResponse.json([]);
      }),
    );
    await api('/dashboard/v1/merchant/api-keys', { method: 'POST', body: {} });
    await api('/dashboard/v1/merchant/api-keys');
    expect(seen.post).toBe('csrf-123');
    expect(seen.get).toBeNull();
  });

  it('turns problem details into ApiError with the stable code', async () => {
    server.use(http.get('/dashboard/v1/merchant/settings', () => problem(403, 'tenant_mismatch', 'You can only view your own merchant.')));
    const error = await api('/dashboard/v1/merchant/settings').catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 403, code: 'tenant_mismatch', message: 'You can only view your own merchant.', requestId: 'req_test' });
  });

  it('hands a 401 to the login redirect', async () => {
    server.use(http.get('/dashboard/v1/me', () => problem(401, 'unauthorized')));
    await expect(api('/dashboard/v1/me')).rejects.toBeInstanceOf(ApiError);
    expect(unauthorized).toHaveBeenCalledOnce();
  });

  it('encodes query parameters and drops empty ones', () => {
    expect(withQuery('/x', { merchant_id: undefined, metrics: ['attempts', 'approval_rate'], limit: 10, q: '' }))
      .toBe('/x?metrics=attempts%2Capproval_rate&limit=10');
  });
});
