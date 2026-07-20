# Week 5 리뷰 — 배포(Docker/VPS) + LOCAL 소스 보안 수정 (Phase 0 / Week 5)

> 담당: Agent B (agent-b-reviewer)
> 대상: `feat/week5-deployment` 브랜치, `docs/design/week5-deployment.md` §6 Resolved 확정 사항 기준
> 검증 상태: 사용자/CI 확인 **166/166 PASS**(전 LLM/임베딩 호출 mock). qa-tester가 동시에 테스트 스위트를 감사 중이라는 지시에 따라 본 리뷰는 `./gradlew test`를 재실행하지 않고 정적으로 코드·설정을 읽어 검증함(W3/W4 리뷰와 동일한 절차). 코드 수정은 하지 않았음(리뷰 전용 라운드).

## 결론 (요약)

- **심각(critical): 0건**
- **보통(moderate): 0건**
- **미약(minor): 3건** — (1) `LocalPathSource`가 `RequestValidation.requireWithinAllowedBaseDirectory`가 검증에 사용한 `toRealPath()` 결과가 아니라 원본(심볼릭 링크일 수 있는) `Path`를 그대로 들고 있어, 검증 시점과 `FileCollector`가 실제로 그 경로를 읽는 시점 사이에 이론상 TOCTOU 여지가 남음(단, 서버 파일시스템을 조작할 수 있는 로컬 공격자가 전제라 v0 단일 신뢰 사용자 모델 밖의 위협). (2) GHCR 패키지가 "private"임을 코드/워크플로우 자체는 보장하지 않고 GitHub의 기본 동작(비공개 리포에서 최초 publish 시 기본 private)에 의존 — 런북에 최초 publish 후 패키지 가시성을 직접 확인하라는 명시적 한 줄이 없음. (3) Dockerfile 런타임 스테이지에 `apt-get install curl`이 들어가 JRE-only 이미지의 최소화 취지를 부분적으로 완화함 — 단, 설계 §2.b가 이미 이 트레이드오프를 명시적으로 논의·채택한 사항이라 재론의 대상 아님.
- Hard Rule 체크: 신규 LLM 호출 0건(배포 산출물 + LOCAL 검증 수정뿐, §2.h 실제 검증은 사용자 본인이 직접 실행하는 것으로 설계에 명시). 신규 Gradle 의존성 없음(`git diff main -- build.gradle.kts`/`settings.gradle.kts` 둘 다 빈 diff 확인). 파일 삭제 없음. 하드코딩 시크릿 없음(전 신규/변경 인프라 파일 그렙 확인, 아래 §2 상술). 원본 소스코드 DB 신규 저장 경로 없음(이번 슬라이스는 인덱싱/생성 로직 자체를 건드리지 않음).
- **LOCAL 소스 보안 수정이 설계(§0)를 정확히 구현함** — `enabled=false`(prod 기본값)가 베이스 디렉토리 설정과 무관하게 즉시 403, 베이스 디렉토리 설정 시 `Path.toRealPath()` + `Path#startsWith`(문자열 prefix 아님, W2/W4 리뷰가 지적한 교훈 그대로 재사용)로 심볼릭 링크·`..` 우회 모두 차단, `@PostConstruct` fail-fast로 잘못된 베이스 디렉토리 설정이 "항상 조용히 거부"로 오작동하지 않도록 방어됨. 신규 테스트 5건(403/베이스밖 400/심볼릭링크 우회 400/베이스안 202/베이스설정+대상없음 400) 모두 실제 동작을 단언.
- **판정: PASS.** 커밋 진행 가능. 미약 3건 모두 즉시 조치 불필요, (1)·(2)는 backlog 후보로 남기는 것을 권고.

---

## 1. 파일별 walkthrough

### 1.1 §0 LOCAL 소스 보안 수정 — `service/LocalSourceProperties.java` (신규) — 정확함

`@ConfigurationProperties(prefix = "codelearn.local-source")`가 `enabled`(기본 `true`)와 `allowedBaseDirectory`(선택 문자열)를 바인딩. `@PostConstruct resolveAllowedBaseDirectory()`가 애플리케이션 기동 시 **1회만** `Path.of(allowedBaseDirectory).toRealPath()`를 호출해 심볼릭 링크까지 해석한 실제 경로를 `resolvedAllowedBaseDirectory`에 캐시 — 요청마다 다시 계산하지 않아 매 요청 파일시스템 접근이 추가되지 않음(성능상 이상 없음, 애초에 v0 저트래픽이라 유의미하진 않지만 설계가 정확히 구현됨). 베이스 디렉토리가 존재하지 않거나(`IOException`) 디렉토리가 아니면(`Files.isDirectory` 실패) **기동 자체를 `IllegalStateException`으로 실패**시켜 "설정 실수로 조용히 모든 LOCAL 요청이 영원히 거부"되는 상태를 방지 — 설계 §0.4가 요구한 fail-fast가 정확히 구현됨. `LocalSourcePropertiesTest`가 기본값/정상 해석/심볼릭 링크 해석/두 종류의 기동 실패를 각각 직접 호출로 실측(Spring 컨텍스트 없이 `@PostConstruct` 메서드를 public으로 노출해 순수 단위 테스트로 검증 — 기존 코드베이스의 "작고 hermetic한 단위 테스트" 선호와 일치).

### 1.2 `web/RequestValidation.java` — `requireLocalSourceEnabled`/`requireWithinAllowedBaseDirectory` (신규) — 정확함, 핵심 검증 포인트

- `requireLocalSourceEnabled`: `enabled=false`면 `LocalSourceDisabledException` throw — 단순하고 정확함. 컨트롤러에서 베이스 디렉토리 검사보다 **먼저** 호출되므로(§1.3) 두 방어가 설계가 명시한 대로 "AND가 아니라 독립적"(disabled면 베이스 디렉토리 설정과 무관하게 즉시 거부)으로 동작함이 코드 순서로 실제 보장됨.
- `requireWithinAllowedBaseDirectory`: 베이스 디렉토리 미설정(`allowedBase == null`)이면 즉시 반환(로컬 개발 기존 동작 무변경, 실측 확인). 설정돼 있으면 요청된 `directory.toRealPath()`를 호출해 심볼릭 링크·`..`를 실제 경로로 정규화한 뒤, **`Path#startsWith`**(컴포넌트 단위 비교)로 베이스와 비교 — 문자열 `String#startsWith`가 아니라는 점을 직접 코드로 확인함. 이는 설계가 요구한 것보다 한 단계 더 안전한 선택이다: 문자열 prefix였다면 `/allowed-base` vs `/allowed-base-evil` 같은 형제 디렉토리 우회가 가능했겠지만(고전적인 prefix-check 버그), `Path#startsWith`는 경로 컴포넌트 경계를 지켜 이런 우회가 구조적으로 불가능하다. 대상이 존재하지 않거나 읽을 수 없으면(`IOException`) "does not exist or is not readable"이라는 **동일한 메시지**로 400 처리 — 설계 §0.2가 요구한 "존재 여부를 굳이 구분해 알려주지 않음(정보 노출 최소화)" 그대로 구현됨(실제로 파일 존재 여부와 권한 거부 여부를 구분하지 않는 단일 catch 블록으로 실증).

### 1.3 `web/RepositoryController.java` — LOCAL 분기 반영, 순서 정확함

```java
RequestValidation.requireLocalSourceEnabled(localSourceProperties);
Path directory = Path.of(location);
RequestValidation.requireWithinAllowedBaseDirectory(directory, localSourceProperties);
source = new LocalPathSource(directory);
```

GIT 분기의 `requireAllowedGitUrl(location)` 호출과 대칭 구조(설계 §0.4 의도 그대로). `enabled` 검사가 `Path.of(location)` 파싱보다도 먼저 실행되므로, 비활성화된 인스턴스에서는 잘못된 형식의 경로 문자열이 들어와도 파싱 예외 이전에 항상 403으로 먼저 거부됨 — 순서가 안전한 방향으로 되어 있음. `LocalSourceProperties` 빈이 생성자 주입으로 추가된 것 외 다른 변경 없음.

### 1.4 `service/LocalSourceDisabledException.java` (신규) / `web/ApiExceptionHandler.java` — 정확함

예외가 `service` 패키지에 위치한 이유(`RequestValidation`이 `service`에 의존할 수 있지만 역방향은 아님)가 Javadoc에 명시되어 있고, 기존 `RepositoryNotFoundException` 등과 동일한 "예외-per-실패유형" 관례를 따름. `ApiExceptionHandler`에 `handleLocalSourceDisabled` 한 항목만 추가되어 403 매핑 — 메시지("LOCAL source is disabled on this instance; use sourceType=GIT instead")에 시크릿·서버 내부 경로 정보 없음.

### 1.5 `RepositoryControllerTest.java` — 신규 5건, 실제로 분기를 덮음

- `createWithLocalSourceTypeReturns403WhenLocalSourceIsDisabled` — `enabled=false` 스텁 → 403 + `verifyNoInteractions(indexingTriggerService)`로 인덱싱 서비스가 호출조차 안 됨을 실측(단순 상태코드 확인을 넘어 "부작용 없음"까지 검증).
- `createWithLocalSourceOutsideTheAllowedBaseDirectoryReturns400` — 베이스 밖 경로 → 400, 마찬가지로 `verifyNoInteractions`.
- `createWithLocalSourceViaSymlinkEscapingTheAllowedBaseDirectoryReturns400` — 베이스 디렉토리 **안**에 있는 심볼릭 링크가 베이스 **밖**을 가리키는 실제 심볼릭 링크를 만들어 검증 — W2 `FileCollectorTest`의 심볼릭 링크 테스트와 동일한 스타일로, "문자열 startsWith였다면 통과했을" 케이스를 정확히 재현해 실패시킴. 심볼릭 링크 미지원 OS/파일시스템에서는 `Assumptions.abort`로 우아하게 스킵 — CI 환경(Linux) 안정성 확보.
- `createWithLocalSourceWithinTheAllowedBaseDirectoryStillSucceeds` — 베이스 설정 상태에서도 정상 경로는 여전히 202로 통과함을 확인(단순 "다 막았다"가 아니라 "허용 케이스는 실제로 허용됨"까지 실측 — 화이트리스트 로직의 대칭성 검증).
- `createWithLocalSourceThatDoesNotExistWhenBaseDirectoryIsRestrictedReturns400` — `toRealPath()` 자체가 실패하는 경우(대상 미존재)의 400 처리.

`@BeforeEach defaultLocalSourceProperties()`가 `enabled=true`/베이스 없음으로 스텁해, 기존 `createWithLocalSourceTypeAndExplicitIdentifierUsesThatIdentifier`(기존 테스트, `/tmp/some-repo`를 그대로 통과시키던 테스트)가 **변경 없이 계속 통과**함을 실제로 확인함 — 설계 §0.5의 "회귀 없음" 주장이 코드로 검증됨.

### 1.6 `application.yml`/`application-prod.yml` — LOCAL 정책 반영 정확함

로컬 개발 프로파일(`application.yml`)은 `codelearn.local-source.enabled: true`, `allowed-base-directory` 미설정(현행 무제한 유지) — 주석으로 명시. `application-prod.yml`은 `enabled: false`만 설정하고 `allowed-base-directory`는 의도적으로 비워둠(주석: "(A) 단독으로 이 프로파일을 충분히 커버, 베이스 디렉토리 화이트리스트는 'LOCAL 활성 + 제한'이라는 중간 지대를 위한 것인데 prod는 그 중간 지대를 쓰지 않음") — 설계 §0.2/§6 결정 6번과 정확히 일치.

### 1.7 인프라 산출물 — 시크릿 그렙, 전부 이상 없음

`Dockerfile`/`docker-compose.prod.yml`/`application-prod.yml`/`.env.example`/`.github/workflows/docker-publish.yml`/`docs/deployment.md`/`.dockerignore` 전체에 대해 실키/토큰/비밀번호 패턴(`sk-ant-`, `AKIA`, 하드코딩된 `password:`/`api-key:` 리터럴, PEM 프라이빗 키 헤더 등)을 그렙 — **0건**. `.env.example`은 값 없는 키 목록뿐(`DB_PASSWORD=`, `ANTHROPIC_API_KEY=`, `VOYAGE_API_KEY=` 전부 빈 값). `Dockerfile`에 `ARG`/`ENV`로 어떤 키도 굽지 않음(그렙 확인 — `ARG`/`ENV` 지시자 자체가 파일에 없음) — 이미지 레이어에 시크릿이 남을 경로가 구조적으로 없음. 실제 값은 서버의 `.env`(`docker-compose.prod.yml`의 `env_file: .env`)로만 주입.

`git status`/`git check-ignore -v .env` 직접 확인: 로컬에 `.env` 파일이 실제로 존재하지만(개발자가 만든 것으로 보임) **`.gitignore:10`에 의해 정확히 무시**되고 있고 `git status`/`git diff --cached`에도 전혀 나타나지 않음 — 스테이징/커밋 위험 없음.

### 1.8 `Dockerfile` — 멀티스테이지, non-root, HEALTHCHECK — 이상 없음, 미약 1건

- 빌드 스테이지(`eclipse-temurin:21-jdk`)가 `./gradlew bootJar --no-daemon -x test`로 젤리를 빌드 — 테스트는 CI(`ci.yml`)가 이미 게이트하므로 이미지 빌드 단계에서 중복 실행하지 않는다는 설명이 합리적(오버엔지니어링 회피).
- 런타임 스테이지(`eclipse-temurin:21-jre`)가 JDK 없이 JRE만 포함 — 공격 표면 축소 의도대로.
- **미약**: `apt-get install curl`이 런타임 스테이지에 추가됨(HEALTHCHECK용) — JRE-only 이미지의 "런타임에 불필요한 도구 없음" 취지를 부분적으로 완화. 다만 설계 §2.b가 "베이스 이미지에 curl이 없으면... 구현 시점 결정"이라고 명시적으로 트레이드오프를 열어뒀고, 실제로 자바 순정 HTTP 헬스체크보다 `curl -f`가 훨씬 단순·명확하다는 판단이 합리적이라 재작업을 요구할 사안은 아님. 기록만 남김.
- non-root: `groupadd`/`useradd --system`으로 전용 계정 생성 후 `chown`+`USER codelearn` — `apt-get install`은 `USER` 지시자 이전(root 권한 필요한 단계)에 정확히 위치, 순서 이상 없음.
- `HEALTHCHECK`가 `/actuator/health`를 호출 — base/prod 양쪽 프로파일 모두 `show-details: never`이므로 헬스체크 자체가 내부 정보를 노출하지 않음.
- `-Xmx` 하드코딩 없음, JVM 컨테이너 인식에 위임 — 설계 §2.b와 일치, 이미지가 특정 VPS 사양을 가정하지 않음.

### 1.9 `docker-compose.prod.yml` — 컨테이너/네트워크 포스처 — 이상 없음

- `app` 서비스: `env_file: .env`로만 시크릿 주입, `SPRING_PROFILES_ACTIVE=prod`/`DB_HOST=db`/`DB_PORT=5432`만 인라인 값(둘 다 비밀 아님) — Hard Rule("API 키·토큰 코드/설정에 하드코딩 금지")과 무관한 위상 정보뿐.
- `db` 서비스: `pgvector/pgvector:pg16`(로컬 개발과 동일 이미지, 재사용성 확인), named volume(`codelearn_pgdata_prod`)로 영속화. **DB 포트를 호스트에 노출하는 `ports:` 항목이 없음** — 컴포즈 내부 DNS(`db`)로만 `app`이 접근 가능, 외부 인터넷에서 5432로 직접 접근 불가(직접 확인, 요구사항 정확히 충족).
- `app.depends_on.db.condition: service_healthy` — DB의 `pg_isready` 헬스체크가 통과한 뒤에야 `app`이 기동 시도 → Flyway 마이그레이션이 DB 미기동 상태에서 재시도 폭주하는 상황을 방지.
- 리버스 프록시(Caddy) 서비스는 전부 주석 처리 — 설계 §6 결정 2·4번("도메인 없음 → HTTPS 이번엔 배선 안 함, 스케치만 남김")과 정확히 일치. **반쯤 배선된 상태가 아니라 완전히 비활성 상태로 남아있음**을 직접 확인(주석 블록 안에 `caddy` 서비스 정의와 `caddy_data` 볼륨이 있고, 활성 `services:`/`volumes:` 블록에는 전혀 반영되지 않음) — "HTTPS 절반만 배선"이라는 우려에 해당하지 않음.
- `app.ports: - "8080:8080"`이 호스트의 모든 인터페이스에 바인딩 — 이것이 바로 설계 §6 결정 2번("IP+HTTP로 1차 배포")이 의미하는 그대로이며, 인증 없는 공개 노출(R9)의 실체가 정확히 이 라인. §1.11에서 상술.
- 로그 로테이션(`json-file`, `max-size: 10m`/`max-file: 3`)이 `app`/`db` 양쪽에 설정 — 무한정 로그 증가 방지, 중앙 로깅 인프라를 새로 만들지 않는다는 설계 §2.f와 일치.

### 1.10 `application-prod.yml` — 설정 일관성 — 이상 없음

- `spring.datasource.hikari.maximum-pool-size: 10`이 base(`application.yml`)의 `20`을 오버라이드 — 작은 VPS를 위한 보수적 하향, 다른 hikari 설정은 base에서 상속(merge 정상 동작, YAML 프로파일 오버라이드 원리상 문제 없음).
- `codelearn.indexing.async.*`(core=1/max=2/queue=10)가 base(2/3/10)보다 작게 재정의 — 일관됨, 스레드풀 고갈로 인한 `TaskRejectedException`(503) 경로는 기존 `ApiExceptionHandler` 매핑이 그대로 커버(이번 슬라이스에서 변경 없음, 재확인).
- `management.endpoints.web.exposure.include: health`만(base의 `health,info`에서 `info` 제거) — `env`/`heapdump`/`beans`/`metrics`/`mappings` 등은 base·prod 어디에도 없어 애초에 노출 안 됨(재확인). `show-details: never`를 prod에서 명시적으로 재선언(base와 동일값이지만, "이 프로파일이 실제로 공개 인터넷에 노출된다"는 이유로 명시 — 방어적 중복, 문제 아님).
- `logging.level.root/com.codelearn: INFO` — SQL/LLM 요청·응답 바디 로깅 없음(코드 변경 없음, 주석으로 "확인만, 변경 없음" 명시 — 실제로 이번 diff에 `SonnetGenerationClient`/`HaikuSummaryClient`/`VoyageEmbeddingRestClient` 등 로깅 관련 코드 변경이 전혀 없음을 `git diff main --stat`으로 재확인).
- `${...}` 플레이스홀더 깨짐 없음 — base가 이미 전부 `${ENV:default}` 패턴이고 prod는 필요한 항목만 오버라이드(리터럴 재선언 없음), 드리프트 없음.

### 1.11 인증 없는 공개 노출 (R9) — 정직하게 인지·수용됨, 별도 완화 없음(의도된 대로)

`docs/design/week5-deployment.md` §3 R9와 §0.3 기각 대안 항목이 "인증을 먼저 붙이는 안"을 Phase 1 스코프로 명시적으로 연기하고, v0의 accept된 위험으로 정확히 기록함. 이번 슬라이스가 닫는 것은 "인증되지 않은 임의 파일 읽기"(LOCAL 취약점, §0)뿐이고, "인증되지 않은 GIT 인덱싱/생성 유발 → 서버 소유자의 LLM 비용 소모" 위험은 여전히 남아 있음(그리고 이는 이 슬라이스의 스코프가 아님) — 설계·런북 양쪽에서 정직하게 그렇다고 밝히고 있음(design §3 R9, `docs/deployment.md`는 별도 rate limiting/인증 언급 없이 §6 운영 메모에도 추가하지 않음 — 이는 설계가 "필요하면 배포 직후 최소 방어를... backlog에 후보로 남긴다(이번 주엔 만들지 않음)"라고 이미 정리한 대로이므로 누락이 아니라 의도된 스코프 경계). **판정: 이번 주 스코프에서 추가 완화를 요구하지 않음** — v0 "신뢰된 단일 사용자, 낮은 트래픽" 전제와 CLAUDE.md Non-goals(레이트리밋/WAF 전부 v1)에 부합.

### 1.12 `.github/workflows/docker-publish.yml` — GHCR 배선 — 이상 없음

`docker/login-action`이 `secrets.GITHUB_TOKEN`(GitHub Actions가 워크플로우 실행마다 자동 발급하는 단기 토큰)만 사용 — PAT(개인 액세스 토큰)를 리포 시크릿으로 추가한 흔적 없음(그렙 확인, `secrets.` 참조가 `GITHUB_TOKEN` 한 곳뿐). `packages: write` 권한이 워크플로우 파일 자체에 명시돼 있고, 실제 동작을 위한 리포 설정("Workflow permissions" → "Read and write")은 사용자 몫으로 정확히 문서화됨(`docs/deployment.md` §0.3). 트리거가 `main` push/`v*` 태그로 제한되어 있어 기능 브랜치 push/PR에서는 GHCR 쓰기 권한이 필요한 이 워크플로우가 아예 실행되지 않음(불필요한 권한 노출 최소화). `ci.yml`은 변경 없음(그렙 확인)이라 테스트 워크플로우에 시크릿이 새로 추가되지도 않음.

**GHCR 패키지 가시성 확인**: `git remote -v`+`gh repo view`로 이 리포가 **비공개(private)**임을 직접 확인함 — GitHub 문서상 `GITHUB_TOKEN`으로 최초 publish된 패키지는 기본적으로 private로 생성되므로, 이 리포/워크플로우 조합에서 "public 패키지로 실수 노출"될 가능성은 낮다. 다만 이 보장은 GitHub의 기본 동작에 의존하며 워크플로우 파일 자체가 가시성을 명시적으로 강제하지는 않음(§3 미약 #2 참고).

### 1.13 `.dockerignore` — 빌드 컨텍스트 축소, 정확함

`build/`/`.git/`/`.github/`/`.idea/`/`docs/`/`*.md` 등 제외 — `Dockerfile`이 실제로 필요로 하는 `gradlew`/`build.gradle.kts`/`settings.gradle.kts`/`gradle/`/`src/`만 컨텍스트에 남음(직접 대조 확인, 누락된 필수 파일 없음). `docker-compose.yml`/`docker-compose.prod.yml`/`application-local.yml`/`.env`/`.env.example`을 명시적으로 제외해 "로컬 전용 설정이 이미지에 절대 들어가지 않는다"는 의도가 이중으로 보장됨(설계 문서가 요구한 것보다 한 단계 더 신중함 — `.env.example`은 비밀이 없는 파일이지만 그래도 배제해 실수 여지를 원천 차단).

### 1.14 `docs/deployment.md` — 런북 — 정확함, 순서·경고 적절

§2.h/§5의 "실제 검증은 반드시 이 순서로" 절차가 설계 문서 그대로 옮겨짐(로컬 최소 검증 → 비용 확인 → 배포 후 재확인 → 본인 레포 1~2회). §0 사전 확인 3단계에 `.env` 미스테이징 확인, GHCR 워크플로우 권한 설정이 명시됨. §7이 "사용자가 직접 해야 하는 것"을 설계 §4.2와 동일하게 반복해 Agent A/B가 대신 실행하지 않았음을 재확인시켜줌 — 실행 경계가 문서 어디에도 흐려지지 않음.

---

## 2. 항목별 하드룰/리뷰 관점 체크

| 관점 | 결과 |
|---|---|
| 하드코딩된 키/토큰 | 없음. 전 신규/변경 인프라 파일 그렙 확인(§1.7). `.env`는 로컬에 실재하나 gitignore로 정확히 차단됨(직접 `git check-ignore -v` 확인). |
| 로그/예외를 통한 시크릿·소스 유출 | 없음. `LocalSourceDisabledException`/`InvalidRequestException` 메시지에 시크릿·서버 내부 파일 시스템 구조 정보 없음(§1.2/§1.4). `application-prod.yml` 로깅 레벨이 LLM 요청/응답 바디를 노출하지 않음(§1.10, 코드 변경 없음 재확인). |
| 신규 LLM 호출 | 0건. §2.h의 "첫 실제 검증"은 사용자 본인이 직접 실행하는 런북 절차일 뿐, 이 코드/설정 슬라이스 자체에 새 호출 경로가 없음(그렙 확인 — `llm/` 패키지 diff 없음). |
| 원본 소스 DB 저장 | 없음. 이번 슬라이스는 인덱싱/생성 로직을 건드리지 않음(`indexing/`/`service/GenerationService.java` 등 diff 없음, `service/LocalSource*` 신규 파일 2개만 추가). |
| 입력 검증 / 남용 표면 | LOCAL 소스 2중 방어(§1.1~1.3) 정확히 구현·실측. GIT 쪽 기존 화이트리스트는 변경 없이 유지(diff 없음, 회귀 없음). |
| Actuator 노출 | prod에서 `health`만, `show-details: never` — 재확인(§1.10). |
| 컨테이너/네트워크 포스처 | non-root 실행, DB 포트 미공개, GHCR `GITHUB_TOKEN`(PAT 아님) — 전부 확인(§1.8/1.9/1.12). |
| 공개 무인증 노출(R9) | v0 명시적 accept, LOCAL 취약점만 이번에 닫힘, GIT 기반 비용 남용 위험은 설계·런북 양쪽에서 정직하게 인지·연기됨(§1.11). |
| 신규 의존성 | 없음(`git diff main -- build.gradle.kts settings.gradle.kts` 둘 다 빈 diff). |
| 파일 삭제 | 없음. |
| 오버엔지니어링 | 없음. 인증/레이트리밋/WAF/무중단배포/HTTPS(도메인 없음이라 연기, 절반 배선 아님) 전부 스코프 밖으로 정확히 유지(§1.9/§1.11에서 직접 확인). Caddy 서비스가 "일부 활성화"된 상태가 아니라 완전히 주석 처리된 스케치로만 존재. |
| Hard Rule — 커밋 전 테스트 그린 | 사용자/CI 확인 166/166(본 리뷰 지시에 따라 재실행하지 않음, qa-tester 병행 감사). |

---

## 3. 등급별 발견 사항 총정리

### 심각(critical) — 0건

없음.

### 보통(moderate) — 0건

없음.

### 미약(minor) — 3건

1. **`LocalPathSource`가 검증에 쓰인 `toRealPath()` 해석 결과가 아니라 원본 `Path`를 보관** — `requireWithinAllowedBaseDirectory`가 심볼릭 링크를 해석해 검증은 정확히 통과시키지만, 그 뒤 `LocalPathSource`에 저장되고 실제 파일 읽기(`FileCollector`)에 쓰이는 값은 원본(심볼릭 링크일 수 있는) 경로다. 검증 시점과 실제 읽기 시점(비동기 인덱싱이라 수 초~수십 초 뒤) 사이에 그 심볼릭 링크의 대상이 바뀌면 이론상 TOCTOU 우회가 가능하다. 다만 이 시나리오는 "서버 파일시스템에 심볼릭 링크를 조작할 수 있는 로컬 공격자"를 전제하는데, 이는 v0의 "단일 신뢰 사용자, 인증 없음이지만 서버 자체는 이미 신뢰된 소유자만 접근" 위협 모델 밖이다(그런 공격자는 이미 서버에 셸 접근이 있는 것과 마찬가지). **권고: 조치 불필요, backlog에 인지 사항으로만 기록 권장.**
2. **GHCR 패키지 가시성이 워크플로우 자체가 아니라 GitHub의 기본 동작(비공개 리포 → 최초 publish 시 기본 private)에 의존** — 이번 확인에서 리포가 실제로 private임을 확인했고(§1.12) 이는 안전한 상태이지만, 런북(`docs/deployment.md`)에 "최초 publish 후 GitHub 패키지 설정에서 가시성이 Private인지 직접 확인" 같은 한 줄이 없다. **권고: 조치 불필요(현재 상태는 안전), `docs/deployment.md` §0 또는 §2에 확인 한 줄 추가를 제안(선택 사항).**
3. **Dockerfile 런타임 스테이지의 `apt-get install curl`** — JRE-only 이미지의 "최소 공격 표면" 취지를 부분적으로 완화하지만, 설계 §2.b가 이미 이 트레이드오프를 열어두고 명시적으로 curl 쪽을 택한 것이므로 재작업 요구 사항 아님. **권고: 조치 불필요, 기록만.**

---

## 4. Agent A에게

리뷰 결과 **PASS**이며 커밋을 막는 항목이 없습니다.

- §0 LOCAL 소스 보안 수정은 설계(§0.2~§0.4) 그대로, 오히려 `Path#startsWith`를 사용해 설계가 요구한 것보다 한 단계 더 안전하게 구현되었습니다(§1.2).
- 인프라 산출물(Dockerfile/compose/prod 설정/CI 워크플로우/.env.example/.dockerignore/런북) 전체에 시크릿 리터럴이 없고, `.env` 미스테이징도 직접 확인했습니다.
- 미약 3건 모두 즉시 조치가 필요 없습니다. 원하시면 (1)·(2)를 `docs/backlog.md`에 한 줄씩 추가해주시면 좋겠지만 필수는 아닙니다.
- 이제 **구현 로그("why" 로그) 작성**으로 넘어가주세요 — 완료되면 다시 알려주시면 커밋을 진행하겠습니다.

**커밋은 로그 작성 완료 확인 후 진행합니다. 푸시는 사용자 승인 후에만 진행합니다.**
