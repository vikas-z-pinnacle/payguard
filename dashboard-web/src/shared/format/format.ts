// Money and dates. Amounts are integers in the currency's minor unit (ISO 4217 exponent: INR 2, JPY 0, BHD 3).

const exponentCache = new Map<string, number>();

/** Number of minor-unit digits for a currency, from the platform's ISO 4217 data. */
export function currencyExponent(currency: string): number {
  const cached = exponentCache.get(currency);
  if (cached !== undefined) return cached;
  let exponent = 2;
  try {
    exponent = new Intl.NumberFormat('en', { style: 'currency', currency }).resolvedOptions().maximumFractionDigits ?? 2;
  } catch {
    exponent = 2; // unknown code: assume cents rather than failing the whole page
  }
  exponentCache.set(currency, exponent);
  return exponent;
}

export function formatMoney(minor: number, currency: string, locale?: string): string {
  const exponent = currencyExponent(currency);
  const major = minor / 10 ** exponent;
  try {
    return new Intl.NumberFormat(locale, { style: 'currency', currency, minimumFractionDigits: exponent, maximumFractionDigits: exponent })
      .format(major);
  } catch {
    return `${major.toFixed(exponent)} ${currency}`;
  }
}

/** Compact money for KPI tiles and axes, e.g. ₹1.2M. */
export function formatMoneyCompact(minor: number, currency: string, locale?: string): string {
  const major = minor / 10 ** currencyExponent(currency);
  try {
    return new Intl.NumberFormat(locale, { style: 'currency', currency, notation: 'compact', maximumFractionDigits: 1 }).format(major);
  } catch {
    return formatMoney(minor, currency, locale);
  }
}

export function formatPercent(ratio: number | null | undefined, locale?: string): string {
  if (ratio === null || ratio === undefined || Number.isNaN(ratio)) return '—';
  return new Intl.NumberFormat(locale, { style: 'percent', maximumFractionDigits: 1 }).format(ratio);
}

export function formatCount(n: number, locale?: string): string {
  return new Intl.NumberFormat(locale).format(n);
}

export function formatDateTime(iso: string, locale?: string): string {
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'medium' }).format(new Date(iso));
}

export function formatTime(iso: string, locale?: string): string {
  return new Intl.DateTimeFormat(locale, { timeStyle: 'medium' }).format(new Date(iso));
}

/** Time ranges offered by the dashboard; ends are "now" rounded down to the minute. */
export type RangeKey = '1h' | '24h' | '7d' | '30d';

const RANGE_MS: Record<RangeKey, number> = { '1h': 3_600_000, '24h': 86_400_000, '7d': 7 * 86_400_000, '30d': 30 * 86_400_000 };

export function rangeFor(key: RangeKey, now: Date = new Date()): { from: string; to: string } {
  const to = new Date(Math.floor(now.getTime() / 60_000) * 60_000 + 60_000);
  return { from: new Date(to.getTime() - RANGE_MS[key]).toISOString(), to: to.toISOString() };
}
