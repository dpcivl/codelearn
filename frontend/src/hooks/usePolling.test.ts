import { renderHook } from '@testing-library/react';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { usePolling } from './usePolling';

// Gap-closing tests (qa-tester, Week 6 audit -- design doc week6-frontend-react.md §④
// risk table: "상태 폴링(setInterval)이 컴포넌트 언마운트 후에도 살아남아 메모리 누수/
// 불필요한 요청 지속"). No prior test exercised this hook in isolation -- only indirectly
// via RepositoryDetailPage, which has no test file at all before this audit. Uses fake
// timers so timing assertions are deterministic instead of relying on real wall-clock
// waits.
describe('usePolling', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('does not call the callback before intervalMs has elapsed', () => {
    const callback = vi.fn();
    renderHook(() => usePolling(callback, 4000, true));

    vi.advanceTimersByTime(3999);

    expect(callback).not.toHaveBeenCalled();
  });

  it('calls the callback once every intervalMs while enabled (matches the 4s design value)', () => {
    const callback = vi.fn();
    renderHook(() => usePolling(callback, 4000, true));

    vi.advanceTimersByTime(4000);
    expect(callback).toHaveBeenCalledTimes(1);

    vi.advanceTimersByTime(8000);
    expect(callback).toHaveBeenCalledTimes(3);
  });

  it('never calls the callback when enabled is false from the start', () => {
    const callback = vi.fn();
    renderHook(() => usePolling(callback, 4000, false));

    vi.advanceTimersByTime(60000);

    expect(callback).not.toHaveBeenCalled();
  });

  it('stops polling once enabled flips from true to false (status reached READY/FAILED)', () => {
    const callback = vi.fn();
    const { rerender } = renderHook(({ enabled }) => usePolling(callback, 4000, enabled), {
      initialProps: { enabled: true },
    });

    vi.advanceTimersByTime(4000);
    expect(callback).toHaveBeenCalledTimes(1);

    rerender({ enabled: false });
    vi.advanceTimersByTime(60000);

    expect(callback).toHaveBeenCalledTimes(1);
  });

  it('resumes polling with a fresh interval if enabled flips back to true', () => {
    const callback = vi.fn();
    const { rerender } = renderHook(({ enabled }) => usePolling(callback, 4000, enabled), {
      initialProps: { enabled: false },
    });

    vi.advanceTimersByTime(10000);
    expect(callback).not.toHaveBeenCalled();

    rerender({ enabled: true });
    vi.advanceTimersByTime(4000);
    expect(callback).toHaveBeenCalledTimes(1);
  });

  it('clears the interval on unmount -- no leaked timer keeps firing after navigating away', () => {
    const callback = vi.fn();
    const clearIntervalSpy = vi.spyOn(window, 'clearInterval');

    const { unmount } = renderHook(() => usePolling(callback, 4000, true));
    unmount();

    expect(clearIntervalSpy).toHaveBeenCalledTimes(1);

    vi.advanceTimersByTime(60000);
    expect(callback).not.toHaveBeenCalled();
  });

  it('always invokes the latest callback identity without tearing down the running interval', () => {
    const calls: string[] = [];
    const { rerender } = renderHook(({ cb }) => usePolling(cb, 4000, true), {
      initialProps: { cb: () => calls.push('first') },
    });

    // A new callback identity on every render (e.g. a fresh `refetch` closure) must not
    // restart the timer -- only intervalMs/enabled changing should do that (see the
    // hook's own doc comment).
    rerender({ cb: () => calls.push('second') });

    vi.advanceTimersByTime(4000);

    expect(calls).toEqual(['second']);
  });
});
