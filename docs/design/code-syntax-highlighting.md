# 코드블록 구문강조 (design + 구현 로그)

작은 프론트 슬라이스라 설계 근거와 구현 로그를 한 문서에 합쳐 짧게 기록한다. 사용자가 이미
`rehype-highlight` 의존성 추가를 승인한 상태로 지시받음. main HEAD `e9af5ed` 기준,
`frontend/` 전용. `docs/backlog.md`의 week6-material-display.md 후속 항목("코드블록
구문강조") 후속 슬라이스.

## ① 배경 — 무엇을, 왜

`MaterialDetailPage`는 LLM이 생성한 마크다운 본문을 `react-markdown`으로 렌더링한다
(week6-material-display.md에서 도입). 코드블록(\`\`\`)은 mono 폰트·배경·가로 스크롤만
있고 언어별 색상 강조가 없어 코드 비중이 큰 학습자료의 가독성이 아쉬웠다
(week6-material-display.md 백로그 항목).

## ② 고른 방법

- **`rehype-highlight`** (승인됨, `^7.0.2` 설치됨)를 `ReactMarkdown`의 `rehypePlugins`에
  추가: `[[rehypeHighlight, { detect: true, ignoreMissing: true }]]`.
  - `detect: true` — 언어 태그가 없는 fenced 블록도 자동 언어 감지해 강조.
  - `ignoreMissing: true` — LLM이 실제 존재하지 않거나 highlight.js가 모르는 언어 태그를
    붙여도(`materialType`처럼 자유도가 있는 입력) throw 없이 플레인 텍스트로 렌더.
- **토큰 색상은 통짜 테마 CSS를 import하지 않고 직접 정의.** `MaterialDetailPage.module.css`에
  주요 토큰 클래스(`hljs-keyword`/`hljs-string`/`hljs-comment`/`hljs-number`/`hljs-title`
  /`hljs-function`/`hljs-attr`/`hljs-built_in`/`hljs-literal`/`hljs-type` 등)만 손으로
  팔레트 지정, 기존 라이트/다크(`prefers-color-scheme`) 대응 패턴을 그대로 따름.

## ③ 대안과 기각 이유

1. **`react-syntax-highlighter`(Prism/highlight.js 래퍼)** — 기각: 훨씬 무거운 의존성
   (자체 번들에 언어 정의 대량 포함), 이미 `rehype-highlight`가 승인된 상태에서 재검토할
   이유가 없음.
2. **highlight.js 공식 테마 CSS 통째로 import(예: `github-dark.css`)** — 기각: 프로젝트
   지시대로 라이트/다크를 `prefers-color-scheme` 미디어쿼리로 직접 관리하는 기존 CSS
   패턴(`index.css`)과 어긋나고, 미사용 토큰 클래스까지 대량으로 딸려 들어와 번들이 더
   커진다. 대신 필요한 토큰만 손으로 정의.
3. **`rehype-raw` 추가** — 명시적으로 배제. 아래 XSS 근거 참조.

## ④ 안전성 — XSS 자세 유지 근거

`MaterialDetailPage`는 의도적으로 `rehype-raw`를 쓰지 않아 LLM 생성 마크다운에 섞인 원시
HTML을 실행 가능 마크업이 아니라 이스케이프된 텍스트로 렌더한다(week6-material-display.md
§②B). `rehype-highlight`는 **이미 파싱된 mdast/hast AST의 `<code>` 텍스트 토큰 노드에
`hljs`/`hljs-*` className만 부여**하는 rehype 플러그인이지, 마크다운/HTML 문자열을 새로
파싱하거나 원시 HTML을 트리에 주입하지 않는다 — 따라서 `rehype-raw`를 추가한 것과 근본적으로
다르고, 이 플러그인 하나만으로 XSS 방어 전제가 바뀌지 않는다. 회귀 테스트로 실증(§⑥).

## ⑤ 위험과 완화

- **신규 LLM 호출: 0.** 순수 표시 계층 변경.
- **신규 런타임 의존성 1개**(`rehype-highlight@^7.0.2`, 승인됨) 외 추가 없음.
- **번들 크기**: `npm run build` 비교 — 추가 전 `589.37 kB → 이전 422.01 kB`(gzip
  `185.25 kB → 132.07 kB`), 즉 gzip 기준 약 **+53 kB(+40%)** 증가. highlight.js가 내장
  언어 정의 다수를 포함하는 라이브러리라 예상된 증가치이고, `detect: true`(자동 감지)를
  쓰려면 다수 언어 정의가 함께 로드돼야 하므로 이 크기가 최소 구성에 가깝다. v0 규모
  (개발자 도구 수준, SPA 단일 번들)에서는 수용 가능하다고 판단 — 실사용 중 로딩 체감이
  나쁘면 코드 스플리팅(동적 import)을 backlog 후속으로 검토.
- **CSS Modules 스코프 함정**: `rehype-highlight`가 다는 `hljs`/`hljs-*`는 컴포넌트
  className이 아니라 마크다운 렌더 결과에 박히는 순수 문자열 클래스명이다. CSS Modules는
  `.hljs` 같은 셀렉터를 기본적으로 로컬 스코프로 해시하므로, 그대로 두면 스타일이 전혀
  먹지 않는다. `MaterialDetailPage.module.css`에서 `.content pre code :global(.hljs-*)`
  형태로 전역 셀렉터를 명시해 우회했고, `.content pre code` 부모 셀렉터로 스코프를
  마크다운 본문 안으로 한정해 전역 CSS 오염(다른 페이지로 누수)도 막았다. 신규 테스트
  (§⑥)로 실제 DOM에 `hljs` 클래스가 붙는지까지 렌더 검증.
- **동시성/N+1/커넥션풀**: 해당 없음.

## ⑥ 구현 및 테스트 (구현 로그)

- `frontend/package.json`/`package-lock.json`: `rehype-highlight ^7.0.2` 추가
  (`npm install rehype-highlight`, 버전은 npm이 정함).
- `frontend/src/pages/MaterialDetailPage.tsx`: `rehypePlugins={[[rehypeHighlight, {
  detect: true, ignoreMissing: true }]]}` 추가, 기존 `remarkPlugins` 순서·주석 유지,
  `rehype-raw` 미추가 이유를 XSS 근거와 함께 주석으로 남김.
- `frontend/src/pages/MaterialDetailPage.module.css`: `.content pre code`에 토큰 색상
  9종 + 다크모드 대응 추가, `:global()`로 전역 스코프 처리.
- `frontend/src/pages/MaterialDetailPage.test.tsx` — 4개 테스트 추가:
  1. 언어 지정(`js`) fenced 블록 → `code.classList`에 `hljs` 포함 + `.hljs-keyword` 실제
     DOM 존재 확인.
  2. 언어 미지정 블록 → throw 없이 렌더 + `detect: true`로 `hljs` 클래스 부여 확인.
  3. 미지원 언어 태그(`not-a-real-language`) → throw 없이 렌더, 텍스트 내용 보존 확인
     (`ignoreMissing: true`).
  4. **XSS 회귀(신규, 코드펜스 특화)** — 코드펜스 안에 `<script>...</script>` 문자열을
     넣고 실행 안 됨(`window` 전역 오염 없음) + `<script>` 엘리먼트 0개 + 원문이 실행
     가능 마크업이 아니라 이스케이프된 텍스트(`code.textContent`)로 그대로 보존됨을 확인.
     기존 "renders script-like generated content"(코드펜스 밖 XSS 회귀)는 그대로 유지,
     이번 추가분은 rehype-highlight가 직접 건드리는 코드펜스 안쪽을 특화 검증.
- 결과: `npx vitest run` — 7 files, **91 passed**(기존 87 + 신규 4). `npx tsc --noEmit`
  — 에러 0. `npm run build` — 성공.
- `./gradlew test --max-workers=1` — 백엔드 무변경이라 전부 `UP-TO-DATE`, BUILD SUCCESSFUL
  (영향 없음 확인 목적, 예상대로).

## ⑦ 백로그 갱신

`docs/backlog.md`의 week6-material-display.md 절 "코드블록 구문강조" 항목을 완료 처리.
