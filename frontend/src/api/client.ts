import type { ApiErrorBody } from './types';

/**
 * Thrown for any non-2xx response. Carries the backend's `{"error": "..."}` message
 * (`web.ApiExceptionHandler`) when present, falling back to the HTTP status text
 * otherwise (e.g. a 500 with no JSON body).
 */
export class ApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

/**
 * Deliberately no `VITE_API_BASE`/env-based base URL (design doc week6-frontend-react.md
 * §②-3-C) -- every call site here uses a path relative to the current origin. In dev,
 * Vite's `server.proxy` (vite.config.ts) forwards these to :8080; in prod, Spring Boot
 * serves both the API and this same-origin static bundle.
 */
async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...init?.headers,
    },
  });

  if (!response.ok) {
    let message = response.statusText || `HTTP ${response.status}`;
    try {
      const body = (await response.json()) as ApiErrorBody;
      if (body?.error) {
        message = body.error;
      }
    } catch {
      // Response had no JSON body (or wasn't JSON) -- fall back to statusText above.
    }
    throw new ApiError(response.status, message);
  }

  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}

export const apiClient = {
  get: <T>(path: string) => request<T>(path),
  post: <T>(path: string, body: unknown) =>
    request<T>(path, { method: 'POST', body: JSON.stringify(body) }),
  delete: <T>(path: string) => request<T>(path, { method: 'DELETE' }),
};
