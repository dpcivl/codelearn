# Week 6 — 비용 리포트 (설계)

design-only 슬라이스. 구현은 사용자 승인 후 별도 커밋으로 진행한다. 현재 main HEAD `3e1079e`(재시도·백오프 병합 직후) 기준.

## ① 기능

PROJECT_SPEC §0/§2, Week 6 스코프: "요청당 $1 → 인덱싱 재사용·모델 이중화·RAG·캐싱으로 자료당 ~$0.05"라는 비용 절감 서사를, `llm_call_log`에 실제로 쌓인 데이터로 **수치화**한다.

산출물은 두 개:
- **REST 엔드포인트** — DB 집계값을 JSON으로 반환(그래프/차트 UI 없음, SPEC "화려한 UI 금지").
- **`docs/decisions.md`** — 그 숫자를 "왜 이렇게 줄었는지" 서술하는 면접용 문서(이번 슬라이스에서 최초 생성 — 지금까지 이 파일 자체가 없었음, CLAUDE.md §7이 "생기면"이라 명시).

읽기 전용, 신규 엔티티/마이그레이션 없음. `llm_call_log`(모델·input/output 토큰·estimated_cost·purpose·repository_id·created_at)와 `learning_material`(repository_id, created_at) 두 기존 테이블만 조회한다.

### 조사 결과 — purpose 6종의 인덱싱/생성 분류

코드에서 실제로 쓰는 `llm_call_log.purpose` 리터럴 6개와 기록 위치:

| purpose | 기록 위치 | 흐름 | 빈도 |
|---|---|---|---|
| `FILE_SUMMARY` | `FileIndexWriter` | 인덱싱 | 파일당 1회(해시 같으면 스킵 — 증분) |
| `MODULE_SUMMARY` | `HierarchicalSummaryIndexWriter` | 인덱싱 | 모듈당 1회 |
| `REPO_SUMMARY` | `HierarchicalSummaryIndexWriter` | 인덱싱 | 레포당 1회 |
| `EMBEDDING` | `EmbeddingIndexWriter` | 인덱싱 | 청크당 1회(embedding NULL인 것만) |
| `QUERY_EMBEDDING` | `MaterialWriter` | 생성 | 학습자료 생성 요청당 1회 |
| `GENERATION` | `MaterialWriter` | 생성 | 학습자료 생성 요청당 1회 |

**인덱싱 4종(FILE/MODULE/REPO_SUMMARY, EMBEDDING)** = 레포당 한 번(재인덱싱 시에만 반복, 그것도 증분 스킵 적용). **생성 2종(QUERY_EMBEDDING, GENERATION)** = 학습자료 한 편마다 반복. 이 대비가 서사의 핵심 축이라 리포트에서 반드시 분리해서 보여준다.

`MaterialWriter.write(...)`는 `learning_material` insert + `QUERY_EMBEDDING`/`GENERATION` 두 로그 insert를 **하나의 `@Transactional`**로 묶는다(`MaterialWriter.java:44`) — 즉 이 두 로그는 항상 `learning_material` row 하나와 원자적으로 1:1 대응한다. 반대로 `GenerationService`가 임베딩 성공 후 `chunks.isEmpty()`로 예외를 던지는 극히 드문 경로(코드 청크가 아직 없는 레포)에서는 그 Voyage 호출의 실비용이 로그에 전혀 안 남는 기존 갭이 있음(과다청구 아님, 과소청구 방향의 갭) — 새 이슈 아니라 W4c backlog와 같은 종류, 이번 리포트가 "완전한 실측"이 아니라 "기록된 것 기준"임을 문서에 명시하는 걸로 충분(§④에서 다시 다룸).

### 기존 `docs/costs.md`와의 관계

`docs/costs.md`는 오늘 만든 **마일스톤 합계 수기 기록**(인프라비 포함, 사람이 채워 넣음). 이번 리포트는 그 반대 극 — **쿼리 한 방으로 항상 최신인 실시간 DB 집계**. 두 문서는 대체 관계가 아니라 보완 관계: `docs/costs.md`는 "언제 얼마 나갔다"는 원장, 이번 엔드포인트+`docs/decisions.md`는 "그 비용이 왜 이 구조였는지"에 대한 근거·서사. `docs/decisions.md`를 쓸 때 이번 엔드포인트가 반환한 실측값을 인용하고, `docs/costs.md`의 마일스톤 숫자와 교차검증한다.

## ② 고른 방법

### 엔드포인트

- `GET /reports/cost` — 전체(모든 레포 합산) 비용 리포트.
- `GET /repositories/{id}/cost` — 레포 하나로 스코프된 비용 리포트. 존재하지 않는 id는 기존 `RepositoryNotFoundException`(404, `ApiExceptionHandler`에 이미 매핑됨)을 그대로 재사용.

두 엔드포인트가 같은 응답 스키마(`CostReportResponse`)를 공유 — `repositoryId`(GLOBAL이면 `null`)와 `repositoryCount`(REPOSITORY 스코프면 `null`, 의미 없으므로) 필드로만 스코프를 구분한다. 새 클래스를 두 벌 만들지 않는 것 — 오버엔지니어링 금지 원칙.

### 컨트롤러/서비스 배치

- `web/CostReportController.java` — 두 엔드포인트, 파라미터 파싱만(패턴: `RepositoryController`/`MaterialController`와 동일하게 얇게).
- `service/CostReportService.java` — 집계 쿼리 2개를 호출해 인덱싱/생성 분류·합계·평균을 **애플리케이션 코드(순수 Java, 추가 쿼리 없음)** 로 계산. 컨트롤러에 계산 로직을 두지 않는 이유: `MaterialController`가 이미 "단순 읽기는 컨트롤러가 리포지토리 직접 호출, 계산/분기가 있으면 서비스로" 패턴을 확립함(`GenerationService` 참고) — 이 리포트는 목적별 분류·나눗셈 로직이 있으므로 서비스 계층에 둔다.
- `web/dto/CostReportResponse.java` + `PurposeCostItem`/`ModelCostItem`/`CostBucket` 레코드 — 기존 `web/dto` 컨벤션(레코드 DTO) 그대로.

### 쿼리 설계 — DB-side GROUP BY 2방, N+1 없음

`LlmCallLogRepository`에 신규 메서드 2개, 둘 다 `repositoryId`가 `null`이면 전체, 아니면 해당 레포로 스코프:

```java
@Query("""
    SELECT new com.codelearn.repository.PurposeCostAggregate(
        l.purpose, COUNT(l), COUNT(l.estimatedCost),
        COALESCE(SUM(l.inputTokens), 0), COALESCE(SUM(l.outputTokens), 0),
        SUM(l.estimatedCost))
    FROM LlmCallLog l
    WHERE (:repositoryId IS NULL OR l.repository.id = :repositoryId)
    GROUP BY l.purpose
    ORDER BY l.purpose
    """)
List<PurposeCostAggregate> aggregateByPurpose(@Param("repositoryId") Long repositoryId);
```

같은 모양으로 `aggregateByModel(...)` (purpose 대신 model로 GROUP BY, `ModelCostAggregate` 레코드). **왜 이 두 쿼리로 충분한가:**

- `COUNT(l)` = 그 purpose/model의 전체 호출 수(estimated_cost가 null이어도 포함).
- `COUNT(l.estimatedCost)` = 그중 가격이 매겨진(non-null) 호출 수. `COUNT(l) - COUNT(l.estimatedCost)` = unpriced 호출 수 — 별도 쿼리 없이 같은 GROUP BY 결과에서 파생.
- `SUM(l.estimatedCost)` = SQL이 NULL을 자동 무시하고 합산(전부 NULL이면 결과 자체가 NULL) — "모르는 건 0으로 지어내지 않는다"는 `LlmCostCalculator`의 기존 원칙과 동일한 널 시맨틱을 그대로 이어받는다.
- **인덱싱/생성 합계, 전체 합계는 이 `byPurpose` 리스트를 서비스 코드에서 한 번 더 순회해서 계산** — 별도 SUM 쿼리를 추가하지 않는다(리스트가 최대 6행이라 애플리케이션 메모리 합산이 DB 왕복 하나 아끼는 것보다 값싸다).

레포 개수/자료 개수는 새 쿼리를 만들지 않고 기존 리포지토리의 내장/파생 메서드로:
- `repositoryRepository.count()` — GLOBAL 스코프에서만 채움("이 리포트가 레포 몇 개에 걸친 집계인가").
- 자료 개수: `learningMaterialRepository.count()`(GLOBAL) 또는 신규 파생 메서드 `countByRepositoryId(Long)`(REPOSITORY) — `LearningMaterialRepository`에 한 줄 추가, 인덱스 이미 있는 FK 컬럼이라 비용 낮음.

**요청 하나당 쿼리 수: 항상 4개**(purpose 집계 1 + model 집계 1 + repo count 1 + material count 1, REPOSITORY 스코프는 repo count 대신 존재 확인 1) — 데이터 행 수와 무관하게 고정. N+1 없음.

### 서사 핵심 숫자 — 자료당 평균 생성비

```
generationBucket.costUsd  = SUM(QUERY_EMBEDDING.cost) + SUM(GENERATION.cost)   (byPurpose에서 유도)
avgGenerationCostPerMaterialUsd = generationBucket.costUsd / materialCount     (materialCount=0이면 null)
```

이게 "$1 → $0.05" 서사의 실측 대응값. `indexingBucket.costUsd`(레포당 1회 지출)와 나란히 보여줘서 "무거운 건 한 번, 가벼운 게 반복"을 숫자로 증명한다.

### 나이브 대비 절감률 — API에 넣지 않는다

**허수 금지** 지시를 그대로 따른다: "나이브 구현이었다면 요청당 $1이었을 것"은 **실측이 아니라 개발 초기 관찰(PROJECT_SPEC §0/§2 서술)**이다. 이 값을 API 응답에 `"naiveCostUsd": 1.0` 같은 필드로 넣으면 실측 집계와 추정치가 같은 JSON 안에서 같은 신뢰도로 보이게 되어 오해를 유발한다. 대신:
- API는 **실측값만** 반환한다(`avgGenerationCostPerMaterialUsd` 등).
- **비교·서술은 `docs/decisions.md`에서 텍스트로**, "초기 나이브 관찰(비측정, 서술) ~$1/요청 vs 이번 리포트 실측 자료당 평균 $X" 형태로 두 값의 근거 수준이 다르다는 것을 명시하고 섞지 않는다.

## ③ 대안과 기각 이유

1. **`llm_call_log`를 순회하며 애플리케이션에서 groupingBy 집계** — 전량을 애플리케이션 메모리로 끌어와 Java `Collectors.groupingBy`로 집계. 기각: 레포/호출 수가 늘면 결국 테이블 풀스캔+전송을 리포트를 볼 때마다 반복하는 것과 같다(리포트는 "언제든 다시 조회 가능"해야 하므로 매 호출이 O(N) 전송이면 안 됨). DB가 이미 GROUP BY/SUM에 최적화돼 있으니 그쪽에 맡기는 게 맞다 — CLAUDE.md의 N+1/무거운 재분석 금지 정신과 같은 이유로 기각.
2. **네이티브 SQL(`@Query(nativeQuery=true)`)** — 기각: 이 프로젝트는 JPQL(`CodeChunkRepository`의 코사인 검색 등)을 이미 표준으로 쓰고, 이번 집계는 pgvector 같은 DB 전용 연산자가 필요 없는 평범한 GROUP BY/SUM이라 JPQL로 충분하다. 네이티브로 갈 이유(HQL이 표현 못 하는 연산)가 없다.
3. **별도 `cost_report` 요약 테이블을 두고 배치/스케줄러로 미리 집계** — 기각: v0 규모(단일 사용자, 레포 수십·호출 수백 단위)에서 라이브 GROUP BY 쿼리는 밀리초 단위로 끝난다. 별도 테이블은 "쓰기 시점과 리포트 시점의 정합성"이라는 새 문제(캐시 무효화)를 만드는 오버엔지니어링. 트래픽이 실제로 문제가 되면 그때 캐싱/구체화 뷰(materialized view) 검토.
4. **나이브 대비 절감률을 API 필드로 노출(`savingsPercent` 등)** — 위 ②에서 이미 기각 이유 설명(허수 금지, 실측/추정 혼동 방지).
5. **`purpose`를 enum으로 리팩터링한 뒤 리포트** — 기각: 기존 `LlmCallLog.purpose`가 `String`이고 4개 서비스 클래스가 리터럴로 쓰고 있음(`FileIndexWriter`, `HierarchicalSummaryIndexWriter`(×2), `EmbeddingIndexWriter`, `MaterialWriter`(×2)). 이번 슬라이스는 "리포트 추가"지 "기존 필드 리팩터링"이 아니다 — 무관한 파일 다수를 건드리는 건 스코프 초과. 인덱싱/생성 분류는 리포트 서비스 안의 `Set<String>` 상수 2개로 충분하고, 미래에 새 purpose가 추가돼도(둘 중 어디에도 안 속하면) 죽지 않고 그냥 두 버킷 합계에서 빠질 뿐 — 이것도 "모르면 죽이지 않고 조용히 제외" 원칙(§④에서 리스크로도 다룸).
6. **레포별 리포트를 `GET /reports/cost?repositoryId=` 쿼리 파라미터로 통합** — 기각(사소): `/repositories/{id}/materials`가 이미 확립한 "레포 리소스 하위 경로" 컨벤션을 따르는 게 `RepositoryController`/`MaterialController`와 일관적이고, 404(레포 없음) 처리도 경로 변수 쪽이 REST 관용에 더 맞는다.

## ④ 위험과 비용 영향

- **신규 LLM 호출: 0.** 순수 DB 읽기(`llm_call_log`, `learning_material` SELECT만). CLAUDE.md §2 "LLM 호출 추가 전 물어볼 것" 해당 없음 — 그대로 명시.
- **estimated_cost는 근사치, 실비용 아님** — 기존에 이미 알려진 두 가지 방향의 오차를 리포트/문서에서 명시:
  - **과다 추정 가능성**: 프롬프트 캐시 히트 시 실제 청구는 캐시 읽기 단가(더 저렴)인데 `LlmCostCalculator`는 캐시 유무를 모르고 일반 input 단가로 계산(W4c backlog에 이미 기록된 한계, `cache_creation_input_tokens`/`cache_read_input_tokens` 미파싱).
  - **과소 추정/누락 가능성**: 가격표에 없는 모델·pre-W4c 레코드는 `estimated_cost IS NULL`(0으로 안 잡힘, 그냥 집계에서 빠짐 — `unpricedCallCount`로 노출). `GenerationService`의 `chunks.isEmpty()` 예외 경로에서는 그 호출이 로그 자체가 없음(§①에서 설명).
  - **완화**: 응답 필드명에 `estimated`를 명시(`totalEstimatedCostUsd`), `unpricedCallCount`를 함께 반환해 "이 숫자가 전체를 커버 못 할 수 있다"를 스스로 드러냄. `docs/decisions.md`에도 "estimated_cost는 스냅샷 단가 기반 근사이며 실제 청구서와 다를 수 있다"를 한 줄로 명시.
- **인증 없는 v0에서 비용/토큰수 노출** — 이 엔드포인트는 GET, 부작용 없음(read-only)이라 데이터 변조·삭제 위험은 없다. 하지만 prod에 인증이 전혀 없으므로(GitHub OAuth는 Phase 1, backlog 확인) 이 리포트는 인터넷에 공개된 누구나 호출 가능 — 토큰 사용량·추정 비용이라는 **사업적으로 민감할 수 있는 숫자**가 노출된다.
  - **비교 기준**: 이미 `GET /repositories/{id}`(상태), `GET /repositories/{id}/materials/{id}`(생성된 학습자료 **본문 전체**)가 인증 없이 공개돼 있다 — 이번 리포트가 노출하는 정보(집계된 숫자)는 이미 공개된 학습자료 본문보다 오히려 덜 민감하다. 즉 **새로운 카테고리의 노출을 만드는 게 아니라 기존 v0 신뢰 모델(단일 신뢰 사용자, 무인증) 위에 얹히는 것**.
  - **소스 코드 유출과는 무관**: 원본 코드는 애초에 DB에 없고(CLAUDE.md §2), 이 리포트는 코드는커녕 파일 경로도 반환하지 않는다(토큰 수·모델명·달러 금액·purpose 라벨뿐).
  - **prod 노출 범위**: `application-prod.yml`이 이미 Spring Actuator는 `health`만 노출하도록 잠가뒀지만, 이건 Actuator가 아니라 애플리케이션 `@RestController` 엔드포인트라 그 설정과 무관하게 항상 열려 있다 — 새 리스크는 아니지만(다른 컨트롤러도 전부 이렇다) 명시적으로 짚어야 할 부분. **완화는 이번 슬라이스 스코프 밖**(인증 자체가 Phase 1) — 대신 `docs/backlog.md`에 "[Phase 1] 인증 붙을 때 리포트 엔드포인트도 함께 잠글 것" 한 줄 추가 예정(구현 단계에서).
- **성능**: `llm_call_log`/`learning_material` 모두 현재 규모(수십~수백 행)에서 GROUP BY 비용 무시 가능. `repository_id` FK 컬럼엔 이미 인덱스가 있어(다른 리포지토리들의 `WHERE sf.repository.id = :id` 패턴이 이미 이 인덱스에 의존) 스코프 쿼리도 인덱스 탐색. 행 수가 수만 단위로 커지면 `created_at` 범위 필터(예: "최근 30일" 파라미터)를 추가하는 걸 검토할 수 있지만, **v0에서 선제 도입하지 않는다**(오버엔지니어링 — 필요해지면 그때 파라미터 추가).
- **동시성**: 읽기 전용이라 커넥션풀 고갈·경쟁 조건 해당 없음. 커넥션 하나를 짧게 잡고 반환하는 일반 SELECT 4개.

## ⑤ 신규 의존성

**없음.** Spring Data JPA(`@Query` + `SELECT new`), Spring Web만 사용 — 둘 다 이미 프로젝트에 있음.

## ⑥ 테스트 계획 (실토큰 0)

모든 테스트가 `llm_call_log`/`learning_material`에 **직접 fixture row를 심어서** 집계 쿼리·분류 로직만 검증한다. 실제 Anthropic/Voyage 호출은 전혀 없음.

1. **`LlmCallLogRepositoryTest`(신규, Testcontainers)** — `CodeChunkRepositoryTest`와 같은 패턴(`@SpringBootTest` + `TestcontainersConfiguration`):
   - 여러 레포·여러 purpose·여러 model로 `LlmCallLog` row를 저장한 뒤 `aggregateByPurpose(null)`이 purpose별 COUNT/SUM을 정확히 반환하는지.
   - `estimatedCost = null`인 row를 섞어서 `COUNT(l) != COUNT(l.estimatedCost)`이 되는지(unpriced 개수 파생 검증), `SUM`이 null을 무시하는지.
   - `aggregateByPurpose(repositoryId)`가 다른 레포의 row를 섞어도 그 레포만 필터링하는지(cross-repository 격리 — `LearningMaterialRepository`의 기존 `findByIdAndRepositoryId` 테스트와 같은 톤).
   - `aggregateByModel(...)`도 동일 패턴 한 벌.
2. **`CostReportServiceTest`(신규, 단위 테스트 — Mockito)** — `LlmCallLogRepository`/`LearningMaterialRepository`/`RepositoryRepository`를 목으로 대체, 미리 만든 `PurposeCostAggregate`/`ModelCostAggregate` 리스트를 리턴하게 설정하고:
   - 인덱싱 4종 vs 생성 2종 분류가 맞는지(각 버킷 합계).
   - `materialCount = 0`일 때 `avgGenerationCostPerMaterialUsd`가 예외 없이 `null`인지(0으로 나누기 방어).
   - 미분류 purpose(예: 테스트용 `"UNKNOWN_FUTURE_PURPOSE"`)가 들어와도 예외 없이 `byPurpose`엔 나타나되 두 버킷 합계에선 조용히 빠지는지(§③ 5번 기각 이유와 짝).
   - 전부 unpriced인 경우 `totalEstimatedCostUsd = null`이면서 `unpricedCallCount = totalCalls`인지.
3. **`CostReportControllerTest`(신규, `@WebMvcTest` — `MaterialControllerTest`와 동일 패턴)** — `CostReportService`를 `@MockBean`으로 대체:
   - `GET /reports/cost` 200 + JSON 필드 존재 확인.
   - `GET /repositories/{id}/cost` 존재하는 id → 200, 존재하지 않는 id(서비스가 `RepositoryNotFoundException` 던지도록 스텁) → 404(기존 `ApiExceptionHandler` 매핑 재사용 확인).
4. **회귀**: `./gradlew test` 전체 그린 유지가 커밋 전 필수 검증(CLAUDE.md §2). 새 테스트가 기존 Testcontainers 스위트 기동 방식(`TestcontainersConfiguration`)을 그대로 재사용하므로 별도 인프라 설정 불필요.

## ⑦ 구현 스케치 (코드 아님 — 파일 목록·시그니처 계획)

```
src/main/java/com/codelearn/
  repository/
    LlmCallLogRepository.java        # + aggregateByPurpose(Long), aggregateByModel(Long)
    PurposeCostAggregate.java        # record: purpose, calls, pricedCalls, inputTokens, outputTokens, costUsd(nullable)
    ModelCostAggregate.java          # record: model, calls, costUsd(nullable)
    LearningMaterialRepository.java  # + countByRepositoryId(Long) (파생 메서드 1줄 추가)
  service/
    CostReportService.java           # buildGlobalReport(), buildRepositoryReport(Long)
                                      # - INDEXING_PURPOSES / GENERATION_PURPOSES 상수 Set<String>
                                      # - repositoryId=null 이면 repositoryRepository.count()도 채움
                                      # - repositoryId!=null 이면 존재 확인 후 RepositoryNotFoundException
  web/
    CostReportController.java        # GET /reports/cost, GET /repositories/{id}/cost
    dto/
      CostReportResponse.java        # record: repositoryId, repositoryCount, totalCalls,
                                      #   totalEstimatedCostUsd, unpricedCallCount,
                                      #   byPurpose: List<PurposeCostItem>, byModel: List<ModelCostItem>,
                                      #   indexing: CostBucket, generation: CostBucket,
                                      #   materialCount, avgGenerationCostPerMaterialUsd
      PurposeCostItem.java           # record: purpose, calls, inputTokens, outputTokens, costUsd
      ModelCostItem.java             # record: model, calls, costUsd
      CostBucket.java                # record: purposes(List<String>), calls, costUsd

docs/
  decisions.md                       # 신규 — "$1 → $X" 서사 서술, 이번 리포트 실측값 인용
```

구현 단계에서 실제로 리뷰 대상이 될 파일은 이 목록 그대로일 예정이며, 기존 파일 중 수정은 `LlmCallLogRepository`(메서드 추가)·`LearningMaterialRepository`(파생 메서드 1줄) 두 곳뿐이다. 나머지 4개 도메인/서비스/설정 파일은 건드리지 않는다.

## 구현 로그 (사후, 2026-07-21)

리뷰(`docs/reviews/week6-cost-report.md`, 심각 0/보통 0/미약 3)와 qa-tester 감사를 모두 통과한 뒤 남기는 "왜" 기록. 설계 자체는 위 문서와 거의 그대로 구현됐으므로(엔드포인트 2개, 쿼리 2개, 스키마 공유 DTO), 여기서는 설계와 실제 구현/검증 사이에 새로 드러난 것만 적는다.

1. **최종 채택 형태는 설계 그대로.** `GET /reports/cost` + `GET /repositories/{id}/cost`가 `CostReportResponse` 하나를 공유하고(`repositoryId`/`repositoryCount`로 스코프만 구분), `LlmCallLogRepository.aggregateByPurpose`/`aggregateByModel`가 `purpose`/`model`로 각각 GROUP BY해 요청당 쿼리 4개(글로벌: purpose 집계·model 집계·`learningMaterialRepository.count()`·`repositoryRepository.count()`, 레포 스코프: `existsById` 대신 count 하나)로 고정됨을 리뷰가 코드로 재확인했다 — N+1 없음. purpose 6종(`FILE_SUMMARY`/`MODULE_SUMMARY`/`REPO_SUMMARY`/`EMBEDDING` = 인덱싱, `QUERY_EMBEDDING`/`GENERATION` = 생성)의 `Set<String>` 상수 분류, `avgGenerationCostPerMaterialUsd` = 생성 버킷 합 ÷ material 수(0분모 방어)도 설계와 동일. 나이브 대비 절감률(`savingsPercent` 등)은 애초에 API에 넣지 않고 서사를 `docs/decisions.md`로 분리하기로 한 결정도 그대로 지켜졌다. 신규 의존성 0, 신규 LLM 호출 0 — 둘 다 CLAUDE.md §2 승인 대상이 아니었던 그대로.

2. **리뷰·QA에서 확정된 사실.** 리뷰는 심각 0/보통 0/미약 3건뿐이었다 — ① `purpose` 문자열 리터럴 기반 분류는 컴파일 타임 보증이 없다(설계 §③.5에서 이미 인지하고 기각한 트레이드오프, "미분류 purpose는 조용히 두 버킷에서만 빠지고 죽지 않는다"가 테스트로 커버돼 있어 재작업 대상 아님), ② 비인증 노출은 `GET /repositories/{id}/materials/{id}`(학습자료 본문 전체)가 이미 무인증 공개돼 있는 것과 같은 카테고리(새 리스크 아님, backlog에 Phase 1 항목으로 기등록), ③ `@PathVariable Long id` 비숫자 입력 시 500은 `RepositoryController`도 이미 갖고 있는 기존 공유 패턴이라 이번 슬라이스가 새로 만든 결함이 아니다. 세 건 모두 재작업 없이 그대로 승인됐다.
   qa-tester가 테스트 9개를 추가해 233개 그린으로 마무리됐다(`CostReportServiceTest` +7, `LlmCallLogRepositoryTest` 기존 커버리지 보강 포함). 그중 실질적으로 값어치가 있었던 건 `averagePerMaterial`의 가드 `materialCount == 0 || generationCostUsd == null` 중 **두 번째 분기**(material은 있는데 generation 버킷 비용이 null인 경우)였다 — 기존 테스트는 전부 `materialCount == 0` 쪽만 건드리고 있어서 이 분기가 assert 없이 그냥 통과만 되는 상태였는데, `avgGenerationCostPerMaterialIsNullWhenThereAreMaterialsButNoGenerationCostYet`/`...OnARepositoryScopedReportEvenWhenGenerationCallsExist` 두 테스트로 글로벌/레포 스코프 양쪽에서 따로 잡았다. 그 외 unpriced 다중 purpose 누적이 단일 row에서만 파생되지 않는지(`unpricedCallCountSumsAcrossMultiplePurposesNotJustFromASinglePurpose`), 대용량 합산이 int4(`~21억`)를 넘는지(`aggregateByPurposeSumsLargeTokenCountsAndCostsWithoutOverflowOrTruncation` — `inputTokens`/`outputTokens`를 `Long`으로 매핑한 게 설계대로 정확히 동작함을 실DB로 확인), 빈 응답에서 null 필드가 JSON에 실제로 안 나가는지(`@WebMvcTest`의 `jsonPath(...).doesNotExist()`)까지 커버됐다.

3. **`docs/decisions.md`에 각인된 사실.** 이번 리포트가 반환하는 실측값(인덱싱 ≈$0.02, 생성 ≈$0.05, 합 ≈$0.072)이 `docs/costs.md`에 사람이 직접 기록해 둔 2026-07-21 W5 첫 실제 검증 값과 정확히 일치함을 리뷰가 교차 대조했다. "나이브 관찰(비측정, 서술) vs 실측(DB 집계)"을 문서 안에서도 표/문단으로 명확히 분리해 둔 게, 두 신뢰도가 다른 숫자를 섞지 않는다는 설계 결정(§②)이 문서 레벨에서도 무너지지 않았음을 뜻한다 — 면접 서사로 방어 가능한 형태임을 리뷰에서 확인받았다.

4. **남은 후속은 backlog로 이관.** 리뷰가 제안한 비차단 후속(purpose enum화, `@PathVariable` 비숫자 400 매핑, 호출 행 수만 단위 시 `created_at` 범위 필터)과 qa-tester가 지적한 "테스트 병렬화를 켜면 `LlmCallLogRepositoryTest`의 global-scope 테스트가 쓰는 `System.nanoTime()` 라벨 격리 주석을 실제 병렬 실행 조건에 맞게 재검증해야 한다"는 지적을 `docs/backlog.md` "Week 6에서 나온 후속(비차단) — `docs/design/week6-cost-report.md`" 절에 이어서 추가했다(기존 "[Phase 1] 리포트 엔드포인트 잠금" 항목과 중복 없이).
