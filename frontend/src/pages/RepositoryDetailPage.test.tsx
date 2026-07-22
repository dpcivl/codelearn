import { act, render, screen, waitFor, within } from '@testing-library/react';
import { fireEvent } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { RepositoryDetailPage } from './RepositoryDetailPage';
import * as repositoriesApi from '../api/repositories';
import * as materialsApi from '../api/materials';
import * as costApi from '../api/cost';
import * as generationEstimateApi from '../api/generationEstimate';
import type {
  CostReportResponse,
  GenerationEstimateResponse,
  IndexingProgressResponse,
  RepositoryResponse,
} from '../api/types';

// Gap-closing tests (qa-tester, Week 6 audit). This page had NO test file at all before
// this audit, despite being the one screen that actually contains the design's riskiest
// piece of logic -- status polling with cleanup (design doc §④ risk table) -- and a
// second cost-trigger ConfirmDialog gate (material generation) that was never verified
// beyond the registration-form gate in RepositoryListPage.test.tsx.

function renderDetail(id = 7) {
  return render(
    <MemoryRouter initialEntries={[`/repositories/${id}`]}>
      <Routes>
        <Route path="/repositories/:repositoryId" element={<RepositoryDetailPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

const readyCost: CostReportResponse = {
  repositoryId: 7,
  repositoryCount: null,
  totalCalls: 3,
  totalEstimatedCostUsd: 0.015,
  unpricedCallCount: 0,
  byPurpose: [],
  byModel: [],
  indexing: { purposes: ['INDEXING'], calls: 1, costUsd: 0.01 },
  generation: { purposes: ['GENERATION'], calls: 2, costUsd: 0.005 },
  failed: { purposes: [], calls: 0, costUsd: null },
  materialCount: 1,
  avgGenerationCostPerMaterialUsd: 0.0025,
};

function repo(status: RepositoryResponse['status'], overrides: Partial<RepositoryResponse> = {}): RepositoryResponse {
  return { id: 7, identifier: 'octocat/hello-world', status, lastIndexedAt: null, errorMessage: null, ...overrides };
}

const readyEstimate: GenerationEstimateResponse = {
  repositoryId: 7,
  model: 'claude-sonnet-5',
  topK: 8,
  maxInputTokens: 4200,
  maxOutputTokens: 8000,
  maxEstimatedCostUsd: 0.1326,
};

function progress(overrides: Partial<IndexingProgressResponse> = {}): IndexingProgressResponse {
  return {
    repositoryId: 7,
    status: 'INDEXING',
    phase: 'SUMMARIZING',
    filesCollected: 0,
    filesSummarized: 0,
    chunksTotal: 0,
    chunksEmbedded: 0,
    lastActivityAt: null,
    indexingStartedAt: null,
    ...overrides,
  };
}

describe('RepositoryDetailPage', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    // Default: no section candidates. Tests that care about the chip UI override this
    // explicitly; every other test is unaffected (graceful degradation to free-text-only,
    // design doc week6-generation-ux.md §②A).
    vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([]);
    // Default: a benign progress response. Only the polling-focused tests below care
    // about its exact shape; every other test just needs this endpoint to resolve rather
    // than hit a real, unmocked fetch() (the page calls it unconditionally while
    // isPolling is true).
    vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress());
    // Default: a benign estimate response. Only READY-status tests ever trigger this
    // fetch at all (design doc generation-cost-estimate.md §②'s conditional-fetch gate);
    // every other test's repository status never reaches READY, so this default is inert
    // for them and this just keeps the READY-path tests from hitting a real fetch().
    vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockResolvedValue(readyEstimate);
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('renders loading indicators for repo/materials/cost before any request resolves', () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockReturnValue(new Promise(() => {}));
    vi.spyOn(materialsApi, 'listMaterials').mockReturnValue(new Promise(() => {}));
    vi.spyOn(costApi, 'getRepositoryCost').mockReturnValue(new Promise(() => {}));

    renderDetail();

    expect(screen.getAllByText('불러오는 중...').length).toBeGreaterThanOrEqual(3);
  });

  it('renders an error message when the repository fetch fails, independent of materials/cost', async () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockRejectedValue(new Error('레포를 찾을 수 없습니다'));
    vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
    vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

    renderDetail();

    expect(await screen.findByText(/오류: 레포를 찾을 수 없습니다/)).toBeInTheDocument();
  });

  it('renders an empty-state message when the repository has no materials yet', async () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
    vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
    vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

    renderDetail();

    expect(await screen.findByText('아직 생성된 학습자료가 없습니다.')).toBeInTheDocument();
  });

  describe('failed-cost bucket (design doc cost-report-failed-bucket.md §②C)', () => {
    it('does not render the "실패로 날린 비용" line when the repository has no failed calls', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost); // failed.calls === 0

      renderDetail();

      await screen.findByText('총 비용');
      expect(screen.queryByText('실패로 날린 비용')).not.toBeInTheDocument();
    });

    it('renders the "실패로 날린 비용" line with its amount when failed.calls > 0', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue({
        ...readyCost,
        failed: { purposes: ['QUERY_EMBEDDING_FAILED'], calls: 1, costUsd: 0.004 },
      });

      renderDetail();

      expect(await screen.findByText('실패로 날린 비용')).toBeInTheDocument();
      expect(screen.getByText('$0.0040')).toBeInTheDocument();
    });
  });

  it('renders an error message for the cost card independently when the cost request fails', async () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
    vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
    vi.spyOn(costApi, 'getRepositoryCost').mockRejectedValue(new Error('비용 조회 실패'));

    renderDetail();

    expect(await screen.findByText(/오류: 비용 조회 실패/)).toBeInTheDocument();
  });

  it('renders a malformed route (non-numeric id) as an explicit error message, without firing any network request', async () => {
    // Same guard-order fix as MaterialDetailPage: the three fetchers must short-circuit
    // *before* calling their API functions when the route id fails to parse, otherwise a
    // bad deep link (e.g. `/repositories/abc`) fires three wasted `*(NaN)` requests.
    const getRepoSpy = vi.spyOn(repositoriesApi, 'getRepository').mockRejectedValue(new Error('unused'));
    const listMaterialsSpy = vi.spyOn(materialsApi, 'listMaterials').mockRejectedValue(new Error('unused'));
    const getCostSpy = vi.spyOn(costApi, 'getRepositoryCost').mockRejectedValue(new Error('unused'));

    render(
      <MemoryRouter initialEntries={['/repositories/abc']}>
        <Routes>
          <Route path="/repositories/:repositoryId" element={<RepositoryDetailPage />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(screen.getByText('오류: 잘못된 레포 ID입니다.')).toBeInTheDocument();
    expect(getRepoSpy).not.toHaveBeenCalled();
    expect(listMaterialsSpy).not.toHaveBeenCalled();
    expect(getCostSpy).not.toHaveBeenCalled();
    await act(async () => {
      await Promise.resolve();
    });
  });

  it('renders script-like repository identifiers as plain text, not executable markup (XSS check)', async () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(
      repo('READY', { identifier: '<img src=x onerror=alert(1)>' }),
    );
    vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
    vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

    renderDetail();

    expect(await screen.findByText('<img src=x onerror=alert(1)>')).toBeInTheDocument();
    expect(document.querySelectorAll('img')).toHaveLength(0);
  });

  describe('FAILED status (design doc week6-indexing-status.md §②A)', () => {
    it('renders the errorMessage via the reused ErrorState component when the repository is FAILED', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(
        repo('FAILED', { errorMessage: 'Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)' }),
      );
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByText(
        '오류: Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)',
      )).toBeInTheDocument();
    });

    it('falls back to a generic Korean message when errorMessage is null on a FAILED repository', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('FAILED', { errorMessage: null }));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByText('오류: 알 수 없는 오류로 인덱싱이 실패했습니다.')).toBeInTheDocument();
    });

    it('renders a script-like errorMessage as plain text, not executable markup (XSS check)', async () => {
      // Gap-closing test (qa-tester, Week 6 audit): errorMessage is one of the fixed
      // sanitized strings from IndexingFailureMessages today, but this endpoint is
      // unauthenticated and the frontend contract makes no such guarantee -- prove the
      // *rendering path* itself (JSX text interpolation inside ErrorState) is safe
      // regardless of what the field actually contains, the same defense-in-depth already
      // proven for `identifier` and section-candidate `label` above.
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(
        repo('FAILED', { errorMessage: '<img src=x onerror=alert(1)>' }),
      );
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByText('오류: <img src=x onerror=alert(1)>')).toBeInTheDocument();
      expect(document.querySelectorAll('img')).toHaveLength(0);
    });

    it('does not poll getRepositoryProgress while FAILED', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('FAILED'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const progressSpy = vi.spyOn(repositoriesApi, 'getRepositoryProgress');

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });

      expect(progressSpy).not.toHaveBeenCalled();
    });
  });

  describe('INDEXING progress/heartbeat (design doc week6-indexing-status.md §②C)', () => {
    it('shows the file-summary/embedding counts and a spinner while INDEXING', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ filesSummarized: 12, chunksTotal: 40, chunksEmbedded: 15 }),
      );

      renderDetail();

      expect(await screen.findByText(/파일 요약 12개 완료 · 임베딩 15\/40/)).toBeInTheDocument();
      expect(document.querySelector('[aria-hidden="true"]')).toBeInTheDocument();
    });

    it('shows "임베딩 대기 중" instead of "0/0" when no chunks exist yet', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ filesSummarized: 0, chunksTotal: 0, chunksEmbedded: 0 }),
      );

      renderDetail();

      expect(await screen.findByText(/파일 요약 0개 완료 · 임베딩 대기 중/)).toBeInTheDocument();
    });

    it('shows "아직 첫 LLM 호출 전" when lastActivityAt is null', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress({ lastActivityAt: null }));

      renderDetail();

      expect(await screen.findByText(/아직 첫 LLM 호출 전/)).toBeInTheDocument();
    });

    it('shows an elapsed-seconds heartbeat when lastActivityAt is present', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const tenSecondsAgo = new Date(Date.now() - 10_000).toISOString();
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ lastActivityAt: tenSecondsAgo }),
      );

      renderDetail();

      expect(await screen.findByText(/마지막 활동: \d+초 전/)).toBeInTheDocument();
    });

    it('also polls getRepositoryProgress (and shows the spinner) while PENDING, not just INDEXING', async () => {
      // Gap-closing test (qa-tester, Week 6 audit): `isPolling` (and thus both poll gates,
      // §②C) is `status === 'PENDING' || status === 'INDEXING'`, but every other test in
      // this describe block only ever used the INDEXING fixture -- the PENDING half of
      // that OR was never actually exercised for the progress-polling behavior.
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('PENDING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const progressSpy = vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress());

      renderDetail();

      await waitFor(() => expect(progressSpy).toHaveBeenCalledWith(7));
      expect(document.querySelector('[aria-hidden="true"]')).toBeInTheDocument();
    });

    it('polls getRepositoryProgress on the same interval as the status poll, and stops once READY', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('READY', { lastIndexedAt: '2026-01-01T00:00:00Z' }));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const progressSpy = vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress());

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      const callsAfterFirstLoad = progressSpy.mock.calls.length;
      expect(callsAfterFirstLoad).toBeGreaterThan(0);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(progressSpy.mock.calls.length).toBeGreaterThan(callsAfterFirstLoad);

      const callsAfterSecondTick = progressSpy.mock.calls.length;
      // Status is now READY (mockResolvedValue default kicks in after the one-shot) --
      // further ticks must not call getRepositoryProgress again.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(progressSpy.mock.calls.length).toBe(callsAfterSecondTick);
    });
  });

  describe('cost/materials refetch on indexing completion (design doc indexing-ux-elapsed.md §②A)', () => {
    it('refetches cost and materials exactly once when isPolling transitions true -> false', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('READY', { lastIndexedAt: '2026-01-01T00:00:00Z' }));
      const listMaterialsSpy = vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      const costSpy = vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(costSpy).toHaveBeenCalledTimes(1);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(1);

      // Status poll tick flips INDEXING -> READY: this is the true -> false transition.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(costSpy).toHaveBeenCalledTimes(2);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(2);

      // Further ticks (already READY, no more transitions) must not add more calls --
      // regression guard against an infinite refetch loop.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(costSpy).toHaveBeenCalledTimes(2);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(2);
    });

    it('does not refetch cost/materials again when the repository is already READY on first load (no transition)', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      const listMaterialsSpy = vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      const costSpy = vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(costSpy).toHaveBeenCalledTimes(1);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(1);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(costSpy).toHaveBeenCalledTimes(1);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(1);
    });

    it('refetches cost/materials on a FAILED transition too, not only READY', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('FAILED'));
      const listMaterialsSpy = vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      const costSpy = vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(costSpy).toHaveBeenCalledTimes(1);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(costSpy).toHaveBeenCalledTimes(2);
      expect(listMaterialsSpy).toHaveBeenCalledTimes(2);
    });
  });

  describe('elapsed time + phase label (design doc indexing-ux-elapsed.md §②B, no ETA)', () => {
    it('renders the Korean phase label and a live elapsed-time counter that updates every second', async () => {
      vi.useFakeTimers();
      vi.setSystemTime(new Date('2026-07-22T10:00:00Z'));
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ phase: 'EMBEDDING', indexingStartedAt: '2026-07-22T09:59:00Z' }), // 60s before "now"
      );

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });

      expect(screen.getByText(/\[임베딩\]/)).toBeInTheDocument();
      expect(screen.getByText(/경과 1m 0s/)).toBeInTheDocument();

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1000);
      });
      expect(screen.getByText(/경과 1m 1s/)).toBeInTheDocument();
    });

    it('renders each phase as its Korean label', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress({ phase: 'COLLECTING' }));

      renderDetail();

      expect(await screen.findByText(/\[수집\]/)).toBeInTheDocument();
    });

    it('omits the elapsed label when indexingStartedAt is null (legacy repository)', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(progress({ indexingStartedAt: null }));

      renderDetail();

      await screen.findByText(/파일 요약/);
      expect(screen.queryByText(/경과 \d/)).not.toBeInTheDocument();
    });

    it('does not render the elapsed label once the repository is READY, and stops ticking', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });

      expect(screen.queryByText(/경과 \d/)).not.toBeInTheDocument();

      // If the ticker leaked (kept running after READY), this would still be a no-op for
      // the assertion below since READY never renders the elapsed block anyway -- this
      // mainly proves advancing time post-READY does not throw/error.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5000);
      });
      expect(screen.queryByText(/경과 \d/)).not.toBeInTheDocument();
    });

    // Gap-closing tests (qa-tester, indexing-ux-elapsed.md audit): the test above cannot
    // actually distinguish "ticker cleaned up" from "ticker leaked but READY never renders
    // the elapsed block anyway" -- its own comment admits this. `vi.getTimerCount()`
    // inspects the fake-timer queue directly (independent of what's rendered), so a leaked
    // `setInterval(..., 1000)` from the ticker effect (RepositoryDetailPage.tsx's own
    // second `useEffect`, separate from the two `usePolling` instances) shows up as a
    // nonzero count even though nothing on screen would reveal it.
    it('leaves zero pending timers (status poll, progress poll, AND the 1s elapsed ticker) once isPolling transitions to false', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('READY', { lastIndexedAt: '2026-01-01T00:00:00Z' }));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ indexingStartedAt: '2026-07-22T09:59:00Z' }),
      );

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      // Three intervals should be live while INDEXING: the status poll, the progress poll,
      // and the elapsed-time ticker.
      expect(vi.getTimerCount()).toBe(3);

      // The 4s status-poll tick flips INDEXING -> READY.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });

      expect(vi.getTimerCount()).toBe(0);
    });

    it('leaves zero pending timers (including the elapsed ticker) on unmount while still INDEXING', async () => {
      vi.useFakeTimers();
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositoryProgress').mockResolvedValue(
        progress({ indexingStartedAt: '2026-07-22T09:59:00Z' }),
      );

      const { unmount } = renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(vi.getTimerCount()).toBe(3);

      unmount();

      expect(vi.getTimerCount()).toBe(0);
    });
  });

  it('disables the "생성" button while the repository is not READY, and enables it once READY', async () => {
    vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
    vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
    vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

    renderDetail();

    // The generate button renders (disabled) even during the initial loading pass, so
    // findByRole can resolve before repoState.data has loaded. The "not READY" helper text,
    // by contrast, only renders once repoState.data is present -- so wait for THAT
    // (findByText retries) before asserting, instead of a one-shot getByText that can race
    // the repo fetch on a slow CI runner (flaky-test fix; see docs/backlog.md).
    expect(
      await screen.findByText('레포가 READY 상태여야 학습자료를 생성할 수 있습니다.'),
    ).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '생성 (실비용 발생)' })).toBeDisabled();
  });

  describe('material-generation confirm gate', () => {
    async function openFilledForm() {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      const button = await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      // The generate button renders (disabled) during the initial loading pass, so
      // findByRole can resolve before repoState.data settles to READY. Wait for it to
      // become enabled instead of a one-shot assertion that races the fetch on slow CI
      // (same flaky-test class as PR #19, disabled-assertion variant).
      await waitFor(() => expect(button).not.toBeDisabled());

      fireEvent.change(screen.getByLabelText('section'), { target: { value: '1장 개요' } });
      return button;
    }

    it('does not call generateMaterial just from submitting the form -- shows the confirm dialog first', async () => {
      const generateSpy = vi.spyOn(materialsApi, 'generateMaterial');
      const button = await openFilledForm();

      fireEvent.click(button);

      expect(await screen.findByText('학습자료 생성 확인')).toBeInTheDocument();
      expect(generateSpy).not.toHaveBeenCalled();
    });

    it('does not call generateMaterial when the confirm dialog is cancelled', async () => {
      const generateSpy = vi.spyOn(materialsApi, 'generateMaterial');
      const button = await openFilledForm();
      fireEvent.click(button);
      const dialog = await screen.findByRole('alertdialog');

      fireEvent.click(within(dialog).getByRole('button', { name: '취소' }));

      expect(screen.queryByText('학습자료 생성 확인')).not.toBeInTheDocument();
      expect(generateSpy).not.toHaveBeenCalled();
    });

    it('calls generateMaterial only after the confirm dialog is confirmed, with the trimmed section', async () => {
      const generateSpy = vi.spyOn(materialsApi, 'generateMaterial').mockResolvedValue({
        id: 99,
        section: '1장 개요',
        materialType: null,
        content: '...',
        model: 'claude-sonnet',
        createdAt: '2026-01-01T00:00:00Z',
      });
      const button = await openFilledForm();
      fireEvent.click(button);
      const dialog = await screen.findByRole('alertdialog');

      fireEvent.click(within(dialog).getByRole('button', { name: '생성 (실비용 발생)' }));

      await waitFor(() => expect(generateSpy).toHaveBeenCalledTimes(1));
      expect(generateSpy).toHaveBeenCalledWith(7, { section: '1장 개요', materialType: undefined });
    });
  });

  describe('section candidate chips (design doc week6-feature-sections.md §②G)', () => {
    it('renders section candidates as clickable chips (label) and fills the section input with the label on click', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([
        { label: 'User Authentication', description: 'Login and session handling' },
        { label: 'Webhook Processing', description: 'Incoming webhook handlers' },
      ]);

      renderDetail();

      const chip = await screen.findByRole('button', { name: 'User Authentication' });
      fireEvent.click(chip);

      const sectionInput = screen.getByLabelText('section') as HTMLInputElement;
      expect(sectionInput.value).toBe('User Authentication');

      // Free-text input must still be editable after a chip click (design §②G "칩은 입력을
      // '채워줄' 뿐, <input> 자체는 계속 편집 가능").
      fireEvent.change(sectionInput, { target: { value: '내가 직접 쓴 주제' } });
      expect(sectionInput.value).toBe('내가 직접 쓴 주제');
    });

    it('exposes the description as the chip title attribute (browser tooltip)', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([
        { label: 'User Authentication', description: 'Login and session handling' },
      ]);

      renderDetail();

      const chip = await screen.findByRole('button', { name: 'User Authentication' });
      expect(chip).toHaveAttribute('title', 'Login and session handling');
    });

    it('renders a chip without a title attribute when the description is null, without erroring', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([
        { label: 'No Description Feature', description: null },
      ]);

      renderDetail();

      const chip = await screen.findByRole('button', { name: 'No Description Feature' });
      expect(chip).not.toHaveAttribute('title');
    });

    it('does not render a chip area when there are no section candidates (empty array)', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([]);

      renderDetail();

      await screen.findByLabelText('section');
      expect(screen.queryAllByRole('button', { name: /Authentication|Webhook/ })).toHaveLength(0);
    });

    it('renders a section candidate label containing markup as plain chip text, not executable markup (XSS check)', async () => {
      // Gap-closing test (qa-tester, Week 6 audit, carried forward from week6-generation-ux.md):
      // the identifier XSS test above only covers repoState.data.identifier -- the sections
      // chip list is a second, independently-rendered untrusted string source (feature
      // labels ultimately come from an LLM response) and was never exercised for the same
      // class of injection.
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockResolvedValue([
        { label: '<img src=x onerror=alert(1)>', description: null },
      ]);

      renderDetail();

      const chip = await screen.findByRole('button', { name: '<img src=x onerror=alert(1)>' });
      expect(chip).toBeInTheDocument();
      expect(document.querySelectorAll('img')).toHaveLength(0);

      fireEvent.click(chip);
      const sectionInput = screen.getByLabelText('section') as HTMLInputElement;
      expect(sectionInput.value).toBe('<img src=x onerror=alert(1)>');
    });

    it('shows a loading message for the section candidates while the sections request is pending', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockReturnValue(new Promise(() => {}));

      renderDetail();

      expect(await screen.findByText(/학습 주제 후보 불러오는 중/)).toBeInTheDocument();
    });

    it('keeps the generation form fully usable when the sections request fails', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(repositoriesApi, 'getRepositorySections').mockRejectedValue(new Error('sections failed'));

      renderDetail();

      const button = await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      // The generate button renders (disabled) during the initial loading pass, so
      // findByRole can resolve before repoState.data settles to READY. Wait for it to
      // become enabled instead of a one-shot assertion that races the fetch on slow CI
      // (same flaky-test class as PR #19, disabled-assertion variant).
      await waitFor(() => expect(button).not.toBeDisabled());
      fireEvent.change(screen.getByLabelText('section'), { target: { value: '자유 입력 주제' } });
      fireEvent.click(button);
      expect(await screen.findByText('학습자료 생성 확인')).toBeInTheDocument();
    });
  });

  describe('materialType custom input accessibility (docs/reviews/week6-generation-ux.md §2-1)', () => {
    it('associates a <label> with the custom materialType text input', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      fireEvent.change(await screen.findByLabelText('materialType (선택)'), { target: { value: 'custom' } });

      expect(screen.getByLabelText('학습자료 스타일 직접 입력')).toBeInTheDocument();
    });
  });

  describe('materialType dropdown (design doc week6-generation-ux.md §②B)', () => {
    it('renders the curated options plus "직접 입력", and reveals a free-text input only when "직접 입력" is selected', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      const select = (await screen.findByLabelText('materialType (선택)')) as HTMLSelectElement;

      expect(within(select).getByText('설명형 (개념과 동작 원리를 차근차근 설명)')).toBeInTheDocument();
      expect(within(select).getByText('요약형 (핵심만 간결하게 정리)')).toBeInTheDocument();
      expect(within(select).getByText('실습 워크스루 (코드를 따라가며 단계별로 설명)')).toBeInTheDocument();
      expect(within(select).getByText('Q&A 형식 (예상 질문과 답변 형태로 구성)')).toBeInTheDocument();
      expect(within(select).getByText('직접 입력')).toBeInTheDocument();
      expect(screen.queryByPlaceholderText('원하는 학습자료 스타일을 직접 입력하세요')).not.toBeInTheDocument();

      fireEvent.change(select, { target: { value: 'custom' } });

      expect(screen.getByPlaceholderText('원하는 학습자료 스타일을 직접 입력하세요')).toBeInTheDocument();
    });

    it('submits the selected curated label as materialType', async () => {
      const generateSpy = vi.spyOn(materialsApi, 'generateMaterial').mockResolvedValue({
        id: 101,
        section: '1장 개요',
        materialType: '요약형 (핵심만 간결하게 정리)',
        content: '...',
        model: 'claude-sonnet',
        createdAt: '2026-01-01T00:00:00Z',
      });
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      const button = await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      fireEvent.change(screen.getByLabelText('section'), { target: { value: '1장 개요' } });
      fireEvent.change(screen.getByLabelText('materialType (선택)'), {
        target: { value: '요약형 (핵심만 간결하게 정리)' },
      });

      fireEvent.click(button);
      const dialog = await screen.findByRole('alertdialog');
      fireEvent.click(within(dialog).getByRole('button', { name: '생성 (실비용 발생)' }));

      await waitFor(() => expect(generateSpy).toHaveBeenCalledTimes(1));
      expect(generateSpy).toHaveBeenCalledWith(7, {
        section: '1장 개요',
        materialType: '요약형 (핵심만 간결하게 정리)',
      });
    });

    it('submits the free-text value when "직접 입력" is selected and filled in', async () => {
      const generateSpy = vi.spyOn(materialsApi, 'generateMaterial').mockResolvedValue({
        id: 102,
        section: '1장 개요',
        materialType: '초등학생도 이해할 수 있게 아주 쉽게',
        content: '...',
        model: 'claude-sonnet',
        createdAt: '2026-01-01T00:00:00Z',
      });
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      const button = await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      fireEvent.change(screen.getByLabelText('section'), { target: { value: '1장 개요' } });
      fireEvent.change(screen.getByLabelText('materialType (선택)'), { target: { value: 'custom' } });
      fireEvent.change(screen.getByPlaceholderText('원하는 학습자료 스타일을 직접 입력하세요'), {
        target: { value: '초등학생도 이해할 수 있게 아주 쉽게' },
      });

      fireEvent.click(button);
      const dialog = await screen.findByRole('alertdialog');
      fireEvent.click(within(dialog).getByRole('button', { name: '생성 (실비용 발생)' }));

      await waitFor(() => expect(generateSpy).toHaveBeenCalledTimes(1));
      expect(generateSpy).toHaveBeenCalledWith(7, {
        section: '1장 개요',
        materialType: '초등학생도 이해할 수 있게 아주 쉽게',
      });
    });
  });

  describe('generation cost estimate (design doc generation-cost-estimate.md §②)', () => {
    it('fetches and renders the max-cost caption alongside the average actual cost when the repository is READY', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const estimateSpy = vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockResolvedValue(readyEstimate);

      renderDetail();

      await waitFor(() => expect(estimateSpy).toHaveBeenCalledWith(7));
      expect(await screen.findByText(
        /예상 비용 ≤ \$0\.1326 \(최대 추정치, 실제는 보통 더 낮음\) · 참고: 지금까지 평균 실제 생성 비용 \$0\.0025/,
      )).toBeInTheDocument();
    });

    it('does not call getGenerationEstimate while the repository is not READY', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      const estimateSpy = vi.spyOn(generationEstimateApi, 'getGenerationEstimate');

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });

      expect(estimateSpy).not.toHaveBeenCalled();
    });

    it('hides the caption entirely when the estimate has not loaded (e.g. request failed)', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockRejectedValue(new Error('estimate failed'));

      renderDetail();

      await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      expect(screen.queryByText(/예상 비용/)).not.toBeInTheDocument();
    });

    it('includes the max-cost ceiling in the ConfirmDialog warning text when confirming generation', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockResolvedValue(readyEstimate);

      renderDetail();
      const button = await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      await waitFor(() => expect(screen.getByText(/예상 비용/)).toBeInTheDocument());
      fireEvent.change(screen.getByLabelText('section'), { target: { value: '1장 개요' } });

      fireEvent.click(button);

      const dialog = await screen.findByRole('alertdialog');
      // Audit gap: the prior assertion only checked the warning text's PREFIX (up to the
      // ceiling amount) -- it never confirmed the design's explicit requirement (§②
      // "두 곳 모두 ... avgGenerationCostPerMaterialUsd ... 나란히 보여준다") that the
      // measured average cost is ALSO present in this same dialog string, not just in the
      // page's standalone caption.
      const dialogWarning = within(dialog).getByText(
        /경고: 이 작업은 Claude\(Sonnet\) 생성 API를 1회 호출합니다\. 실비용이 발생합니다\. 예상 비용 ≤ \$0\.1326/,
      );
      expect(dialogWarning).toBeInTheDocument();
      expect(dialogWarning.textContent).toContain('참고: 지금까지 평균 실제 생성 비용 $0.0025');
    });

    it('does not render the caption yet while the estimate request is still in flight', async () => {
      // Loading state: the fetch has started (repo already resolved as READY) but the
      // estimate promise has not resolved -- same "never-resolving promise" pattern used
      // by the top-of-file loading test, applied to this specific fetch instead of all
      // three. The generation form (and its now-disabled-by-status button) must render
      // without the caption flashing a stale/undefined value.
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockReturnValue(new Promise(() => {}));

      renderDetail();

      await screen.findByRole('button', { name: '생성 (실비용 발생)' });
      expect(screen.queryByText(/예상 비용/)).not.toBeInTheDocument();
    });

    it('renders a dash (not a crash) when maxEstimatedCostUsd is null (unpriced model)', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);
      vi.spyOn(generationEstimateApi, 'getGenerationEstimate').mockResolvedValue({
        ...readyEstimate,
        maxEstimatedCostUsd: null,
      });

      renderDetail();

      expect(await screen.findByText(/예상 비용 ≤ — \(최대 추정치, 실제는 보통 더 낮음\)/)).toBeInTheDocument();
    });
  });

  describe('status polling', () => {
    it('polls GET /repositories/{id} every 4s while INDEXING, and stops once the status reaches READY', async () => {
      vi.useFakeTimers();
      const getRepoSpy = vi
        .spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('READY', { lastIndexedAt: '2026-01-01T00:00:00Z' }));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(1);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(2);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(3);
      // Use a synchronous query, not findByText/waitFor: those poll via real setTimeout
      // internally, which deadlocks while fake timers are active and nothing is
      // advancing them. The preceding `act` has already flushed the re-render.
      expect(screen.getByText('READY')).toBeInTheDocument();

      // Status is now READY -- further ticks must NOT trigger additional polls.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(3);
    });

    it('never polls at all when the repository is already READY on first load', async () => {
      vi.useFakeTimers();
      const getRepoSpy = vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(1);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(1);
    });

    it('stops polling on FAILED status too, not only READY', async () => {
      vi.useFakeTimers();
      const getRepoSpy = vi
        .spyOn(repositoriesApi, 'getRepository')
        .mockResolvedValueOnce(repo('INDEXING'))
        .mockResolvedValue(repo('FAILED'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      await act(async () => {
        await Promise.resolve();
      });

      await act(async () => {
        await vi.advanceTimersByTimeAsync(4000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(2);
      // See the READY test above for why this is a synchronous query under fake timers.
      expect(screen.getByText('FAILED')).toBeInTheDocument();

      await act(async () => {
        await vi.advanceTimersByTimeAsync(20000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(2);
    });

    it('clears the polling interval on unmount so navigating away does not keep firing requests', async () => {
      vi.useFakeTimers();
      const getRepoSpy = vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      const { unmount } = renderDetail();
      await act(async () => {
        await Promise.resolve();
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(1);

      unmount();

      await act(async () => {
        await vi.advanceTimersByTimeAsync(60000);
      });
      expect(getRepoSpy).toHaveBeenCalledTimes(1);
    });
  });

  describe('repository delete (design doc repository-deletion.md §②E, task addendum: 상세에도 버튼)', () => {
    it('disables the delete button while the repository is INDEXING, with a hint message', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('INDEXING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByRole('button', { name: '레포 삭제' })).toBeDisabled();
      expect(
        await screen.findByText('인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.'),
      ).toBeInTheDocument();
    });

    it('disables the delete button while the repository is PENDING', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('PENDING'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByRole('button', { name: '레포 삭제' })).toBeDisabled();
    });

    it('enables the delete button once the repository is READY', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByRole('button', { name: '레포 삭제' })).not.toBeDisabled();
    });

    it('enables the delete button for a FAILED repository too', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('FAILED'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();

      expect(await screen.findByRole('button', { name: '레포 삭제' })).not.toBeDisabled();
    });

    it('does not call deleteRepository just from clicking the button -- shows the confirm dialog first', async () => {
      const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository');
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      fireEvent.click(await screen.findByRole('button', { name: '레포 삭제' }));

      expect(await screen.findByText('레포 삭제 확인')).toBeInTheDocument();
      expect(deleteSpy).not.toHaveBeenCalled();
    });

    it('does not call deleteRepository when the confirm dialog is cancelled', async () => {
      const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository');
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      fireEvent.click(await screen.findByRole('button', { name: '레포 삭제' }));
      const dialog = await screen.findByRole('alertdialog');

      fireEvent.click(within(dialog).getByRole('button', { name: '취소' }));

      expect(screen.queryByText('레포 삭제 확인')).not.toBeInTheDocument();
      expect(deleteSpy).not.toHaveBeenCalled();
    });

    it('calls deleteRepository and navigates to /repositories after confirming', async () => {
      const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository').mockResolvedValue(undefined);
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      render(
        <MemoryRouter initialEntries={['/repositories/7']}>
          <Routes>
            <Route path="/repositories/:repositoryId" element={<RepositoryDetailPage />} />
            <Route path="/repositories" element={<div>레포 목록 페이지</div>} />
          </Routes>
        </MemoryRouter>,
      );
      fireEvent.click(await screen.findByRole('button', { name: '레포 삭제' }));
      const dialog = await screen.findByRole('alertdialog');

      fireEvent.click(within(dialog).getByRole('button', { name: '삭제 (되돌릴 수 없음)' }));

      await waitFor(() => expect(deleteSpy).toHaveBeenCalledWith(7));
      expect(await screen.findByText('레포 목록 페이지')).toBeInTheDocument();
    });

    it('shows an error message and stays on the page when deleteRepository fails (e.g. 409)', async () => {
      const deleteSpy = vi
        .spyOn(repositoriesApi, 'deleteRepository')
        .mockRejectedValue(new Error('인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.'));
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      fireEvent.click(await screen.findByRole('button', { name: '레포 삭제' }));
      const dialog = await screen.findByRole('alertdialog');

      fireEvent.click(within(dialog).getByRole('button', { name: '삭제 (되돌릴 수 없음)' }));

      await waitFor(() => expect(deleteSpy).toHaveBeenCalledTimes(1));
      expect(await screen.findByText(/오류: 인덱싱 중에는 삭제할 수 없습니다/)).toBeInTheDocument();
      expect(screen.getByText('octocat/hello-world')).toBeInTheDocument();
    });

    it('includes the identifier and irreversibility warning in the confirm dialog text', async () => {
      vi.spyOn(repositoriesApi, 'getRepository').mockResolvedValue(repo('READY'));
      vi.spyOn(materialsApi, 'listMaterials').mockResolvedValue([]);
      vi.spyOn(costApi, 'getRepositoryCost').mockResolvedValue(readyCost);

      renderDetail();
      fireEvent.click(await screen.findByRole('button', { name: '레포 삭제' }));
      const dialog = await screen.findByRole('alertdialog');

      expect(within(dialog).getByText(/되돌릴 수 없습니다/)).toBeInTheDocument();
      expect(within(dialog).getByText(/octocat\/hello-world/)).toBeInTheDocument();
    });
  });
});
