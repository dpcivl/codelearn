# Week 5 설계 — 배포(Docker/VPS) + 도메인·HTTPS + 첫 실사용 검증 (Phase 0 / Week 5)

> 상태: **설계 초안 — 사용자 승인 대기** (코드/인프라 프로비저닝/실제 API 호출 없음)
> 담당: Agent A (agent-a-coder)
> 브랜치: `feat/week5-deployment`
> 관련 스펙: PROJECT_SPEC §0(왜), §2(비용 설계), §4(Week 5), §6(유출 방지), CLAUDE.md Hard Rules, WORKFLOW §3
> 선행 문서: `docs/design/week1~4-*.md`, `docs/backlog.md`(특히 `[W5 배포 전 필수]` LOCAL 경로 항목), `docker-compose.yml`(현재 로컬 개발 DB 전용)

이 문서는 **설계만** 담는다. Week 5는 두 종류의 작업이 섞여 있다: (a) Agent A가 지금 리포에서 만들 수 있는 코드/설정 산출물, (b) 사용자 본인의 인프라·계정·실제 API 키가 있어야만 실행 가능한 단계. §4에서 이 둘을 명시적으로 나눈다. 이번 주로 이 프로젝트 **최초의 실제(비-mock) LLM 호출**이 발생하므로, CLAUDE.md Hard Rule("LLM 호출을 새로 추가하기 전에 물어볼 것")은 적용 대상이 아니지만(신규 호출 지점이 아니라 기존 mock 호출 지점을 실제 키로 처음 실행하는 것) 실비용이 실제로 발생하는 첫 순간이라는 점에서 §2.h·§3에서 별도로 무겁게 다룬다.

---

## 0. 선결 보안 수정 — `sourceType=LOCAL` 경로 검증 (배포 전 필수, 유일한 코드 변경)

### 0.1 문제

`docs/backlog.md`의 `[W5 배포 전 필수]` 항목, `docs/reviews/week4-generation-async.md` §1.13(보통 #1) 그대로. `RepositoryController.create`는 `sourceType=GIT`일 때만 `RequestValidation.requireAllowedGitUrl(location)`(스킴 화이트리스트, `file://` 차단)을 거치고, `sourceType=LOCAL`일 때는 `Path.of(location)`으로 **아무 검증 없이** `LocalPathSource`를 생성한다(`RepositoryController.java:56-57`). `IndexingService`가 그 경로 아래 파일을 읽어(`FileCollector`) Haiku로 요약·Voyage로 임베딩하고 `learning_material`/`file_summary` 등으로 응답에 노출한다.

v0 "단일 신뢰 사용자, 인증 없음" 전제에서는 무해했다(로컬에서 자기 자신만 호출). **Week 5가 이 REST API를 도메인+HTTPS로 공개 VPS에 얹으면, 인증이 없는(Phase 1 이전) 상태 그대로 배포되므로 이는 "인증되지 않은 임의 파일 읽기 프리미티브"가 된다** — 예: `{"sourceType":"LOCAL","location":"/etc/passwd"}` 또는 `~/.ssh/`, `.env`, 서버에 있는 다른 사용자 프로젝트 등. GIT 경로만 `file://`를 막아 같은 위협에 비대칭 방어 중이라는 점도 W4 리뷰가 이미 지적했다.

### 0.2 채택 — 두 방어를 **함께** 건다 (둘 다 config로, 코드는 JDK만)

**(A) 배포 프로파일에서 기본 비활성화.** `codelearn.local-source.enabled`(boolean, 기본값 `true` — 로컬 개발 편의 유지) 프로퍼티 신설. 아래 §1에서 만들 `application-prod.yml`에서 `false`로 재정의 — **배포된 인스턴스는 LOCAL 소스를 아예 받지 않는다.** GIT(스킴 화이트리스트 이미 적용됨)만 남는다. 이것이 1차 방어선이자 사실상 충분조건 — v0 실사용 시나리오("본인 레포를 인덱싱")는 GitHub public 레포이므로 GIT으로 충분하고 LOCAL이 배포 환경에서 필요할 이유가 없다.

**(B) 켜져 있을 때를 위한 2차 방어 — 허용 베이스 디렉토리, symlink-aware.** `codelearn.local-source.allowed-base-directory`(선택, 문자열, 기본값 없음=제한 없음 — 로컬 개발 시 기존 동작 유지). 설정돼 있으면 요청된 `location`은 **반드시 그 디렉토리 하위**여야 한다. 검증은 문자열 `startsWith`가 아니라 **`Path.toRealPath()`로 심볼릭 링크까지 실제 경로로 해석한 뒤 비교**한다 — W2 `FileCollector`가 이미 겪은 교훈(`Files.isRegularFile()`처럼 심볼릭 링크를 따라가는 API를 그대로 쓰면 베이스 디렉토리 안에 있는 것처럼 보이는 심볼릭 링크가 실제로는 바깥을 가리켜 검증을 우회할 수 있다)을 재사용한다. `..` 트래버설도 `toRealPath()`가 정규화하므로 별도 처리가 필요 없다. 대상 경로가 존재하지 않거나 읽을 수 없으면(`IOException`) 400으로 거부(존재 여부를 굳이 구분해 알려주지 않음 — 정보 노출 최소화).

두 방어를 **AND**가 아니라 **각자 독립적**으로 적용한다: `enabled=false`면 베이스 디렉토리 설정과 무관하게 즉시 거부. `enabled=true`이고 베이스 디렉토리가 설정돼 있으면 그 안으로 제한. `enabled=true`이고 베이스 디렉토리 미설정이면 현행 동작(무제한) — 이것이 기본 로컬 개발 프로파일의 현재 상태이며 변경하지 않는다(로컬 개발 워크플로우 회귀 방지).

### 0.3 기각한 대안

- **인증을 먼저 붙인다** — Phase 1 스코프(CLAUDE.md Non-goals: "GitHub OAuth / 멀티유저"), 이번 한 주에 세로 슬라이스를 하나 더 얹는 것은 배포라는 이번 주 목표와 충돌(오버엔지니어링). 인증 없이 배포하는 v0 전제 자체는 유지하고, LOCAL 프리미티브만 배포 프로파일에서 끈다 — 공격 표면을 "임의 파일 읽기"에서 "공개 GitHub 레포만 인덱싱 가능"으로 줄이는 것만으로 이번 주 목표(§0.1)를 충분히 달성.
- **LOCAL을 코드에서 완전히 삭제** — 로컬 개발/디버깅(작은 샘플 레포 + Haiku, CLAUDE.md §5 관례)이 LOCAL 소스에 의존하므로 기각. 대신 배포 프로파일에서만 끈다.
- **문자열 prefix 비교만으로 베이스 디렉토리 검증** — W2가 이미 겪은 심볼릭 링크 우회를 그대로 재현하므로 기각, `toRealPath()` 채택.
- **베이스 디렉토리 미설정 시에도 기본 상한(예: 프로젝트 홈)을 강제** — 로컬 개발 편의를 해치고(개발자가 임의 위치의 샘플 레포를 늘 쓴다), 어차피 배포 프로파일은 (A)로 LOCAL 자체를 끄므로 이중 방어가 실질적 이득이 적음. "필요해지면 그때" 원칙 적용.

### 0.4 구현 스케치 (설계 수준, 코드는 §4 승인 후)

- `service/LocalSourceProperties`(신규, `@ConfigurationProperties(prefix = "codelearn.local-source")`) — `enabled`(기본 `true`), `allowedBaseDirectory`(`Optional<String>`, 기본 없음). 베이스 디렉토리가 설정된 경우 애플리케이션 기동 시 1회 `toRealPath()`로 해석해 캐시(존재하지 않거나 디렉토리가 아니면 **기동 자체를 실패**시켜 "항상 거부"로 조용히 오작동하는 설정 실수를 방지 — fail-fast, 비용 없음).
- `web/RequestValidation`에 신설:
  - `requireLocalSourceEnabled(LocalSourceProperties)` — `enabled=false`면 신규 `LocalSourceDisabledException`(403 매핑, `ApiExceptionHandler`에 항목 추가) throw. 기존 예외-per-실패유형 관례(`RepositoryNotFoundException` 등)와 동일한 패턴.
  - `requireWithinAllowedBaseDirectory(Path directory, LocalSourceProperties)` — 베이스 디렉토리 미설정이면 통과, 설정돼 있으면 `directory.toRealPath()`가 캐시된 베이스의 실제 경로로 시작하는지 검사, 아니면 `InvalidRequestException`(400).
- `RepositoryController.create`의 LOCAL 분기 맨 앞에서 위 두 검사를 호출(GIT 분기의 `requireAllowedGitUrl` 호출과 대칭 구조).
- `application.yml`(기본, 로컬 개발) — `codelearn.local-source.enabled: true`, `allowed-base-directory` 미설정(현행 동작 무변경).
- `application-prod.yml`(§1.d 신설) — `codelearn.local-source.enabled: false`.

### 0.5 테스트 영향 (짚어둠, 회귀 없음 확인용)

`RepositoryControllerTest.createWithLocalSourceTypeAndExplicitIdentifierUsesThatIdentifier`(현재 `/tmp/some-repo`를 검증 없이 통과시킴)는 `@WebMvcTest` 슬라이스에서 실제 `LocalSourceProperties` 빈이 기본값(`enabled=true`, 베이스 디렉토리 없음)으로 주입되므로 **변경 없이 계속 통과**한다(0.2의 "기본은 무제한"이 정확히 이 이유). 신규 테스트로 (i) `enabled=false`일 때 LOCAL 요청이 403인지, (ii) 베이스 디렉토리가 설정된 상태에서 그 바깥 경로가 400인지, (iii) 베이스 디렉토리 내부이지만 바깥을 가리키는 심볼릭 링크가 400인지(W2 `FileCollectorTest`의 심볼릭 링크 테스트와 동일한 스타일)를 추가한다.

---

## 1. Scope + Non-goals

### 1.1 이번 슬라이스가 다루는 것 (PROJECT_SPEC §4 Week 5)

- §0의 LOCAL 경로 보안 수정(유일한 애플리케이션 코드 변경).
- `Dockerfile` — 멀티스테이지 빌드, 배포 가능한 이미지.
- 배포용 `docker-compose`(app + DB + 리버스프록시), `application-prod.yml`(env 기반, 비밀 없음).
- 도메인 + HTTPS 리버스프록시 설정 스케치(Caddyfile 또는 nginx.conf).
- 로깅·헬스체크 설정.
- 이미지 전달(레지스트리) 방식 결정 + 필요 시 CI 워크플로우 스케치.
- **본인 레포로 첫 실제 end-to-end 검증 런북**(실제 Haiku/Voyage/Sonnet 호출) — 실행 자체는 사용자 인프라·키가 있어야 하므로 이 문서는 "무엇을, 어떤 순서로, 얼마나 조심스럽게" 검증할지의 계획만 제공.

### 1.2 Non-goals — 다른 주로 명시적 연기

| 항목 | 연기 대상 |
|---|---|
| 에러 재시도 프레임워크 | Week 6 |
| 최소 UI(생성 결과 확인용) | Week 6 |
| "요청당 $1 → $?" 비용 절감 리포트 정리 | Week 6 |
| GitHub OAuth·멀티유저·private 레포·인증 전반 | Phase 1(CLAUDE.md Non-goals) |
| 캐시 토큰 정확 회계, `LlmCostCalculator` 가격표 실시간화 | backlog(W4c 이관분, 비차단) |
| 무중단 배포·블루그린·오토스케일링 | v0 스코프 아님 — "실제로 배포되어 굴러갈 것"(PROJECT_SPEC §0)이 목표지 고가용성 플랫폼이 목표가 아님 |
| WAF/rate limiting/DDoS 방어 | v0은 "신뢰된 단일 사용자, 낮은 트래픽" 전제 유지, 필요해지면 backlog |

---

## 2. 핵심 결정 (선택 · 기각한 대안 · 이유)

### 2.a 배포 토폴로지 — ⚠️ 열린 결정 (인프라 계정 필요)

**두 안을 제시하고, 단순한 쪽을 권장한다.**

| | 안 1 — 단일 VPS + docker-compose | 안 2 — EC2 + RDS(관리형 Postgres) |
|---|---|---|
| 구성 | VPS 한 대에 `app` + `db`(pgvector 컨테이너) + `caddy/nginx` 컨테이너 3개를 docker-compose로 기동 | EC2 인스턴스에 앱 컨테이너만, DB는 RDS/Aurora 별도 관리형 인스턴스 |
| pgvector | `pgvector/pgvector:pg16` 이미지 그대로 사용 가능(이미 로컬 개발에서 검증됨) | **주의**: RDS Postgres는 `CREATE EXTENSION vector`를 지원하는 엔진 버전에서만 가능(Aurora PostgreSQL 15.4+/RDS PostgreSQL 15.4+ 등 최근 버전). 인스턴스 생성 시점에 지원 여부·리전을 반드시 재확인해야 함 — 지원 안 하면 이 안 자체가 무산 |
| 비용 | VPS 한 대(월 $5~20대) — 가장 저렴 | EC2 + RDS 별도 과금, RDS가 유휴 상태에도 시간당 과금(중지 못 하는 프로덕션 모드 기준) — v0 "면접 서사용 자기 사용" 규모에는 과함 |
| 운영 부담 | DB 백업/패치를 직접 관리(v0은 "가끔 재인덱싱하면 되는" 데이터라 완전 유실 시 재인덱싱으로 복구 가능 — 원본 소스는 어차피 미보존이라 잃을 게 요약·임베딩·자료뿐) | RDS가 자동 백업/패치 제공 — 운영 부담은 낮지만 이번 프로젝트 목표(PROJECT_SPEC §0, "상용 배포·운영 경험 채우기")상 오히려 관리형에 맡기면 얻는 경험이 줄어드는 역설이 있음 |
| PROJECT_SPEC §0 정합성 | "실제로 배포되어 굴러갈 것" 목표를 가장 적은 마찰로 달성 | 더 "엔터프라이즈"스럽지만 이번 스코프(1인 자기 사용)엔 과설계 |

**권장: 안 1(단일 VPS + docker-compose)**. 이유: (1) 이번 프로젝트 규모(1인 사용자, 면접 서사)에 맞는 최소 복잡도, (2) 기존 로컬 개발이 이미 `pgvector/pgvector:pg16` docker-compose로 검증돼 있어 "로컬과 같은 이미지를 그대로 프로덕션에 올린다"는 재사용성, (3) 비용이 예측 가능하고 낮음, (4) DB 하나 잃어도 원본 소스가 없으므로(§0.1 근본 설계 원칙) 최악의 경우도 재인덱싱으로 복구 가능 — RDS의 자동 백업이 막아주는 손실 시나리오 자체가 이 프로젝트에선 원래 가볍다.

**OPEN**: 실제 호스트(어느 VPS 제공자? 이미 계정이 있는지, 예산은?) — 사용자 확인 필요. EC2/RDS를 원하면 안 2로 전환 가능하나 pgvector 확장 지원 리전/엔진 버전을 사용자가 먼저 확인해야 함.

### 2.b Dockerfile

- **멀티스테이지**: 1단계 `gradle:8-jdk21`(또는 `eclipse-temurin:21-jdk` + Gradle wrapper, 후자가 이미지 재현성이 더 좋음 — `./gradlew build`를 컨테이너 안에서 그대로 실행) → `build/libs/*.jar` 산출. 2단계 `eclipse-temurin:21-jre`(JRE만, JDK 불필요 — 이미지 축소).
- **non-root 사용자**로 실행(`useradd`/`USER` 지시자) — 컨테이너 탈출 시 피해 최소화, 표준 관행.
- **JVM 컨테이너 인식**: Java 21은 기본으로 cgroup 메모리/CPU 제한을 인식하므로(`-XX:+UseContainerSupport`가 JDK 10+ 기본 활성) 별도 `-Xmx` 하드코딩 없이 `docker run --memory=...`/`docker-compose`의 `mem_limit`로 컨테이너 자체를 제한하는 쪽을 채택 — 이미지 안에 특정 서버 사양을 가정한 힙 크기를 박아넣지 않음(VPS 사양이 바뀌어도 이미지 재빌드 불필요).
- **레이어드 jar**(Spring Boot `bootBuildImage` 대신 `bootJar` + `docker build`를 채택 — 이유는 아래): `layertools`로 의존성 레이어와 애플리케이션 레이어를 분리해 코드만 바뀌었을 때 재빌드/재푸시 레이어를 최소화.
- **헬스체크**: Dockerfile의 `HEALTHCHECK` 지시자가 `/actuator/health`를 curl(또는 `wget`)로 호출 — 컨테이너 자체의 헬스 상태를 docker/compose가 인식하도록. 베이스 이미지에 curl이 없으면 Java 자체로 HTTP 체크하는 대안도 고려(이미지 크기 vs 의존성 트레이드오프, 구현 시점 결정).
- **비밀 없음**: `ARG`/`ENV`로 어떤 API 키도 굽지 않음 — 전부 컨테이너 기동 시 `docker run -e`/compose `env_file`로 주입(§2.d).
- **Spring Boot 공식 Buildpacks(`bootBuildImage`) vs 손으로 쓴 멀티스테이지 Dockerfile**: Buildpacks는 설정이 적고 레이어 최적화가 자동이지만, "직접 Dockerfile을 써서 배포 경험을 남긴다"는 이번 프로젝트의 면접 서사 목적(PROJECT_SPEC §0)에는 손으로 쓴 Dockerfile 쪽이 더 맞는다고 판단해 후자를 채택.

### 2.c DB in prod — ⚠️ 열린 결정 (§2.a와 연동)

안 1(VPS)을 따르면 자연히 **컨테이너화된 `pgvector/pgvector:pg16` + named volume**. Flyway는 기존과 동일하게 앱 기동 시 자동 마이그레이트(`spring.flyway.enabled: true`, 이미 설정됨 — 변경 없음). 백업은 v0에서는 가볍게: named volume을 주기적으로 `pg_dump`하는 cron 한 줄 정도를 런북에 남기되(§4), 자동화된 백업 인프라(WAL 아카이빙 등)는 이번 스코프에 넣지 않는다 — 위 §2.a 논거(원본 미보존 설계상 최악의 손실도 재인덱싱으로 복구 가능)와 동일한 이유로 v0에 걸맞지 않은 과설계.

**OPEN**: 안 2(RDS)로 갈 경우 이 항목 자체가 "관리형 DB 프로비저닝 + pgvector 확장 활성화"로 대체됨 — §2.a의 사용자 결정에 종속.

### 2.d 시크릿/설정 — 배포 프로파일

- **`ANTHROPIC_API_KEY`/`VOYAGE_API_KEY`/`DB_PASSWORD`는 절대 이미지·리포에 없음** — 서버의 `.env`(gitignore 대상, 서버에만 존재) 또는 docker-compose의 `environment`/`env_file`로 프로세스 환경변수 주입. 기존 `application.yml`이 이미 `${ANTHROPIC_API_KEY:}`/`${VOYAGE_API_KEY:}`/`${DB_PASSWORD:codelearn}` 형태(env 우선, 빈 값/기본값 폴백)라 **애플리케이션 설정 자체는 이미 이 패턴을 따르고 있음 — 변경 불필요**, prod에서는 그 env var들을 실제로 채우기만 하면 됨.
- **신규 `application-prod.yml`**(리포에 커밋, 비밀 리터럴 0개 — `application-local.yml`과 달리 이건 gitignore 대상이 아니라 "prod 환경에서만 다른 안전한 기본값"을 담는 파일):
  - `codelearn.local-source.enabled: false`(§0).
  - `management.endpoints.web.exposure.include: health`만(현재 `health,info`에서 `info` 제거 — 공개 인스턴스에 불필요한 정보 노출 표면을 하나라도 줄임). `show-details: never`는 이미 기본값이라 유지.
  - 로깅 레벨/포맷 조정(§2.f).
  - `SPRING_PROFILES_ACTIVE=prod` 환경변수로 활성화(기존 `local` 프로파일과 대칭 — `local`은 이미 있는 패턴 재사용, 신규 메커니즘 없음).
- **`.env.example`** 신설(리포에 커밋, 실제 값 없이 키 목록만) — 서버에서 `.env`로 복사해 채우는 템플릿. `DB_PASSWORD`/`ANTHROPIC_API_KEY`/`VOYAGE_API_KEY`/`DB_USER`/`DB_NAME` 등.
- **Actuator**: 이미 `health,info`만 노출(`application.yml`), `show-details: never` — 추가로 prod에서 `info`도 빼는 것 외엔 기존 설정이 이미 안전한 기본값. `/actuator/heapdump`/`/actuator/env` 등은 애초에 `exposure.include`에 없으므로 노출 안 됨(재확인만, 변경 없음).

### 2.e 도메인 + HTTPS — ⚠️ 열린 결정 (도메인 소유 여부 필요)

**Caddy 권장** (nginx+certbot 대비): Caddy는 `Caddyfile` 몇 줄로 자동 Let's Encrypt 발급·갱신을 처리한다(nginx는 nginx 설정 + certbot 별도 크론/타이머 + 갱신 훅 배선까지 직접 구성해야 함). 이번 프로젝트 규모(단일 도메인, 단일 백엔드)에서 nginx의 세밀한 제어력이 필요한 이유가 없어 Caddy의 단순함이 더 맞는다(오버엔지니어링 회피 원칙과 동일한 판단).

스케치:
```
your-domain.example {
    reverse_proxy app:8080
}
```
(compose 네트워크 안에서 `app` 서비스명으로 프록시, `docker-compose`의 서비스 간 DNS 사용 — 포트 8080은 앱 컨테이너 내부 포트만, 외부에는 프록시의 443/80만 노출.)

**OPEN**: 사용자가 보유한 도메인이 있는지, 어느 도메인인지, DNS를 그 프로바이더에서 이 서버 IP로 가리킬 수 있는지 확인 필요. 도메인이 없다면 이번 주는 IP+포트로만 1차 검증하고 도메인·HTTPS는 확보되는 대로 붙이는 것도 가능(§4에서 순서 옵션으로 남김).

### 2.f 로깅 · 헬스체크

- **로깅**: 표준출력(stdout)으로 유지(컨테이너 표준 관행, 로그 수집을 docker/시스템 로그 드라이버에 위임 — 별도 로깅 인프라를 이번에 새로 만들지 않음). docker의 로그 로테이션(`json-file` 드라이버의 `max-size`/`max-file` 옵션)을 compose에 설정해 무한정 쌓이는 것만 방지 — ELK/CloudWatch 같은 중앙 로깅은 v0 스코프 아님.
- **로그 레벨**: prod 프로파일에서 애플리케이션 패키지는 `INFO`, Spring/Hibernate SQL 로그는 기본(과다 로깅 방지, 특히 LLM 요청/응답 바디를 로그에 남기지 않도록 재확인 — 코드 유출 방지 원칙과 연결, 기존 클라이언트들이 이미 응답 바디 전체를 로깅하지 않음을 재확인만 하고 변경 없음).
- **헬스체크 이중화**: (1) Dockerfile `HEALTHCHECK`(컨테이너 자체 상태, §2.b) — liveness 성격. (2) Caddy/nginx가 `/actuator/health`를 프록시 상단에서 그대로 통과시켜 외부에서도 확인 가능하게 함(단, Actuator 자체가 인증 없이 공개되므로 `health`만 노출된 현재 설정을 유지하는 것이 중요 — §2.d와 동일 원칙). readiness는 별도로 만들지 않음(Spring Boot Actuator의 기본 `/actuator/health`가 DB 연결까지 포함한 UP/DOWN을 이미 반영하므로 liveness/readiness를 굳이 분리할 필요가 약함 — 단일 인스턴스·단일 사용자 규모에서 오버엔지니어링).

### 2.g 이미지 전달 / CI-CD

**권장: GHCR(GitHub Container Registry)로 이미지 빌드·푸시 → 서버에서 pull.** 이미 GitHub을 쓰고 있고(기존 CI가 GitHub Actions), private 리포지토리로 이미지를 둘 수 있어 추가 계정/서비스가 필요 없음. "서버에서 git pull + 직접 빌드"는 (1) 서버에 JDK/Gradle 빌드 환경을 올려야 해서 런타임 이미지보다 공격 표면·리소스 사용이 큼, (2) 빌드 실패가 서버에서 일어나면 디버깅이 더 불편함 — 로컬/CI에서 빌드해 검증된 이미지만 서버로 보내는 쪽이 "빌드는 CI, 서버는 실행만"이라는 명확한 책임 분리가 됨.

- 기존 `ci.yml`(테스트 전용)은 그대로 유지, **신규 워크플로우**(`.github/workflows/docker-publish.yml` 등, 예: `main` 브랜치 push 또는 태그 시 트리거)를 추가해 이미지 빌드 + GHCR 푸시. 이 워크플로우는 코드/CI 설정이므로 §4에서 "Agent A가 만들 수 있는 것"에 포함하되, **GHCR 인증(`GITHUB_TOKEN` 권한 부여, 리포 설정에서 패키지 쓰기 권한)은 사용자의 GitHub 리포 설정** 몇 클릭이 필요함(사용자 몫으로 명시).
- 서버 쪽은 `docker compose pull && docker compose up -d`(또는 `docker compose watchtower` 같은 자동 갱신 도구 — 이번 스코프엔 과함, 수동 pull로 충분) 한 줄로 갱신 — 배포 자동화(예: SSH로 원격 실행하는 CD 파이프라인)는 v0에서 수동 실행으로 시작하고 필요하면 backlog.

### 2.h 첫 실제 검증 계획 (중요 — 이번 주의 실질적 목표)

CLAUDE.md 비용 규율("개발·디버깅은 작은 샘플 레포 + Haiku로. 실제 레포·Sonnet은 마지막 검증에만")을 그대로 적용한 런북. **여기가 이 프로젝트 최초로 실제 돈이 나가는 순간**이므로 가장 조심스럽게 다룬다.

**순서 (반드시 이 순서, 단계마다 확인 후 다음으로):**

1. **로컬(비-배포 환경)에서 먼저** — 서버에 올리기 전에, 개발 머신에서 `application-local.yml`에 진짜 `ANTHROPIC_API_KEY`/`VOYAGE_API_KEY` 1개씩 채우고, **가장 작은 샘플 레포**(few files, 기존 테스트 픽스처 수준)를 GIT 또는 LOCAL 소스로 1회 인덱싱. 목표는 실제 API 계약이 우리 mock이 가정한 것과 일치하는지 확인:
   - 모델 id 문자열이 실존하는지(`claude-haiku-4-5-20251001`/`claude-sonnet-5`/`voyage-code-3`) — 특히 `claude-sonnet-5`는 각주로만 남겨둔 가정값이라 이번이 첫 실제 검증.
   - 요청 헤더(`x-api-key`, `anthropic-version`), 요청/응답 JSON 필드명이 우리 `HaikuSummaryClient`/`SonnetGenerationClient`/`VoyageEmbeddingRestClient`의 파싱 코드와 실제로 맞는지.
   - `cache_control` 필드가 우리가 보내는 shape(`{"type":"ephemeral"}`)으로 Anthropic이 실제로 인식하는지(캐시 생성/히트 토큰 필드가 응답에 실제로 나타나는지, 우리가 이미 무시하도록 만든 필드와 일치하는지).
   - Voyage `input_type`(`document`/`query`)·`output_dimension`(1024) 파라미터가 실제로 요청된 차원의 벡터를 돌려주는지(`code_chunk.embedding vector(1024)`와 불일치하면 즉시 insert 실패로 드러남 — 조용히 틀어질 수 없는 지점이라는 점을 확인만).
2. **`llm_call_log`에서 실비용 확인** — 1의 결과로 쌓인 로그 행의 `estimated_cost`(및 원본 `input_tokens`/`output_tokens`)를 조회해, 가정한 가격표(`application.yml`의 `llm.pricing.*`, 스냅샷이라고 이미 각주됨)가 Anthropic/Voyage 공식 가격표와 맞는지 재확인.
3. **서버 배포 후, 딱 한 번 더** — 배포된 인스턴스에서도 같은 작은 샘플 레포로 1회 인덱싱 + 생성 1회를 돌려 "로컬에서 되던 게 컨테이너/prod 프로파일에서도 되는지"만 확인(네트워크 아웃바운드 방화벽, `application-prod.yml` env 로딩 등 배포 환경 특유의 문제를 잡는 것이 목적 — LLM 계약 검증은 이미 1에서 끝났으므로 반복 안 함).
4. **본인 실제 레포 1개, Sonnet 포함 1~2회만** — 위 1~3이 전부 통과한 뒤에만, 실사용 목표(PROJECT_SPEC §4 "본인이 실사용자 1호") 그대로 자기 레포를 인덱싱 + 학습자료 생성 1~2건. 여기서도 큰 레포로 반복 실험하지 않는다(디버깅에 상위 모델 태우지 말 것, CLAUDE.md §5).

**Mock 가정과 실제가 다를 경우 조정 예상 지점(미리 인지)**:
- Anthropic 응답의 `content` 배열 shape(텍스트 블록 외 다른 타입이 섞여 오는 경우)가 파서 가정과 다를 수 있음.
- `usage` 필드의 정확한 키 이름(`input_tokens`/`output_tokens`/`cache_creation_input_tokens`/`cache_read_input_tokens`)이 문서와 실제 응답에서 미세하게 다를 가능성 — 이미 `@JsonIgnoreProperties(ignoreUnknown = true)`로 알 수 없는 필드는 무시하도록 방어돼 있어 크래시는 없지만, 값 자체를 못 읽으면 `estimated_cost`가 조용히 부정확해질 수 있음.
- Voyage 응답의 `data[].embedding` 배열 순서가 요청 배열 순서와 항상 일치하는지(비동기 배치 처리 시 순서가 보장되는 벤더도/아닌 벤더도 있음).
- Rate limit(429) 응답 처리 — 현재 클라이언트들에 재시도 로직이 없음(W6 스코프로 이미 연기됨) — 실호출에서 429가 나면 그 인덱싱/생성 요청은 그냥 실패하고 끝남(Week 6 전까지는 의도된 동작).

---

## 3. 위험 + 완화

| # | 위험 | 완화 |
|---|---|---|
| R1 | **실 API 계약이 mock과 다름**(모델 id, 필드명, `cache_control` shape) — W2~W4 전체가 mock으로 개발됨 | §2.h의 단계적 검증 런북(로컬 최소 검증 → 비용 확인 → 배포 후 재확인 → 본인 레포). 문제 발견 시 조정은 각 클라이언트의 파싱 계층에 국한(도메인/서비스 계층 무영향으로 설계돼 있음, W2~W4 설계 원칙 재확인). |
| R2 | **LOCAL 소스 무검증으로 인한 임의 파일 읽기**(§0.1) — 배포 시점 즉시 실현 가능한 취약점 | §0의 코드 수정(배포 프로파일 기본 비활성화 + 선택적 베이스 디렉토리 화이트리스트, symlink-aware) — Week 5의 유일한 필수 코드 변경. |
| R3 | **시크릿 유출**(이미지/리포에 키 커밋) | `application-prod.yml`은 비밀 리터럴 0개로 설계(§2.d), 실제 값은 서버의 `.env`(gitignore)로만. 커밋 전 `git status`/diff 확인 관례 유지(Agent B 리뷰 시 재확인 포인트). |
| R4 | **pgvector 확장 미지원**(안 2 EC2+RDS 선택 시) | §2.a에서 명시적으로 각주, 안 1(컨테이너화 pgvector) 채택 시 이 위험 자체가 사라짐 — 안 2를 원하면 프로비저닝 전에 리전/엔진 버전에서 vector 확장 지원을 먼저 확인하도록 런북에 명시(§4). |
| R5 | **첫 실제 Sonnet 호출에서 비용 폭증**(잘못된 `max_tokens`/무한 루프성 재시도 등) | 현재 `sonnet-max-tokens: 2000` 상한이 이미 설정에 존재(W4c), 재시도 로직 자체가 아직 없어(W6 스코프) "폭주 재시도"는 구조적으로 불가능 — 실패하면 그냥 실패. §2.h가 "1~2회만" 규율을 명시. |
| R6 | **커넥션 풀 고갈(실부하 하에서)** — 지금까지의 Hikari max=20/스레드풀 상한=3은 전부 "실측 없는 보수적 여유값"(W4 설계가 이미 인지) | v0은 단일 사용자·저트래픽이라 이번 주 실측으로 문제가 드러날 가능성은 낮음 — 드러나면 W6에서 조정(이번 주 스코프에 새 튜닝 로직을 만들지 않음). |
| R7 | **HTTPS/인증서 이슈**(도메인 DNS 전파 지연, Let's Encrypt rate limit 등) | Caddy의 자동 재시도/갱신에 위임(§2.e). 도메인이 아직 없거나 DNS가 안 붙으면 이번 주는 IP+HTTP로 1차 검증하고 도메인 확보 후 HTTPS를 붙이는 단계적 진행도 허용(§4). |
| R8 | **데이터 영속성/볼륨 손실**(named volume 삭제, 서버 재구축 등) | §2.c에서 명시: 원본 소스 미보존 설계상 최악의 손실도 "재인덱싱"으로 복구 가능 — 자동 백업 인프라를 이번 주에 새로 만들지 않는 결정의 근거. 가벼운 수동 `pg_dump` 절차만 런북에 남김. |
| R9 | **인증 없는 공개 노출**(v0 전제, Phase 1 이전) — LOCAL 취약점(§0)을 막아도 REST API 자체는 여전히 누구나 호출 가능 | v0 명시적 accept(CLAUDE.md/PROJECT_SPEC 전제) — 남는 공격 표면은 "공개 GitHub URL을 인덱싱시키고 Sonnet 호출을 유발"하는 비용 남용 정도. 심각도는 낮지만 0은 아님 — 인지만 하고 인증은 Phase 1로 명시 연기. 필요하면 배포 직후 최소 방어(예: 요청당 crude in-memory rate limit)를 backlog에 후보로 남김(이번 주엔 만들지 않음). |
| R10 | **`GIT_TERMINAL_PROMPT=0`/60s 클론 타임아웃(W4)이 실네트워크에서 재확인 안 됨** | 지금까지 hermetic(`file://`) 테스트로만 검증됨 — §2.h 1단계(실제 GitHub URL로 첫 인덱싱)가 이 경로를 처음으로 실네트워크에서 태움, 문제 있으면 이번 주에 함께 관찰. |

---

## 4. 구현/배포 체크리스트

### 4.1 Agent A가 지금 리포에서 만들 수 있는 것 (코드/설정, 실제 인프라·키 불필요)

- [ ] §0 LOCAL 소스 검증 수정: `LocalSourceProperties`, `RequestValidation.requireLocalSourceEnabled`/`requireWithinAllowedBaseDirectory`, `LocalSourceDisabledException` + `ApiExceptionHandler` 매핑, `RepositoryController` LOCAL 분기 반영 + 단위/웹슬라이스 테스트(§0.5).
- [ ] `Dockerfile`(멀티스테이지, non-root, `HEALTHCHECK`, JVM 컨테이너 인식 — §2.b).
- [ ] 배포용 `docker-compose.prod.yml`(app + db + caddy 3개 서비스, named volume, `env_file` 참조 — 기존 로컬 `docker-compose.yml`은 DB 전용으로 그대로 유지, prod용은 별도 파일로 분리해 로컬 개발 흐름과 섞이지 않게 함).
- [ ] `application-prod.yml`(§2.d — 비밀 리터럴 0개).
- [ ] `Caddyfile`(§2.e 스케치를 실제 파일로).
- [ ] `.env.example`(키 목록만, 값 없음).
- [ ] (선택, 승인 시) `.github/workflows/docker-publish.yml`(GHCR 빌드·푸시 — §2.g).
- [ ] 배포 런북 문서(`docs/deployment-runbook.md` 또는 이 설계 문서 §5 구현 로그에 흡수 — 서버 최초 세팅 절차, `.env` 채우기, `docker compose up`, DNS 설정 순서, §2.h 검증 절차를 사람이 따라 할 수 있는 순서로 정리).
- [ ] 위 전부에 대해 `./gradlew test` 그린 유지(§0 신규 테스트 포함, LLM 실호출 없음 — 여전히 mock).

### 4.2 사용자 본인의 인프라/자격증명이 필요한 것 (Agent A가 대신 실행 불가)

- [ ] 호스트 프로비저닝(§2.a OPEN 결정 — VPS 제공자 선택·계정·서버 생성, 또는 EC2+RDS).
- [ ] 도메인 확보/DNS를 서버 IP로 지정(§2.e OPEN 결정).
- [ ] 서버에 Docker/docker-compose 설치, 이 리포 pull 또는 이미지 pull.
- [ ] `.env` 파일을 서버에 직접 생성 + 실제 `ANTHROPIC_API_KEY`/`VOYAGE_API_KEY`/`DB_PASSWORD` 채우기(리포에 올리지 않음).
- [ ] GHCR을 쓰기로 하면 리포 설정에서 패키지 쓰기 권한 부여(§2.g).
- [ ] `docker compose up -d` 실행, 최초 기동 확인(Flyway 자동 마이그레이트 로그 확인).
- [ ] §2.h의 실제 검증 런북을 본인이 직접 실행(진짜 API 키·진짜 과금 발생 — Agent A는 실행하지 않음, 계획만 제공).
- [ ] `llm_call_log` 실비용을 보고 가격표(§2.f `llm.pricing.*`) 재확인.

---

## 5. 의존성 추가 예정

**예상: 신규 Gradle 의존성 없음.** 이번 주는 인프라/설정 작업이 대부분이고, §0의 LOCAL 경로 수정은 JDK 표준 라이브러리(`java.nio.file.Path.toRealPath()`)만 사용한다. Dockerfile/compose/Caddyfile은 애플리케이션 의존성이 아니라 별도 인프라 산출물이다. 이미지 빌드에 필요한 것은 전부 이미 존재하는 Gradle `bootJar` 태스크로 충분(Spring Boot 플러그인이 기본 제공).

무언가 추가로 필요해지면(예: Dockerfile `HEALTHCHECK`용 curl이 베이스 이미지에 없어 대체 수단이 필요한 경우) 구현 시점에 별도로 확인받는다.

---

## 6. 결정 — Resolved (사용자 승인 완료, 잠금)

아래 항목은 사용자 승인으로 **확정**되었다. 재론의 없음. (원래 §6은 "열린 항목" 초안이었으나, 사용자 결정 반영 후 W4 설계 문서(`week4-generation-async.md` §7)와 동일한 "Resolved" 형식으로 갱신한다.)

1. **호스트 토폴로지 = 안 1, 단일 VPS + docker-compose**(§2.a) 확정 — EC2+RDS(안 2)는 채택하지 않음. `app` + `db`(컨테이너화 pgvector) 2개 서비스(+ 후속으로 붙일 리버스 프록시, 항목 4 참조)를 한 호스트에서 docker-compose로 기동.
2. **도메인 = 없음 → IP+HTTP로 1차 배포, HTTPS는 도메인 확보 시까지 연기**(§2.e) 확정 — 이번 주는 앱 컨테이너의 HTTP 포트를 호스트에 직접 노출한다(TLS 종단 없음). 리버스 프록시(Caddy) 배선은 `docker-compose.prod.yml`에 주석 처리된 형태로만 남겨 도메인이 생기면 바로 활성화할 수 있게 한다 — 지금 TLS를 배선하지는 않는다.
3. **DB = 컨테이너화 pgvector(권장안)**(§2.c) 확정 — 1번 결정(안 1)에 종속. `pgvector/pgvector:pg16` 이미지 + named volume, Flyway 자동 마이그레이트(변경 없음).
4. **리버스 프록시 = Caddy**(§2.e) 확정 — 단, 2번 결정(도메인 없음)에 따라 이번 주엔 **활성화하지 않고** `docker-compose.prod.yml`에 주석 처리된 서비스 스케치로만 남긴다. 도메인이 생기면 사용자가 주석을 해제하고 `Caddyfile`을 추가해 활성화.
5. **이미지 전달 = GHCR(권장안)**(§2.g) 확정 — 신규 `.github/workflows/docker-publish.yml`로 `main` 브랜치 push/태그 시 이미지 빌드·GHCR 푸시(private). 기존 `ci.yml`(테스트)은 변경 없이 유지. 리포 패키지 쓰기 권한 부여는 사용자 몫(§4.2).
6. **LOCAL 소스 정책(§0.2)** — 기본안 그대로 확정: 배포 프로파일(`application-prod.yml`) `codelearn.local-source.enabled: false`, 로컬 개발 프로파일(`application.yml`)은 `enabled: true` + 베이스 디렉토리 미설정(현행 무제한 동작 유지). 로컬 개발 프로파일에 처음부터 베이스 디렉토리 제한을 추가로 거는 안은 채택하지 않음(개발 편의 우선, §0.3의 기각 사유 그대로).
7. **§2.h 실제 검증(실제 API 키·실비용 발생) 실행 시점/예산** — Agent A는 이번 라운드에서 실행하지 않는다(코드/설정 산출물만 준비, 실제 인프라 프로비저닝·`.env` 실값 채우기·`docker compose up`·실제 키 검증은 전부 사용자 본인이 §4.2/`docs/deployment.md` 런북을 따라 직접 수행). 시점·예산은 사용자가 런북을 보고 스스로 결정.

---

## 7. 구현 로그 (as-built)

> 상태: Agent B 리뷰 **PASS**(`docs/reviews/week5-deployment.md`, 심각 0 / 보통 0 / 미약 3, 코드 수정 불필요) 확인 후 작성. qa-tester 감사 완료(184/184 그린, 프로덕션 버그 0건). 아래는 "무엇을 왜 이렇게 만들었나"만 다룬다 — 코드 자체의 상세 walkthrough는 리뷰 문서 §1을 참조하고 여기서 반복하지 않는다.

### 7.1 무엇이 만들어졌나

**애플리케이션 코드 변경은 §0 LOCAL 소스 보안 수정 하나뿐**(설계가 처음부터 그렇게 스코프를 잡음, §4.1):
- `service/LocalSourceProperties`(신규) — `codelearn.local-source.enabled`/`allowed-base-directory` 바인딩, `@PostConstruct`에서 베이스 디렉토리를 `toRealPath()`로 1회 해석·캐시.
- `web/RequestValidation`에 `requireLocalSourceEnabled`/`requireWithinAllowedBaseDirectory` 추가.
- `service/LocalSourceDisabledException`(신규, 403) + `web/ApiExceptionHandler`에 매핑 1건 추가.
- `web/RepositoryController`의 LOCAL 분기 앞단에 위 두 검사를 배선(GIT 분기의 `requireAllowedGitUrl`과 대칭).
- `application.yml`(로컬 기본값 `enabled: true`, 베이스 디렉토리 미설정=무제한, 현행 유지) / `application-prod.yml`(`enabled: false`)에 플래그 반영.

**나머지는 전부 인프라 산출물**(신규 파일, 애플리케이션 로직 무관): `Dockerfile`(멀티스테이지, non-root, HEALTHCHECK), `.dockerignore`, `docker-compose.prod.yml`(app+db, Caddy는 주석 처리), `application-prod.yml`(Hikari/비동기 풀 축소, actuator `health`만), `.env.example`, `.github/workflows/docker-publish.yml`(GHCR 빌드·푸시), `docs/deployment.md`(런북).

### 7.2 설계 대비 실제 — 편차/보강과 그 이유

- **LOCAL 수정이 설계보다 한 단계 더 안전하게 나왔다.** 설계 §0.2는 "`toRealPath()`로 심볼릭 링크까지 해석 후 비교"까지만 명시했는데, 실제 비교 연산자로 `Path#startsWith`(경로 컴포넌트 단위 비교)를 썼다. 문자열 `String#startsWith`였다면 `/allowed-base` vs `/allowed-base-evil` 같은 형제 디렉토리 이름이 우연히 접두어로 겹치는 경우 우회가 가능했을 것 — `Path#startsWith`는 경로 세그먼트 경계를 지키므로 이 클래스의 버그가 구조적으로 불가능하다. 리뷰에서 별도로 확인·인정된 보강(review §1.2).
- **`toRealPath()` 심볼릭 링크 인식 + `@PostConstruct` fail-fast**는 설계 그대로 구현됨. 잘못된(존재하지 않거나 디렉토리가 아닌) `allowed-base-directory`를 설정하면 기동 자체가 `IllegalStateException`으로 실패한다 — "설정 실수가 조용히 항상-거부로 오작동"하는 실패 모드를 배포 전에 잡기 위한 설계 의도가 그대로 코드로 옮겨짐.
- **IP+HTTP만, Caddy는 완전 주석 처리**(설계 §6 결정 2·4번 그대로) — "절반만 배선된 HTTPS"가 아니라 활성 `services:`/`volumes:` 블록에는 전혀 반영되지 않는 순수 주석 스케치로 남겼다. 도메인이 생기면 주석 해제 + `Caddyfile` 추가로 활성화하는 것이 남은 절차(런북 §6에 명시).
- **Actuator를 prod에서 `health`만 노출**(base의 `health,info`에서 `info` 제거) — 설계 §2.d 그대로, 공개 인스턴스의 정보 노출 표면을 하나라도 줄이는 최소 조치.
- **Dockerfile이 런타임(JRE) 스테이지에 `curl`을 설치**한 것은 설계 §2.b가 "베이스 이미지에 curl이 없으면... 구현 시점 결정"이라 열어둔 트레이드오프를 curl 쪽으로 확정한 것 — JRE-only 이미지의 "불필요한 도구 없음" 취지를 부분적으로 완화하지만, `HEALTHCHECK` 지시자에서 `curl -f`가 자바 순정 HTTP 체크보다 훨씬 단순·명확해 채택. 리뷰가 이 트레이드오프를 재확인만 하고 재작업을 요구하지 않음(review §1.8, 미약 #3).

### 7.3 검증

- `./gradlew test` **184/184 그린**(리뷰 시점 166 → qa-tester 감사로 +18, 신규 프로덕션 버그 없음). LOCAL 수정 관련 신규 5건이 실제 분기를 덮는다: `enabled=false` → 403(+ `verifyNoInteractions`로 인덱싱 트리거 자체가 안 불림까지 확인), 베이스 디렉토리 밖 → 400, 베이스 안이지만 밖을 가리키는 심볼릭 링크 → 400(W2 `FileCollectorTest`와 동일 스타일, 심볼릭 링크 미지원 환경은 `Assumptions.abort`로 스킵), 베이스 안 정상 경로 → 202(허용 케이스도 실제로 허용됨을 확인), 대상 미존재 + 베이스 제한 → 400.
- 기존 `createWithLocalSourceTypeAndExplicitIdentifierUsesThatIdentifier`(`/tmp/some-repo`를 검증 없이 통과시키던 테스트)는 `@BeforeEach`가 기본값(`enabled=true`, 베이스 미설정)을 스텁하므로 **변경 없이 계속 통과** — 설계 §0.5가 예견한 "회귀 없음"이 실측으로 확인됨.
- 인프라 산출물(Dockerfile/compose/prod yml/`.env.example`/CI 워크플로우/런북)은 설정이라 단위 테스트 대상이 아님 — 리뷰가 시크릿 그렙(0건)과 `.gitignore`로 `.env`가 실제로 차단됨을 직접 확인(review §1.7). Docker 이미지 빌드 자체와 실제 서버 배포는 사용자의 몫(§4.2, `docs/deployment.md` §1~4).
- 이번 슬라이스에서 실제(비-mock) LLM 호출은 0건 — 신규 LLM 호출 지점도 추가되지 않음(review §2 표 확인).

### 7.4 리뷰 결과

**PASS**(`docs/reviews/week5-deployment.md`) — 심각 0 / 보통 0 / 미약 3, 코드 수정 불필요. 커밋 진행에 문제 없음.

### 7.5 알려진 후속(비차단)

리뷰의 미약 3건 + W4 항목 1건 해소를 `docs/backlog.md`에 정리했다(본 라운드에서 갱신):
1. `LocalPathSource`가 `toRealPath()` 해석 결과가 아니라 원본 경로를 보관 — 검증 시점과 비동기 파일 읽기 시점 사이 이론상 TOCTOU. 서버 파일시스템을 조작 가능한 로컬 공격자를 전제해 v0 위협 모델 밖.
2. GHCR 패키지 private 여부가 워크플로우 자체가 아니라 GitHub 기본 동작에 의존 — 현재 안전(리포가 private) 확인됐으나 런북에 확인 절차 한 줄 보강(§7.6 참고).
3. Dockerfile 런타임 스테이지의 `curl` 설치 — 이미 승인된 트레이드오프, 기록만.
4. **W4 `[W5 배포 전 필수] LOCAL 소스 경로 무검증`은 본 슬라이스로 RESOLVED** — §0에서 다룬 그대로.

### 7.6 환경/실행 각주

이번 슬라이스는 코드/설정 산출물만 준비했고, 실제 첫 번째 비-mock LLM 호출(이 프로젝트 최초의 실비용 발생 지점)과 서버 배포 자체는 여기 포함되지 않는다 — `docs/deployment.md` §5를 사용자가 직접 순서대로 실행해야 한다. 배포 토폴로지는 IP+HTTP(도메인 없음, Phase 1 이전이라 인증 없음), 단일 VPS + docker-compose(설계 §6 확정 사항 그대로), 인증/레이트리밋은 v0 스코프 밖으로 명시적으로 accept됨(design §3 R9).

### 7.7 첫 실제 검증 (§2.h 런북 실행 결과) — 2026-07-21

§2.h 런북(로컬 `bootRun` + 실제 Anthropic/Voyage 키 + `sindresorhus/slugify`)을 실행, 인덱싱→임베딩→계층요약→학습자료 생성 전 과정이 **실제 API로 end-to-end 성공**했다. 상세 조사·시도·원인·해결은 `docs/debugging/2026-07-21-first-real-validation.md`에 별도 기록(다섯 이슈: 네이티브 postgres 포트 선점, `.env` vs `application-local.yml` 로딩 경로 혼선 2건, Voyage 무료 티어 레이트리밋, Sonnet `temperature` 400).

실제 코드 변경은 그 중 하나뿐: **`SonnetGenerationClient.generate`가 더 이상 `temperature`를 요청 바디에 보내지 않는다** — `claude-sonnet-5`가 이 파라미터를 deprecated로 거부함을 실호출로 처음 확인(design §2.h가 "각주로만 남겨둔 가정값, 첫 실제 검증 대상"이라 미리 지목했던 지점이 정확히 여기서 드러남). Haiku(`claude-haiku-4-5-20251001`)는 `temperature`를 여전히 받아들이므로 `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`는 변경하지 않았다. 회귀 방지로 `SonnetGenerationClientTest`에 요청 바디가 `temperature`를 포함하지 않음을 고정하는 테스트를 추가.

나머지 네 이슈는 전부 로컬 환경/설정 문제(리포 코드 변경 없음) — 요지는 "`.env`는 prod docker-compose 배포 전용, 로컬 `bootRun`은 `application-local.yml`을 쓴다"는 원칙이 실제로 안 지켜져 두 건(Voyage 401, DB 인증 실패)이 발생했다는 것. `llm_call_log` 실측 비용(인덱싱+생성 1건 ≈ $0.072, 인덱싱 자체는 ≈ $0.02로 재사용됨)은 PROJECT_SPEC §0/§2의 비용 서사 근거로 디버깅 문서에 정리했다.
