# Week 6 — 비용 리포트 (코드 리뷰)

리뷰 대상: `docs/design/week6-cost-report.md` 설계를 따라 구현된 슬라이스. 현재 작업트리 기준(커밋 전, `main` 위에 unstaged/untracked 상태)으로 리뷰했다. qa-tester가 이미 테스트 커버리지 감사를 마치고 9개 테스트를 추가한 뒤라 테스트 코드 자체의 분기 커버리지는 훑기만 하고, 프로덕션 코드 정확성·보안·설계 준수·오버엔지니어링에 집중했다.

`./gradlew test --rerun` 실행 확인: **BUILD SUCCESSFUL**, `LlmCallLogRepositoryTest`(Testcontainers 실DB)/`CostReportServiceTest`(Mockito)/`CostReportControllerTest`(`@WebMvcTest`) 전부 통과.

## 코드별 동작 예측

### `repository/LlmCallLogRepository.java` — `aggregateByPurpose`/`aggregateByModel`

- `WHERE (:repositoryId IS NULL OR l.repository.id = :repositoryId)` — `repositoryId=null`이면 전체, non-null이면 해당 레포만. `LlmCallLog.repository`는 FK가 nullable("일부 호출은 레포에 안 묶임" 주석)이지만, `l.repository.id = :repositoryId`는 `repository`가 null인 행에서 SQL 3치 논리상 unknown(false)이 되어 자동으로 걸러진다 — 의도한 동작과 일치, 별도 `IS NOT NULL` 방어 불필요.
- `COUNT(l)` vs `COUNT(l.estimatedCost)` → `calls`/`pricedCalls` 분리, `SUM(l.estimatedCost)`는 그룹 전체가 NULL이면 SQL이 NULL을 반환(0으로 안 지어냄) — `LlmCallLogRepositoryTest`의 `aggregateByPurposeReturnsNullCostWhenEveryRowInTheGroupIsUnpriced`로 실DB 검증됨. 정확.
- `COALESCE(SUM(l.inputTokens), 0L)` — JPQL의 `SUM(Integer)`이 `Long`을 반환하는 것에 맞춰 `PurposeCostAggregate.inputTokens()`도 `Long`. 실측 테스트(`aggregateByPurposeSumsLargeTokenCountsAndCostsWithoutOverflowOrTruncation`, 40억 토큰 SUM)로 int4 오버플로 안 남을 확인함 — 꼼꼼함.
- `repository_id` FK엔 `V2` 마이그레이션의 `idx_llm_call_log_repo_created (repository_id, created_at)` 복합 인덱스가 이미 있어 레포 스코프 쿼리는 인덱스를 탄다. 글로벌(`repositoryId IS NULL`) 쿼리는 어차피 전체 집계라 인덱스 유무가 의미 없음 — 현재 규모에서 문제 없음.

### `repository/LearningMaterialRepository.java` — `countByRepositoryId`

파생 메서드 1줄. `idx_learning_material_repository`가 이미 있어 비용 낮음. 문제 없음.

### `service/CostReportService.java`

- 요청당 쿼리 수: 글로벌 4개(`aggregateByPurpose`, `aggregateByModel`, `learningMaterialRepository.count()`, `repositoryRepository.count()`), 레포 스코프 4개(`existsById` + `aggregateByPurpose` + `aggregateByModel` + `countByRepositoryId`) — 설계 문서 그대로, N+1 없음. `byPurpose`/`byModel`은 최대 6/모델수 행이라 이후 버킷 합계·평균은 애플리케이션 메모리 순회로 처리(추가 쿼리 없음) — 확인됨.
- `INDEXING_PURPOSES`(`FILE_SUMMARY`/`MODULE_SUMMARY`/`REPO_SUMMARY`/`EMBEDDING`) / `GENERATION_PURPOSES`(`QUERY_EMBEDDING`/`GENERATION`) — 실제 코드에서 `LlmCallLog`를 쓰는 4개 파일(`FileIndexWriter`, `HierarchicalSummaryIndexWriter` ×2, `EmbeddingIndexWriter`, `MaterialWriter` ×2)의 리터럴을 전수 확인했다. 정확히 이 6개 문자열만 쓰이고 있어 **빠짐없이·중복없이** 덮는다. 다만 이 매핑은 문자열 리터럴 기반이라 향후 새 purpose 추가나 오타에 대해 컴파일 타임 보증이 없음(design §③.5에서 이미 인지·기각한 트레이드오프, 테스트로 "미분류 purpose는 조용히 두 버킷에서만 빠지고 죽지 않는다"를 검증함) — 아래 미약 항목 참고.
- `averagePerMaterial`: `materialCount == 0 || generationCostUsd == null` → `null` 반환. 0분모 방어 확인. `AVERAGE_SCALE = 6`으로 `estimated_cost numeric(10,6)`과 정밀도 일치.
- `unpricedCallCount = totalCalls - pricedCalls`는 `byPurpose` 전체를 순회하며 누적한 뒤 계산 — 단일 purpose에서만 파생하는 버그(다중 purpose 합산 누락)가 없음을 `unpricedCallCountSumsAcrossMultiplePurposesNotJustFromASinglePurpose` 테스트가 별도로 잡아냄.
- `avgGenerationCostPerMaterialUsd`의 분자(`generation.costUsd` = `QUERY_EMBEDDING`+`GENERATION` 합)와 분모(`materialCount`)의 스코프 일치 여부를 `MaterialWriter.write(...)`까지 추적 확인: `@Transactional` 안에서 `learning_material` insert 1건 + 두 로그 insert가 항상 원자적으로 묶이므로, 정상 경로에서 분자·분모는 항상 1:1로 대응한다. `GenerationService.generate(...)`가 `chunks.isEmpty()`로 예외를 던지는 경로는 `materialWriter.write(...)` 호출 전에 실패하므로 `QUERY_EMBEDDING`/`GENERATION` 로그 자체가 안 남고 `learning_material`도 안 남아 분모·분자 둘 다 그 실패 건을 안 세는 쪽으로 일관됨(과소평가 방향으로 치우치되 분자/분모가 서로 어긋나진 않음) — design §①/④가 서술한 그대로이고, 코드로 재확인해도 서술이 정확하다.

### `web/CostReportController.java`

두 엔드포인트 모두 얇은 위임만, 비즈니스 로직 없음. `RepositoryController`/`MaterialController`와 같은 씬 컨트롤러 패턴 일치.

- `GET /repositories/{id}/cost`의 `@PathVariable Long id`가 숫자가 아닌 값(`/repositories/abc/cost`)이면 `MethodArgumentTypeMismatchException`이 `ApiExceptionHandler`에 안 잡혀 있어 500이 된다 — 다만 이건 `RepositoryController.get(@PathVariable Long id)`도 동일하게 갖고 있는 **기존 패턴이지 이번 슬라이스가 새로 만든 결함이 아니다**. 재확인만 하고 이번 리뷰의 결함으로는 세지 않음(아래 백로그 후보 참고).

### DTO/레코드 (`CostReportResponse`, `PurposeCostItem`, `ModelCostItem`, `CostBucket`, `PurposeCostAggregate`, `ModelCostAggregate`)

- 응답 필드에 코드 경로·원본 소스·키·토큰 등 유출 소지 있는 값 없음 — purpose 라벨(문자열 상수)·모델명(`claude-haiku-...`/`claude-sonnet-5` 같은 이미 공개된 모델 식별자)·호출수·토큰수·달러 금액뿐. 확인.
- `costUsd`/`totalEstimatedCostUsd`는 명시적으로 null 허용(레코드 필드가 박싱 타입) — `@WebMvcTest` 테스트가 실제 JSON에서 `null` 필드가 `doesNotExist()`로 잡히는 것까지 실행해서 통과 확인(Jackson 기본 직렬화로 `null` 필드가 나가고, Spring의 `jsonPath(...).doesNotExist()`가 "경로 없음"과 "값이 null"을 동일 취급하는 것과 맞물려 정확히 동작).
- **오버엔지니어링 여부**: DTO 4종(`CostReportResponse`/`PurposeCostItem`/`ModelCostItem`/`CostBucket`) + JPQL 프로젝션 레코드 2종(`PurposeCostAggregate`/`ModelCostAggregate`) = 6개. `SELECT NEW` 생성자 표현식은 JPQL 특성상 프로젝션 모양마다 전용 클래스가 필요해 최소 구성이고, 응답 DTO 쪽도 "purpose별/model별/인덱싱·생성 버킷"이라는 설계가 요구하는 형태 그대로다. 두 엔드포인트가 스키마를 공유하도록 설계해(`repositoryId`/`repositoryCount` null로 스코프 구분) 별도 Global/Repository DTO 두 벌을 만들지 않은 것도 확인됨 — 요청 범위를 넘는 추상화나 v1 기능 유입 없음. 오버엔지니어링 아님.

### 문서 (`docs/design/week6-cost-report.md`, `docs/decisions.md`, `docs/backlog.md`)

- `docs/decisions.md`가 "나이브 관찰(비측정, 서술)"과 "실측값(W5 검증)"을 표와 문단으로 명확히 분리했고, API 응답에는 나이브 추정치를 넣지 않는다는 설계 결정과 일치. 인용한 숫자(인덱싱 ≈$0.02, 생성 ≈$0.05, 합계 ≈$0.072)가 `docs/costs.md`의 실측 기록과 정확히 일치함을 대조 확인했다 — 허수·과장 없음.
- `docs/decisions.md`의 프롬프트 캐싱 관련 서술("캐싱이 있는데도 캐시 파싱 미비로 `estimated_cost`가 더 비싸 보일 수 있다")도 기존 W4c backlog 항목과 일치하는 정확한 서술.
- `docs/backlog.md`에 "[Phase 1] 인증 붙을 때 리포트 엔드포인트도 잠글 것" 1줄 추가됨 — 설계 문서 §④에서 예고한 그대로 실제로 반영됨.

## 이상 항목 (등급별)

**심각(critical): 0건**

**보통(moderate): 0건**

**미약(minor): 3건**

1. **`purpose` 문자열 리터럴 기반 분류의 구조적 취약성** — `INDEXING_PURPOSES`/`GENERATION_PURPOSES`가 `Set<String>` 상수라 향후 새 purpose 리터럴 추가나 기존 리터럴 오타(예: `FileIndexWriter`에서 `"FILE_SUMMARY"`를 잘못 리네임)가 나면, 컴파일 에러 없이 `byPurpose`엔 나타나되 `indexing`/`generation` 버킷 합계·`totalCalls`에선 조용히 빠져 리포트 숫자가 과소평가된다. 지금은 6개 리터럴이 정확히 일치해 문제없고, 이 동작 자체가 설계에서 의도적으로 선택한 "모르면 죽이지 않고 조용히 제외"라 테스트(`anUnclassifiedPurposeAppearsInByPurposeButIsExcludedFromBothBuckets`)로도 덮여 있다. 지금 당장 고칠 필요는 없지만, `purpose`를 나중에 enum화하면(설계 §③.5가 이번 슬라이스 스코프 밖으로 이미 기각) 이 리스크가 구조적으로 사라진다는 점만 백로그로 남겨둘 만하다.
2. **비인증 v0에서 비용/토큰수 노출** — `GET /reports/cost`, `GET /repositories/{id}/cost` 둘 다 인증 없이 누구나 호출 가능. design/decisions 양쪽에서 "이미 `GET /repositories/{id}/materials/{id}`(학습자료 본문 전체)가 같은 이유로 무인증 공개돼 있어 새로운 카테고리의 노출이 아니다"라는 판단 근거를 확인했고, 실제로 `application-prod.yml`엔 Spring Security 자체가 없어(프로젝트 전체에 `spring-boot-starter-security` 의존성 없음) 이 판단이 정확하다 — 다른 컨트롤러들도 전부 동일 노출 수준. `docs/backlog.md`에 Phase 1 항목으로 이미 등록됨. 판단은 타당하다고 보되, "리포트 엔드포인트만 별도로 위험하다"는 인상을 주지 않도록 문서에 "기존 무인증 노출과 동일 카테고리"라는 표현을 유지한 것은 좋은 선택.
3. **`@PathVariable Long id` 비숫자 입력 시 500** — `RepositoryController.get`과 동일한 기존 패턴을 그대로 따른 것이라 이번 슬라이스가 새로 만든 결함은 아니지만, 두 엔드포인트 모두 이 갭을 공유한다는 점은 기록해 둘 만하다.

## 비차단 후속 (백로그 후보)

- `purpose` 분류를 문자열 `Set` 대신 enum 또는 상수 참조로 묶어 오타/누락을 컴파일 타임에 잡는 방안(위 미약 #1) — 리포트뿐 아니라 4개 writer 클래스도 함께 건드리는 리팩터링이라 별도 슬라이스로.
- `@PathVariable Long id` 파싱 실패(비숫자)를 `ApiExceptionHandler`에서 400으로 매핑 — `RepositoryController`/`CostReportController` 공통 이슈, 별도 작은 슬라이스로 한 번에 처리 가능.
- (design §④가 이미 명시) 호출 행이 수만 단위로 커지면 `created_at` 범위 필터 파라미터 추가 검토 — v0에서는 불필요, 트리거 조건이 명확히 문서화돼 있어 추가 조치 불필요.

## 형상관리 관련 확인 사항 (참고, 이번 리뷰 범위는 코드지만 기록)

현재 이 변경분은 브랜치 없이 `main` 워킹트리에 uncommitted 상태로 존재한다(신규 파일 untracked, 수정 파일 unstaged). 커밋을 진행하는 단계에서는 WORKFLOW.md §2 "기능마다 기능 브랜치 생성"에 따라 기능 브랜치를 만든 뒤 커밋해야 한다 — 이번 요청은 리뷰 보고서 작성까지만이라 브랜치 생성·커밋은 하지 않았다.

## 다음 단계

리뷰는 클린하다(심각/보통 0건). agent-a-coder에게 구현 "왜" 로그 작성을 요청할 단계로 넘어가면 된다. 커밋/브랜치 생성/푸시는 사용자 지시가 있을 때 별도로 진행.
