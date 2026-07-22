import { afterEach, describe, expect, it, vi } from 'vitest';
import { deleteRepository } from './repositories';
import { ApiError } from './client';

// Design doc repository-deletion.md §⑥: fetch-mock unit test for the new deleteRepository
// function, same pattern as api/generationEstimate.test.ts (no MSW/real network).
describe('deleteRepository', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('DELETEs /repositories/{id} and resolves with no value on a 204 response', async () => {
    const json = vi.fn();
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, status: 204, json });
    vi.stubGlobal('fetch', fetchMock);

    const result = await deleteRepository(7);

    expect(fetchMock).toHaveBeenCalledWith(
      '/repositories/7',
      expect.objectContaining({ method: 'DELETE' }),
    );
    expect(result).toBeUndefined();
    expect(json).not.toHaveBeenCalled();
  });

  it('propagates an ApiError on a 409 response (repository still PENDING/INDEXING)', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 409,
        statusText: 'Conflict',
        json: async () => ({ error: '레포 id 7는 현재 INDEXING 상태입니다 — 인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.' }),
      }),
    );

    await expect(deleteRepository(7)).rejects.toBeInstanceOf(ApiError);
    await expect(deleteRepository(7)).rejects.toMatchObject({ status: 409 });
  });

  it('propagates an ApiError on a 404 response (repository does not exist)', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: false,
        status: 404,
        statusText: 'Not Found',
        json: async () => ({ error: 'No repository found with id 999' }),
      }),
    );

    await expect(deleteRepository(999)).rejects.toMatchObject({ status: 404 });
  });
});
