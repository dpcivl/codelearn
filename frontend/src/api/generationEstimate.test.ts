import { afterEach, describe, expect, it, vi } from 'vitest';
import { getGenerationEstimate } from './generationEstimate';
import { ApiError } from './client';

// Design doc generation-cost-estimate.md §⑥: fetch-mock unit test for the new API
// function, same pattern as `client.test.ts` (no MSW/real network).
describe('getGenerationEstimate', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('GETs /repositories/{id}/generation-estimate and returns the parsed body', async () => {
    const body = {
      repositoryId: 7,
      model: 'claude-sonnet-5',
      topK: 8,
      maxInputTokens: 4200,
      maxOutputTokens: 8000,
      maxEstimatedCostUsd: 0.1326,
    };
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => body });
    vi.stubGlobal('fetch', fetchMock);

    const result = await getGenerationEstimate(7);

    expect(fetchMock).toHaveBeenCalledWith('/repositories/7/generation-estimate', expect.anything());
    expect(result).toEqual(body);
  });

  it('propagates an ApiError on a non-2xx response (e.g. 409 repository not ready)', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 409,
        statusText: 'Conflict',
        json: async () => ({ error: 'Repository id 7 is not READY (current status: INDEXING)' }),
      }),
    );

    await expect(getGenerationEstimate(7)).rejects.toBeInstanceOf(ApiError);
    await expect(getGenerationEstimate(7)).rejects.toMatchObject({
      status: 409,
      message: 'Repository id 7 is not READY (current status: INDEXING)',
    });
  });
});
