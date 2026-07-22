import { useState, type FormEvent, type MouseEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { StatusBadge } from '../components/StatusBadge';
import { EmptyState, ErrorState, LoadingState } from '../components/RequestState';
import { createRepository, deleteRepository, listRepositories } from '../api/repositories';
import { useFetch } from '../hooks/useFetch';
import type { RepositoryResponse } from '../api/types';
import styles from './RepositoryListPage.module.css';

/** PENDING/INDEXING repositories reject DELETE with 409 (design doc repository-deletion.md
 * §②B) -- the row's delete button is disabled up front so a user never hits that 409 from
 * the list screen. */
function isDeletable(status: RepositoryResponse['status']): boolean {
  return status === 'READY' || status === 'FAILED';
}

function formatDate(value: string | null): string {
  if (!value) {
    return '-';
  }
  return new Date(value).toLocaleString();
}

export function RepositoryListPage() {
  const { data: repositories, loading, error, refetch } = useFetch(listRepositories, []);
  const navigate = useNavigate();

  const [showForm, setShowForm] = useState(false);
  const [identifier, setIdentifier] = useState('');
  const [sourceType, setSourceType] = useState<'GIT' | 'LOCAL'>('GIT');
  const [location, setLocation] = useState('');
  const [showConfirm, setShowConfirm] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);

  // Row-level delete confirm gate (design doc repository-deletion.md §②E adapted for the
  // list view -- design's original draft was detail-only, extended to per-row here). The
  // target repository being confirmed for deletion; null means no dialog is open.
  const [deleteTarget, setDeleteTarget] = useState<RepositoryResponse | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState<string | null>(null);

  function handleDeleteClick(event: MouseEvent, repo: RepositoryResponse) {
    // Row itself has an onClick that navigates to the detail page -- must not fire that
    // when the delete button inside the row is clicked.
    event.stopPropagation();
    setDeleteError(null);
    setDeleteTarget(repo);
  }

  async function handleConfirmDelete() {
    if (!deleteTarget) {
      return;
    }
    setDeleting(true);
    setDeleteError(null);
    try {
      await deleteRepository(deleteTarget.id);
      setDeleteTarget(null);
      await refetch();
    } catch (err) {
      setDeleteError(err instanceof Error ? err.message : '레포 삭제에 실패했습니다.');
      setDeleteTarget(null);
    } finally {
      setDeleting(false);
    }
  }

  function handleSubmit(event: FormEvent) {
    event.preventDefault();
    if (!location.trim()) {
      return;
    }
    setShowConfirm(true);
  }

  async function handleConfirm() {
    setShowConfirm(false);
    setSubmitting(true);
    setSubmitError(null);
    try {
      const created = await createRepository({
        identifier: identifier.trim() || undefined,
        sourceType,
        location: location.trim(),
      });
      setShowForm(false);
      setIdentifier('');
      setLocation('');
      navigate(`/repositories/${created.id}`);
    } catch (err) {
      setSubmitError(err instanceof Error ? err.message : '레포 등록에 실패했습니다.');
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <section>
      <h2>레포 목록</h2>
      <div className={styles.toolbar}>
        <button type="button" className={styles.actionButton} onClick={refetch}>
          새로고침
        </button>
        <button
          type="button"
          className={styles.primaryButton}
          onClick={() => setShowForm((prev) => !prev)}
        >
          + 레포 등록
        </button>
      </div>

      {showForm && (
        <form className={styles.form} onSubmit={handleSubmit}>
          <div className={styles.formRow}>
            <label htmlFor="repo-identifier">identifier (선택)</label>
            <input
              id="repo-identifier"
              type="text"
              value={identifier}
              onChange={(e) => setIdentifier(e.target.value)}
            />
          </div>
          <div className={styles.formRow}>
            <label htmlFor="repo-source-type">sourceType</label>
            <select
              id="repo-source-type"
              value={sourceType}
              onChange={(e) => setSourceType(e.target.value as 'GIT' | 'LOCAL')}
            >
              <option value="GIT">GIT</option>
              <option value="LOCAL">LOCAL</option>
            </select>
          </div>
          <div className={styles.formRow}>
            <label htmlFor="repo-location">location</label>
            <input
              id="repo-location"
              type="text"
              required
              value={location}
              onChange={(e) => setLocation(e.target.value)}
              placeholder={sourceType === 'GIT' ? 'https://github.com/owner/repo.git' : '/path/to/repo'}
            />
          </div>
          {submitError && <ErrorState message={submitError} />}
          <div className={styles.formActions}>
            <button type="submit" className={styles.primaryButton} disabled={submitting}>
              {submitting ? '등록 중...' : '등록 (인덱싱 시작)'}
            </button>
            <button type="button" className={styles.actionButton} onClick={() => setShowForm(false)}>
              취소
            </button>
          </div>
        </form>
      )}

      {showConfirm && (
        <ConfirmDialog
          title="레포 등록 확인"
          warning="경고: 이 작업은 인덱싱을 트리거하며, 파일별 요약 생성을 위해 Claude(Haiku) API를 실제로 호출합니다. 실비용이 발생합니다."
          confirmLabel="등록 (실비용 발생)"
          onConfirm={handleConfirm}
          onCancel={() => setShowConfirm(false)}
        />
      )}

      {loading && <LoadingState />}
      {error && <ErrorState message={error} />}
      {deleteError && <ErrorState message={deleteError} />}
      {!loading && !error && repositories && repositories.length === 0 && (
        <EmptyState label="등록된 레포가 없습니다. '+ 레포 등록'으로 시작하세요." />
      )}
      {!loading && !error && repositories && repositories.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>identifier</th>
              <th>status</th>
              <th>마지막 인덱싱</th>
              <th>삭제</th>
            </tr>
          </thead>
          <tbody>
            {repositories.map((repo) => (
              <tr
                key={repo.id}
                className={styles.row}
                onClick={() => navigate(`/repositories/${repo.id}`)}
              >
                <td data-label="identifier" className={styles.identifierCell}>
                  {repo.identifier}
                  {repo.status === 'FAILED' && repo.errorMessage && (
                    <div className={styles.errorSubtext} title={repo.errorMessage}>
                      {repo.errorMessage}
                    </div>
                  )}
                </td>
                <td data-label="status">
                  <StatusBadge status={repo.status} />
                </td>
                <td data-label="마지막 인덱싱" className={styles.mutedCell}>
                  {formatDate(repo.lastIndexedAt)}
                </td>
                <td data-label="삭제">
                  <button
                    type="button"
                    className={styles.dangerButton}
                    disabled={!isDeletable(repo.status) || deleting}
                    onClick={(event) => handleDeleteClick(event, repo)}
                  >
                    삭제
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {deleteTarget && (
        <ConfirmDialog
          title="레포 삭제 확인"
          warning={
            `경고: 이 작업은 되돌릴 수 없습니다. '${deleteTarget.identifier}' 레포의 인덱싱 결과, ` +
            '생성된 학습자료, 비용 이력이 모두 함께 삭제됩니다.'
          }
          confirmLabel="삭제 (되돌릴 수 없음)"
          onConfirm={handleConfirmDelete}
          onCancel={() => setDeleteTarget(null)}
        />
      )}
    </section>
  );
}
