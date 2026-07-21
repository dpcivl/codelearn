import { Link, useParams } from 'react-router-dom';
import { ErrorState, LoadingState } from '../components/RequestState';
import { getMaterial } from '../api/materials';
import { useFetch } from '../hooks/useFetch';
import styles from './MaterialDetailPage.module.css';

export function MaterialDetailPage() {
  const { repositoryId, materialId } = useParams<{ repositoryId: string; materialId: string }>();
  const repoId = Number(repositoryId);
  const matId = Number(materialId);
  // Guard the fetcher itself, not just the render branch below -- hooks cannot be called
  // conditionally, so `useFetch` always runs, but the fetcher it's given must short-circuit
  // *before* calling `getMaterial` when the route is malformed. Otherwise a bad deep link
  // (e.g. `/repositories/abc/...`) still fires a wasted `getMaterial(NaN, NaN)` request whose
  // result is then discarded in favor of the error message below (caught by qa-tester).
  const invalid = Number.isNaN(repoId) || Number.isNaN(matId);

  const { data, loading, error } = useFetch(
    () => (invalid ? Promise.reject(new Error('잘못된 요청입니다.')) : getMaterial(repoId, matId)),
    [repoId, matId],
  );

  if (invalid) {
    return <ErrorState message="잘못된 요청입니다." />;
  }

  return (
    <section>
      <Link className={styles.backLink} to={`/repositories/${repoId}`}>
        &larr; 레포 상세로
      </Link>

      {loading && <LoadingState />}
      {error && <ErrorState message={error} />}
      {data && (
        <>
          <h2>{data.section}</h2>
          <p className={styles.meta}>
            {data.materialType ?? '(타입 없음)'} · {data.model} ·{' '}
            {new Date(data.createdAt).toLocaleString()}
          </p>
          <pre className={styles.content}>{data.content}</pre>
        </>
      )}
    </section>
  );
}
