# 리뷰: 레포 목록 FAILED 행 실패 사유 1줄 노출

- 대상 커밋: 미커밋 (working tree, main `9522289` 위)
- 대상 파일: `frontend/src/pages/RepositoryListPage.tsx`, `frontend/src/pages/RepositoryListPage.module.css`, `frontend/src/pages/RepositoryListPage.test.tsx`, `docs/backlog.md`, `docs/design/week6-indexing-status.md`
- 범위: 프론트 전용, 백엔드/DB/LLM 무변경

## 등급: 승인 (블로킹 이슈 없음)

## 1. 코드 추적

`RepositoryListPage.tsx` identifier 셀:

```tsx
{repo.identifier}
{repo.status === 'FAILED' && repo.errorMessage && (
  <div className={styles.errorSubtext} title={repo.errorMessage}>
    {repo.errorMessage}
  </div>
)}
```

- 조건이 `status==='FAILED'`와 `errorMessage`(truthy) 둘 다를 요구 — `errorMessage`가 빈 문자열(`''`)이거나 `null`이면 서브텍스트 자체가 렌더 트리에 안 들어간다. 다른 3개 상태(PENDING/INDEXING/READY)는 `errorMessage`가 항상 `null`이라는 백엔드 write-time 불변식(`api/types.ts` 주석, week6-indexing-status.md §②A)에 기대고 있는데, 프론트 조건식이 `status`도 같이 체크하므로 설사 그 불변식이 깨져 다른 상태에 `errorMessage`가 실려 와도(예: 방어 실패) 화면엔 안 뜬다 — 방어적으로 잘 짜였다.
- `{repo.errorMessage}`는 JSX 텍스트 자식(React 기본 텍스트 바인딩) — `dangerouslySetInnerHTML` 없음. React가 문자열을 텍스트 노드로 이스케이프하므로 `errorMessage`에 `<script>`나 `<img onerror=...>` 같은 문자열이 들어와도 DOM에 엘리먼트로 파싱되지 않는다. 같은 파일의 기존 XSS 회귀 테스트(`<img src=x onerror=alert(1)>` 케이스, 156번째 줄대)가 이미 이 렌더 경로 전반을 커버하고 있고, 이번 신규 서브텍스트도 같은 JSX 텍스트-바인딩 패턴이라 별도 취약점을 추가하지 않는다.
- `title={repo.errorMessage}` 속성도 React가 속성값으로 안전하게 이스케이프해서 렌더 — HTML 인젝션 경로 아님.
- 원본 소스코드 노출 경로 없음. `errorMessage`는 애초에 백엔드가 "키워드 매칭 → 고정 상수" 구조(`IndexingFailureMessages`, 이전 슬라이스에서 이미 보안 회귀 테스트로 확정됨)로 생성한 정제 문구만 채우므로, 서버 임시 경로나 clone stderr 원문이 여기 실려 올 가능성은 백엔드 계층에서 이미 차단되어 있음. 이번 프론트 변경은 그 위에 얹힌 순수 렌더링이라 새로운 유출 표면을 만들지 않는다.
- 행 클릭 이동(`onClick={() => navigate(...)}`)은 `<tr>`에 걸려 있고, 서브텍스트 `<div>`는 별도 `onClick`/`stopPropagation`이 없어 이벤트가 자연히 버블링됨 — 클릭 시 라우팅 회귀 없음(테스트로도 확인).

## 2. CSS

`.errorSubtext` — `overflow:hidden` + `text-overflow:ellipsis` + `white-space:nowrap` + `max-width:28rem` + `width:100%` 조합은 단일 라인 ellipsis의 표준 패턴으로 실제 동작함. `color: var(--color-danger)`는 `index.css`에 이미 라이트/다크 두 톤이 정의돼 있어 별도 미디어쿼리 분기 없이 재사용 — 적절함. `identifierCell`의 기존 `color: var(--color-accent)`보다 클래스 선택자 우선순위가 같은 자식 셀렉터라 정상적으로 override됨. 좁은 화면(≤600px) 카드형 반응형 블록에서 `.errorSubtext`를 별도로 건드리지 않았는데, `width:100%`가 부모 `td`(그 반응형에서 `display:block`)를 따라가므로 레이아웃 안 깨짐 — 문제없음.

## 3. 발견 사항

- **미약**: `errorMessage`가 매우 긴 문자열일 때 `title` 속성(네이티브 브라우저 툴팁)만으로 전문을 보여주는데, 모바일/터치 환경에서는 `title` hover 툴팁이 사실상 동작하지 않는다. 다만 상세 페이지의 `ErrorState`가 이미 전문을 보여주고 있고(design doc 확인됨), 행 클릭으로 바로 이동 가능해 실사용상 큰 불편은 아님 — 개선하려면 별도 슬라이스(예: 클릭 시 팝오버)로.
- **미약**: 서브텍스트 `<div>`가 `<td>` 안에 있어 `data-label="identifier"` 반응형 카드뷰(≤600px)에서 `::before` 라벨과 함께 identifier 옆에 붙어 나오는데, 실사용 시 라벨 열 폭이 좁으면 살짝 답답해 보일 수 있음(치명적이지 않음, 스크린샷 확인은 안 했으나 CSS 로직상 깨지지는 않음).
- 그 외 심각/보통 등급 이슈 없음.

## 4. 하드룰 점검 (CLAUDE.md §2)

- 신규 의존성: 0 (`package.json`/`package-lock.json` diff 없음 확인)
- 백엔드/LLM 신규 호출: 0 (백엔드 파일 변경 없음)
- 하드코딩 키/토큰: 없음
- 원본 소스코드 DB 저장: 해당 없음 (프론트 렌더링 변경)
- 파일 삭제: 없음

## 5. 검증 결과

- `npx vitest run`: 7 files, **102/102 통과** (신규 4건: FAILED 노출, 3개 정상 상태 미노출 `it.each`, 긴 메시지 DOM 유지, 클릭 라우팅 회귀 — 직접 재실행해 확인)
- `npx tsc --noEmit`: 0 에러 (직접 재실행해 확인)
- 백엔드 `./gradlew test`: 이번 슬라이스는 백엔드 파일 변경이 없어 실행 생략 — 커밋 직전 관행대로 재확인 예정

## 6. 과설계 여부

요청 범위(FAILED 행 1줄 요약, ellipsis, hover로 전문)를 정확히 구현했고 그 이상 손대지 않음. 백엔드 API 변경, 신규 컴포넌트 추상화, 클릭 팝오버 등 v1스러운 확장 없음 — 오버엔지니어링 없음.

## 7. 다음 단계

리뷰 결과 블로킹 이슈 없음. agent-a-coder에게 구현 "why" 로그 작성을 요청한다(단, `docs/design/week6-indexing-status.md`에 이미 addendum이 상세히 남아 있어 사실상 완료된 상태로 보임 — 추가 작성이 필요한지는 A가 판단).
