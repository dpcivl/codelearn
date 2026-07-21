# Review — Week 6 "생성 결과 표시 개선"

리뷰 대상: main HEAD `d5fb9f6` 위 미커밋 워킹트리 (`feat/week6-material-display`로 브랜치 예정).
설계 문서: `docs/design/week6-material-display.md`.

## 결론

**심각(critical) 0건.** 보통 0건. 미약(minor) 1건(범위 밖 파일의 stale 주석). 커밋 진행.

## 1. 백엔드 — `sonnetMaxTokens` 2000 → 8000

- `AnthropicProperties.java`: 필드 기본값만 변경, 클라이언트(`SonnetGenerationClient.java:76`)는 이미
  `properties.getSonnetMaxTokens()`를 그대로 요청 바디에 넣고 있어 로직 변경 없음 — 설정값 변경만으로
  동작. 예측대로 동작할 것.
- `application.yml`: `anthropic.sonnet-max-tokens: 8000`. 주석에 최악 비용
  `8000 * $15/1e6 = $0.12`를 명시. `llm.pricing.models.claude-sonnet-5.output-per-million-tokens: 15.00`과
  대조해 계산 검증 — 일치함.
- **신규 LLM 호출 없음.** 기존 호출 1개의 파라미터 조정뿐이라 "LLM 호출 추가 전 사용자 승인" 규칙 대상이
  아님. 태스크 지시에 "사용자가 max_tokens 8000·react-markdown 렌더링을 승인함"이 명시돼 있어 이 변경은
  사용자 승인 범위 안.
- 테스트: `SonnetGenerationClientTest`의 두 요청 바디 검증(`jsonPath("$.max_tokens").value(...)`)과
  `buildProperties()` 헬퍼가 8000으로 일관되게 갱신됨. 나머지(캐싱 헤더, 파싱, 에러 케이스)는 무변경 —
  회귀 위험 낮음.
- **미약(minor)**: `HaikuFeatureExtractionClient.java:50`(이번 diff에 포함되지 않은 파일)의 Javadoc이
  `AnthropicProperties#getSonnetMaxTokens()` 값을 "(2000, for a full learning-material generation)"으로
  구주석을 달고 있어 이제 실제 값(8000)과 어긋남. 이번 슬라이스가 건드리지 않은 파일이라 커밋을 막을
  사유는 아니지만, 다음에 그 파일을 만질 때(또는 백로그) 갱신 권장.

## 2. 프론트 — `<pre>{content}</pre>` → `ReactMarkdown`

- `MaterialDetailPage.tsx`: `remarkPlugins={[remarkGfm, remarkCjkFriendly]}` — 설계 문서·해당 패키지
  README가 명시한 순서(gfm 먼저, cjk-friendly 나중)와 일치.
- **XSS**: `rehype-raw`가 import되지 않음을 코드로 직접 확인(`grep`으로 해당 심볼이 diff/파일 어디에도
  없음). `react-markdown` v10 기본 동작(raw HTML을 렌더링하지 않고 이스케이프)이 유지되므로, LLM이 생성한
  신뢰할 수 없는 본문에 `<script>`/`<img onerror>` 같은 페이로드가 섞여도 실행되지 않음 — 기존 `<pre>`
  버전과 동등한 안전선. `react-markdown`의 기본 `urlTransform`이 `javascript:` 스킴 링크도 추가로
  차단하므로(라이브러리 자체 방어), 이번 변경으로 새로 열리는 유출/실행 경로는 없음.
- 회귀 테스트(`MaterialDetailPage.test.tsx`)가 이 판단을 실행으로 고정: `<script>`/`<img onerror>` 케이스
  뿐 아니라, 표 셀에 삽입된 `<img onerror>`까지 별도 케이스로 덮음(GFM 표 경로도 동일 방어인지 확인).
  실행하면 `window.__material_xss`가 여전히 `undefined`이고 DOM에 `script`/`img` 요소가 0개 — 예측한 대로.
- CJK 강조 테스트(`**볼드**`/`*이탤릭*`이 한글·문장부호에 바로 붙는 경우)가 `<strong>`/`<em>`로 렌더되고
  원문 `**`가 텍스트로 남지 않는지 확인 — `remark-cjk-friendly` 도입 이유를 실행으로 고정.
- CSS(`MaterialDetailPage.module.css`): 마크다운 태그를 `.content` 스코프 안에서만 타겟팅해 다른 페이지로
  스타일이 새지 않음. 기존 `--color-*`/`--font-mono` 변수를 재사용해 라이트/다크 모드 대응이 자동으로
  따라옴 — 새 다크모드 분기 없이도 맞을 것으로 예측됨(코드 리뷰 범위에서는 실제 렌더 스크린샷까지는
  확인하지 않았음. 육안 확인은 백로그성 후속으로 남겨도 무방).

## 3. 신규 의존성 3개 (react-markdown, remark-gfm, remark-cjk-friendly)

- 모두 태스크 지시·설계 문서에 "사용자 승인됨"으로 명시.
- `package-lock.json`의 신규 패키지는 전부 unified/remark/micromark/hast/mdast 생태계의 통상적인
  transitive dependency이고, resolved 레지스트리는 전부 `registry.npmjs.org` — 이상 없음.
- `hasInstallScript`가 걸린 유일한 패키지는 `fsevents`(macOS 전용, Vite/chokidar가 기존에 이미 끌어오는
  선택적 의존성)뿐 — 이번 3개 신규 패키지가 새로 install script를 들여온 것은 없음.
- `remark-cjk-friendly`는 설계 문서에 유지보수 상태·peer dep 호환성 확인 근거가 남아있어 임의 채택이
  아님. 오버엔지니어링 아님 — 실사용에서 발견된 버그(CJK flanking) 수정이 목적이고, 스코프(취소선 CJK
  대응 등)를 명시적으로 backlog로 미룬 것도 적절.
- 구문강조(syntax highlighting)를 이번 슬라이스에서 배제하고 `docs/backlog.md`에 항목만 남긴 판단은
  "요청 슬라이스만" 원칙에 부합 — 오버엔지니어링 없음.

## 4. Hard-rule 체크리스트

- [x] `./gradlew test` green (백엔드, Node 없이).
- [x] `cd frontend && npm test` — 7 files / 75 tests green.
- [x] 신규 LLM 호출 0 (기존 호출 파라미터 조정만).
- [x] 원본 소스코드 DB 미저장 — 이번 슬라이스는 표시 계층/설정값 변경뿐, DB 스키마·저장 경로 무변경.
- [x] 신규 의존성(프론트 3개) — 사용자 승인됨. 신규 Java 의존성 0.
- [x] 하드코딩 키/토큰 없음 — diff 전체에 자격증명 문자열 없음(육안 확인).
- [x] `frontend/node_modules`, `frontend/dist`, `build/`, `docs/design/week6-indexing-status.md`
      (별개 대기 슬라이스) — 전부 `git status`상 미스테이징이거나 `.gitignore`로 확인됨.

## 5. 등급별 요약

| 등급 | 건수 | 내용 |
|---|---|---|
| 심각 | 0 | — |
| 보통 | 0 | — |
| 미약 | 1 | `HaikuFeatureExtractionClient.java:50`의 stale 주석("2000") — 범위 밖 파일, 커밋 비차단 |

리뷰 결과 커밋 진행 가능. Agent A에게 구현 "왜" 로그 작성을 요청함(설계 문서가 이미 상세해 로그는
간단히 확인 수준으로 충분할 것으로 예상).
