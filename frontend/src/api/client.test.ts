import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, apiClient } from './client';

// Gap-closing tests (qa-tester, Week 6 audit). `client.ts` is the single choke point
// every API call goes through, but had zero direct tests before this audit -- error
// handling (4xx/5xx, non-JSON bodies, 204, network failure) was only ever exercised
// indirectly by mocking the higher-level `api/repositories.ts`/`api/materials.ts`
// functions in page tests, which bypasses this file entirely and never actually proves
// the fetch/response-parsing branches here work.
describe('apiClient', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('returns the parsed JSON body on a 200 response', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        json: async () => ({ id: 1, identifier: 'octocat/hello-world' }),
      }),
    );

    const result = await apiClient.get<{ id: number }>('/repositories/1');

    expect(result).toEqual({ id: 1, identifier: 'octocat/hello-world' });
  });

  it('returns undefined for a 204 No Content response without attempting to parse a body', async () => {
    const json = vi.fn();
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, status: 204, json }));

    const result = await apiClient.get('/health');

    expect(result).toBeUndefined();
    expect(json).not.toHaveBeenCalled();
  });

  it('sends POST with a JSON content-type header and the serialized body', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      ok: true,
      status: 202,
      json: async () => ({ id: 5 }),
    });
    vi.stubGlobal('fetch', fetchMock);

    await apiClient.post('/repositories', { sourceType: 'GIT', location: 'https://x' });

    expect(fetchMock).toHaveBeenCalledWith(
      '/repositories',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ sourceType: 'GIT', location: 'https://x' }),
        headers: expect.objectContaining({ 'Content-Type': 'application/json' }),
      }),
    );
  });

  it('throws an ApiError carrying the backend "error" message on a 4xx JSON body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 400,
        statusText: 'Bad Request',
        json: async () => ({ error: 'location must start with https://, http://, or git@' }),
      }),
    );

    await expect(apiClient.post('/repositories', {})).rejects.toMatchObject({
      status: 400,
      message: 'location must start with https://, http://, or git@',
    });
  });

  it('is an instance of ApiError (distinguishable from a generic Error) and carries the status', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 409,
        statusText: 'Conflict',
        json: async () => ({ error: 'already being indexed' }),
      }),
    );

    await expect(apiClient.post('/repositories', {})).rejects.toBeInstanceOf(ApiError);

    try {
      await apiClient.post('/repositories', {});
      expect.fail('expected apiClient.post to reject');
    } catch (err) {
      expect(err).toBeInstanceOf(ApiError);
      expect((err as ApiError).status).toBe(409);
    }
  });

  it('falls back to statusText when a 5xx response has no JSON body at all', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 500,
        statusText: 'Internal Server Error',
        json: async () => {
          throw new SyntaxError('Unexpected end of JSON input');
        },
      }),
    );

    await expect(apiClient.get('/repositories')).rejects.toMatchObject({
      status: 500,
      message: 'Internal Server Error',
    });
  });

  it('falls back to "HTTP <status>" when both statusText and the JSON body are empty', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 502,
        statusText: '',
        json: async () => {
          throw new Error('no body');
        },
      }),
    );

    await expect(apiClient.get('/repositories')).rejects.toMatchObject({
      status: 502,
      message: 'HTTP 502',
    });
  });

  it('ignores a JSON error body that has no "error" field and falls back to statusText', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 404,
        statusText: 'Not Found',
        json: async () => ({ timestamp: '2026-01-01T00:00:00Z', path: '/repositories/999' }),
      }),
    );

    await expect(apiClient.get('/repositories/999')).rejects.toMatchObject({
      status: 404,
      message: 'Not Found',
    });
  });

  it('propagates a network failure (fetch itself rejects, e.g. offline/CORS) without swallowing it', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));

    await expect(apiClient.get('/repositories')).rejects.toThrow('Failed to fetch');
  });
});
