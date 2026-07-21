# Week 6 — React 프론트엔드 리뷰

리뷰어: agent-b-reviewer. 기준: main HEAD `d85e514`, 워킹트리 미커밋 상태 전체(`frontend/` 신규,
`build.gradle.kts`/`Dockerfile`/`.dockerignore`/`ci.yml` 변경, `RepositoryController` `GET
/repositories` 추가, 문서 갱신, 기존 `static/{index.html,app.js,style.css}` 삭제). **커밋·푸시는
하지 않음 — 리뷰 보고서만.**

## 검증 방법 (실제로 실행함)

- `./gradlew test --dry-run` → 태스크 그래프에 npm/node 관련 태스크가 전혀 나타나지 않음 확인.
- `./gradlew test` 2회 실행(1회는 `build/frontend-dist` 존재 상태, 1회는 삭제한 상태) → 둘 다
  `BUILD SUCCESSFUL`, 전체 30개 테스트 클래스 `failures="0" errors="0"`.
- `staticIndexPageIsServedAt200WhenTheFrontendHasBeenBuilt` 테스트가 프론트 빌드 산출물 유무에 따라
  실제로 스킵/실행 두 경로 모두 타는 것을 XML 리포트로 직접 확인.
- `cd frontend && npm ci && npm test` → 7개 테스트 전부 통과.
- `./gradlew bootJar` 실행 → `build/frontend-dist/static/index.html`이 정확히
  `static/` 하위에 nest되어 생성, `build/resources/main/static/`으로 복사, 최종 jar
  (`BOOT-INF/classes/static/index.html`, `.../static/assets/*.js|css`)에 정상 포함 확인.
- `docker build .` 전체 멀티스테이지 빌드 성공. 런타임 이미지에서 `which node`/`which npm` 둘 다
  not found(exit 1) 확인 — Node가 런타임에 전혀 없음.
- 로컬에 `frontend/node_modules`가 이미 존재하는 상태(호스트 macOS arm64 바이너리 포함)에서 빌드해
  `.dockerignore`의 `frontend/node_modules/` 제외가 실제로 빌드 컨텍스트에서 걸러지는지 로그로 확인
  (`COPY frontend/ ./`가 `npm ci`로 만든 컨테이너 내부 `node_modules`를 덮어쓰지 않음).

## 등급별 요약

- 심각: 0건
- 보통: 1건
- 미약: 4건

## 영역별 리뷰

### 1. 빌드 파이프라인 (핵심 검증 대상)

**`test`/Node 분리 — 정확함.** `build.gradle.kts`에서 `npmInstall`/`npmRunBuild`/`buildFrontend`
세 태스크는 오직 `bootJar`에만 `dependsOn`으로 연결되고, `processResources`는 `mustRunAfter`(순서
보장용, 의존성 아님)만 갖는다. `sourceSets.main.resources.srcDir(...)`는 디렉터리 경로 선언일
뿐 태스크 의존을 만들지 않는다는 설명이 실측과 일치 — `test`만 단독 실행하면 `buildFrontend`가
아예 태스크 그래프에 들어오지 않는다(dry-run으로 확인). Node를 전혀 안 쓰는 머신에서도
`./gradlew test`가 항상 그린이라는 하드룰은 실제로 지켜진다.

**`static/` nesting 수정 — 정확함.** `buildFrontend` Copy 태스크가 `into(...frontend-dist/static)`로
한 단계 더 감싸는 처리가 실제로 `classpath:/static/index.html`에 놓이는 것까지 실측 확인. 이 nesting이
없었다면 정적 서빙이 404였을 것이라는 주장이 맞다.

**`mustRunAfter`의 범위 — 보통 등급 이슈.** `processResources { mustRunAfter("buildFrontend") }`는
"둘 다 스케줄된 경우"에만 순서를 강제한다. `bootJar`를 통해 실행되는 정상 경로(로컬 개발, CI
`frontend` job, Dockerfile)에서는 `bootJar dependsOn buildFrontend`가 `buildFrontend`를 그래프에
강제로 포함시키므로 문제없이 동작한다(실측 확인). 하지만 **`./gradlew processResources`나
`./gradlew jar`(Spring Boot 플러그인이 기본 활성화하는 일반 `jar` 태스크)를 단독으로 실행하면
`buildFrontend`가 스케줄되지 않아 `mustRunAfter`가 아무 효과가 없고, 그 시점에 우연히
`build/frontend-dist`가 비어있거나 stale하면 그 상태 그대로 조용히 복사된다.** 지금 CI/Docker/런북
모두 `bootJar`만 쓰므로 실제 사고 경로는 아니지만, "안전한 고정" 대신 "안전한 관행에 의존"이라는 점은
설계 문서의 "완전히 분리"라는 표현보다 한 단계 약하다. — **보통**: 코드 자체를 바꿀 필요는 없지만
(다시 `dependsOn`으로 되돌리면 `test`가 다시 위험해지므로 지금 선택이 맞음), 이 제약을 `build.gradle.kts`
주석이나 런북에 "반드시 `bootJar`/`build`로만 패키징할 것, 단독 `jar`/`processResources` 호출 금지"로
명시해 두는 걸 권장.

**CI 잡 분리 — 정상.** `backend`(Node 없이 `./gradlew test`만) / `frontend`(Node 설치 + `npm test` +
`./gradlew bootJar`) 두 잡으로 분리해 하드룰이 지켜지는 잡과 프론트 빌드 잡의 pass/fail이 서로
마스킹하지 않는다는 설계 그대로. 다만 리포에 브랜치 보호 규칙이 걸려있지 않음을 `gh api`로 확인했으므로
잡 이름이 `build`→`backend`/`frontend`로 바뀐 것 자체가 당장 CI 게이트를 깨뜨리진 않는다(참고 사항,
Pro 업그레이드/브랜치 보호 설정 시 재확인 필요 — 백로그감).

**CI `frontend` job의 중복 npm 호출 — 미약.** `frontend` job이 `npm ci`(잡 자체 스텝) → `npm test` →
`./gradlew bootJar`(내부적으로 `buildFrontend`→`npmInstall`이 다시 `npm ci` 실행) 순으로 돌아, 같은
`npm ci`가 CI 한 잡 안에서 두 번 실행된다. 캐시(`actions/setup-node`의 `cache: npm`) 덕에 비용은
작지만 불필요한 왕복. 시급하지 않음 — 백로그 후보.

**Dockerfile — 정확함.** `frontend-build`(node:20-alpine) 스테이지가 `build`(JDK) 스테이지와 완전히
분리되어 있고, `COPY --from=build`만 `runtime`으로 넘어가 Node 관련 레이어는 최종 이미지에 전혀 없음을
실측 확인(이미지 내 `which node`/`which npm` not found). `-PskipFrontendNpm=true`로 JDK 스테이지에서
npm 재호출을 막는 처리도 실제로 동작(로그상 `buildFrontend`가 스킵되지 않고 COPY로 이미 채워진
디렉터리를 그대로 사용).

**`.dockerignore` 수정 — 정확하고 검증됨.** `frontend/node_modules/`, `frontend/dist/`,
`frontend/dist-ssr/` 제외가 실제로 필요한 수정이었음을, 로컬에 이미 존재하는 host node_modules가 있는
상태로 빌드해 컨테이너 내부 `npm ci` 결과를 덮어쓰지 않는 것으로 확인.

### 2. 보안·유출

- `MaterialDetailPage`가 자료 본문을 `<pre>{data.content}</pre>`로 렌더 — React 기본 이스케이프,
  `dangerouslySetInnerHTML`/`eval`/`innerHTML` 사용 전무(grep 확인).
- `frontend/src/**`, `vite.config.ts`, `package.json`에 API 키/토큰/시크릿 패턴 없음(grep 확인).
- `import.meta.env.VITE_*` 기반 API base URL을 아예 두지 않는 설계 — 번들에 평문 유출될 자리 자체가
  없음. `apiClient`가 상대 경로만 쓰고, dev 프록시(`vite.config.ts`)는 `server.proxy`(dev 서버
  전용 설정)라 프로덕션 빌드 산출물(`vite build`)에는 전혀 영향 없음 — Vite의 `server.*`는 빌드
  타임에 번들로 나가지 않는 dev-server-only 옵션이라는 사실과 일치.
- 신규 백엔드 엔드포인트는 `GET /repositories`(목록) 1개뿐이고, 필드도 기존 `GET /repositories/{id}`가
  이미 노출하던 것과 동일(id/identifier/status/lastIndexedAt) — 새 정보 카테고리 없음. 인증 없는
  v0 노출 범위가 넓어지지 않았다는 설계 주장과 일치.

### 3. 실비용 방어 UX

`RepositoryListPage`/`RepositoryDetailPage` 모두 `POST` 호출이 `ConfirmDialog`를 통과해야만 발생하는
구조를 코드로 확인(`handleSubmit`은 `setShowConfirm(true)`만 하고, 실제 `createRepository`/
`generateMaterial` 호출은 `handleConfirm`에만 존재). `RepositoryListPage.test.tsx`의 3개 테스트가
"제출만으로는 호출 안 됨 / 취소 시 호출 안 됨 / 확인 클릭 시에만 정확한 payload로 1회 호출"을 회귀
테스트로 고정 — 실행해서 모두 통과함을 확인. 생성 폼은 `status !== 'READY'`일 때 버튼
`disabled`(이중 안전장치, 백엔드 409가 최종 방어선). 게이트가 문서상 주장이 아니라 실제 코드·테스트로
뒷받침됨.

### 4. 신규 의존성

`package.json` 확인 결과 런타임 의존성은 `react`/`react-dom`/`react-router-dom` 3개뿐, 설계 문서 ⑤와
정확히 일치. dev 의존성도 `vite`/`@vitejs/plugin-react`/`typescript`/`@types/*`/테스트 스택
(`vitest`, `@testing-library/*`, `jsdom`)으로 설계 승인 목록과 일치. `@types/node`는 `tsconfig.node.json`
(`vite.config.ts` 자체를 타입체크하기 위한 Node 환경 타입)에 쓰이는 dev-only glue로 타당. Java 쪽
`build.gradle.kts`에 신규 `dependencies {}` 항목 0개, 신규 Gradle 플러그인도 0개 — 확인.
Tailwind/MUI/TanStack Query/Redux 등 기각된 후보 전부 실제로 안 들어와 있음.

### 5. 오버엔지니어링

화면 5개(목록/등록/상세/자료상세/비용), 전역 상태관리 없음(라우트 파라미터 + 컴포넌트 로컬 상태),
커스텀 훅 2개(`useFetch`, `usePolling`)로 데이터 페칭 전부 처리 — 설계에서 그은 상한선 그대로 구현됨.
`useFetch`가 `mounted` 가드로 stale response race를 막는 처리는 "이번 슬라이스에 필요한 최소
견고성"으로 과설계로 보지 않음(리액트 `useEffect` fetch의 흔한 실수를 미리 막은 것, 코드량도 적음).

`usePolling`의 `clearInterval` cleanup을 코드로 직접 확인 — `useEffect` 반환 함수가 항상
`window.clearInterval(id)`를 호출하고, `enabled`가 `false`가 되면(즉 `READY`/`FAILED` 도달 시)
effect가 재실행되며 기존 interval을 정리한 뒤 재등록하지 않음. 언마운트 시에도 동일 cleanup 경로.
누수 없음 확인.

### 6. 문서 정합성

- `CLAUDE.md` §1 Non-goal 문구가 "1페이지 유지" 제약 안에서 한 줄 교체로 갱신, 톤도 "여전히 개발자
  도구 수준" 문구로 과확장을 스스로 경계하는 표현 — 적절.
- `docs/decisions.md`의 "정적 HTML→React 뒤집은 이유" 기록이 처음 결정의 근거·뒤집은 이유·타이밍이
  저렴했던 이유(REST API가 이미 계층 분리되어 있었음)까지 구조적으로 서술 — 면접 서사로도, 재현
  가능한 의사결정 기록으로도 방어 가능한 수준.
- `docs/backlog.md`에 `/api` 리네이밍+`BrowserRouter`, `GET /reports/cost` 미소비, 데이터
  페칭/상태관리 재검토 시점 3건이 실제로 기록되어 있음 확인.

### 7. 사소한 발견 (미약)

- **`ConfirmDialog.tsx`의 JSDoc이 존재하지 않는 파일(`ConfirmDialog.test.tsx`)을 가리킴** — 실제
  회귀 테스트는 `RepositoryListPage.test.tsx`에 있다(내용 자체는 맞고 실행도 됨, 주석의 파일 경로만
  틀림). 코드 동작에 영향 없음, 다음 슬라이스에서 주석만 고치면 됨.
- **`RepositoryDetailPage`가 `id`가 `NaN`인 잘못된 라우트에서도 `getRepository(NaN)` 등 3개 fetch를
  일단 발사**한 뒤 컴포넌트 하단에서 `Number.isNaN(id)` 체크로 에러 화면을 렌더한다(React Hook 규칙상
  훅을 조건부로 건너뛸 수 없어 불가피한 순서). LLM 호출도 아니고 PK 조회 GET 3건이라 비용/보안
  영향은 없음 — 잘못된 URL을 손으로 입력했을 때만 발생하는 낭비성 호출.
- **`docs/design/week6-minimal-ui.md`가 "대체된" 설계임에도 여전히 워킹트리에 남아 신규 파일로
  잡힘** — `week6-frontend-react.md` §머리말이 "이 문서를 대체한다"고 명시하고 있어 의도는 분명하나,
  커밋 시 두 설계 문서가 함께 들어가면 나중에 "어느 게 최신인지" 헷갈릴 여지가 있다. 커밋 메시지나
  파일 상단에 대체 관계가 이미 명시돼 있으므로 치명적이진 않음.

## 하드룰 체크리스트

- [x] `./gradlew test` 통과 (실측, 30개 스위트 전부 `failures=0 errors=0`) — Node 유무 두 상태 모두 그린.
- [x] 신규 LLM 호출 없음 — 프론트는 기존 인덱싱(Haiku)/생성(Sonnet) 트리거의 새 진입 경로일 뿐,
  코드상 새 LLM 클라이언트 호출 없음(전부 기존 REST 컨트롤러 재사용).
- [x] 원본 소스코드 DB 미저장 — 이번 슬라이스는 UI 레이어라 DB 스키마/저장 로직 변경 없음, 해당 없음.
- [x] 신규 의존성은 설계 승인 목록과 일치(런타임 3개, dev 8개, Java 0개) — 위 §4.
- [x] 파일 삭제(`static/{index.html,app.js,style.css}`) — git에 커밋된 적 없는 워킹트리 전용
  파일이었음을 `git log`로 확인(추적 이력 없음). 삭제 자체가 "기존 파일 삭제 전 승인" 룰의 대상이
  되는 커밋된 자산이 아니었고, 설계 문서에도 명시적으로 다뤄짐 — 문제 없음.
- [x] 하드코딩 키/토큰 없음 — grep 확인.

## 다음 단계

리뷰에서 커밋을 막을 심각/보통 결함은 없음(보통 1건은 코드 변경이 아니라 문서/런북 보강 권고). 사용자
승인 시 아래 순서 진행 가능:
1. `mustRunAfter` 범위 제약을 `build.gradle.kts` 주석 또는 런북에 "패키징은 `bootJar`/`build`로만,
   단독 `processResources`/`jar` 금지"로 한 줄 명시(선택, 비차단).
2. agent-a-coder에게 구현 "왜" 로그 작성 요청.
3. 로그 완료 후 `git status`/`./gradlew test` 재확인 → 커밋 → 사용자에게 푸시 승인 요청.
