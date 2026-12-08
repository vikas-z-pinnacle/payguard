import type { Problem } from './types';

/**
 * The only way the app talks to the backend: same-origin requests to the gateway BFF.
 * - The session is an HttpOnly cookie; JavaScript never sees a token (ADR-0013 §3).
 * - State-changing requests echo the PG_CSRF cookie in X-CSRF-Token (double submit).
 * - Errors are RFC 9457 problems, surfaced as ApiError with the stable `code`.
 * - A 401 means the session is gone: hand over to the login redirect.
 */
export const LOGIN_URL = '/oauth2/authorization/payguard';

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly requestId: string | undefined;

  constructor(status: number, problem: Partial<Problem>) {
    super(problem.detail ?? problem.title ?? `Request failed (${status})`);
    this.name = 'ApiError';
    this.status = status;
    this.code = problem.code ?? 'unknown_error';
    this.requestId = problem.request_id;
  }
}

let onUnauthorized: () => void = () => window.location.assign(LOGIN_URL);

/** Tests replace the redirect. */
export function setUnauthorizedHandler(handler: () => void): void {
  onUnauthorized = handler;
}

export function readCookie(name: string): string | undefined {
  const prefix = `${name}=`;
  for (const part of document.cookie.split(';')) {
    const c = part.trim();
    if (c.startsWith(prefix)) return decodeURIComponent(c.slice(prefix.length));
  }
  return undefined;
}

const UNSAFE = new Set(['POST', 'PUT', 'PATCH', 'DELETE']);

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  body?: unknown;
  query?: Record<string, string | number | boolean | undefined | null | string[]>;
  headers?: Record<string, string>;
  contentType?: string;
  signal?: AbortSignal;
}

export function withQuery(path: string, query?: RequestOptions['query']): string {
  if (!query) return path;
  const params = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    params.set(k, Array.isArray(v) ? v.join(',') : String(v));
  }
  const qs = params.toString();
  return qs ? `${path}?${qs}` : path;
}

export interface ApiResponse<T> {
  data: T;
  headers: Headers;
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<ApiResponse<T>> {
  const method = options.method ?? 'GET';
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers };
  if (options.body !== undefined) headers['Content-Type'] = options.contentType ?? 'application/json';
  if (UNSAFE.has(method)) {
    const csrf = readCookie('PG_CSRF');
    if (csrf) headers['X-CSRF-Token'] = csrf;
  }
  // Absolute same-origin URL: identical in the browser, and required by fetch outside one (tests).
  const response = await fetch(new URL(withQuery(path, options.query), window.location.origin), {
    method,
    headers,
    credentials: 'same-origin',
    body: options.body === undefined ? undefined : JSON.stringify(options.body),
    signal: options.signal,
  });
  if (response.status === 401) {
    onUnauthorized();
    throw new ApiError(401, await problem(response));
  }
  if (!response.ok) throw new ApiError(response.status, await problem(response));
  if (response.status === 202 || response.status === 204) return { data: undefined as T, headers: response.headers };
  return { data: (await response.json()) as T, headers: response.headers };
}

export async function api<T>(path: string, options: RequestOptions = {}): Promise<T> {
  return (await request<T>(path, options)).data;
}

async function problem(response: Response): Promise<Partial<Problem>> {
  try {
    return (await response.json()) as Partial<Problem>;
  } catch {
    return { status: response.status, title: response.statusText };
  }
}
