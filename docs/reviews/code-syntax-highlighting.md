# 코드블록 구문강조 — 리뷰 보고서

리뷰 대상: main `e9af5ed` 위 미커밋 워킹트리 diff. `frontend/` 전용 (`docs/backlog.md` 갱신 포함).
범위: `rehype-highlight@^7.0.2` 추가 + `MaterialDetailPage.tsx`/`.module.css`/`.test.tsx`.

## 1. 코드 워크스루 및 동작 예측

### `frontend/package.json` / `package-lock.json`
- 런타임 의존성 `rehype-highlight@^7.0.2` 1개만 최상위 추가. 전이 의존성(`lowlight`,
  `highlight.js@11.11.1`, `hast-util-*`, `unist-util-find-after`)은 모두 그 하위로 lockfile에
  정상 반영됨 — 별도 top-level 의존성 추가 없음. CLAUDE.md §2 "새 의존성 추가 전 물어볼 것"은
  이미 사용자 승인 하에 진행된 것으로 지시받았고, 실제 diff도 승인된 패키지 1개 외 이질적인
  추가가 없음을 확인. **판정: 문제 없음.**

### `MaterialDetailPage.tsx`
- `rehypePlugins={[[rehypeHighlight, { detect: true, ignoreMissing: true }]]}`만 추가, 기존
  `remarkPlugins`·`rehype-raw` 미사용 상태는 그대로. `rehype-highlight`는 이미 파싱된
  hast AST의 `<code>` 텍스트 토큰 노드에 `hljs`/`hljs-*` className만 부여하는 rehype
  플러그인이고, 원시 HTML 문자열을 새로 파싱하거나 트리에 주입하지 않는다 — `rehype-raw`와는
  근본적으로 다른 동작. 실제로 `rehype-raw`는 전체 diff·소스 어디에도 없음(grep 확인, 주석
  에서만 "안 씀"이라 언급). 코드펜스 안에 `<script>...</script>`를 넣는 신규 회귀 테스트가
  `document.querySelectorAll('script')` 0개, `window` 전역 오염 없음, `code.textContent`에
  원문이 그대로(이스케이프된 텍스트로) 보존됨을 실제로 단언 — XSS 방어 전제가 이번 변경으로
  깨지지 않았음을 런타임으로 실증. 기존 "renders script-like generated content"(코드펜스 밖)
  테스트도 유지됨을 diff에서 확인. **판정: XSS 안전 — 문제 없음.**
- `detect: true` + `ignoreMissing: true`: 언어 태그 없는 펜스는 자동감지, LLM이 존재하지
  않는/모르는 언어 태그를 붙여도 throw 대신 플레인 텍스트 렌더. 둘 다 "LLM 생성물은 형식이
  일정치 않다"는 이 프로젝트의 입력 전제에 맞는 합리적 선택. 자동감지 오검출(예: 언어 미지정
  블록이 실제와 다른 언어로 강조)은 미관상 리스크일 뿐 보안·기능 리스크 없음 — **미약(minor)**
  으로 기록.

### `MaterialDetailPage.module.css`
- `.hljs*`는 rehype-highlight가 렌더 DOM에 순수 문자열로 박는 클래스라 CSS Modules가 로컬
  해시로 스코프하면 매칭이 끊긴다는 점을 정확히 인지하고 `:global(.hljs-*)`로 우회, `.content
  pre code` 부모 셀렉터로 스코프를 마크다운 본문 내부로 한정(다른 페이지로 전역 오염 없음).
  라이트 팔레트 + `prefers-color-scheme: dark` 재정의 쌍 모두 존재. 신규 테스트 1번이
  `code.classList.contains('hljs')`와 `.hljs-keyword` 실제 DOM 존재를 확인하지만, **계산된
  색상 값(`getComputedStyle`)까지는 검증하지 않음** — jsdom은 외부 `.module.css` 실제 로딩·
  적용을 안 하므로 이 갭은 테스트 인프라 한계이지 이번 슬라이스만의 결함은 아님(기존 페이지의
  다른 CSS 스타일도 동일하게 미검증). `npm run build` 결과물 CSS(`index-Q4tzfCbZ.css`)가
  실제로 생성되는 것으로 간접 확인. **판정: 미약(minor)** — 시각적 회귀는 배포 후 육안 확인
  권장, 차단 사유 아님.
- 토큰 9종(comment/quote, keyword/selector-tag/literal/built_in, string/attr/doctag, number,
  title/title.function_/function, type/class.title)은 mainstream 언어(JS/TS/Java/Python 등)의
  핵심 강조 범주를 커버하는 통상적인 최소 팔레트로, 과하지도 부족하지도 않음. 통짜 테마 CSS
  import 대신 손으로 정의한 선택도 기존 `index.css` 라이트/다크 패턴과 일관됨. **판정: 과설계
  아님.**

### `MaterialDetailPage.test.tsx`
- 4개 테스트: (1) 언어 지정 펜스 하이라이트 클래스 부착, (2) 언어 미지정 자동감지, (3) 미지원
  언어 태그 throw 없음, (4) 코드펜스 내부 XSS 회귀. 모두 실제 동작을 검증하는 어서션(클래스
  존재·textContent·DOM 부재)이고 껍데기 렌더 확인에 그치지 않음. `npx vitest run` 재실행 결과
  7 files / **91 passed** 재확인(직접 실행), `npx tsc --noEmit` 에러 0 재확인. **판정: 문제
  없음.**

## 2. 번들 크기 +40% (gzip 132.07KB → 185.25KB, 직접 `npm run build` 재실행으로 수치 재확인)

- highlight.js는 언어 정의를 다수 내장하는 라이브러리라 증가 자체는 구조적으로 불가피하고,
  `rehype-highlight`는 옵션 미지정 시 이미 "all"이 아니라 lowlight의 "common"(주요 언어
  서브셋) 세트를 기본 로드 — 이미 최소에 가까운 구성. `detect: true`(자동 언어감지)를 쓰려면
  후보 언어 정의가 함께 로드돼야 하므로 이 이상 줄이려면 감지 정확도를 희생해야 함.
- 이 SPA는 현재 라우트 기반 코드 스플리팅(`React.lazy`)이 전혀 없는 단일 번들 구조(App.tsx
  확인) — 이번 슬라이스에서 `MaterialDetailPage`만 동적 import로 분리하는 것은 기존 아키텍처
  패턴을 벗어나는 별도 작업이라 "요청받은 기능 관련 코드만" 원칙상 이번 범위에 넣지 않은 판단은
  타당함.
- **의견**: v0("개발자 도구 수준" 명시, non-goal에 UI 최적화 없음) 규모에서 gzip 185KB는
  수용 가능. 다만 이후 실사용 중 체감 로딩 지연이 있으면 "MaterialDetailPage 라우트 lazy
  import" 또는 "언어 목록을 프로젝트가 실제 다루는 언어(JS/TS/Java/Python/SQL/YAML/JSON/Bash
  등)로 수동 축소" 두 옵션을 backlog에 후속으로 남기는 것을 권장. **판정: 미약(minor)**,
  차단 사유 아님.

## 3. Hard Rule 체크리스트

- `./gradlew test`: 이번 diff는 프론트엔드/문서만 변경, 백엔드 파일 무변화 — 재실행 불필요
  확인(diff에 backend 소스 없음). 설계 로그에 기록된 이전 실행도 UP-TO-DATE/성공.
- 신규 LLM 호출: **0** (순수 표시 계층).
- 원본 소스코드 DB 저장: 해당 변경 없음(프론트 렌더링만, DB 접점 없음).
- 신규 의존성: `rehype-highlight` 1개, 사용자 사전 승인 지시받음 — lockfile에도 그 외
  이질적 top-level 추가 없음.
- 파일 삭제: 없음.
- 하드코딩 키/토큰: 없음(grep 확인).

## 4. 종합 판정

- **차단 사유: 없음.**
- **보안(XSS) 판정: 안전.** `rehype-raw` 미추가 유지, `rehype-highlight`는 AST 토큰에
  className만 부여하며 원시 HTML을 열지 않음 — 회귀 테스트로 실증됨.
- **발견 이슈: 심각 0건 / 보통 0건 / 미약 3건**(CSS 계산 색상값 미검증, `detect:true` 오검출
  미관 리스크, 번들 +40%를 backlog 후속 최적화로 명시 이관 권장) — 모두 비차단.
- **등급: 승인(정상 진행 가능).** 커밋·푸시는 이번 라운드 지시대로 진행하지 않음.

agent-a-coder에게: 리뷰 통과. 이번 기능 구현 "왜" 로그(`docs/design/code-syntax-highlighting.md`)는
이미 설계+구현 로그 형태로 작성되어 있어 WORKFLOW상 요구되는 별도 "구현 이유" 로그 산출물이
사실상 충족된 것으로 판단됨 — 추가 작성 없이 다음 단계(커밋은 user 지시 대기)로 넘어가도 무방.
