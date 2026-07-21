import { useEffect, useRef } from 'react';

/**
 * Re-runs `callback` every `intervalMs` while `enabled` is true (design doc
 * week6-frontend-react.md §②-4 "레포 상세" polling for PENDING/INDEXING status).
 *
 * Risk mitigations called out in the design's risk table, both handled here:
 * - `enabled` flipping to `false` (e.g. status reaches READY/FAILED) tears down the
 *   existing interval via the effect's own cleanup + re-run, so polling stops itself.
 * - The effect's cleanup function always calls `clearInterval` on unmount, so navigating
 *   away from the repository-detail screen mid-poll cannot leak a timer or keep firing
 *   requests against an unmounted component.
 *
 * `callback` is read through a ref (rather than an effect dependency) so a new callback
 * identity on every render does not tear down and restart the interval each time --
 * only `enabled`/`intervalMs` changing does that.
 */
export function usePolling(callback: () => void, intervalMs: number, enabled: boolean): void {
  const callbackRef = useRef(callback);
  callbackRef.current = callback;

  useEffect(() => {
    if (!enabled) {
      return undefined;
    }
    const id = window.setInterval(() => callbackRef.current(), intervalMs);
    return () => window.clearInterval(id);
  }, [enabled, intervalMs]);
}
