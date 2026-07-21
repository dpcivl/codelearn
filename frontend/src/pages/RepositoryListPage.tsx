import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { ConfirmDialog } from '../components/ConfirmDialog';
import { StatusBadge } from '../components/StatusBadge';
import { EmptyState, ErrorState, LoadingState } from '../components/RequestState';
import { createRepository, listRepositories } from '../api/repositories';
import { useFetch } from '../hooks/useFetch';
import styles from './RepositoryListPage.module.css';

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
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
