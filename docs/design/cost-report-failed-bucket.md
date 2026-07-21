# 비용 리포트 개선: 예방(청크 없음 낭비 차단) + 가시화(failed 버킷) (설계)

`docs/design/generation-failure-handling.md`(PR #12)의 직접 후속 슬라이스. main HEAD `4672850`
기준. WORKFLOW §3 형식.

## ① 기능

PROJECT_SPEC Week 6 "안정화 + 비용 리포트" 스코프. 두 가지를 묶는다 — 둘 다 작지만 서로 관련
있고("실패 비용을 줄이기" ↔ "줄이지 못한 실패 비용을 보여주기"), 같은 파일들(`GenerationService`,
`CostReportService`, 프론트 비용 카드)을 건드리므로 한 슬라이스로 진행.

1. **예방** — `GenerationService.generate`가 청크가 아예 없는 레포에서도 Voyage 쿼리 임베딩을
   **먼저 쓰고** 나서야 `NoIndexedContentException`(409)을 던지는 낭비를 없앤다. 임베딩 호출 전에
   싼 존재 체크를 넣어 청크가 없으면 그 자리에서 바로 막는다.
2. **가시화** — 직전 슬라이스(PR #12)가 실패 경로에도 `llm_call_log`를 `_FAILED` 접미사 purpose로
   기록하게 했지만, `CostReportService`의 명명 버킷(`indexing`/`generation`)이 정확매칭이라
   `_FAILED`를 아무 데도 안 담는다 — `totalEstimatedCostUsd`엔 있는데 명명 버킷 어디에도 없어
   "총합 = 버킷 합"이 안 맞는다(`docs/backlog.md` 143행, 리뷰 발견 #1 그대로). 이번에 `failed`
   버킷을 신설해 명시적으로 보여준다.

**HTTP 상태·예외 타입 변경 없음**(여전히 409/`NoIndexedContentException`), **API 계약 변경
있음**(`CostReportResponse`에 `failed` 필드 추가 — additive, 기존 필드 제거/이름변경 없음).

## ② 방법

### A. 예방 — 임베딩 호출 전 존재 체크

`CodeChunkRepository`에 아래 메서드 추가:

```java
/**
 * Cheap existence check (design doc cost-report-failed-bucket.md §②A) — used by
 * GenerationService BEFORE spending a Voyage query-embedding call to find out whether
 * this repository has any RAG content at all. Mirrors findNearestByRepository's own
 * WHERE clause (embedding IS NOT NULL) so a "yes" here guarantees that query can find at
 * least one candidate. A plain @Query boolean expression, not COUNT(*) -- Hibernate/HQL
 * compiles "count(c) > 0" to a short-circuiting exists-style plan, cheaper than counting
 * every row.
 */
@Query("SELECT COUNT(c) > 0 FROM CodeChunk c "
        + "WHERE c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL")
boolean existsEmbeddedByRepositoryId(@Param("repositoryId") Long repositoryId);
```

`GenerationService.generate`에서 상태 체크(`READY` 확인) 직후, `try` 블록 진입(=첫 네트워크 호출)
**전에** 삽입:

```java
if (repository.getStatus() != RepositoryStatus.READY) {
    throw new RepositoryNotReadyException(repositoryId, repository.getStatus());
}
if (!codeChunkRepository.existsEmbeddedByRepositoryId(repositoryId)) {
    throw new NoIndexedContentException(repositoryId);
}
```

이 체크는 `try` 블록 **밖**에 둔다 — 이 시점까지 과금된 호출이 전혀 없으므로
`materialWriter.writeFailedCallLogs(...)`로 기록할 것도 없다(빈 실패 로그를 만드는 헛수고를
피함). `RepositoryNotReadyException` 체크와 나란히, 두 개 다 "이 요청을 시작하기 전에 이미 알 수
있는 사전조건 실패"라는 같은 성격.

**라인 91의 사후 `chunks.isEmpty()` throw는 유지한다** (제거하지 않음). 근거:
- 두 호출(`existsEmbeddedByRepositoryId` 체크와 `findNearestByRepository`) 사이에는
  트랜잭션이 없다(R9, "느린 외부 호출은 트랜잭션 밖" 원칙 — 이 둘 사이에 Voyage 호출이 끼어 있어
  더더욱 하나의 트랜잭션으로 묶을 수 없다). 그 사이에 **같은 레포의 재인덱싱이 동시에 진행되며
  청크를 삭제**하면(`CodeChunkRepository.deleteBySourceFileId`, 파일 재청킹 시 호출됨) 존재
  체크는 통과했지만 실제 nearest 조회는 빈 리스트를 반환하는 진짜 레이스가 가능하다 — 드물지만
  0이 아니다.
- 두 throw 모두 동일한 `NoIndexedContentException`/409이므로 사용자에게 보이는 동작은 완전히
  같다. 사후 체크를 지우면 얻는 이득은 코드 두 줄뿐이고, 잃는 것은 "레이스로 빈 프롬프트가
  Sonnet에 나가는" 이론적 가능성을 막는 마지막 방어선이다 — 남겨두는 쪽이 위험 대비 비용이 낮다.
- 코드에 근거 주석을 남긴다(레이스 시나리오 명시).

**"낭비 0"의 의미**: 청크가 하나도 없는 레포에 대한 생성 요청은 이제 Voyage API를 아예 호출하지
않는다(`voyageEmbeddingClient` 자체가 `verifyNoInteractions`). 청크가 하나라도 있는 레포는
기존과 완전히 동일한 경로(존재 체크 통과 → 임베딩 → nearest 조회, 항상 ≥1건).

### B. 가시화 — `failed` 버킷

`CostReportService.bucketFor`를 정확매칭 `Set<String>` 대신 **술어(`Predicate<String>`)를
받는 단일 메서드**로 일반화 — 오버로드 두 개를 만들지 않고 기존 호출부만 람다로 바꾼다(중복
최소화, 설계 지시사항 그대로):

```java
private static CostBucket bucketFor(List<PurposeCostAggregate> byPurpose, Predicate<String> classifier) {
    List<String> purposes = new ArrayList<>();
    long calls = 0;
    BigDecimal cost = null;
    for (PurposeCostAggregate aggregate : byPurpose) {
        if (classifier.test(aggregate.purpose())) {
            purposes.add(aggregate.purpose());
            calls += aggregate.calls();
            cost = addNullable(cost, aggregate.costUsd());
        }
    }
    return new CostBucket(purposes, calls, cost);
}
```

호출부:

```java
CostBucket indexing = bucketFor(byPurpose, INDEXING_PURPOSES::contains);
CostBucket generation = bucketFor(byPurpose, GENERATION_PURPOSES::contains);
CostBucket failed = bucketFor(byPurpose, purpose -> purpose.endsWith("_FAILED"));
```

`INDEXING_PURPOSES`/`GENERATION_PURPOSES`는 정확매칭 Set이라 `_FAILED` 접미사 문자열
(`QUERY_EMBEDDING_FAILED`, `GENERATION_FAILED`)을 절대 포함하지 않으므로 세 버킷은 서로 겹치지
않는다(`indexing`/`generation`은 성공 호출만, `failed`는 실패 호출만). 접미사 술어를 쓰는 이유:
미래에 Haiku 3클라(`FILE_SUMMARY_FAILED` 등, `docs/backlog.md`에 이미 후속 항목으로 존재)가 같은
`_FAILED` 컨벤션을 따르면 이 서비스를 다시 안 고쳐도 자동으로 `failed` 버킷에 합류한다.

`CostReportResponse`에 `CostBucket failed` 필드 추가(순서: `indexing`, `generation`, `failed`
바로 뒤, `materialCount`/`avgGenerationCostPerMaterialUsd` 앞), `build()`의 생성자 호출 갱신,
Javadoc에 "실패로 소모된(자료 생성 없이 과금된) 비용" 설명 추가.

`totalEstimatedCostUsd`/`unpricedCallCount`는 이미 `byPurpose` 전체를 순회해 계산하므로
무변경(`_FAILED` 행은 이미 포함돼 있었음).

### C. 프론트

- `frontend/src/api/types.ts`의 `CostReportResponse`에 `failed: CostBucket;` 추가(백엔드
  필드 순서 그대로 `generation` 다음).
- `RepositoryDetailPage.tsx` 비용 카드에 "실패로 날린 비용" 항목 추가, **`costState.data.failed.calls
  > 0`일 때만 렌더** — 기존 `costCard`/`costItem`/`costLabel`/`costValue` 클래스와
  `formatUsd` 재사용, 새 CSS 없음(4열 그리드에 조건부 5번째 항목이 추가되는 것뿐, 실패가 없는
  레포에선 카드 모양이 기존과 완전히 동일).

## ③ 대안과 기각 이유

1. **사후 `chunks.isEmpty()` throw 제거** — §②A에서 기각. 재인덱싱과의 레이스(트랜잭션 없이
   두 호출 사이 시간차 존재) 대비 마지막 방어선을 코드 두 줄 절약을 위해 지울 이유가 없다. 동일
   예외/상태라 사용자에게 보이는 차이도 없다.
2. **`failed` 버킷: 접미사 술어 대신 명시적 `Set.of("QUERY_EMBEDDING_FAILED",
   "GENERATION_FAILED")`** — 기각. 지금 당장은 둘 다 동일 결과지만, `bucketFor`를 정확매칭
   전용으로 유지한 채 이 Set만 추가하면 미래에 Haiku `*_FAILED` purpose가 추가될 때마다
   `CostReportService`를 또 고쳐야 한다(정확히 직전 슬라이스가 남긴 "리포트가 자동으로 못
   따라옴" 문제의 재발). 술어 버전은 접미사 컨벤션만 지키면 코드 변경 없이 자동 합류 — 구현
   비용은 거의 같은데 유지보수 이득이 크다.
3. **`bucketFor` 오버로드(Set용 하나 + 접미사용 하나 별도 메서드)** — 기각. 로직이 "purpose
   문자열 하나가 조건을 만족하면 버킷에 담는다"로 완전히 동일해 `Predicate<String>` 파라미터
   하나로 합치는 쪽이 중복이 없다. 호출부에서 `Set::contains`/람다로 조건만 바꿔주면 됨.
4. **"실패로 날린 비용" 줄을 항상 표시(값이 0이어도)** — 기각. 정상적으로 돌아가는 대다수
   레포는 `failed.calls == 0`일 것이므로 매번 "$0.0000"짜리 줄을 보여주는 건 잡음이다.
   `calls > 0`일 때만 렌더해 "뭔가 실패해서 돈이 샜다"는 신호가 있을 때만 눈에 띄게 한다 —
   `errorMessage`가 `status === 'FAILED'`일 때만 보이는 것과 같은 패턴(기존 컨벤션과 일관).
5. **예방 체크를 `try` 블록 안(첫 줄)에 넣고 실패 로그 경로도 타게 하기** — 기각. 이 시점엔
   과금된 호출이 전혀 없어 `writeFailedCallLogs`가 아무것도 안 쓰는 빈 호출이 된다. `try` 밖의
   `RepositoryNotReadyException` 체크와 나란히 두는 게 "사전조건 검사는 사전조건 검사끼리"로
   더 읽기 쉽고, 불필요한 트랜잭션 진입도 없다.

## ④ 위험 · 완화

| 위험 | 영향 | 완화 |
|---|---|---|
| **PR #12(직전 슬라이스)가 추가한 "청크 없음 → `QUERY_EMBEDDING_FAILED` 1행 기록" 테스트와 충돌** | `GenerationServiceTest.generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet`가 현재 "Voyage 임베딩이 성공하고 그 비용이 `QUERY_EMBEDDING_FAILED`로 기록된다"를 검증 중인데, 예방 체크를 넣으면 Voyage 자체를 안 부르므로 이 테스트는 실패(주석·verify·mock 전부 낡음) | 이 테스트를 **의도된 개선**으로 갱신: `voyageEmbeddingClient` `verifyNoInteractions`로 바꾸고, `llm_call_log` 행이 0개임을 검증, `NoIndexedContentException`은 그대로 유지. 테스트 주석에 "이건 회귀가 아니라 낭비 제거"라고 명시(§⑥) |
| 존재 체크와 nearest 조회 사이 레이스(재인덱싱이 동시에 청크 삭제) | 이론상 존재 체크는 통과했는데 nearest가 빈 리스트 반환 가능 | §②A에서 이미 결정: 사후 `chunks.isEmpty()` throw를 방어적으로 유지 — 동일 예외라 사용자 영향 없음 |
| `existsEmbeddedByRepositoryId`가 매 생성 요청마다 도는 추가 쿼리 1개 | 쿼리 수 +1(기존 대비) | 인덱스(`idx_code_chunk_source_file`/`sf.repository.id` 경로, `findNearestByRepository`가 이미 같은 WHERE 절로 인덱스 탐 것과 동일 컬럼) 커버, `COUNT(c) > 0`는 첫 매치에서 조기 종료 가능한 형태 — v0 스케일에서 무시 가능한 비용. 반대급부로 청크 없는 레포에 대해선 Voyage 네트워크 호출 자체(수백ms~초 단위)를 절약하므로 순이득 |
| `CostReportResponse`에 필드 추가 = API 계약 변경 | 프론트가 새 `failed` 필드를 안 읽으면 무해(additive)하지만, 백엔드만 먼저 배포되면 프론트 타입이 낡은 상태로 컴파일은 되지만 필드 누락 | 이번 슬라이스에서 백엔드+프론트를 함께 갱신(같은 커밋 범위) — 배포 시차 이슈는 v0 단일 배포물(React가 Spring Boot에 서빙됨, `week6-frontend-react.md`)이라 실질적으로 발생 안 함 |
| `Predicate<String>` 파라미터로 바꾸며 기존 `INDEXING_PURPOSES`/`GENERATION_PURPOSES` 버킷 분류가 실수로 달라질 위험 | 리팩터 중 정확매칭 의미가 깨지면 기존 리포트 숫자가 틀어짐 | 기존 `CostReportServiceTest`의 인덱싱/제네레이션 버킷 테스트가 전부 회귀 기준(변경 없이 그대로 통과해야 함) — §⑥ |

## ⑤ 신규 의존성

**0.** `java.util.function.Predicate`는 표준 라이브러리. 새 라이브러리·스키마 변경 없음
(`llm_call_log.purpose`는 이미 자유 문자열, `code_chunk`/`llm_call_log` 테이블 구조 무변경).
**신규 LLM 호출 0** — 오히려 청크 없는 레포에 대해 Voyage 호출을 하나 줄인다.

## ⑥ 테스트 계획 (실토큰 0)

**`CostReportServiceTest` 확장**
- `_FAILED` 접미사 purpose(`QUERY_EMBEDDING_FAILED`, `GENERATION_FAILED`)가 `failed` 버킷에만
  잡히고 `indexing`/`generation`엔 안 잡히는지.
- 임의의 `X_FAILED` purpose(Haiku 미래분 시뮬레이션, 예: `FILE_SUMMARY_FAILED`)도 술어 매칭으로
  `failed`에 합류하는지 — 명시적 Set이 아님을 실제로 검증하는 케이스.
- 실패 로그가 전혀 없을 때 `failed` 버킷이 비어있는지(`costUsd` null, `calls` 0).
- `totalEstimatedCostUsd`엔 `_FAILED` 비용이 여전히 포함되는지(기존 동작 회귀 확인).
- 기존 인덱싱/제네레이션 버킷 테스트는 전부 무변경으로 통과해야 함(리팩터 회귀 기준).

**`CostReportControllerTest` 갱신**
- 4개 테스트의 `new CostReportResponse(...)` 호출부에 `failed` 인자 추가(컴파일 요구사항).

**`GenerationServiceTest` 갱신 + 신규**
- `generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet` 갱신: Voyage
  `verifyNoInteractions`, `NoIndexedContentException` 유지, `llm_call_log` 0행. 주석으로
  "의도된 개선(낭비 제거), 회귀 아님" 명시.
- 신규: 청크는 있지만 전부 `embedding IS NULL`(임베딩 백필 전) 레포 — 기존 동작 그대로
  `NoIndexedContentException`(예방 체크가 `embedding IS NOT NULL` 조건까지 정확히 반영하는지
  확인, 청크 row는 있지만 값은 없는 케이스를 놓치지 않는지가 핵심).
- 회귀: 청크가 있는 정상 경로 테스트들(이미 존재)이 예방 체크 추가 후에도 그대로 통과하는지.

**프론트 (`RepositoryDetailPage.test.tsx`)**
- `readyCost` 픽스처에 `failed: { purposes: [], calls: 0, costUsd: null }` 추가(컴파일
  요구사항, 기존 테스트들의 암묵적 "미표시" 케이스가 됨).
- 신규: `failed.calls > 0`인 별도 픽스처로 렌더 → "실패로 날린 비용" 텍스트와 금액이 보이는지.
- 신규: `failed.calls === 0`(기본 `readyCost`)일 때 해당 텍스트가 없는지 명시적 assertion.

## ⑦ 단계 (승인 후)

1. `CodeChunkRepository.existsEmbeddedByRepositoryId` 추가.
2. `GenerationService.generate`에 예방 체크 삽입, 사후 체크 유지 근거 주석 추가.
3. `CostReportService.bucketFor`를 `Predicate<String>` 버전으로 일반화, `failed` 버킷 추가.
4. `CostReportResponse`에 `failed` 필드 추가, Javadoc 갱신.
5. `frontend/src/api/types.ts`, `RepositoryDetailPage.tsx` 갱신.
6. §⑥ 테스트 전부 작성/갱신.
7. `./gradlew test --max-workers=1` + `cd frontend && npx vitest run` 그린 확인.
8. 구현 로그는 리뷰(agent-b-reviewer) 통과 후 이 문서에 append.

---

## 구현 로그 (2026-07-21)

설계대로 구현 완료. main `4672850` 기준(커밋 전 상태). 설계에서 벗어나거나 구현 중 판단이 필요했던
지점만 기록.

- **`existsEmbeddedByRepositoryId`를 `COUNT(c) > 0` HQL 표현식으로 구현**: Hibernate 6(hibernate-vector
  6.5.3, 이 프로젝트가 이미 씀)이 HQL select 절의 비교식(`COUNT(c) > 0`)을 boolean으로 그대로
  반환하는 걸 지원해, `findNearestByRepository`가 이미 도는 것과 동일한 `sf.repository.id = ...
  AND c.embedding IS NOT NULL` WHERE 절을 그대로 재사용할 수 있었다. Spring Data 파생 쿼리
  (`existsBySourceFileRepositoryIdAndEmbeddingIsNotNull`)도 검토했으나, 이 리포지토리의 다른 모든
  커스텀 메서드가 `@Query` + Javadoc 컨벤션을 따르고 있어 일관성을 위해 명시적 `@Query`를 선택.
- **예방 체크의 위치: `try` 블록 밖, `RepositoryNotReadyException` 체크 바로 다음** — 설계
  그대로. 이 시점까지 과금된 호출이 없어 `writeFailedCallLogs`에 넘길 것도 없으므로, 다른
  사전조건 검사와 나란히 두는 게 가장 읽기 쉬웠다.
- **사후 `chunks.isEmpty()` throw는 설계대로 유지** — 레이스 컨디션(재인덱싱이 동시에 청크를
  지우는 경우) 방어. 코드에 근거 주석 남김.
- **직전 슬라이스(PR #12) 테스트와의 실제 충돌 지점이 설계 예상보다 2개 더 있었음**: 설계 문서가
  명시한 `generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet` 외에도,
  `generateWhenQueryEmbeddingItselfThrowsAnLlmUpstreamExceptionRecordsOnlyThatRowAndNeverCallsGeneration`와
  `generateWhenQueryEmbeddingItselfThrowsARawRestClientExceptionRecordsNothingAndNeverCallsGeneration`
  이 청크를 하나도 안 만든 채 `voyageEmbeddingClient.embedQuery`가 실패하는 시나리오를 목업하고
  있었다 — 예방 체크가 그 목업 호출 자체에 도달하기 전에 `NoIndexedContentException`으로 선점해
  두 테스트의 "Voyage가 직접 던진 예외가 그대로 전파된다"는 원래 취지를 무력화시켰다. 실제
  `./gradlew test --max-workers=1` 1차 실행에서 이 2건이 실패로 나와서 발견 — 각 테스트에 임베딩된
  청크 1개씩을 추가해 "청크는 있는데 Voyage 호출 자체가 실패하는" 원래 의도된 시나리오로
  복원했다. 회귀가 아니라 예방 체크가 노출한 낡은 테스트 픽스처(청크 없이 Voyage 실패를
  가정했던) 문제.
- **`CostReportService.bucketFor`는 설계대로 `Predicate<String>` 단일 메서드로 일반화** —
  `indexing`/`generation`은 `Set::contains`, `failed`는 `purpose.endsWith("_FAILED")`. 세
  버킷이 서로 배타적임(교집합 없음)을 `failedSuffixedPurposesAreClassifiedIntoTheFailedBucketNotIndexingOrGeneration`
  테스트로 직접 검증.
- **`CostReportResponse` 필드 추가로 인해 컴파일 요구사항으로 4개 위치의 생성자 호출 갱신**:
  `CostReportService.build()`(설계에 포함) 외에, `CostReportControllerTest`의 기존 4개 테스트가
  전부 포지셔널 레코드 생성자를 직접 호출하고 있어 `failed` 인자를 추가해야 컴파일이 됨(설계
  문서에 명시적으로 안 적혀 있었지만 자연스러운 결과). 겸사겸사 `failed` 버킷이 실제 JSON
  응답에 노출되는지 확인하는 신규 컨트롤러 테스트(`repositoryReportSurfacesTheFailedBucketWhenThereAreFailedCalls`)
  1개 추가.
- **프론트 카드 레이아웃 무변경**: `costCard`는 4열 그리드인데 `failed` 항목이 조건부(calls>0)로
  5번째 자리에 추가되므로 CSS 그리드가 자동으로 다음 줄로 넘어간다 — 새 CSS 클래스 추가 없이
  기존 `costItem`/`costLabel`/`costValue` 재사용, 실패 없는 레포는 카드 모양이 기존과 완전히
  동일함을 확인.
- **결과**: 백엔드 `./gradlew test --max-workers=1` 380개 테스트 전부 green(신규/갱신 다수 포함),
  프론트 `npx vitest run` 87개 테스트 전부 green, `npx tsc --noEmit` 타입 오류 0.
- **신규 LLM 호출 0, 신규 의존성 0**(`java.util.function.Predicate`는 표준 라이브러리),
  **스키마 변경 0**(`llm_call_log.purpose`/`code_chunk` 테이블 구조 무변경) — 설계대로 재확인.
  오히려 청크 없는 레포에 대한 생성 요청은 이제 Voyage 호출을 하나 덜 쓴다(순비용 감소).

## 리뷰·QA 반영 마무리 (2026-07-21)

- **리뷰(agent-b-reviewer) 결과: 승인 가능, 블로킹 0, 미약 2건**(`docs/reviews/cost-report-failed-bucket.md`).
  QA(qa-tester)가 커버리지 감사에서 테스트 2건을 추가해 최종 백엔드 **382개**(`./gradlew
  test --max-workers=1`, 0 failures), 프론트 `npx vitest run` **87개** 전부 green으로 확정.
- **미약 #1(`existsEmbeddedByRepositoryId`와 `countEmbeddedByRepositoryId` WHERE절 중복,
  성능 근거 오류) 처리**: 코드는 건드리지 않고(시그니처·동작·쿼리 불변) 주석의 성능 근거만
  정정했다. 기존 주석은 "`COUNT(c) > 0`가 쿼리 자체에서 short-circuit돼 매 행을 세는 것보다
  싸다"고 주장했는데, 이 HQL은 진짜 SQL `EXISTS`나 `LIMIT 1`이 아니라 여전히 매칭 행 전체를
  세는 `count(*) > 0` 형태로 컴파일된다 — 근거가 틀렸다. Javadoc을 "boolean 반환은 순수
  가독성 선택(호출부가 existence만 필요)이지 성능 최적화가 아니며, 진짜 short-circuit 쿼리나
  `countEmbeddedByRepositoryId` 재사용으로의 합류는 backlog의 후속 정리 대상"으로 교체했다.
  두 메서드를 하나로 합치는 리팩터는 이번 슬라이스 범위가 아니므로 하지 않음(`docs/backlog.md`
  신규 항목으로만 남김).
- **미약 #2(`docs/backlog.md` 143행 완료 표시 누락) 처리**: 143행을 기존 완료 항목과 동일한
  `~~취소선~~` + `**완료(날짜, 문서 링크)**` 표기로 갱신하고, 이번 슬라이스가 실제로 해소한
  내용(예: `Predicate` 기반 `failed` 버킷, additive API 필드, 프론트 조건부 노출)을 요약해
  덧붙였다. 미약 #1의 후속 정리 항목도 backlog에 신규 추가.
- **확인**: 주석 정정 후 `./gradlew test --max-workers=1` 재실행 — 382 tests, 0 failures,
  0 errors(주석 변경만이라 예상대로 회귀 없음). 커밋·푸시는 이번 마무리 패스에서도 수행하지
  않음(사용자 지시 대기).
