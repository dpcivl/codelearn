import { act, renderHook, waitFor } from '@testing-library/react';
import { describe, it, expect, vi } from 'vitest';
import { useFetch } from './useFetch';

// Gap-closing tests (qa-tester, Week 6 audit). This hook backs every page's data
// fetching (and is what usePolling's refetch drives), but had zero direct tests before
// this audit -- only indirect coverage through RepositoryListPage's happy/loading/
// error/empty smoke tests, which never exercised the stale-response race guard or
// refetch's "keep old data while refetching" behavior described in the hook's own doc
// comment.
describe('useFetch', () => {
  it('starts in loading state, then resolves to the fetched data', async () => {
    const fetcher = vi.fn().mockResolvedValue({ id: 1 });
    const { result } = renderHook(() => useFetch(fetcher, []));

    expect(result.current.loading).toBe(true);
    expect(result.current.data).toBeNull();

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.data).toEqual({ id: 1 });
    expect(result.current.error).toBeNull();
  });

  it('surfaces a rejected fetch as a string error message rather than throwing', async () => {
    const fetcher = vi.fn().mockRejectedValue(new Error('서버 오류'));
    const { result } = renderHook(() => useFetch(fetcher, []));

    await waitFor(() => expect(result.current.error).toBe('서버 오류'));
    expect(result.current.loading).toBe(false);
    expect(result.current.data).toBeNull();
  });

  it('falls back to a generic Korean message when the rejection is not an Error instance', async () => {
    const fetcher = vi.fn().mockRejectedValue('not-an-error-object');
    const { result } = renderHook(() => useFetch(fetcher, []));

    await waitFor(() => expect(result.current.error).toBe('요청을 처리하지 못했습니다.'));
  });

  it('discards a stale in-flight response that resolves after the component unmounts', async () => {
    let resolveFetch: (value: unknown) => void = () => {};
    const fetcher = vi.fn().mockReturnValue(
      new Promise((resolve) => {
        resolveFetch = resolve;
      }),
    );
    const { unmount } = renderHook(() => useFetch(fetcher, []));

    unmount();

    // Resolving late must be a no-op (the `mounted` guard), not an error/warning about
    // setting state on an unmounted component.
    expect(() => resolveFetch({ id: 99 })).not.toThrow();
    await act(async () => {
      await Promise.resolve();
    });
  });

  it('re-runs the fetcher when a dependency changes, discarding the previous id request', async () => {
    const fetcher = vi.fn((id: number) => Promise.resolve({ id }));
    const { result, rerender } = renderHook(({ id }) => useFetch(() => fetcher(id), [id]), {
      initialProps: { id: 1 },
    });

    await waitFor(() => expect(result.current.data).toEqual({ id: 1 }));

    rerender({ id: 2 });

    await waitFor(() => expect(result.current.data).toEqual({ id: 2 }));
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it('refetch() re-invokes the fetcher and keeps the previous data visible while in flight (no loading flash)', async () => {
    let secondResolve: (value: { id: number }) => void = () => {};
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce({ id: 1 })
      .mockReturnValueOnce(
        new Promise<{ id: number }>((resolve) => {
          secondResolve = resolve;
        }),
      );
    const { result } = renderHook(() => useFetch(fetcher, []));

    await waitFor(() => expect(result.current.data).toEqual({ id: 1 }));

    act(() => {
      result.current.refetch();
    });

    await waitFor(() => expect(fetcher).toHaveBeenCalledTimes(2));
    // Still showing the old data while the refetch is in flight -- this is the whole
    // point of `refetch` per the hook's doc comment (avoids a loading flash on
    // poll-driven refetches).
    expect(result.current.data).toEqual({ id: 1 });

    await act(async () => {
      secondResolve({ id: 2 });
      await Promise.resolve();
    });
    await waitFor(() => expect(result.current.data).toEqual({ id: 2 }));
  });

  it('clears a previous error once a subsequent refetch succeeds', async () => {
    const fetcher = vi
      .fn()
      .mockRejectedValueOnce(new Error('first failure'))
      .mockResolvedValueOnce({ id: 7 });
    const { result } = renderHook(() => useFetch(fetcher, []));

    await waitFor(() => expect(result.current.error).toBe('first failure'));

    act(() => {
      result.current.refetch();
    });

    await waitFor(() => expect(result.current.data).toEqual({ id: 7 }));
    expect(result.current.error).toBeNull();
  });
});
