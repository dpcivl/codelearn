# Week 6 — 생성 결과 표시 개선 (설계)

결정 다 확정된 상태로 지시받은 슬라이스(사용자 승인: `max_tokens 8000`, `react-markdown` 렌더링). 구현과 동시에 작성. main HEAD `d5fb9f6` 기준. `docs/design/week6-indexing-status.md`(별개 대기 슬라이스)는 건드리지 않는다.

## ① 배경 — 실사용에서 확인된 문제 2가지

1. **정확히 2000 토큰에서 잘림.** `AnthropicProperties.sonnetMaxTokens` 기본값이 2000이고, 실제 Sonnet 호출에서 `output_tokens=2000`이 실측됨 — 모델이 답을 다 못 쓰고 하드 상한에 걸려 끊긴 것(콘텐츠 품질 문제가 아니라 설정값 문제).
2. **가독성.** `MaterialDetailPage`가 LLM이 생성한 마크다운 본문을 `<pre>{data.content}</pre>`로 그대로 찍어서, 제목(`#`)·코드블록(\`\`\`)·리스트·표 같은 마크다운 문법이 원문 그대로 화면에 노출됨.

## ② 고른 방법

### A. 잘림 → `sonnetMaxTokens` 8000

- `AnthropicProperties.sonnetMaxTokens` 기본값 `2000 → 8000`.
- `application.yml`의 `anthropic.sonnet-max-tokens: 2000 → 8000`, 왜 8000인지(비용 상한 재계산 포함) 주석에 남김.
- `SonnetGenerationClient`는 이미 `properties.getSonnetMaxTokens()`를 그대로 요청 바디에 꽂고 있어 클라이언트 코드 변경 없음 — 오직 설정값 변경.
- **비용 영향**: Sonnet output 단가(설계 시점 확인치, `application.yml`의 `llm.pricing` 표 참고) 기준 산정 시, 자료 1건의 최대 output 비용이 2000토큰 상한 대비 4배로 올라간다. 실제 청구는 "상한"이 아니라 "실제 생성된 토큰 수"로 매겨지므로(잘렸던 이유가 바로 이거다 — 모델이 8000 이내에서 알아서 끝맺는다), 대부분의 실제 자료는 8000보다 훨씬 적게 쓴다. 다만 최악의 경우(모델이 8000까지 다 채우는 응답) 대비 코드/설정 주석에 최대 비용치를 명시해 둔다.

### B. 가독성 → `react-markdown` + `remark-gfm`

- `MaterialDetailPage.tsx`의 `<pre>{data.content}</pre>`를 `<ReactMarkdown remarkPlugins={[remarkGfm]}>{data.content}</ReactMarkdown>`로 교체.
- `remark-gfm`을 얹는 이유: 표·취소선·작업목록 등 GitHub-flavored 마크다운은 LLM이 자연스럽게 자주 쓰는 문법(특히 표)인데 기본 `react-markdown`(순수 CommonMark)은 표를 지원하지 않는다.
- **`rehype-raw` 등 원문 HTML 허용 플러그인은 넣지 않는다.** `react-markdown` 기본 동작은 마크다운 소스에 섞인 raw HTML을 렌더링하지 않고 텍스트로 그대로 보여준다(이스케이프) — LLM이 생성한 신뢰할 수 없는 본문에 대한 기존 XSS 방어(현재 `<pre>` 버전의 안전성)를 그대로 유지하기 위한 필수 제약. 기존 `MaterialDetailPage.test.tsx`의 XSS 회귀 테스트를 마크다운 렌더링 이후에도 통과하도록 유지·보강한다.
- CSS Module(`MaterialDetailPage.module.css`)에 렌더된 마크다운 요소별 스타일 추가: `h1~h3`, 문단, 리스트(`ul`/`ol`), 코드블록(``pre code``, mono 폰트·배경·가로 스크롤 — 긴 코드 라인이 레이아웃을 깨지 않게), 인라인 코드, 인용문(`blockquote`), 표(`table`/`th`/`td`). 기존 `--color-*`/`--font-mono` CSS 변수(`index.css`, 라이트/다크 이미 대응)를 그대로 재사용해서 라이트/다크 자동 대응.
- **구문강조(syntax highlighting)는 이번 범위 밖.** `rehype-highlight`/`react-syntax-highlighter` 등은 의존성을 더 늘리고(신규 승인 필요 항목이 늘어남) 이번 슬라이스의 스코프(잘림 수정 + 기본 마크다운 렌더링)를 넘는다 — `docs/backlog.md`에 항목 추가.

## ③ 대안과 기각 이유

1. **`sonnetMaxTokens`를 무제한/훨씬 크게(예: 32000) 설정** — 기각: CLAUDE.md의 "토큰 비용이 급소" 원칙과 상충. 8000은 사용자 승인을 받은 구체적 값이고, 학습자료 한 편 분량으로 실용적인 상한이라 이 이상 늘릴 근거가 없다(필요해지면 재요청).
2. **자체 마크다운 파서 작성(의존성 0)** — 기각: 코드블록/중첩 리스트/표 등 엣지케이스를 직접 안전하게(XSS 없이) 처리하는 건 사실상 `react-markdown`을 다시 만드는 것 — 오버엔지니어링. `react-markdown`은 npm 다운로드 최상위권의 성숙한 라이브러리로 신규 위험이 작다.
3. **`dangerouslySetInnerHTML` + `marked`/`markdown-it` 조합** — 기각: 직접 sanitize 로직을 관리해야 해서 XSS 방어 책임이 우리 코드로 넘어옴. `react-markdown`은 기본이 텍스트 트리 렌더링(HTML 문자열을 만들지 않음)이라 구조적으로 더 안전.
4. **구문강조까지 이번에 포함** — 기각(§②B 후반부): 스코프 확장 + 의존성 추가 승인 항목 증가. Backlog로 이관.

## ④ 위험과 완화

- **신규 LLM 호출: 0.** (기존 Sonnet 생성 호출 1회의 `max_tokens` 값만 변경)
- **비용**: 위 §②A. 최악의 경우 자료당 output 비용 상한이 4배 증가하지만, 실제 사용량은 모델이 자연 종료하는 토큰 수를 따르므로 대부분 그보다 훨씬 적다. `llm_call_log`에 이미 실제 토큰/비용이 기록되므로(Week 4c) 실사용 후 비용 추이를 그대로 관찰 가능 — 별도 계측 추가 불필요.
- **XSS**: §②B에서 `rehype-raw` 배제로 원천 차단. 회귀 테스트로 고정.
- **레이아웃 깨짐(긴 코드 줄/긴 URL)**: 코드블록에 `overflow-x: auto`, 표에 `overflow-x: auto` 래퍼 필요 여부는 구현 중 실제 렌더로 확인.
- **동시성/N+1/커넥션풀**: 해당 없음 — 순수 표시 계층 변경, 신규 쿼리·DB 접근 없음.

## ⑤ 신규 의존성

- `react-markdown`, `remark-gfm` (frontend runtime dependency, 사용자 승인됨).

## ⑥ 테스트 계획 (실토큰 0)

### 백엔드
- `SonnetGenerationClientTest`: `max_tokens` 기대값 2000 → 8000 갱신(요청 바디 검증 부분). 나머지(캐싱/파싱/에러 케이스)는 무변경.

### 프론트 (Vitest)
- `MaterialDetailPage.test.tsx` 기존 테스트를 마크다운 렌더링에 맞게 갱신:
  - 마크다운(`# 제목` 등)이 실제로 `<h1>`/`<h2>` 등으로 렌더되는지.
  - 코드블록(\`\`\`)이 `<pre>`/`<code>`로 렌더되는지.
  - 기존 XSS 회귀 테스트(`<script>`/`<img onerror>`) — 마크다운 렌더링 이후에도 실행되지 않고 텍스트로 이스케이프되는지 유지.
  - 기존 로딩/에러/메타데이터/`materialType` null 케이스는 렌더 방식만 바뀌므로 그대로 유지·필요시 셀렉터만 조정.

## CJK 강조 깨짐 (실사용 발견, 같은 슬라이스에 포함)

- **증상**: `react-markdown`(micromark)이 CommonMark 강조 flanking 규칙을 엄격히 따라, 닫는 `**`/`*`가 문장부호와 한글 사이(예: `...실습)**라는`)에 오면 강조로 인정되지 않고 원문 `**`가 화면에 그대로 노출됨. 실사용 중 재현 확인.
- **채택**: `remark-cjk-friendly@2.3.1`(유지보수 중, npm 최신 태그, 한 달 전 배포, peer dep `unified@^11`이 이미 설치된 `react-markdown@10`/`remark-gfm@4` 스택과 호환 확인 후 채택). `remarkPlugins={[remarkGfm, remarkCjkFriendly]}` — 패키지 README가 명시한 순서(`remarkGfm` 다음 `remarkCjkFriendly`)를 그대로 따름.
- **미포함**: 이 패키지는 GFM 취소선(`~~`)의 CJK 대응은 안 함(별도 패키지 `remark-cjk-friendly-gfm-strikethrough` 필요) — 이번 슬라이스 스코프 밖이라 미채택, 필요해지면 backlog로.
- **보안**: `rehype-raw` 미도입 원칙 그대로 유지(§②B) — 순수 파싱 규칙 확장이라 XSS 방어에 영향 없음.
- **테스트**: `MaterialDetailPage.test.tsx`에 한글 인접 `**볼드**`/`*이탤릭*`이 `<strong>`/`<em>`으로 렌더되고 원문 `**`가 화면에 남지 않는지 확인하는 케이스 추가.

## ⑦ 구현 스케치

```
src/main/java/com/codelearn/llm/AnthropicProperties.java   # sonnetMaxTokens 기본값 2000 -> 8000 (+주석)
src/main/resources/application.yml                          # anthropic.sonnet-max-tokens 2000 -> 8000 (+비용 주석)
src/test/java/com/codelearn/llm/SonnetGenerationClientTest.java  # max_tokens 기대값 8000으로 갱신

frontend/package.json                       # + react-markdown, remark-gfm
frontend/src/pages/MaterialDetailPage.tsx    # <pre> -> <ReactMarkdown remarkPlugins={[remarkGfm]}>
frontend/src/pages/MaterialDetailPage.module.css  # 마크다운 요소별 스타일 추가
frontend/src/pages/MaterialDetailPage.test.tsx    # 마크다운 렌더/XSS 회귀 테스트 갱신
docs/backlog.md                              # 구문강조(syntax highlighting) 항목 추가
```
