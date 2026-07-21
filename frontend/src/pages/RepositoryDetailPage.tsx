import { useState, type FormEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { StatusBadge } from '../components/StatusBadge';
import { EmptyState, ErrorState, LoadingState } from '../components/RequestState';
import { getRepository } from '../api/repositories';
import { listMaterials, generateMaterial } from '../api/materials';
import { getRepositoryCost, formatUsd } from '../api/cost';
import { useFetch } from '../hooks/useFetch';
import { usePolling } from '../hooks/usePolling';
import styles from './RepositoryDetailPage.module.css';

// PENDING/INDEXING states are transient -- 4s balances "feels responsive" against
// polling load (design doc §②-4 risk table: PK-only lookups, negligible DB cost at v0
// scale, but still not aggressive).
const POLL_INTERVAL_MS = 4000;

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

  const isPolling = repoState.data?.status === 'PENDING' || repoState.data?.status === 'INDEXING';
  usePolling(repoState.refetch, POLL_INTERVAL_MS, isPolling);

  const [section, setSection] = useState('');
  const [materialType, setMaterialType] = useState('');
  const [showConfirm, setShowConfirm] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);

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
        materialType: materialType.trim() || undefined,
      });
      setSection('');
      setMaterialType('');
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
          </div>
          <p className={styles.metaSub}>
            {isPolling
              ? '인덱싱 진행 중 -- 자동으로 상태를 갱신합니다.'
              : `마지막 인덱싱: ${repoState.data.lastIndexedAt ? new Date(repoState.data.lastIndexedAt).toLocaleString() : '-'}`}
          </p>
        </>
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
        </div>
      )}

      <h3>학습자료 생성</h3>
      <form className={styles.form} onSubmit={handleSubmit}>
        <p className={styles.warningNote}>
          경고: 이 작업은 Claude(Sonnet) 생성 API를 1회 호출합니다. 실비용이 발생합니다.
        </p>
        <div className={styles.formRow}>
          <label htmlFor="material-section">section</label>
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
          <input
            id="material-type"
            type="text"
            value={materialType}
            onChange={(e) => setMaterialType(e.target.value)}
          />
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
          warning="경고: 이 작업은 Claude(Sonnet) 생성 API를 1회 호출합니다. 실비용이 발생합니다."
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
