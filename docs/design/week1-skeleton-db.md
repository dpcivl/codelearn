# Week 1 설계 — 뼈대 + DB (Phase 0 / Week 1)

> 상태: **승인됨 · 구현 완료** (아래 §6 결정 잠금 반영)
> 담당: Agent A (agent-a-coder)
> 관련 스펙: PROJECT_SPEC §3(데이터 모델), §4(Week 1), CLAUDE.md Hard Rules, WORKFLOW §1

이 문서는 **설계만** 담는다. 코드/도커/엔티티/CI 파일은 아직 만들지 않는다. 사용자가 이 문서를 승인하면 그때 구현으로 넘어간다.

---

## 1. 이번 주에 만드는 것 (Scope)

PROJECT_SPEC §4 Week 1 그대로:

- Spring Boot 3 + Java 21 + Gradle 프로젝트 스캐폴딩
- `docker-compose`로 PostgreSQL + pgvector 로컬 기동
- §3 데이터 모델 6개 테이블: JPA 엔티티 + DB 마이그레이션
  (`repository`, `source_file`, `file_summary`, `code_chunk`(pgvector 임베딩 컬럼 포함), `learning_material`, `llm_call_log`)
- 헬스체크 엔드포인트
- `./gradlew test`가 초록색으로 도는 최소 테스트 1~2개
- 최소 CI 세팅

### Non-goals (이번 주에 명시적으로 안 하는 것)

- **LLM 호출 코드/의존성 없음** — Claude API 연동은 W2+. W1에는 LLM SDK 의존성도 넣지 않는다.
- **인덱싱 파이프라인 없음** (파일 수집/파싱/청킹/요약) → W2.
- **임베딩 생성·유사도 검색·벡터 인덱스(ivfflat/hnsw) 없음** → W3. W1은 벡터 **컬럼만** 만들고 인덱스는 안 만든다.
- **학습자료 생성·@Async·프롬프트 캐싱** → W4.
- **인증/멀티유저/OAuth/화려한 UI** → Phase 1 (CLAUDE.md Non-goals).
- 엔티티에 **비즈니스 로직 없음** — W1은 순수 스키마 매핑 + 저장/조회 스모크만.

---

## 2. 핵심 결정 (선택 · 기각한 대안 · 이유)

### 2.1 마이그레이션 도구 → **Flyway** (채택)

| 후보 | 판정 | 이유 |
|---|---|---|
| **Flyway** | ✅ 채택 | Spring Boot 1급 지원(자동 실행). **순수 SQL** 마이그레이션이라 `CREATE EXTENSION vector`와 `vector(N)` 컬럼 DDL을 있는 그대로 쓸 수 있음. 버전 번호로 실행 순서 확정(확장 → 테이블 순서 보장). 학습·운영 단순. |
| Liquibase | ❌ 기각 | XML/YAML changeset 추상화가 pgvector 같은 확장 타입엔 오히려 방해. 결국 raw SQL로 빠져야 함 → Flyway의 SQL-first가 더 자연스러움. 스켈레톤 주엔 과함. |
| Hibernate `ddl-auto` | ❌ 기각 | 운영 안전성 없음(스키마 드리프트), 버전 이력 없음, **`CREATE EXTENSION`을 못 함**, 롤백/재현 불가. 검증 루프의 신뢰를 못 줌. `ddl-auto: validate`만 병행(엔티티↔스키마 불일치를 부팅 시 잡는 안전망)으로 사용. |

**결정:** Flyway로 스키마를 만들고, Hibernate는 `ddl-auto: validate`로 **검증만** 한다(생성은 안 함).

### 2.2 pgvector의 JPA 모델링

세 가지를 정해야 한다: (a) 확장 설치 방법, (b) 컬럼 타입, (c) 차원(dimension).

- **(a) 확장 설치** — Flyway `V1__enable_pgvector.sql`에서 `CREATE EXTENSION IF NOT EXISTS vector;` 를 **가장 먼저** 실행. 테이블 생성(V2)보다 낮은 버전이므로 `vector` 타입이 항상 먼저 존재. docker-compose와 Testcontainers **둘 다** `pgvector/pgvector` 이미지를 써서 확장 바이너리가 이미지에 포함되도록 함(§4 위험 참조).
- **(b) JPA 매핑** — **Hibernate 6.4+ `hibernate-vector` 모듈** 채택. 엔티티에서 `float[] embedding` 필드에 `@JdbcTypeCode(SqlTypes.VECTOR)` + `@Array(length = N)`(또는 `@Column(columnDefinition="vector(N)")`)로 매핑. 커스텀 `UserType`을 손으로 짤 필요가 없어짐.
  - 기각안: `com.pgvector:pgvector` Java 클라이언트 + 손수 짠 Hibernate `UserType`. 동작은 하지만 보일러플레이트가 많고 Hibernate 네이티브 지원이 생긴 지금은 불필요. (필요 시 대안으로 남겨둠.)
- **(c) 차원(dimension)** — 임베딩 모델은 **W3 결정 사항**이지만 컬럼 DDL은 지금 `vector(N)`으로 N을 박아야 한다.
  - **권장: N = 1024** (Anthropic이 권장하는 임베딩 파트너 **Voyage AI의 `voyage-code-3`** 기본 차원, 코드 특화). 대안 1536(OpenAI `text-embedding-3-small`)도 흔함.
  - **가정 명시:** W3에서 실제 모델 확정 시 N이 바뀔 수 있음. W1엔 실데이터가 없으므로 변경 비용이 거의 0(마이그레이션 한 줄 수정 또는 신규 V 추가). 차원은 Flyway **placeholder**(`${embedding_dim}`, 기본 1024)로 두어 config 한 곳에서 바꾸게 함.
  - ⚠️ **이 N 값은 사용자 승인이 필요한 열린 결정.**

### 2.3 패키지 레이아웃

베이스 패키지 `com.codelearn` 아래 (CLAUDE.md §5 파일 구조 준수):

```
com.codelearn
├─ web/         REST 컨트롤러 (W1: 헬스체크만; actuator 쓰면 거의 빔)
├─ service/     서비스 계층 (W1: 비어 있음/거의 없음)
├─ domain/      JPA 엔티티 6개
├─ repository/  Spring Data JPA 리포지토리 인터페이스
├─ llm/         Claude 연동 (W1: 빈 패키지 — W2+)
├─ indexing/    인덱싱 파이프라인 (W1: 빈 패키지 — W2+)
└─ config/      설정/빈 정의 (필요 시)
```

`llm/`, `indexing/`는 W1엔 사실상 비지만, 구조를 미리 고정해 이후 슬라이스가 자리를 못 찾는 일을 없앤다. **빈 패키지에 억지 클래스는 넣지 않는다**(오버엔지니어링 금지).

- 빌드 스크립트: **Gradle Kotlin DSL(`build.gradle.kts`)** 권장(현대 기본값). Groovy DSL도 무방 — 사소한 취향, 사용자 선호 있으면 따름.

### 2.4 설정·시크릿 전략

W1의 유일한 시크릿은 **로컬 DB 비밀번호**(docker-compose 개발용 고정값). LLM 키는 W1에 없음.

- 커밋: `src/main/resources/application.yml` — **시크릿 리터럴 0**. DB host/port/name 같은 로컬 기본값 + `${DB_PASSWORD:codelearn}` 형태의 **env 플레이스홀더**만. (플레이스홀더만 있는 파일은 안전하게 커밋 가능.)
- 로컬 오버라이드: `application-local.yml`(gitignore) 또는 `.env`로 실제 시크릿 주입. 운영은 순수 env 변수.
- 커밋용 예시: `application-local.yml.example`(빈 틀 + 주석).
- ⚠️ **WORKFLOW §1은 "`.gitignore`에 `application.yml`"이라 문자 그대로 적혀 있음.** 하지만 Spring Boot는 부팅에 base config가 필요하고, 시크릿 없는 base `application.yml`은 커밋해도 안전하다. 그래서 **base는 커밋(시크릿 0) + `application-local.yml`/`.env`만 gitignore** 로 살짝 조정하기를 제안. → **사용자 확인 필요.** (문자 그대로 `application.yml` 통째 gitignore를 원하면 `application.yml.example`을 커밋하고 복사해서 쓰는 방식으로 감.)

### 2.5 W1 테스트 방식 → **Testcontainers (pgvector 이미지)** (채택)

| 후보 | 판정 | 이유 |
|---|---|---|
| **Testcontainers + `pgvector/pgvector:pg16`** | ✅ 채택 | 우리 스키마가 **pgvector 확장·`vector` 타입·`CREATE EXTENSION`**을 실제로 요구. 진짜 Postgres에서만 Flyway 마이그레이션이 그대로 검증됨. |
| H2 (인메모리) | ❌ 기각 | **pgvector 없음**, `CREATE EXTENSION`·`vector(N)`·Postgres 전용 SQL 미지원 → 우리 마이그레이션이 아예 안 돎. 스키마를 못 믿음. |

- **"작은 샘플 + 저렴" 규율은 LLM 토큰 이야기**지 DB가 아님. Testcontainers는 LLM 호출 0, 컨테이너는 무료 → 비용 규율과 충돌 없음.
- **최소 테스트가 단언하는 것(1~2개):**
  1. Spring context 로드 성공 + Flyway 마이그레이션이 실 Postgres에 전부 적용됨(부팅 자체가 마이그레이션+`ddl-auto: validate` 검증).
  2. 헬스체크 엔드포인트가 200/`UP` 반환(MockMvc 또는 `@SpringBootTest`).
  3. (얇은 스모크) `code_chunk`를 임베딩 `float[]` 채워 저장→조회 → **pgvector 컬럼 왕복이 실제로 동작**함을 증명.
- 공통 컨테이너는 `@ServiceConnection`(Spring Boot 3.1+ Testcontainers 지원)으로 자동 배선.

### 2.6 CI → GitHub Actions 최소 파이프라인

- 워크플로 1개 `ci.yml`, `push`/`pull_request` 트리거.
- 단계: checkout → `setup-java@v4`(temurin 21) → Gradle 캐시 → `./gradlew test`.
- **Docker 필요함** — 테스트가 Testcontainers를 쓰므로. **GitHub-hosted `ubuntu-latest` 러너엔 Docker가 기본 포함**돼 추가 설정 없이 pgvector 컨테이너가 뜬다.
- ⚠️ 셀프호스티드/다른 CI로 옮기면 Docker 데몬을 별도 보장해야 함(§4 위험).

### 2.7 크로스플랫폼 (Windows + macOS)

- `.gitattributes`: `* text=auto eol=lf` (+ `*.bat text eol=crlf`, `gradlew text eol=lf` 정도). 줄바꿈 정규화 필수(WORKFLOW §1).
- `.gitignore`: `application-local.yml`, `.env`, `build/`, `.gradle/`, `bin/`, `out/`, `.idea/`, `*.iml`, `.vscode/`, `.DS_Store`, `*.log`.
- **`git init` 시점:** 지금(설계 단계)은 안 함. **W1 구현 스텝의 맨 첫 동작**으로 `git init` → 곧바로 `.gitattributes`/`.gitignore`를 **첫 커밋**으로 넣어 커밋 1번부터 eol 정규화가 걸리게 함. (커밋은 Agent B 담당이지만 리포 초기화·정규화 파일은 코드보다 먼저 있어야 함 → 이 순서를 구현 체크리스트에 명시.)

---

## 3. 데이터 모델 상세 (6개 테이블)

공통: PK는 `BIGINT GENERATED BY DEFAULT AS IDENTITY`, 시각은 `timestamptz`, 모든 `@ManyToOne`은 **`FetchType.LAZY`**(EAGER 기본값 → N+1 방지, §4 위험).

### 3.1 `repository`
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| identifier | varchar NOT NULL **UNIQUE** | 레포 식별자(예: `owner/repo` 또는 URL) |
| status | varchar NOT NULL | enum, 아래 참조 |
| last_indexed_at | timestamptz NULL | |
| created_at / updated_at | timestamptz NOT NULL | |

- **`status` enum: `PENDING` / `INDEXING` / `READY` / `FAILED`.** JPA `@Enumerated(EnumType.STRING)`로 **문자열 저장**, DB엔 `varchar` + `CHECK` 제약. Postgres 네이티브 `ENUM` 타입은 **기각**(값 추가 시 마이그레이션 고통, JPA 매핑 번거로움).
- 인덱스: `identifier` UNIQUE.

### 3.2 `source_file`
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| repository_id | bigint FK→repository NOT NULL | ON DELETE CASCADE |
| path | varchar NOT NULL | 레포 기준 상대경로 |
| content_hash | varchar(64) NOT NULL | sha-256 hex, **증분 처리 키** |
| language | varchar NULL | |
| created_at / updated_at | timestamptz NOT NULL | |

- 🚩 **Hard Rule 준수: 원본 소스 컬럼 없음.** `source_file`은 **경로·해시·언어만** 저장. 스키마 구조로(by construction) 원본이 안 들어가게 못박음.
- 인덱스: UNIQUE `(repository_id, path)`; `content_hash`에 인덱스(증분 조회용).

### 3.3 `file_summary`
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| source_file_id | bigint FK→source_file NOT NULL | ON DELETE CASCADE |
| summary_text | text NOT NULL | 요약(원본 아님) |
| token_count | int NULL | |
| model | varchar NULL | 생성 모델(예: claude-haiku) |
| created_at | timestamptz NOT NULL | |

- 인덱스: `source_file_id`.

### 3.4 `code_chunk`  (pgvector)
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| source_file_id | bigint FK→source_file NOT NULL | ON DELETE CASCADE |
| content | text NOT NULL | 청크 텍스트(RAG 최소 단위) |
| embedding | **vector(N)** NULL | W1엔 NULL 허용, W3에서 채움 |
| symbol_name | varchar NULL | 함수/클래스명 |
| start_line / end_line | int NULL | 라인 범위 |
| created_at | timestamptz NOT NULL | |

- 🚩 **원본 미보존 규칙과의 긴장점(명시적으로 짚음):** SPEC §3은 `code_chunk`에 "청크 텍스트"를 저장한다고 못박음. 청크는 소스의 *조각*이라 "원본 미보존"과 표면상 충돌한다. 해석: **금지 대상은 "레포 전체/파일 통째 원본 보존"**이고, 청크는 **RAG에 필요한 최소 단위**로 의도적으로 보관(생성 시 LLM에 넣을 실제 텍스트가 필요). `source_file`엔 소스 0, `code_chunk`엔 최소 조각만 — 이 경계를 문서로 고정. 청크 크기/경계 정책은 W2·W3 결정이고 W1은 컬럼만 만든다.
- 임베딩 차원 N = §2.2 결정값(권장 1024).
- **벡터 인덱스(ivfflat/hnsw)는 W3로 연기 — 여기선 만들지 않음.** 이유: ivfflat은 데이터로 학습(training)이 필요해 빈 테이블에서 만들 이유 없음(hnsw는 아님). 인덱스 타입 선택 자체가 W3 RAG 튜닝 사안. W1은 `source_file_id` btree 인덱스만.

### 3.5 `learning_material`
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| repository_id | bigint FK→repository NOT NULL | ON DELETE CASCADE |
| section | varchar NULL | 섹션/주제 |
| material_type | varchar NULL | 유형 |
| content | text NOT NULL | 생성 본문 |
| source_chunk_ids | **bigint[]** (또는 jsonb) | 생성에 쓴 청크 ID들(출처 추적용) |
| model | varchar NULL | 생성 모델 |
| created_at | timestamptz NOT NULL | |

- `source_chunk_ids`는 **Postgres 배열(bigint[])** 로 단순 저장(출처는 정보성). 조인 테이블은 참조무결성이 필요할 때만 — W1엔 과함(기각). Hibernate `@Array`/`@JdbcTypeCode(SqlTypes.ARRAY)`로 매핑.
- 인덱스: `repository_id`.

### 3.6 `llm_call_log`
| 컬럼 | 타입 | 비고 |
|---|---|---|
| id | bigint PK | |
| repository_id | bigint FK→repository NULL | 레포와 무관한 호출도 있으므로 NULL 허용 |
| model | varchar NOT NULL | |
| input_tokens / output_tokens | int NULL | |
| estimated_cost | numeric(10,6) NULL | USD 추정 |
| purpose | varchar NULL | FILE_SUMMARY / GENERATION / EMBEDDING 등 |
| created_at | timestamptz NOT NULL | |

- 인덱스: `(repository_id, created_at)`. **W1엔 이 테이블에 쓰는 코드 없음** — 스키마만(비용 로깅은 W4).

### 마이그레이션 파일 구성 (`src/main/resources/db/migration`)
- `V1__enable_pgvector.sql` — `CREATE EXTENSION IF NOT EXISTS vector;`
- `V2__create_core_tables.sql` — 6개 테이블 + FK + 인덱스 + CHECK 제약. (벡터/HNSW 인덱스는 없음.)

---

## 4. 위험 + 완화 (적극 탐색)

| # | 위험 | 완화 |
|---|---|---|
| R1 | **pgvector 확장이 Docker 이미지/테스트 DB에 없음** → `CREATE EXTENSION vector` 실패 | docker-compose·Testcontainers **둘 다 `pgvector/pgvector:pg16` 이미지**로 통일(확장 바이너리 포함). 순정 `postgres` 이미지 금지. |
| R2 | **임베딩 차원을 지금 박고 W3에서 바뀜** | W1엔 실데이터 0 → 변경 비용 ≈ 0. 차원을 Flyway placeholder(`${embedding_dim}`)로 한 곳에서 관리. 바뀌면 컬럼 재정의 마이그레이션 1개면 됨. **N은 사용자 승인 결정.** |
| R3 | **Flyway·확장 설치 순서** — `vector` 타입이 없는데 컬럼이 참조 | 확장을 `V1`(최저 버전)에, 테이블을 `V2`에. Flyway는 버전 오름차순 실행 → 타입이 항상 먼저 존재. |
| R4 | **커넥션풀 기본값** — Hikari 기본 max 10. W4의 `@Async` 인덱싱 + 웹이 동시에 풀을 고갈시킬 수 있음 | W1은 기본 10으로 충분(부하 없음). 값은 config로 노출해두고 **W4에서 재검토**(여기선 안 건드림 — 오버엔지니어링 금지). |
| R5 | **Testcontainers가 CI에서 Docker 필요** | GitHub-hosted `ubuntu-latest`엔 Docker 기본 포함 → 무설정 동작. 셀프호스티드로 옮길 때만 Docker 데몬 보장 필요(문서에 기록). |
| R6 | **FK/fetch 전략 → N+1** | 모든 `@ManyToOne` **LAZY** 고정. W1엔 조회 로직이 거의 없어 실질 위험 낮지만 기본을 안전하게 못박음. |
| R7 | **원본 소스가 DB로 새어듦** | 구조로 방지: `source_file`에 소스 컬럼 없음(경로·해시·언어만), `code_chunk`만 최소 조각 보유. 코드가 아니라 **스키마**가 규칙을 강제. |
| R8 | **`ddl-auto`가 스키마를 멋대로 생성/변경** | `ddl-auto: validate`로 고정 — 생성은 Flyway만, Hibernate는 엔티티↔스키마 불일치 검출만. |

---

## 5. 다음(구현) 스텝 산출물 체크리스트

구현 스텝(별도 승인 후)에서 만들 것:

- [ ] `git init` → 첫 커밋으로 `.gitattributes`(`* text=auto eol=lf`) + `.gitignore`
- [ ] Gradle 프로젝트(`build.gradle.kts`, `settings.gradle.kts`, `gradlew`), Java 21 toolchain, Spring Boot 3.x
- [ ] `docker-compose.yml` — `pgvector/pgvector:pg16` 서비스(로컬 DB)
- [ ] `application.yml`(시크릿 0) + `application-local.yml.example`
- [ ] Flyway `V1__enable_pgvector.sql`, `V2__create_core_tables.sql`
- [ ] `domain/` 엔티티 6개 + `repository/` JPA 인터페이스
- [ ] 헬스체크 엔드포인트(Actuator `/actuator/health` 또는 최소 컨트롤러)
- [ ] 최소 테스트: context 로드 + 헬스 200 + `code_chunk` 임베딩 왕복(Testcontainers)
- [ ] `.github/workflows/ci.yml` — `./gradlew test`
- [ ] `./gradlew test` 초록 확인

### 의존성 — 추가 예정 목록 (Hard Rule: 추가 전 사용자 승인 필요)

**W1에 새 LLM 호출 없음. LLM/Claude SDK 의존성도 안 넣음.** 아래가 추가할 의존성 전부:

- `org.springframework.boot:spring-boot-starter-web`
- `org.springframework.boot:spring-boot-starter-data-jpa`
- `org.springframework.boot:spring-boot-starter-actuator`  ← 헬스체크용(대안: 직접 컨트롤러 → actuator 미추가)
- `org.springframework.boot:spring-boot-starter-validation` *(선택 — W1엔 입력 검증 거의 없어 뺄 수 있음)*
- `org.flywaydb:flyway-core`
- `org.flywaydb:flyway-database-postgresql`  ← Flyway 10+는 Postgres 지원이 별도 모듈
- `org.postgresql:postgresql` (runtime 드라이버)
- `org.hibernate.orm:hibernate-vector`  ← **pgvector 네이티브 매핑(신규, 승인 요망)**
- (테스트) `org.springframework.boot:spring-boot-starter-test`
- (테스트) `org.springframework.boot:spring-boot-testcontainers`
- (테스트) `org.testcontainers:junit-jupiter`, `org.testcontainers:postgresql` (+ `testcontainers-bom`)

**안 넣는 것(명시):** Lombok(선택 — W1은 최소 의존성 위해 **미추가** 권장, 필요 시 승인), Claude/Anthropic SDK(W2+), 임베딩 클라이언트(W3+), `com.pgvector:pgvector`(hibernate-vector로 대체하므로 불필요).

---

## 6. 결정 — Resolved (사용자 승인 완료, 잠금)

아래 항목은 사용자 승인으로 **확정**되었으며 구현에 그대로 반영됨. 재론의 없음.

1. **의존성 목록(§5) 전체 승인** — `hibernate-vector`, `actuator`, Testcontainers 3종 포함 승인. LLM/Claude SDK는 W1에 넣지 않음(W2+). (구현 시 `hibernate-vector`는 Spring Boot BOM이 버전 관리를 안 해 Hibernate ORM `6.5.3.Final`로 명시 고정.)
2. **마이그레이션 도구 = Flyway (순수 SQL)** 확정. Hibernate `ddl-auto: validate`만 병행.
3. **테스트 DB = Testcontainers `pgvector/pgvector:pg16`** 확정 (H2 아님). 최소 테스트가 context 로드 + `/health` 200 + `code_chunk` 임베딩 `float[]` 왕복을 실 Postgres에서 검증.
4. **임베딩 차원 N = 1024** 확정 (Voyage `voyage-code-3` 방향, 코드 특화). W1엔 컬럼만 nullable로 두고 임베딩 생성은 W3. `vector(N)`은 Flyway placeholder `${embedding_dim}`(기본 1024) 한 곳에서 관리. 벡터 인덱스(ivfflat/hnsw)는 W3로 연기.
5. **설정 전략 = base `application.yml` 커밋(시크릿 0) + `application-local.yml` gitignore + env 오버라이드** 확정. `application-local.yml.example` 제공.
6. **Gradle Kotlin DSL(`build.gradle.kts`)** 채택, **Lombok 미추가** 확정.
7. **크로스플랫폼** — `git init` 수행, `.gitattributes`(`* text=auto eol=lf`, `*.bat` CRLF 유지), `.gitignore`(`build/`·`.gradle/`·IDE·`application-local.yml`) 추가.
8. **CI** — GitHub Actions 워크플로 1개(`.github/workflows/ci.yml`), push/PR에서 `./gradlew build`. GitHub-hosted ubuntu 러너는 Docker 기본 포함이라 Testcontainers 동작.

---

## 7. 구현 로그 (as-built)

> 작성 시점: Agent B 리뷰 PASS(0 critical / 3 moderate / 5 minor / hard-rule 위반 0) 후, WORKFLOW §2 사이클에 따라 커밋 전 단계. §1–§6(설계 근거)은 수정하지 않고 참조만 함.

### 7.1 무엇이 만들어졌나 (as-built)

§5 체크리스트 전 항목이 그대로 구현·완료됨(설계 대비 편차 없음, 편차가 있는 항목은 7.2에서 별도로 짚음):

- `git init` + 첫 커밋 대상 `.gitattributes`(`* text=auto eol=lf` + `.bat`/`gradlew` 예외) + `.gitignore`.
- Gradle Kotlin DSL(`build.gradle.kts`, `settings.gradle.kts`) + `gradlew`/`gradlew.bat`, Java 21 toolchain, Spring Boot 3.x. 의존성은 §5 승인 목록과 1:1 일치(신규 항목 없음).
- `docker-compose.yml` — `pgvector/pgvector:pg16` 단일 서비스, healthcheck 포함.
- `application.yml`(시크릿 리터럴 0, 전부 `${ENV:default}` 플레이스홀더) + `application-local.yml.example`.
- Flyway `V1__enable_pgvector.sql`(확장 설치) → `V2__create_core_tables.sql`(6개 테이블 + FK + 인덱스 + CHECK). `ddl-auto: validate`로 Hibernate는 검증만.
- `domain/` 엔티티 6개(`Repository`, `SourceFile`, `FileSummary`, `CodeChunk`, `LearningMaterial`, `LlmCallLog`) + `repository/` JPA 인터페이스 6개. 모든 `@ManyToOne`이 `LAZY`. `source_file`엔 원본 소스 컬럼이 구조적으로 없음(Hard Rule을 스키마로 강제).
- 헬스체크: 커스텀 `/health` 컨트롤러 + Actuator `/actuator/health` (7.2 참조).
- 테스트: `CodelearnApplicationTests`(2개) + `TestcontainersConfiguration`(`pgvector/pgvector:pg16`, `@ServiceConnection`). H2 미사용.
- `.github/workflows/ci.yml` — `setup-java@v4`(temurin 21) → `./gradlew build`(ubuntu-latest, Docker 내장이라 Testcontainers 무설정 동작).
- 크로스플랫폼 파일(`.gitattributes`/`.gitignore`) 커밋 1번째부터 적용.

### 7.2 설계 대비 실제 (편차/보강)

전체적으로 설계 §1–§6을 그대로 따랐고, 아래 두 건만 설계 문서 표현보다 살짝 넓게 구현됨 — 둘 다 의도적 선택이며 리뷰에서 minor로 확인, 조치 불필요로 판정됨.

- **헬스체크 이중화(`/health` + `/actuator/health`).** 설계 §5 체크리스트는 "Actuator 또는 최소 컨트롤러"로 택일을 시사했지만 실제로는 둘 다 넣음. 이유: `actuator` 의존성은 §5 승인 목록에 이미 포함돼 있어(추가 승인 불필요) 헬스만 반환하는 얕은 `/health`(외부 노출용, 상세 정보 없음)와 DB 등 실제 컴포넌트 상태까지 보는 깊은 `/actuator/health`(운영/디버깅용, `show-details: never`로 잠금)를 분리하는 편이 각 용도에 맞다고 판단. 테스트는 `/health` 하나만 사용해 스코프를 최소로 유지. 오버엔지니어링이라기보단 이미 승인된 의존성을 두 목적으로 나눠 쓴 것.
- **`RepositoryRepository.findByIdentifier`, `SourceFileRepository.findByRepositoryIdAndPath` 선제 추가.** 설계 문서엔 없던 두 개의 파생 쿼리 메서드. W2 인덱싱 파이프라인이 "레포 식별자로 조회" / "경로 기준 파일 조회(증분 처리의 핵심 키)"를 곧바로 필요로 할 것이 SPEC §4/아키텍처 불변식(파일 해시 기반 증분 스킵)상 명백해서 미리 넣음. 둘 다 한 줄짜리 Spring Data 파생 쿼리라 구현 리스크·유지보수 비용이 사실상 0이고, W1엔 호출부가 없어 "한 번에 하나의 세로 슬라이스" 원칙을 실질적으로 어기지 않음(로직 추가 아님, 조회 시그니처 선언뿐). 현재 미사용·미테스트 상태이며, W2 설계에서 실제 사용처와 함께 테스트를 붙일 예정.

### 7.3 검증

`./gradlew test` **GREEN, 2/2 PASS** — 실제 Postgres(Testcontainers `pgvector/pgvector:pg16`) 기준.

1. `contextLoadsAndHealthIsUp()` — Spring context 로드 성공(= Flyway V1/V2 마이그레이션이 실 Postgres에 전부 적용되고 `ddl-auto: validate`가 엔티티↔스키마 불일치 없음을 확인) + `/health`가 200과 `"UP"`을 반환.
2. `codeChunkEmbeddingRoundTripsThroughPgvectorColumn()` — `Repository`→`SourceFile`→`CodeChunk`를 저장하고 `float[1024]` 임베딩(첫/끝 인덱스에 값 채움)을 채운 뒤 재조회, 값이 그대로 일치함을 확인 — `vector(1024)` 컬럼의 Hibernate `hibernate-vector` 매핑이 실제로 동작함을 증명.

두 테스트 모두 §2.5에서 정한 "1~2개 최소 테스트, 실 Postgres 기준" 요구를 그대로 충족. `learning_material`(bigint[])과 타임스탬프 자동 population은 이번 테스트 스코프 밖(7.4 참조).

### 7.4 알려진 후속 (비차단, W1 스코프 아님)

Agent B 리뷰의 moderate 3건, 이미 `docs/backlog.md`에 기록·이관됨. 이번 로그에서 다시 고치지 않음:

1. **[W2 착수 전] 타임스탬프 자동화** — `Repository`/`SourceFile`의 `created_at`/`updated_at`이 `insertable=false, updatable=false` + DB `DEFAULT now()`뿐이라 저장 직후 in-memory 값이 null이고 `updated_at`은 UPDATE 시 절대 갱신 안 됨. W2가 `repository.status`를 갱신하기 전에 `@CreationTimestamp`/`@UpdateTimestamp` 또는 DB 트리거로 해결 필요.
2. **[W3] 임베딩 차원 단일 출처화** — `vector(1024)`가 `application.yml` placeholder / `CodeChunk.EMBEDDING_DIM` 상수 / `columnDefinition="vector(1024)"` 리터럴 3곳에 중복. `ddl-auto: validate`가 드리프트를 fail-fast로 잡아주긴 하나, W3에서 차원을 실제로 바꾸기 전에 한 곳으로 정리.
3. **[W4 첫 쓰기 전] `learning_material.source_chunk_ids`(`bigint[]`) 왕복 스모크 테스트** — `code_chunk.embedding`과 달리 현재 테스트 커버리지 0. W4가 이 테이블에 처음 쓰기 시작하기 전에 추가.

### 7.5 환경 각주

로컬 검증(`./gradlew test`)은 macOS에서 Docker Desktop 29.6.1의 소켓 keep-alive 버그 + docker-java의 낮은 API 버전 협상 문제로 처음엔 실패했고, Colima(네이티브 dockerd)로 전환 + 로컬 전용 Gradle/Testcontainers 설정(리포 파일 변경 없음)으로 해결했다. 코드/마이그레이션/Testcontainers 선택엔 문제가 없었음. 전체 경위는 `docs/debugging/2026-07-20-docker-desktop-testcontainers.md` 참조. CI(GitHub Actions ubuntu-latest)는 네이티브 dockerd라 이 문제와 무관.
