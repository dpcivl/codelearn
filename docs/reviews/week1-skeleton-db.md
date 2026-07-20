# Week 1 리뷰 — 뼈대 + DB (Phase 0 / Week 1)

> 담당: Agent B (agent-b-reviewer)
> 대상: `docs/design/week1-skeleton-db.md`에 따라 구현된 스캐폴딩 전체 (현재 staged, 커밋 전)
> 검증 상태: 사용자가 `./gradlew test` 실행 → **2/2 PASS** (context+health, code_chunk pgvector 왕복) 확인됨. 본 리뷰는 그 결과를 신뢰하고 코드 자체를 정적으로 검토함(별도로 재실행하지 않음).

## 결론 (요약)

- **심각(critical) 발견: 0건**
- **보통(moderate) 발견: 3건** — 모두 "지금 당장 깨지는 버그"는 아니고, W2 이후 조용히 문제를 일으킬 수 있는 잠재 리스크. 커밋을 막을 사유 아님.
- **미약(minor) 발견: 5건** — 스타일/네이밍/사소한 스코프 노트. 조치 불필요, 기록용.
- Hard Rule 위반: 없음 (하드코딩 시크릿 없음 · 신규 LLM 호출 없음 · 원본 소스 DB 저장 없음 · 승인 목록 밖 의존성 없음 · 파일 삭제 없음).
- **판정: PASS.** 구현 로그 작성 단계로 넘어가도 됨.

---

## 1. 파일별 walkthrough

### 1.1 빌드/인프라

**`build.gradle.kts`** — 이상 없음.
의존성이 설계 §5 승인 목록과 정확히 일치(web, data-jpa, actuator, hibernate-vector 6.5.3.Final 고정, flyway-core/postgresql, postgres 드라이버, 테스트 3종). LLM/Claude SDK, Lombok, `com.pgvector:pgvector` 등 명시적으로 안 넣기로 한 것들이 실제로 없음 — 확인됨. `useJUnitPlatform()`만 있고 불필요한 플러그인 없음.

**`settings.gradle.kts`** — 이상 없음. `rootProject.name`만.

**`docker-compose.yml`** — 이상 없음.
`pgvector/pgvector:pg16` 이미지 사용(R1 완화 그대로 반영), healthcheck 존재. `POSTGRES_PASSWORD: ${DB_PASSWORD:-codelearn}` 처럼 로컬 기본값이 리터럴로 보이지만, 이는 로컬 전용 더미값이고 설계 §2.4에서 이미 "플레이스홀더만 있는 파일은 커밋 가능"으로 승인된 패턴과 일치. 운영 시크릿 아님 — 문제 아님(§3 미약-4 참조).

**`.github/workflows/ci.yml`** — 이상 없음.
`./gradlew build`로 실행되며 `build`는 `test`에 의존하므로 CLAUDE.md의 "커밋 전 `./gradlew test` 통과" 정신과 어긋나지 않음. 설계 §6 결정과 정확히 일치. ubuntu-latest는 Docker 내장이라 Testcontainers 그대로 동작.

**`.gitattributes` / `.gitignore`** — 이상 없음.
`* text=auto eol=lf` + `.bat`/`gradlew` 예외 처리, `application-local.yml`/`.env`만 무시(base `application.yml`은 커밋 대상 — 설계 §2.4 의도적 결정과 일치).

### 1.2 설정

**`application.yml`** — 이상 없음(시크릿 리터럴 0 확인).
`${DB_HOST:localhost}` 등 전부 env 플레이스홀더. `ddl-auto: validate` 확정(하이버네이트가 스키마를 만들지 않음 — R8 완화 반영). `management.endpoint.health.show-details: never`로 액추에이터가 상세 정보(빈/환경변수 등)를 유출하지 않도록 잠가둔 것도 확인 — 보안상 바람직.

**`application-local.yml.example`** — 이상 없음. `change-me-locally` 플레이스홀더뿐, 실제 시크릿 없음.

### 1.3 마이그레이션

**`V1__enable_pgvector.sql`** — 이상 없음. `CREATE EXTENSION IF NOT EXISTS vector;` 단독, 버전 순서로 확장 선install 보장(R3 완화).

**`V2__create_core_tables.sql`** — 이상 없음, 설계 §3 그대로 구현됨.
- `repository.status`에 `CHECK (status IN (...))` 존재 ✓
- `source_file`엔 원본 소스 컬럼이 **구조적으로 없음** ✓ (path/content_hash/language뿐 — Hard Rule을 스키마로 강제, R7 완화 그대로)
- 인덱스 체크: `identifier` UNIQUE ✓, `(repository_id, path)` UNIQUE ✓, `content_hash` 인덱스 ✓, 각 FK 컬럼(`source_file.repository_id`, `file_summary.source_file_id`, `code_chunk.source_file_id`, `learning_material.repository_id`)에 btree 인덱스 ✓, `llm_call_log (repository_id, created_at)` 복합 인덱스 ✓ — 설계 문서 요구사항과 1:1 매칭.
- 모든 FK `ON DELETE CASCADE` ✓ (`llm_call_log.repository_id`는 nullable+CASCADE로 정확히 설계대로).
- 벡터 유사도 인덱스(ivfflat/hnsw) 없음 ✓ — W3로 명시 연기, 스코프 이탈 없음.

### 1.4 엔티티 (`domain/`)

**`CodeChunk.java`** — 대체로 이상 없음, **보통(moderate) 1건**.
`@ManyToOne(fetch = FetchType.LAZY, optional = false)` ✓. `@JdbcTypeCode(SqlTypes.VECTOR)` + `@Array(length = EMBEDDING_DIM)`로 `float[] embedding` ↔ `vector(1024)` 매핑, nullable 유지 ✓ (스키마·엔티티 일치, 테스트로 왕복 검증까지 됨).

> **[보통] 임베딩 차원 리터럴이 이중으로 박혀있음.** `EMBEDDING_DIM = 1024` 상수를 정의해놓고, 바로 아래 `@Column(columnDefinition = "vector(1024)")`는 상수를 참조하지 않고 `"1024"`를 별도 리터럴로 다시 씀. 결과적으로 "1024"가 `application.yml`(embedding_dim 플레이스홀더) + `EMBEDDING_DIM` 상수 + `columnDefinition` 문자열, 총 3곳에 독립적으로 박힘. 설계 문서(§2.2, R2)가 이 차원값은 W3에서 바뀔 수 있다고 명시적으로 경고했는데, 지금 구조에서는 나중에 바꿀 때 `columnDefinition` 리터럴을 깜빡하기 쉽다(다만 그 경우 `ddl-auto: validate`가 부팅 시 즉시 실패시켜주므로 조용히 넘어가진 않음 — fail-fast는 됨). 수정은 간단함: `columnDefinition = "vector(" + EMBEDDING_DIM + ")"`로 상수 참조. **지금 당장 블로커는 아니고, W3에서 차원을 실제로 바꾸기 전에만 고치면 됨.**

**`FileSummary.java`, `LlmCallLog.java`** — 이상 없음. LAZY 연관관계, nullable 정책(특히 `LlmCallLog.repository`는 optional 미지정=nullable 기본, 스키마의 nullable FK와 일치) 모두 설계대로.

**`Repository.java`** — 기능적으로 이상 없음, **미약(minor) 1건**.
`identifier` unique, `status`는 `@Enumerated(EnumType.STRING)` + `length=20`으로 varchar 매핑, DB `CHECK` 제약과 함께 이중 방어 ✓.

> **[미약] 네이밍: `com.codelearn.domain.Repository`가 Spring Data의 마커 인터페이스 `org.springframework.data.repository.Repository`와 단순 이름이 동일.** 컴파일/런타임 문제는 없음(테스트 통과, import 충돌 없음 — 실제로 사용된 import는 전부 정확함). 다만 이 클래스가 `com.codelearn.repository` 패키지와도 이름이 겹쳐서, 이후 기여자가 IDE 자동완성/문서에서 헷갈릴 여지가 있음. 지금 리네임은 과함(마이그레이션 필요 없이 Java 클래스명만 바꾸면 되지만 우선순위 낮음) — 기록만 남김.

**`RepositoryStatus.java`, `SourceFile.java`** — 이상 없음. `SourceFile`은 Hard Rule 주석까지 명시(“no raw-source column”)하고 실제로 path/content_hash/language만 보유.

**`LearningMaterial.java`** — 매핑 자체는 설계대로이나, **보통(moderate) 1건**.
`@JdbcTypeCode(SqlTypes.ARRAY)` + `long[] sourceChunkIds` ↔ `bigint[]` 매핑, `content`는 TEXT로 원본 아닌 "생성 본문"만 저장 — 설계 §3.5와 일치.

> **[보통] `source_chunk_ids` 배열 매핑이 테스트로 한 번도 왕복 검증되지 않음.** `code_chunk`는 테스트가 pgvector 컬럼 왕복까지 실제로 검증했지만, `learning_material`은 어떤 테스트에서도 insert/select되지 않는다. `ddl-auto: validate`는 컬럼 존재/타입/nullable만 검사할 뿐 Hibernate가 Postgres `bigint[]` ↔ Java `long[]`를 실제로 올바르게 직렬화/역직렬화하는지는 검증하지 않는다(Hibernate 6의 네이티브 배열 지원은 대체로 안정적이지만 버전별 이슈 이력이 있는 영역). 지금 당장 이 테이블에 쓰는 코드가 없으므로(W4까지 미사용) 급하지는 않지만, W4에서 `learning_material`을 처음 저장하는 시점에 반드시 왕복 스모크 테스트를 추가해야 함 — 지금 통과한 빌드가 이 경로를 검증했다고 착각하면 안 됨.

### 1.5 리포지토리 (`repository/`)

**`CodeChunkRepository`, `FileSummaryRepository`, `LearningMaterialRepository`, `LlmCallLogRepository`** — 이상 없음. `JpaRepository<T, Long>` 그대로, 커스텀 쿼리 없음 — 스코프 정확히 최소.

**`RepositoryRepository` (`findByIdentifier`), `SourceFileRepository` (`findByRepositoryIdAndPath`)** — 기능적으로 이상 없음, **미약(minor) 1건**.

> **[미약] 두 커스텀 파인더 메서드가 현재 어디서도 호출되지 않고 테스트 커버리지도 없음.** W2의 증분 처리(레포 조회, 경로 기준 파일 조회)를 예상한 선제적 추가로 보이며, 한 줄짜리 Spring Data 파생 쿼리라 구현 리스크는 사실상 0. "한 번에 하나의 세로 슬라이스만" 원칙에 비추면 약간 앞서갔다고 볼 수도 있으나, 워낙 트리비얼해서 오버엔지니어링으로 보긴 어려움. 참고용 기록.

### 1.6 웹 (`web/`)

**`HealthController.java`** — 기능적으로 이상 없음, **미약(minor) 1건**. 입력 파라미터 없음(검증 대상 자체가 없음), 하드코딩된 문자열 응답뿐 — 보안 이슈 없음.

> **[미약] 헬스체크 경로가 두 개(Actuator `/actuator/health` + 커스텀 `/health`).** 설계 문서 §5 체크리스트는 "Actuator **또는** 최소 컨트롤러"로 택일을 시사했는데 실제로는 둘 다 존재. 코드 주석에 "얕은 liveness(`/health`) vs 깊은 health(`/actuator/health`, DB 등)"로 역할을 분리해 정당화하고 있고, 테스트도 `/health`만 사용 — 실질적 위험이나 유지보수 부담은 없음. 스코프 이탈이라기보단 근거 있는 설계 선택으로 판단, 조치 불필요.

### 1.7 `llm/`, `indexing/` 패키지

**`llm/package-info.java`, `indexing/package-info.java`** — 이상 없음. 패키지 존재 이유만 Javadoc으로 남기고 억지 클래스 없음 — 설계 §2.3 "빈 패키지에 억지 클래스 넣지 않는다" 그대로 준수.

### 1.8 테스트

**`CodelearnApplicationTests.java`** — 이상 없음.
테스트 1: `/health` 200 + `"UP"` 포함 확인 → context 로드 + Flyway 마이그레이션 + `ddl-auto: validate` 통과를 간접 증명.
테스트 2: `code_chunk` 임베딩(첫/끝 인덱스에 값 채움) 저장 → 재조회 → 값 일치 확인 → **pgvector 컬럼 왕복이 실제로 동작함**을 증명. 설계 §2.5가 요구한 "1~2개 최소 테스트"와 정확히 일치.
가벼운 관찰: `Repository`/`SourceFile` 저장 시 `createdAt`/`updatedAt`을 단언하지 않음 — 아래 **보통(moderate)** 항목과 연결됨(값 자체가 저장 직후엔 null이라 애초에 단언 불가능했을 가능성이 높음, 아래 참조).

**`TestcontainersConfiguration.java`** — 이상 없음. `pgvector/pgvector:pg16`을 `asCompatibleSubstituteFor("postgres")`로 등록, `@ServiceConnection`으로 자동 배선 — 설계 §2.5·CI §2.6과 정확히 일치, H2 사용 없음 확인.

### 1.9 공통 — 엔티티 전반의 타임스탬프 매핑

`Repository`, `SourceFile`은 `created_at`/`updated_at`, 나머지(`FileSummary`, `CodeChunk`, `LearningMaterial`, `LlmCallLog`)는 `created_at`만 갖고 있고, 전부 `@Column(..., insertable = false, updatable = false)`로 매핑되어 있음(DB `DEFAULT now()`에 값 생성을 위임).

> **[보통] 저장 직후 in-memory 엔티티의 타임스탬프 필드가 항상 null.** `insertable=false`이면 Hibernate가 INSERT문에 해당 컬럼을 아예 안 넣으므로가, DB가 `DEFAULT now()`로 값을 채워도 Hibernate는 그 값을 다시 읽어오지 않음(별도 `@Generated`/refresh가 없으므로). 즉 `repositoryRepository.save(...)`를 호출한 직후 `getCreatedAt()`은 null을 반환하고, `save()` 후 재조회(`findById`)를 해야만 실제 값이 보인다. 추가로 `updated_at`은 `updatable=false`라서 이후 어떤 `save()`(update)를 해도 DB 값이 절대 갱신되지 않는다(DEFAULT는 INSERT 시에만 적용됨, UPDATE 트리거 없음). 지금(W1)은 이 값을 읽는 코드가 전혀 없어 실피해는 0이지만, **W2에서 인덱싱 파이프라인이 `repository.status`를 갱신하면서 `updated_at`이 같이 바뀔 거라 기대하면 조용히 틀린 값(항상 최초 INSERT 시각)을 보게 됨.** W2 착수 전에 `@CreationTimestamp`/`@UpdateTimestamp`(Hibernate) 또는 DB 트리거 중 하나를 선택해 명시적으로 고쳐야 함 — Agent A에게 W2 설계 단계에서 다뤄달라고 요청 권장. 지금 커밋을 막을 사유는 아님(현재 스코프에 영향 없음, 테스트도 이 값을 단언하지 않아 통과에도 영향 없음).

---

## 2. 항목별 하드룰/리뷰 관점 체크

| 관점 | 결과 |
|---|---|
| 하드코딩된 키/토큰 | 없음. `application.yml`/`docker-compose.yml`은 전부 env 플레이스홀더 + 로컬 더미 기본값(설계 승인됨). LLM 키 자체가 W1에 존재하지 않음. |
| 입력 검증 누락 | 해당 없음 — W1엔 사용자 입력을 받는 엔드포인트가 `/health`(파라미터 없음) 뿐. |
| 원본 소스 DB 저장 | 없음(구조적으로 차단). `source_file`엔 소스 컬럼 자체가 없고, `code_chunk.content`는 설계 문서가 명시적으로 정의한 "RAG 최소 단위 조각"만 — 레포/파일 전체 원본 아님. |
| N+1 / fetch 전략 | 모든 `@ManyToOne` 5곳(`CodeChunk`, `FileSummary`, `LearningMaterial`, `LlmCallLog`, `SourceFile`) 전부 `FetchType.LAZY` 명시 — EAGER 기본값 노출 없음. |
| 인덱스/제약 | 설계 §3 요구사항과 1:1 매칭(위 §1.3 참조). |
| `ddl-auto` | `validate`로 고정, Flyway가 스키마 생성 전담 — 설계·Hard Rule 그대로. |
| 신규 LLM 호출 | 없음. |
| 신규 의존성 | 없음(승인 목록과 정확히 일치, 대조 완료). |
| 파일 삭제 | 없음(초기 스캐폴딩이라 해당 없음). |
| 오버엔지니어링 | 없음(심각/보통 수준). 미약한 스코프 이탈 후보 2건(듀얼 헬스체크, 미사용 파인더 메서드)은 근거가 있거나 트리비얼해서 조치 불필요로 판단. |

---

## 3. 등급별 발견 사항 총정리

### 심각(critical) — 0건

없음.

### 보통(moderate) — 3건

1. **타임스탬프 population 갭** (`Repository.java`, `SourceFile.java`, 그리고 나머지 엔티티의 `createdAt`) — 저장 직후 in-memory 값이 항상 null, `updated_at`은 UPDATE 시 절대 갱신 안 됨. W2 착수 전 해결 필요. (§1.9)
2. **임베딩 차원 리터럴 중복** (`CodeChunk.java`) — `EMBEDDING_DIM` 상수와 `columnDefinition="vector(1024)"` 문자열이 분리되어 있어 드리프트 위험. `ddl-auto: validate`가 fail-fast는 해주지만, W3에서 차원 변경 시 고치는 걸 잊기 쉬움. (§1.4)
3. **`learning_material.source_chunk_ids` 배열 매핑 미검증** — `code_chunk`와 달리 실제 왕복 테스트가 없음. W4에서 처음 쓰기 전 스모크 테스트 필요. (§1.4)

### 미약(minor) — 5건

1. `com.codelearn.domain.Repository` 클래스명이 Spring Data `Repository` 마커 인터페이스와 이름 충돌(동작엔 문제 없음, 가독성 이슈만). (§1.4)
2. `/health`(커스텀) + `/actuator/health`(Actuator) 이중 헬스체크 경로 — 근거는 있으나 설계 문서의 "or" 문구보단 살짝 넓음. (§1.6)
3. `RepositoryRepository.findByIdentifier`, `SourceFileRepository.findByRepositoryIdAndPath` — 현재 미사용/미테스트, W2 선점형 추가. 트리비얼해서 리스크 낮음. (§1.5)
4. `docker-compose.yml`/`application.yml`의 로컬 DB 기본값(`codelearn`/`codelearn`)이 평문으로 커밋됨 — 설계 §2.4에서 이미 승인된 패턴이고 실제 운영 시크릿이 아니므로 조치 불필요, 기록만. (§1.1)
5. CI 워크플로에 브랜치/경로 필터 없음 — 지금 단일 브랜치 단계라 비용 문제 없음, 추후 최적화 후보. (§1.1)

---

## 4. 최종 판정

**PASS.** 심각 발견 0건, Hard Rule 위반 0건. 보통/미약 발견은 전부 "지금 당장 고쳐야 커밋 가능"이 아니라 "W2 이전 또는 해당 기능 사용 시점에 처리하면 되는" 성격 — 커밋을 막지 않음.

Agent A에게 요청:
1. 이 리뷰가 클린하다고 판단, 다음 단계인 **구현 로그(`docs/design/week1-skeleton-db.md` 관련 "why" 로그 혹은 별도 구현 로그)** 작성으로 넘어가 주세요.
2. 위 보통(moderate) 3건은 즉시 코드 수정을 요구하는 게 아니라 **W2 설계 착수 시 반영해야 할 노트**로 가져가 주세요(특히 타임스탬프 갱신 전략은 W2 인덱싱 파이프라인이 `repository.status`/`updated_at`을 갱신하는 로직과 맞물리므로 W2 설계 문서에서 명시적으로 다뤄주시길 권장).
