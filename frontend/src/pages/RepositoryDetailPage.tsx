import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { StatusBadge } from '../components/StatusBadge';
import { EmptyState, ErrorState, LoadingState } from '../components/RequestState';
import {
  deleteRepository,
  getRepository,
  getRepositoryProgress,
  getRepositorySections,
} from '../api/repositories';
import { listMaterials, generateMaterial } from '../api/materials';
import { getRepositoryCost, formatUsd } from '../api/cost';
import { getGenerationEstimate } from '../api/generationEstimate';
import { useFetch } from '../hooks/useFetch';
import { usePolling } from '../hooks/usePolling';
import type { IndexingProgressResponse } from '../api/types';
import styles from './RepositoryDetailPage.module.css';

// PENDING/INDEXING states are transient -- 4s balances "feels responsive" against
// polling load (design doc §②-4 risk table: PK-only lookups, negligible DB cost at v0
// scale, but still not aggressive).
const POLL_INTERVAL_MS = 4000;

// Curated free-text style labels sent to the backend as-is (design doc
// week6-generation-ux.md §②B): materialType has no server-side enum/branching -- these
// strings are inserted verbatim into the generation prompt as a soft style instruction.
// Descriptive labels (not short keywords) give the model a clearer style signal. All are
// well under MaterialController.MAX_MATERIAL_TYPE_LENGTH (64 chars).
const MATERIAL_TYPE_OPTIONS = [
  '설명형 (개념과 동작 원리를 차근차근 설명)',
  '요약형 (핵심만 간결하게 정리)',
  '실습 워크스루 (코드를 따라가며 단계별로 설명)',
  'Q&A 형식 (예상 질문과 답변 형태로 구성)',
];
const CUSTOM_MATERIAL_TYPE = 'custom';

/** "N/Z" for the embedding step, or a "not started yet" label when nothing is chunked yet
 * (design doc week6-indexing-status.md §②C -- avoids misreading "0/0" as "0% complete"). */
function formatEmbeddingProgress(progress: IndexingProgressResponse): string {
  if (progress.chunksTotal === 0) {
    return '임베딩 대기 중';
  }
  return `임베딩 ${progress.chunksEmbedded}/${progress.chunksTotal}`;
}

/** Recomputed on every render (poll tick), not by a separate 1s timer -- see design doc
 * §②C "1초 타이머는 오버엔지니어링" / §③-7. */
function formatHeartbeat(lastActivityAt: string | null): string {
  if (!lastActivityAt) {
    return '아직 첫 LLM 호출 전';
  }
  const elapsedSeconds = Math.max(0, Math.round((Date.now() - new Date(lastActivityAt).getTime()) / 1000));
  return `마지막 활동: ${elapsedSeconds}초 전`;
}

// Korean labels for IndexingProgressResponse.phase (design doc indexing-ux-elapsed.md §②B).
const PHASE_LABELS: Record<string, string> = {
  COLLECTING: '수집',
  SUMMARIZING: '요약',
  EMBEDDING: '임베딩',
  FINALIZING: '마무리',
};

function formatPhaseLabel(phase: string | null): string | null {
  if (!phase) {
    return null;
  }
  return PHASE_LABELS[phase] ?? phase;
}

/** "경과 Xm Ys" from `indexingStartedAt` to `nowMs` (design doc indexing-ux-elapsed.md §②B).
 * Deliberately NO ETA -- see design doc §③-2 (candidate paths cannot bound total work
 * early in a run, and the project rejects showing numbers it cannot back up). `null` when
 * `indexingStartedAt` is unknown (legacy repositories indexed before this field existed). */
function formatElapsed(indexingStartedAt: string | null, nowMs: number): string | null {
  if (!indexingStartedAt) {
    return null;
  }
  const elapsedSeconds = Math.max(0, Math.round((nowMs - new Date(indexingStartedAt).getTime()) / 1000));
  const minutes = Math.floor(elapsedSeconds / 60);
  const seconds = elapsedSeconds % 60;
  return `경과 ${minutes}m ${seconds}s`;
}

export function RepositoryDetailPage() {
  const { repositoryId } = useParams<{ repositoryId: string }>();
  const id = Number(repositoryId);
  const navigate = useNavigate();
  // Guard the three fetchers themselves, not just the render branch below -- hooks cannot
  // be called conditionally, so `useFetch` always runs, but each fetcher must short-circuit
  // *before* calling its API function when the route is malformed. Otherwise a bad deep link
  // (e.g. `/repositories/abc`) still fires three wasted `*(NaN)` requests whose results are
  // then discarded in favor of the error message below (caught by qa-tester).
  const invalidId = Number.isNaN(id);

  const repoState = useFetch(
    () => (invalidId ? Promise.reject(new Error('잘못된 레포 ID입니다.')) : getRepository(id)),
    [id],
  );
  const materialsState = useFetch(
    () => (invalidId ? Promise.reject(new Error('잘못된 레포 ID입니다.')) : listMaterials(id)),
    [id],
  );
  const costState = useFetch(
    () => (invalidId ? Promise.reject(new Error('잘못된 레포 ID입니다.')) : getRepositoryCost(id)),
    [id],
  );
  // Read-only section-candidate suggestions (design §②A). Deliberately not surfaced as a
  // blocking error state -- if this fails or comes back empty, the form still works with
  // free-text-only input (no candidate chips shown).
  const sectionsState = useFetch(
    () => (invalidId ? Promise.reject(new Error('잘못된 레포 ID입니다.')) : getRepositorySections(id)),
    [id],
  );

  const isReady = repoState.data?.status === 'READY';
  // Pre-generation cost ceiling (design doc generation-cost-estimate.md §②) -- fetched
  // once when the repository becomes READY, not re-fetched per keystroke in the `section`
  // field (this value does not depend on `section`: computing it never embeds a query,
  // see the backend design doc's constraint ①). Same conditional-fetch shape as
  // `progressState` below.
  const estimateState = useFetch(
    () => (invalidId || !isReady ? Promise.resolve(null) : getGenerationEstimate(id)),
    [id, isReady],
  );

  const isPolling = repoState.data?.status === 'PENDING' || repoState.data?.status === 'INDEXING';
  usePolling(repoState.refetch, POLL_INTERVAL_MS, isPolling);

  // Progress/heartbeat polling (design doc week6-indexing-status.md §②C) -- same gate
  // (isPolling) and interval as the status poll above, a second useFetch+usePolling pair
  // rather than a new hook (design's explicit "no new hooks" choice). Resolves to `null`
  // while not polling so this never fires a wasted request once the repo reaches
  // READY/FAILED.
  const progressState = useFetch(
    () => (invalidId || !isPolling ? Promise.resolve(null) : getRepositoryProgress(id)),
    [id, isPolling],
  );
  usePolling(progressState.refetch, POLL_INTERVAL_MS, isPolling);

  // Cost-card staleness fix (design doc indexing-ux-elapsed.md §②A): costState/materialsState
  // are only fetched once on mount (deps = [id]), so they go stale once indexing produces new
  // llm_call_log rows. Refetch both exactly once when isPolling transitions true -> false
  // (indexing/generation-adjacent work just finished, READY or FAILED either way). A ref
  // tracks the previous isPolling value so this only fires on the transition, not on every
  // render -- refetch() itself is a stable useCallback (useFetch.ts) and is deliberately left
  // out of the deps array so this effect only re-runs when isPolling itself changes.
  const prevIsPolling = useRef(isPolling);
  useEffect(() => {
    if (prevIsPolling.current && !isPolling) {
      costState.refetch();
      materialsState.refetch();
    }
    prevIsPolling.current = isPolling;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isPolling]);

  // Live elapsed-time ticker (design doc indexing-ux-elapsed.md §②B) -- only ticks while
  // isPolling, cleared on stop/unmount. Deliberately a plain re-render trigger (no fetch),
  // separate from the existing 4s status/progress polling.
  const [nowMs, setNowMs] = useState(() => Date.now());
  useEffect(() => {
    if (!isPolling) {
      return undefined;
    }
    const tickerId = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(tickerId);
  }, [isPolling]);

  const [section, setSection] = useState('');
  const [materialTypeOption, setMaterialTypeOption] = useState('');
  const [customMaterialType, setCustomMaterialType] = useState('');
  const [showConfirm, setShowConfirm] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);

  // Delete confirm gate (design doc repository-deletion.md §②E). PENDING/INDEXING blocks
  // the button up front, mirroring the backend's 409 (design §②B), so this dialog only
  // ever opens for READY/FAILED repositories.
  const isDeletable = repoState.data?.status === 'READY' || repoState.data?.status === 'FAILED';
  const [showDeleteConfirm, setShowDeleteConfirm] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState<string | null>(null);

  async function handleConfirmDelete() {
    setShowDeleteConfirm(false);
    setDeleting(true);
    setDeleteError(null);
    try {
      await deleteRepository(id);
      navigate('/repositories');
    } catch (err) {
      setDeleteError(err instanceof Error ? err.message : '레포 삭제에 실패했습니다.');
    } finally {
      setDeleting(false);
    }
  }

  const effectiveMaterialType =
    materialTypeOption === CUSTOM_MATERIAL_TYPE ? customMaterialType.trim() : materialTypeOption;

  // Shown in two places (design §②): the generation form's caption and the ConfirmDialog
  // warning text. Both already-loaded values (estimateState/costState) are reused as-is --
  // no new fetch triggered by opening the dialog. `null` when the estimate has not
  // resolved yet (loading/failed/not READY), matching this page's existing gating for the
  // "생성" button itself.
  const estimateCaption = estimateState.data
    ? `예상 비용 ≤ ${formatUsd(estimateState.data.maxEstimatedCostUsd)} (최대 추정치, 실제는 보통 더 낮음) ` +
      `· 참고: 지금까지 평균 실제 생성 비용 ${formatUsd(costState.data?.avgGenerationCostPerMaterialUsd ?? null)}`
    : null;

  function handleSubmit(event: FormEvent) {
    event.preventDefault();
    if (!section.trim()) {
      return;
    }
    setShowConfirm(true);
  }

  async function handleConfirm() {
    setShowConfirm(false);
    setSubmitting(true);
    setSubmitError(null);
    try {
      const created = await generateMaterial(id, {
        section: section.trim(),
        materialType: effectiveMaterialType || undefined,
      });
      setSection('');
      setMaterialTypeOption('');
      setCustomMaterialType('');
      navigate(`/repositories/${id}/materials/${created.id}`);
    } catch (err) {
      setSubmitError(err instanceof Error ? err.message : '학습자료 생성에 실패했습니다.');
    } finally {
      setSubmitting(false);
    }
  }

  if (invalidId) {
    return <ErrorState message="잘못된 레포 ID입니다." />;
  }

  // Derived display strings (design doc indexing-ux-elapsed.md §②B), computed here (not
  // hooks) so they simply re-derive on every render from progressState.data/nowMs.
  const phaseLabel = formatPhaseLabel(progressState.data?.phase ?? null);
  const elapsedLabel = formatElapsed(progressState.data?.indexingStartedAt ?? null, nowMs);

  return (
    <section>
      <Link className={styles.backLink} to="/repositories">
        &larr; 목록으로
      </Link>

      {repoState.loading && <LoadingState />}
      {repoState.error && <ErrorState message={repoState.error} />}
      {repoState.data && (
        <>
          <div className={styles.meta}>
            <h2>{repoState.data.identifier}</h2>
            <StatusBadge status={repoState.data.status} />
            <button
              type="button"
              className={styles.dangerButton}
              disabled={!isDeletable || deleting}
              onClick={() => setShowDeleteConfirm(true)}
            >
              {deleting ? '삭제 중...' : '레포 삭제'}
            </button>
          </div>
          {!isDeletable && (
            <p className={styles.metaSub}>인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.</p>
          )}
          {deleteError && <ErrorState message={deleteError} />}
          {repoState.data.status === 'FAILED' && (
            <ErrorState message={repoState.data.errorMessage ?? '알 수 없는 오류로 인덱싱이 실패했습니다.'} />
          )}
          {isPolling && (
            <p className={styles.metaSub}>
              <span className={styles.spinner} aria-hidden="true" />
              {phaseLabel && `[${phaseLabel}] `}
              {elapsedLabel && `${elapsedLabel} · `}
              {progressState.data
                ? `파일 요약 ${progressState.data.filesSummarized}개 완료 · ${formatEmbeddingProgress(progressState.data)}`
                : '인덱싱 진행 중 -- 자동으로 상태를 갱신합니다.'}
              {' · '}
              {formatHeartbeat(progressState.data?.lastActivityAt ?? null)}
            </p>
          )}
          {!isPolling && repoState.data.status !== 'FAILED' && (
            <p className={styles.metaSub}>
              마지막 인덱싱: {repoState.data.lastIndexedAt ? new Date(repoState.data.lastIndexedAt).toLocaleString() : '-'}
            </p>
          )}
        </>
      )}

      {showDeleteConfirm && repoState.data && (
        <ConfirmDialog
          title="레포 삭제 확인"
          warning={
            `경고: 이 작업은 되돌릴 수 없습니다. '${repoState.data.identifier}' 레포의 인덱싱 결과, ` +
            '생성된 학습자료, 비용 이력이 모두 함께 삭제됩니다.'
          }
          confirmLabel="삭제 (되돌릴 수 없음)"
          onConfirm={handleConfirmDelete}
          onCancel={() => setShowDeleteConfirm(false)}
        />
      )}

      <h3>비용 (이 레포)</h3>
      {costState.loading && <LoadingState />}
      {costState.error && <ErrorState message={costState.error} />}
      {costState.data && (
        <div className={styles.costCard}>
          <div className={styles.costItem}>
            <span className={styles.costLabel}>총 비용</span>
            <span className={styles.costValue}>{formatUsd(costState.data.totalEstimatedCostUsd)}</span>
          </div>
          <div className={styles.costItem}>
            <span className={styles.costLabel}>인덱싱 비용</span>
            <span className={styles.costValue}>{formatUsd(costState.data.indexing.costUsd)}</span>
          </div>
          <div className={styles.costItem}>
            <span className={styles.costLabel}>자료당 평균 생성 비용</span>
            <span className={styles.costValue}>
              {formatUsd(costState.data.avgGenerationCostPerMaterialUsd)}
            </span>
          </div>
          <div className={styles.costItem}>
            <span className={styles.costLabel}>총 호출 수</span>
            <span className={styles.costValue}>{costState.data.totalCalls}</span>
          </div>
          {costState.data.failed.calls > 0 && (
            <div className={styles.costItem}>
              <span className={styles.costLabel}>실패로 날린 비용</span>
              <span className={styles.costValue}>{formatUsd(costState.data.failed.costUsd)}</span>
            </div>
          )}
        </div>
      )}

      <h3>학습자료 생성</h3>
      <form className={styles.form} onSubmit={handleSubmit}>
        <p className={styles.warningNote}>
          경고: 이 작업은 Claude(Sonnet) 생성 API를 1회 호출합니다. 실비용이 발생합니다.
        </p>
        {estimateCaption && <p className={styles.metaSub}>{estimateCaption}</p>}
        <div className={styles.formRow}>
          <label htmlFor="material-section">section</label>
          {sectionsState.loading && (
            <p className={styles.metaSub}>학습 주제 후보 불러오는 중... (최초 1회 분석이 걸릴 수 있습니다)</p>
          )}
          {sectionsState.data && sectionsState.data.length > 0 && (
            <div className={styles.sectionChips}>
              {sectionsState.data.map((candidate, index) => (
                <button
                  key={`${candidate.label}-${index}`}
                  type="button"
                  className={styles.sectionChip}
                  title={candidate.description ?? undefined}
                  onClick={() => setSection(candidate.label)}
                >
                  {candidate.label}
                </button>
              ))}
            </div>
          )}
          <input
            id="material-section"
            type="text"
            required
            value={section}
            onChange={(e) => setSection(e.target.value)}
          />
        </div>
        <div className={styles.formRow}>
          <label htmlFor="material-type">materialType (선택)</label>
          <select
            id="material-type"
            value={materialTypeOption}
            onChange={(e) => setMaterialTypeOption(e.target.value)}
          >
            <option value="">선택 안 함 (기본)</option>
            {MATERIAL_TYPE_OPTIONS.map((option) => (
              <option key={option} value={option}>
                {option}
              </option>
            ))}
            <option value={CUSTOM_MATERIAL_TYPE}>직접 입력</option>
          </select>
          {materialTypeOption === CUSTOM_MATERIAL_TYPE && (
            <>
              {/* Accessibility fix (docs/reviews/week6-generation-ux.md §2-1): a bare
                  placeholder is not an accessible name -- pair the input with a real
                  <label>, same as every other form field on this page. */}
              <label htmlFor="material-type-custom">학습자료 스타일 직접 입력</label>
              <input
                id="material-type-custom"
                type="text"
                placeholder="원하는 학습자료 스타일을 직접 입력하세요"
                value={customMaterialType}
                onChange={(e) => setCustomMaterialType(e.target.value)}
              />
            </>
          )}
        </div>
        {submitError && <ErrorState message={submitError} />}
        <button
          type="submit"
          className={styles.primaryButton}
          disabled={submitting || repoState.data?.status !== 'READY'}
        >
          {submitting ? '생성 중...' : '생성 (실비용 발생)'}
        </button>
        {repoState.data && repoState.data.status !== 'READY' && (
          <p className={styles.metaSub}>레포가 READY 상태여야 학습자료를 생성할 수 있습니다.</p>
        )}
      </form>

      {showConfirm && (
        <ConfirmDialog
          title="학습자료 생성 확인"
          warning={
            '경고: 이 작업은 Claude(Sonnet) 생성 API를 1회 호출합니다. 실비용이 발생합니다.' +
            (estimateCaption ? ` ${estimateCaption}` : '')
          }
          confirmLabel="생성 (실비용 발생)"
          onConfirm={handleConfirm}
          onCancel={() => setShowConfirm(false)}
        />
      )}

      <h3>자료 목록</h3>
      {materialsState.loading && <LoadingState />}
      {materialsState.error && <ErrorState message={materialsState.error} />}
      {!materialsState.loading && !materialsState.error && materialsState.data?.length === 0 && (
        <EmptyState label="아직 생성된 학습자료가 없습니다." />
      )}
      {materialsState.data && materialsState.data.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>section</th>
              <th>materialType</th>
              <th>생성 시각</th>
            </tr>
          </thead>
          <tbody>
            {materialsState.data.map((material) => (
              <tr
                key={material.id}
                className={styles.row}
                onClick={() => navigate(`/repositories/${id}/materials/${material.id}`)}
              >
                <td>{material.section}</td>
                <td>{material.materialType ?? '-'}</td>
                <td>{new Date(material.createdAt).toLocaleString()}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
