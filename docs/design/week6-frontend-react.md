# Week 6 — React 프론트엔드 전환 (설계)

design-only 슬라이스. **구현·커밋 금지, 사용자 승인 후 별도 진행한다.** 현재 main HEAD `d85e514`
기준. 이 결정은 CLAUDE.md §1 Non-goal("화려한 UI 금지 → 최소 REST + 텍스트 확인만")을
사용자가 의식적으로 뒤집은 것 — `docs/design/week6-minimal-ui.md`(정적 HTML/바닐라 JS 설계)를
**대체**한다.

## ① 기능

PROJECT_SPEC §4 Week 6 "최소 UI"를 "실제 프론트엔드 프레임워크 기반 UI"로 재정의. 기능 범위는
`week6-minimal-ui.md`와 동일(레포 목록/등록/상세/자료본문/비용 — 새 REST 엔드포인트 없음,
`GET /repositories`까지 이미 백엔드에 구현·테스트됨, 워킹트리에 미커밋 상태로 유지). 이번 슬라이스가
바뀌는 건 오직 **UI를 만드는 방식**(정적 HTML+바닐라 JS → React SPA)과, 그로 인해 파생되는
**빌드/서빙/배포 파이프라인**이다.

범위 밖(여전히 non-goal, 프레임워크를 쓴다고 늘리지 않음): 인증/로그인, 페이지네이션, 실시간
WebSocket/SSE, i18n, 다크모드, 디자인 시스템/컴포넌트 라이브러리, 서버사이드 렌더링.

### 현재 워킹트리의 미커밋 정적 UI 파일 처리

`src/main/resources/static/{index.html,app.js,style.css}` — 이번 슬라이스에서 **삭제**한다.
React 빌드 산출물이 같은 `classpath:/static/`에 서빙되므로 공존시키면 `index.html` 충돌(둘 중
하나가 다른 하나를 덮어씀, 어느 쪽이 이기는지도 불명확)만 생긴다. `RepositoryController.java`에
추가된 `GET /repositories`(목록) 핸들러와 그 테스트는 **그대로 유지** — React UI도 동일하게
필요한, 프레임워크와 무관한 백엔드 변경이다.

## ② 고른 방법

### 1. 스택 — Vite + React + TypeScript, npm

- **Vite**: 순수 SPA(클라이언트에서만 렌더링, 서버는 정적 파일만 서빙)로 요구사항이 완결된다.
  Next.js는 SSR/ISR/파일 기반 라우팅을 위해 **자체 Node 서버 프로세스**를 전제로 설계됐다 — 이걸
  쓰려면 (a) Next 서버를 Spring Boot와 별도로 띄우거나(단일 배포물 원칙 위반), (b) Next의
  `output: 'export'`(정적 export)로 강제해 SSR 기능을 안 쓰는데, 그러면 Next가 주는 이점을 다 버리고
  Vite보다 무거운 빌드 도구를 쓰는 꼴이 된다. Vite는 처음부터 "빌드하면 순수 정적 산출물"이 기본
  동작이라 Spring Boot 정적 서빙 모델과 정확히 맞는다. 개발 서버도 esbuild 기반이라 빠르다.
- **TypeScript**: REST DTO(`RepositoryResponse`, `MaterialResponse` 등)를 프론트에서 타입으로
  따라가면 필드명 오타 같은 소비 버그를 빌드 타임에 잡는다. `npm create vite@latest -- --template
  react-ts`로 스캐폴딩 자체가 표준 제공.
- **npm**: Node에 내장, 별도 설치 불필요(yarn/pnpm 대비 추가 툴 없음). `package-lock.json` 커밋,
  CI/Docker 모두 `npm ci`(락파일 그대로 재현) 사용.

### 2. 스타일링 — 순수 CSS + CSS Modules (신규 의존성 0)

Vite가 `*.module.css`를 기본 지원(설정·의존성 추가 없이 바로 동작). 컴포넌트가 5개 화면×여러
서브컴포넌트로 늘어나면 전역 클래스명 충돌 위험이 생기는데, CSS Modules는 그걸 **문법 변경 없이**
막아준다(그냥 CSS, 스코프만 자동). Tailwind(유틸리티 클래스, 새 문법·`tailwindcss`+`postcss`+
`autoprefixer` 3개 신규 의존성+설정파일)나 컴포넌트 라이브러리(MUI/Chakra/AntD — 무거운 런타임
의존성+그 자체가 하나의 디자인 시스템)는 "과한 디자인 시스템 지양" 지시와 정면으로 배치돼 기각.
공통 색상/여백은 `:root` CSS 변수 몇 개로만 통일.

### 3. 백엔드 연동/서빙 — 핵심 결정

**단일 배포물 유지: SPA 빌드 산출물을 Spring Boot가 `classpath:/static/`으로 서빙한다.** 세부는
아래 3-A~3-D.

#### 3-A. 라우팅 — HashRouter 채택 (BrowserRouter 대비)

`react-router-dom`의 `HashRouter`를 쓴다(`#/repositories/3` 형태). 이유: 해시 프래그먼트는
브라우저가 서버로 **아예 보내지 않는다** — 딥링크 새로고침이든 직접 URL 입력이든 서버는 항상
`GET /`만 받고 `index.html`을 반환하면 끝이다. 즉 **SPA 라우팅 fallback을 위한 서버 쪽 코드가
0줄**이다.

대안(`BrowserRouter`, 깨끗한 URL `/repositories/3`)은 기각하지 않고 **백로그로 유보**: 이건
서버가 `/repositories/3` 같은 경로를 받았을 때 "REST API 응답(JSON)"인지 "SPA 페이지 새로고침(HTML
반환)"인지 구분해야 하는데, 지금 REST 경로가 이미 `/repositories/{id}` 형태라 **SPA 라우트와
API 경로가 정확히 충돌**한다. 제대로 하려면 기존 REST 엔드포인트 전체를 `/api/**`로 옮기는
리네이밍이 필요(모든 컨트롤러의 `@RequestMapping` 변경 + 테스트 경로 수정 — 기계적이지만 이번
슬라이스 범위를 넘는 별도 변경). "실제 배포 느낌"엔 깨끔한 URL이 더 어울리지만, 이번 슬라이스는
"정적 HTML→React 프레임워크 전환"에 집중하고, `/api` 리네이밍은 승인 시 별도 슬라이스로 제안한다
(⑦ Phase 참고, `docs/backlog.md` 기록 예정).

#### 3-B. Gradle 빌드 통합 — 그리고 `./gradlew test`를 npm에서 완전히 분리

**핵심 리스크 완화: `buildFrontend`(npm 실행) 태스크를 `test` 태스크 그래프에서 제외한다.**
CLAUDE.md §2 "커밋 전 반드시 `./gradlew test` 통과"가 유일한 검증 루프인데, 만약 `processResources`
(→ `test`의 classpath가 의존)가 npm 태스크에 의존하게 만들면, Node가 없는 개발 머신에서
`./gradlew test`가 실패한다 — 이건 절대 안 됨.

대신:
- `frontend/` 디렉터리(Vite 프로젝트, `src/`, `package.json`, `vite.config.ts`, `tsconfig.json`)를
  레포 루트에 새로 둔다. **`src/main/resources/`와 완전히 분리**.
- Gradle에 `Exec` 타입 태스크 `buildFrontend` 추가: `frontend/`에서 `npm ci && npm run build`
  실행, 산출물(`frontend/dist`)을 `build/frontend-dist`로 복사(또는 Vite `build.outDir`을 바로
  그 경로로 설정). `onlyIf { !project.hasProperty("skipFrontendNpm") }`로 스킵 가능하게 함(Docker용,
  3-C 참고).
- `sourceSets.main.resources.srcDir(layout.buildDirectory.dir("frontend-dist"))`로 그 결과물을
  Spring Boot 정적 리소스 클래스패스에 편입.
- **의존성 연결은 `bootJar`(패키징) 쪽에만**: `tasks.named("bootJar") { dependsOn("buildFrontend")
  }`. `test` 태스크는 건드리지 않는다 — `./gradlew test`는 지금처럼 순수 Java/Testcontainers만
  돈다, Node 설치 여부와 무관하게 항상 그린이어야 한다는 하드룰을 그대로 지킨다.
- 대가: `./gradlew build`(=`check`+`assemble`)나 `./gradlew bootRun`, `./gradlew bootJar`는 여전히
  Node가 필요하다 — 이건 "앱을 패키징/실행"하는 행위지 "테스트 루프"가 아니므로 허용 가능한
  트레이드오프로 판단.
- Gradle 플러그인 `com.github.node-gradle.node`(Node 자동 설치·버전 관리)는 **쓰지 않는다** — 새
  Gradle 플러그인 의존성을 추가하는 대신, `frontend/package.json`의 `engines.node`와
  `frontend/.nvmrc`(둘 다 텍스트 파일, 신규 의존성 아님) + CI/Docker에서 Node 버전을 명시적으로
  고정(`actions/setup-node@v4 node-version: 20`, `node:20-alpine`)하는 것으로 충분한 재현성을
  얻는다. 순수 `Exec` 태스크가 더 투명하고 디버깅하기 쉽다.

#### 3-C. 개발 워크플로 (로컬)

- 백엔드: `SPRING_PROFILES_ACTIVE=local ./gradlew bootRun` (기존과 동일, 포트 8080).
- 프론트: `cd frontend && npm run dev` (Vite dev server, 기본 포트 5173). `vite.config.ts`에
  `server.proxy`로 `/repositories`, `/reports`, `/health` 를 `http://localhost:8080`으로 프록시 —
  프론트 코드는 dev/prod 구분 없이 항상 상대 경로(`fetch('/repositories')`)만 쓴다. **`VITE_API_BASE`
  같은 환경변수 기반 API base URL을 두지 않는다** — 두 가지 이유: (a) 불필요한 분기, (b) Vite의
  `import.meta.env.VITE_*` 값은 **빌드된 JS 번들에 그대로 평문 포함**되므로, 실수로 여기에 API
  키를 넣는 사고를 애초에 만들 여지를 남기지 않는다(아래 위험 표에도 명시).
- 즉 "프론트 개발 중엔 두 프로세스(Vite :5173 + Spring Boot :8080)를 같이 띄운다"가 dev 워크플로,
  "빌드 후엔 8080 하나만"이 prod/패키징 워크플로.

#### 3-D. Docker 멀티스테이지 — Node 스테이지 분리, 런타임 이미지엔 Node 없음

`Dockerfile`에 build 스테이지 앞에 새 스테이지 추가:

```
FROM node:20-alpine AS frontend-build
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build          # -> /workspace/frontend/dist

FROM eclipse-temurin:21-jdk AS build
...(기존과 동일하게 gradlew/소스 COPY)...
COPY --from=frontend-build /workspace/frontend/dist ./build/frontend-dist
RUN ./gradlew bootJar --no-daemon -x test -PskipFrontendNpm=true
```

- `build` 스테이지(JDK)엔 Node를 **설치하지 않는다** — `frontend-build` 스테이지에서 미리 만든
  `dist`를 Gradle이 기대하는 경로로 그냥 COPY하고, `-PskipFrontendNpm=true`로 `buildFrontend`
  태스크가 npm을 다시 호출하지 않게 막는다(3-B).
- `runtime` 스테이지(JRE)는 지금과 **완전히 동일** — 최종 이미지엔 Node가 전혀 들어가지 않는다.
  jar 안에 이미 정적 리소스(React 빌드 산출물)가 번들되어 있으므로 런타임에 별도 파일 서버/Node
  프로세스가 필요 없다. **런타임 이미지 크기·공격 표면 증가 없음.**
- 빌드 시간: `frontend-build` 스테이지가 병렬로(BuildKit) 돌 수 있고, npm ci+vite build는 이 정도
  규모 앱이면 수십 초 수준 — 전체 이미지 빌드 시간에 완만한 증가(대략 +30~60초 추정, 실측은 구현
  단계에서).

`docker-compose.prod.yml` / `application-prod.yml`: **변경 없음.** 여전히 `app` 컨테이너 하나가
8080에서 REST+정적 파일을 같이 서빙, actuator 노출 범위나 LOCAL 소스 차단 등 기존 보안 설정에
영향 없음(HashRouter라 서버 쪽 라우팅 규칙 추가도 없음).

### 4. 화면·UX

`week6-minimal-ui.md` §2의 5개 화면(레포 목록/등록/상세/자료상세/비용)을 그대로 React 컴포넌트로
옮긴다:

- **레포 목록** (`GET /repositories`) — 로딩/빈 상태/에러 상태를 명시적으로 렌더링(스피너 대신
  텍스트/간단 애니메이션 정도, "화려함" 없이). 행 클릭 → 상세로 이동(`HashRouter` 링크).
- **레포 등록 폼** — `POST /repositories`. 제출 전 **확인 모달**(`window.confirm()`이 아니라 작은
  재사용 `ConfirmDialog` 컴포넌트, React를 쓰는 김에 최소 UI보다 한 단계 나은 UX로) — "인덱싱은
  파일당 Haiku 호출 비용이 실제로 발생합니다" 경고 + 확인/취소.
- **레포 상세** — 상태 표시 + **상태 폴링**: `INDEXING`/`PENDING`일 때만 `useEffect` 안에서
  `setInterval`(예: 3~5초)로 `GET /repositories/{id}` 재조회, `READY`/`FAILED` 도달 시 자동 정지,
  **컴포넌트 언마운트 시 반드시 `clearInterval`**(리액트 흔한 메모리 누수 포인트 — 아래 위험 표).
  자료 목록 + "학습자료 생성" 폼(동일 확인 모달, "Sonnet 생성 1회 호출, 실비용 발생"). `status !==
  'READY'`면 버튼 비활성화(기존 최소 UI 설계와 동일한 이중 안전장치).
- **자료 상세** — `content`를 `<pre>`로 그대로 표시(마크다운 렌더러 없음, 최소 UI 설계와 동일
  이유 — 신규 의존성/CDN 회피).
- **비용 리포트** — `GET /reports/cost`, `GET /repositories/{id}/cost` 최소 표.

**반응형**: 미디어 쿼리 하나 정도(표를 좁은 화면에서 카드형으로 접는 수준) — 별도 CSS 프레임워크
없이 CSS Modules 안에서 처리.

**데이터 페칭/상태관리**: 커스텀 훅 2~3개(`useFetch`, `usePolling`)로 충분 — TanStack Query/SWR
같은 데이터 페칭 라이브러리는 이 규모(엔드포인트 6개, 복잡한 캐시 무효화 요구 없음)엔 과함, 기각.
Redux/Zustand 등 전역 상태관리도 불필요(선택된 레포/자료는 라우트 파라미터로, 에러 배너 하나만
컴포넌트 로컬 상태) — CLAUDE.md 오버엔지니어링 금지 원칙과 직결.

## ③ 대안과 기각 이유

- **Next.js** — SSR/자체 서버 프로세스 필요, "단일 배포물" 원칙과 충돌(②-1에서 상술). 기각.
- **BrowserRouter(깨끗한 URL)** — 지금 REST 경로와 SPA 라우트가 충돌, `/api` 리네이밍이라는
  별도 범위의 변경이 선행돼야 함. 이번 슬라이스에선 HashRouter로 시작, 승인 시 후속 슬라이스로
  제안(②-3-A, ⑦ Phase 5).
- **Tailwind CSS / 컴포넌트 라이브러리(MUI 등)** — 신규 의존성 규모(Tailwind 3개, MUI류는 런타임
  의존성 자체가 무거움)와 "과한 디자인 시스템 지양" 지시에 반해 기각. CSS Modules로 충분.
- **TanStack Query/SWR, Redux/Zustand** — 이 규모의 앱엔 과한 추상화, 커스텀 훅+로컬 상태로 충분.
  기각(오버엔지니어링).
- **`com.github.node-gradle.node` Gradle 플러그인** — Node 버전을 Gradle이 자동 관리해주는 편의는
  있으나 새 빌드 툴 의존성 추가. 순수 `Exec` 태스크 + `.nvmrc`/CI·Docker 버전 고정으로 동일한
  재현성을 신규 의존성 없이 달성 가능해 기각.
- **`processResources`/`test`에 `buildFrontend` 의존 걸기(Gradle 통합을 더 "자동"으로)** — 언뜻
  편해 보이지만 `./gradlew test`가 Node 설치 여부에 의존하게 되어 CLAUDE.md의 유일한 검증 루프를
  깨뜨림. `bootJar`(패키징)에만 걸어 test와 완전히 분리 — ②-3-B.
- **마크다운 렌더러(marked.js 등)** — 최소 UI 설계와 동일한 이유로 기각(신규 의존성/CDN, "텍스트
  확인" 스펙엔 `<pre>`가 더 정확).
- **정적 HTML+바닐라 JS 유지(`week6-minimal-ui.md` 안 그대로)** — 사용자가 이미 이 결정을
  명시적으로 뒤집었으므로 해당 없음(이 문서가 그 대체).

## ④ 위험과 대응 (비용·배포영향 포함)

| 위험 | 대응 |
|---|---|
| `./gradlew test`가 Node 설치 여부에 의존하게 됨 | `buildFrontend`를 `test` 그래프에서 완전히 제외, `bootJar`에만 연결(②-3-B). Node 없는 머신에서도 `./gradlew test`는 항상 그린. |
| CI(`ci.yml`)가 현재 Node 셋업이 없음 — `./gradlew build`는 `assemble`(→`bootJar`)을 포함하므로 그대로 두면 CI가 깨짐 | `actions/setup-node@v4`(Node 20, npm 캐시) 스텝을 Gradle 셋업 앞에 추가. 빌드 시간 소폭 증가(추정 수십 초) — 감내 가능한 트레이드오프로 판단, 실측은 구현 단계. |
| Docker 런타임 이미지에 Node/빌드 도구가 섞여 들어가 이미지 크기·공격표면 증가 | Node는 별도 멀티스테이지(`frontend-build`)에만 존재, `runtime` 스테이지는 지금과 동일(JRE only). jar에 정적 산출물만 번들. 최종 이미지 크기 사실상 불변(②-3-D). |
| SPA 라우팅과 Spring 정적 서빙의 딥링크 새로고침 fallback 처리 | HashRouter 채택 — 프래그먼트는 서버에 전송되지 않으므로 fallback 컨트롤러 자체가 불필요(②-3-A). |
| Vite 빌드 시 `import.meta.env.VITE_*`가 번들에 평문 포함 — 실수로 API 키를 여기 넣으면 브라우저에 그대로 노출 | 애초에 프론트가 LLM 프로바이더를 직접 호출하지 않음(모든 LLM 호출은 여전히 Spring Boot 서버사이드, 불변) + API base URL 환경변수 자체를 두지 않아(②-3-C) 그런 값을 넣을 자리를 설계에서 없앰. |
| 상태 폴링(`setInterval`)이 컴포넌트 언마운트 후에도 살아남아 메모리 누수/불필요한 요청 지속 | `useEffect` cleanup에서 반드시 `clearInterval`, `READY`/`FAILED` 도달 시 자체 정지, 폴링은 레포 상세 화면 1곳에서만(목록 화면 등에서 중복 폴링 금지)(②-4). |
| 폴링으로 인한 요청량 증가가 커넥션 풀·DB에 부담 | 폴링 대상 쿼리는 PK 단건 조회(`findById`)뿐, N+1 없음, prod HikariCP `maximum-pool-size: 10`(application-prod.yml 기존값) 대비 개인 개발자 1인 규모 폴링은 무시 가능한 부하. 트래픽이 커지면 별도 재검토(백로그). |
| React 컴포넌트가 늘며 사실상 대형 SPA로 스코프가 흘러갈 위험 | 화면 5개, 데이터 페칭 라이브러리·전역 상태관리 없음(②-4)으로 스코프 상한선을 설계에서 명시. ⑦의 Phase 단위로 쪼개 각 Phase 종료 시 재검토. |
| 신규 LLM 호출 | **0.** 이번 슬라이스는 UI 프레임워크 교체일 뿐, 기존 인덱싱(Haiku)/생성(Sonnet) 트리거 진입 경로가 바뀌지 않는다(경고 모달로 사용자 인지시키는 것도 최소 UI 설계와 동일). |
| 프론트 테스트(Vitest 등)가 CI를 불안정하게 만들거나 과도해짐 | ⑥에서 범위를 스모크 1~2건으로 명시 제한, 선택사항으로 사용자 승인 대상. |

## ⑤ 신규 의존성 전면 목록

**런타임(빌드된 JS 번들에 포함, 브라우저에서 실행)**
- `react`, `react-dom`
- `react-router-dom` (HashRouter — ②-3-A. 화면 간 네비게이션+뒤로가기를 직접 구현하는 대신 표준
  라이브러리 사용, 매우 널리 쓰이는 소형 라이브러리)

**개발 전용(빌드 도구, 최종 배포물엔 포함 안 됨)**
- `vite`, `@vitejs/plugin-react`
- `typescript`, `@types/react`, `@types/react-dom`
- (스타일링: CSS Modules는 Vite 내장 기능 — **추가 없음**)
- (테스트, ⑥에서 승인 대상): `vitest`, `@testing-library/react`, `@testing-library/jest-dom`,
  `jsdom`

**Java(`build.gradle.kts`)**: **0개.** Gradle 플러그인도 추가 없음(순수 `Exec` 태스크, ②-3-B).

**CI/Docker 툴체인**: `actions/setup-node@v4`(GitHub Action, 신규 npm/Gradle 의존성 아님),
`node:20-alpine`(Docker 빌드 스테이지 전용 베이스 이미지, 런타임 이미지엔 포함 안 됨).

## ⑥ 테스트 계획

**백엔드(변경 없음, 계속 그린이어야 함)**: `GET /repositories`는 이미 `RepositoryControllerTest`에
테스트 존재(워킹트리 미커밋 상태로 이미 작성됨) — 유지. 정적 서빙 스모크 테스트(`GET /` → 200 +
`text/html`)는 유지하되 응답 바디 검증은 하지 않음(React 빌드 산출물 내용에 의존하지 않게).

**프론트 — 권고: 최소 스모크 2건만, 사용자 승인 필요(신규 dev 의존성)**
- Vite와 같은 생태계(esbuild 기반, 별도 트랜스폼 설정 불필요)인 **Vitest + React Testing Library**
  선택 — Jest는 Vite 프로젝트에 얹으려면 추가 변환 설정이 필요해 비교 열위.
- 권고 스모프 2건: (1) 레포 목록 컴포넌트가 로딩/빈/에러/데이터 4개 상태를 각각 올바로 렌더링하는지,
  (2) 확인 모달(`ConfirmDialog`)이 "확인" 클릭 전엔 실제 `POST`를 안 보내는지(비용 트리거 안전장치
  자체를 회귀 테스트로 고정 — 가장 실수하기 쉬운 로직이라 가치가 큼).
- 그 이상(라우팅 통합 테스트, 폴링 타이머 테스트 등)은 이번 슬라이스에서 생략 — 필요해지면 후속.
- **대안**: 프론트 테스트를 아예 생략하고 기존 백엔드 `GET /repositories` + 정적 서빙 스모크만
  유지하는 선택지도 있음(신규 dev 의존성 4개를 아예 안 씀) — 사용자가 최소주의를 더 우선하면 이
  옵션 채택. 최종 결정은 사용자 승인 시 확정.

**수동 확인(런북, 구현 완료 후 기록)**:
1. `./gradlew test` — Node 미설치 상태를 흉내내도(PATH에서 node 제거) 여전히 통과하는지 확인.
2. `cd frontend && npm run dev` + `./gradlew bootRun` 동시 기동, `localhost:5173`에서 프록시 경유
   API 호출 확인.
3. `./gradlew bootJar` 후 `java -jar build/libs/*.jar` 단독 기동, `localhost:8080/` 에서 React
   빌드 산출물 서빙 확인, 해시 라우팅으로 레포 상세/자료상세 딥링크 새로고침 확인.
4. Docker 멀티스테이지 빌드(`docker build .`) 성공, 런타임 이미지에 `node`/`npm` 바이너리가
   없는지 확인(`docker run --rm <image> which node` → not found).
5. Week 5 배포 러너로 prod 컨테이너에서 `curl https://<domain-or-ip>/` 200 확인.

## ⑦ 구현 스케치·단계 (코드 없음, 구조·순서만)

한 번에 다 하지 않고 5개 Phase로 쪼갤 것을 제안(각 Phase 종료 시 `./gradlew test` 그린 확인):

- **Phase 1 — 파이프라인 뼈대** (가장 리스크 큰 부분을 먼저 검증): `frontend/`
  스캐폴딩(`npm create vite@latest -- --template react-ts`), placeholder 화면 1개, Gradle
  `buildFrontend`+`sourceSets` 연결, `ci.yml`에 `setup-node`, `Dockerfile` 멀티스테이지 추가, 기존
  `static/{index.html,app.js,style.css}` 삭제. 목표: `./gradlew test` 그린 + `./gradlew bootJar` 후
  placeholder 페이지가 8080에서 뜨는 것 확인. 실제 화면 로직은 아직 없음.
- **Phase 2 — 레포 목록/등록**: `GET /repositories`, `POST /repositories` 소비, 로딩/에러/빈 상태,
  `ConfirmDialog` 컴포넌트(재사용) 도입.
- **Phase 3 — 레포 상세 + 폴링**: `GET /repositories/{id}`, 상태 폴링(cleanup 포함), 자료 목록 +
  생성 폼(`ConfirmDialog` 재사용).
- **Phase 4 — 자료 상세 + 비용 리포트**: `GET .../materials/{id}`(`<pre>` 표시), `GET /reports/cost`
  / `GET /repositories/{id}/cost` 표.
- **Phase 5(선택, 승인 시)** — 프론트 스모크 테스트 2건(⑥), 반응형 마무리 패스, 문서 갱신(⑧).
  이후 별도 슬라이스로 `/api` 프리픽스 리네이밍 + BrowserRouter 전환을 원하면 `docs/backlog.md`에
  기록해두고 이번 슬라이스엔 포함하지 않음.

## ⑧ 문서 갱신 계획 (구현 시 반영, 지금은 안 함)

- `CLAUDE.md` §1 Non-goals: "화려한 UI → 최소 REST + 텍스트 확인만" 문구를 "UI: React SPA(Vite,
  단일 배포물로 Spring Boot가 서빙) — 여전히 개발자 도구 수준, 디자인 시스템·인증·i18n 등은
  non-goal"로 교체. CLAUDE.md 자체가 "1페이지 넘기지 말 것" 제약이 있으므로 한두 줄 교체 수준으로
  최소화.
- `docs/PROJECT_SPEC.md` §4 Week 6 항목의 "최소 UI(생성 결과 확인용)" 줄에 이 결정을 반영하는
  짧은 각주(이 설계 문서로 링크) 추가 — 계획 로그 성격이라 과거 기록을 다시 쓰기보다 갱신 사실만
  덧붙임.
- `docs/decisions.md`: "UI 방향을 정적 HTML→React SPA로 뒤집은 이유"를 큰 결정으로 1항목 기록(면접
  서사에도 쓸 수 있는 소재 — "왜 처음엔 UI를 최소화했다가 나중에 실제 프레임워크로 바꿨는가").
- `docs/backlog.md`: `/api` 프리픽스 리네이밍 + `BrowserRouter` 전환(②-3-A에서 유보한 항목) 기록.

## 구현 로그 (사후, 2026-07-21)

design-only로 승인된 이 문서대로 구현이 끝나고 리뷰(agent-b-reviewer)·QA(qa-tester) 감사를
통과했다(차단 이슈 0). 사후 기록.

**최종 채택 (설계 그대로 구현됨)**
- Vite + React + TypeScript, npm(`package-lock.json` 커밋).
- 스타일링: 순수 CSS + CSS Modules, 신규 스타일링 의존성 0.
- 라우팅: `HashRouter`(`#/repositories/3`) — 서버 쪽 SPA fallback 코드 0줄.
- 서빙: 단일 배포물 유지, Vite 빌드 산출물을 Spring Boot `classpath:/static/`으로 서빙.
- Gradle: `buildFrontend`(`npmInstall`→`npmRunBuild`→Copy)를 `bootJar`에만 연결하고 `test` 그래프와
  완전히 분리 — `./gradlew test`는 Node 설치 여부와 무관하게 항상 그린으로 유지(CLAUDE.md 하드룰).

**구현 중 실제로 잡은 버그 3건**

1. **Gradle "implicit dependency" 검증 경고** — `processResources`와 `buildFrontend`가 둘 다
   `build/frontend-dist`를 건드리는데 태스크 간 명시적 관계가 없어 Gradle이 순서를 보장 못 한다고
   경고했다. `dependsOn`으로 묶으면 `test`까지 `buildFrontend`(npm)에 끌려 들어가 하드룰을
   깨므로, `mustRunAfter`(순서만 강제, 의존은 아님)로 해결 — `bootJar`만 실제 `dependsOn`을 가짐.
   이번 수정에서 이 제약의 "패키징은 반드시 `bootJar`/`build`로만" 함의를 주석 한 줄로 명시했다
   (`jar`/`processResources` 단독 실행 시 frontend-dist가 stale/빈 채로 복사될 수 있음).
2. **`static/` 중첩 없이 복사하면 404** — Vite 빌드 산출물을 `build/frontend-dist`에 바로
   복사했더니 Spring Boot의 정적 리소스 핸들러가 그 경로를 서빙하지 않았다(`classpath:/static|
   public|...`처럼 정확히 그 디렉터리 이름으로만 인식). `build/frontend-dist/static/`으로 한 겹 더
   감싸 복사하도록 고쳐서 해결 — 실제 `./gradlew bootJar` + `curl localhost:8080/` 스모크로 확정.
3. **`.dockerignore`의 `node_modules` 오염** — Docker 멀티스테이지 빌드 초기 시도에서
   `frontend/node_modules`가 빌드 컨텍스트에 그대로 포함돼 컨텍스트 업로드가 느려지고, 호스트에서
   설치된 `node_modules`(다른 OS/arch일 수 있음)가 실수로 이미지에 섞여 들어갈 위험이 있었다.
   `.dockerignore`에 `frontend/node_modules`를 추가해 `frontend-build` 스테이지가 매번
   컨테이너 안에서 `npm ci`로 새로 설치하도록 강제.

**리뷰/QA에서 확정된 사항**
- 빌드 파이프라인 3단계(로컬 `bootJar`, Docker 멀티스테이지, Node-미설치 환경에서 `./gradlew
  test`)를 실측으로 검증 완료(런북 ⑥ 그대로 실행).
- 프론트 테스트: 최초 스모크 7건 → qa-tester 감사로 커버리지 갭(빈 페이지 테스트, XSS 검증,
  폴링 cleanup, confirm 게이트 등)을 메워 60건으로 확장.
- 이번 수정(위 §"수정" 참고)으로 두 상세 페이지의 NaN 가드 순서 버그를 고치고, 그 버그를 pin하고
  있던 `MaterialDetailPage.test.tsx` 테스트를 "호출 안 함"을 검증하도록 갱신, `RepositoryDetailPage`
  쪽에도 동일 패턴의 신규 회귀 테스트 1건 추가.

**신규 의존성**
- 런타임(브라우저 번들): `react`, `react-dom`, `react-router-dom` — 3개.
- 개발 전용: `vite`, `@vitejs/plugin-react`, `typescript`, `@types/react`, `@types/react-dom`,
  `vitest`, `@testing-library/react`, `@testing-library/jest-dom`, `jsdom` + `@types/node` — 8개
  이상.
- Java(`build.gradle.kts`): 0개(순수 `Exec`/`Copy` 태스크만, Gradle 플러그인 추가 없음).

**유보 항목 (백로그로, 이번 슬라이스 범위 밖)**
- `BrowserRouter` 전환 + REST를 `/api/**`로 리네이밍(②-3-A) — 승인 시 별도 슬라이스.
- 데이터 페칭 라이브러리(TanStack Query/SWR) 재검토 — 화면·엔드포인트 규모가 지금(6개)을 벗어나면.

**브라우저 실제 확인**: 로컬에서 목업(design §④ UX 스케치)대로 5개 화면이 렌더됨을 직접 확인했고,
레포 상세 화면의 비용 카드가 실측 `totalEstimatedCostUsd ≈ $0.0717`(Week 5 첫 실사용 검증값과
정합, `docs/decisions.md` Week 6 비용 절감 서사 절 참고)로 정상 표시되는 것도 함께 확인했다.
