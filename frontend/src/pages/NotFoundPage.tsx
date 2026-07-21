import { Link } from 'react-router-dom';

export function NotFoundPage() {
  return (
    <section>
      <h2>페이지를 찾을 수 없습니다</h2>
      <p>
        <Link to="/repositories">레포 목록으로 돌아가기</Link>
      </p>
    </section>
  );
}
