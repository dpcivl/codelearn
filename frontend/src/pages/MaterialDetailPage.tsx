import { Link, useParams } from 'react-router-dom';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import remarkCjkFriendly from 'remark-cjk-friendly';
import rehypeHighlight from 'rehype-highlight';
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
          <div className={styles.content}>
            {/* react-markdown's default HTML handling escapes raw HTML in the source as
                inert text instead of rendering it -- deliberately NOT adding rehype-raw,
                which would allow it through (design doc week6-material-display.md §②B).
                LLM-generated content is untrusted input, so this default is load-bearing
                for XSS safety (see the "renders script-like generated content" test). */}
            {/* remarkGfm must run before remarkCjkFriendly (package README's documented
                order) -- CJK emphasis (**볼드**) immediately next to Korean/CJK text or
                punctuation is otherwise not recognized by CommonMark's strict flanking
                rule and falls back to showing literal "**" (found in real usage, see
                design doc week6-material-display.md §CJK 강조). */}
            {/* rehypeHighlight runs on the parsed AST (adds `hljs`/`hljs-*` class names to
                existing <code> token nodes) -- it does NOT parse or inject raw HTML, so it
                cannot reopen the XSS hole that omitting rehype-raw above closes (design doc
                docs/design/code-syntax-highlighting.md). detect:true also highlights fenced
                blocks with no language tag; ignoreMissing:true renders unsupported/unknown
                language tags as plain text instead of throwing. */}
            <ReactMarkdown
              remarkPlugins={[remarkGfm, remarkCjkFriendly]}
              rehypePlugins={[[rehypeHighlight, { detect: true, ignoreMissing: true }]]}
            >
              {data.content}
            </ReactMarkdown>
          </div>
        </>
      )}
    </section>
  );
}
