import { useCallback, useEffect, useRef, useState } from 'react';

export interface FetchState<T> {
  data: T | null;
  loading: boolean;
  error: string | null;
  /** Re-runs `fetcher` without resetting `data` to null first (avoids a loading flash
   * on poll-driven refetches -- see `usePolling`). */
  refetch: () => void;
}

/**
 * Minimal data-fetching hook (design doc week6-frontend-react.md §②-4 "커스텀 훅 2~3개로
 * 충분" -- TanStack Query/SWR rejected as overkill for this app's scale). `fetcher` is
 * called once on mount and again whenever `deps` changes; `refetch` re-runs it on demand
 * (e.g. after a mutating POST, or from `usePolling`).
 *
 * A `mounted` guard discards results from stale/in-flight requests that resolve after
 * the component unmounts or `deps` changes again -- otherwise a slow first request
 * could overwrite a newer one's state (classic race in naive fetch-in-useEffect code).
 */
export function useFetch<T>(fetcher: () => Promise<T>, deps: unknown[]): FetchState<T> {
  const [data, setData] = useState<T | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const fetcherRef = useRef(fetcher);
  fetcherRef.current = fetcher;
  const [refetchToken, setRefetchToken] = useState(0);

  useEffect(() => {
    let mounted = true;
    setLoading(true);
    setError(null);
    fetcherRef
      .current()
      .then((result) => {
        if (mounted) {
          setData(result);
          setLoading(false);
        }
      })
      .catch((err: unknown) => {
        if (mounted) {
          setError(err instanceof Error ? err.message : '요청을 처리하지 못했습니다.');
          setLoading(false);
        }
      });
    return () => {
      mounted = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, refetchToken]);

  const refetch = useCallback(() => setRefetchToken((t) => t + 1), []);

  return { data, loading, error, refetch };
}
