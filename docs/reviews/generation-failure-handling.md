# 리뷰: 생성 실패 경로 처리 개선

- 리뷰 대상: 미커밋 diff (main `a53d78a` 기준, agent-a-coder 구현)
- 설계 문서: `docs/design/generation-failure-handling.md`
- 리뷰어: agent-b-reviewer
- 검증: `./gradlew test --max-workers=1` — 366 tests, 0 failures/errors (테스트 결과 산출물이 소스 mtime보다 최신임을 확인해 캐시 재사용이 아니라 실제 재실행임을 검증)

## 등급: **승인 가능 (블로킹 없음)**. 보통 1건 + 미약 2건 + 의견 요청 사항 1건(§4).

---

## 1. 코드별 동작 예측 및 이상 여부

### `LlmUpstreamException` / `NoIndexedContentException` (신설)
- 순수 데이터 캐리어. `purpose/model/inputTokens/outputTokens` 전부 nullable, `hasUsage() = model != null` — `LlmCostCalculator`의 "모른다=null" 톤과 일치.
- `NoIndexedContentException` 메시지는 레포 id + 고정 문장뿐, 벤더 정보 없음 → 409 그대로 노출해도 안전. 문제 없음.

### `SonnetGenerationClient`
- usage 추출(`responseModel`/`inputTokens`/`outputTokens`)을 파싱 체크 두 개보다 앞으로 이동. `response == null`이어도 삼항 null-가드로 안전하게 null 처리 — NPE 위험 없음. 실행 추적: `response==null` → 전부 null로 예외 생성 / `content==null||empty` → usage 실어서 `GENERATION_FAILED` / 텍스트 블록 없음 → 동일. 회귀 테스트(`throwsLlmUpstreamExceptionWithNullUsageWhenTheResponseBodyItselfIsMissing` 등 3개)가 세 갈래를 다 커버. 문제 없음.

### `VoyageEmbeddingRestClient.embedQuery`
- `callEmbeddingsApi`가 이미 `response != null`을 보장하므로 `response.usage()` 접근 전에 null 가드 불필요 — 맞게 작성됨. `callEmbeddingsApi` 공용 헬퍼(문서 §②E 권고대로) 미변경 확인 — `embed()`(배치) 쪽 예외 타입 그대로, collateral 없음.

### `GenerationService.generate`
- `queryEmbedding`/`generationResult`를 try 밖에서 `null` 선언 후 try 안에서 대입 → catch에서 그 시점까지 확보된 값만 안전하게 참조. 성공 경로는 try 블록 안에서 `return`으로 끝나 catch 미실행 — **이중 로깅이 코드 구조상 불가능**(설계 §④ 주장 그대로 코드에서 확인됨).
- `catch (RuntimeException failure)`가 메시지/타입을 바꾸지 않고 `writeFailedCallLogs` 호출 뒤 그대로 rethrow — `ApiExceptionHandler`의 매핑 로직에 영향 없음. 확인됨.
- 청크 없음 지점만 `NoIndexedContentException`으로 분리, 나머지(빈 콘텐츠 방어 체크)는 `LlmUpstreamException`으로 승격 — 설계 §A #1 vs #4 분류와 일치.

### `MaterialWriter`
- `write()`/`writeFailedCallLogs()`가 `logQueryEmbedding`/`logGeneration`/`logCallLog` 3단 헬퍼를 공유 — 계산식 중복 0, `MaterialWriterTest`의 cost-parity 테스트(`writeFailedCallLogsComputesTheSameEstimatedCostAsTheSuccessPathWriteForIdenticalInputs`)로 실증. `writeFailedCallLogs`가 `@Transactional`인 것도 설계와 일치.

### `ApiExceptionHandler`
- `NoIndexedContentException`→409(`e.getMessage()` 그대로 노출, 안전), `LlmUpstreamException`/`RestClientException`→502(고정 한국어 문구, `e.getMessage()` 미사용, `log.warn(..., e)`로 원본만 서버 로그) — **설계 §②D 요구사항 정확히 구현**. `MaterialControllerTest`에 원문 미노출을 직접 검증하는 테스트(`not(containsString(...))`) 존재 — 확인 방식도 적절.
- `RestClientException` 전역 502 매핑: 현재 `RestClient` 사용처가 `HaikuFeatureExtractionClient`/`HaikuHierarchicalSummaryClient`/`HaikuSummaryClient`/`SonnetGenerationClient`/`VoyageEmbeddingRestClient`/`LlmRestClientConfig`/`LlmRetryInterceptor`뿐임을 grep으로 직접 확인 — 전부 LLM/임베딩 벤더용, controller에서 직접 쓰는 곳 없음. 인덱싱 쪽 Haiku 클라이언트의 `RestClientException`도 전부 `IndexingService`의 비동기 파이프라인 catch에서 삼켜지고 컨트롤러까지 도달하지 않음(코드로 확인) — "지금은 안전"이라는 설계 주장이 코드와 일치.

---

## 2. 보안/유출 판정 — 안전

- 502 바디: 고정 문구만, `e.getMessage()` 미사용 확인(코드 + 테스트 이중 확인).
- 409 바디: 레포 id + 고정 문장만.
- 원본은 `log.warn(msg, e)`로 서버 로그에만 — 스택트레이스 포함해 원인 추적 가능하되 API 응답엔 안 나감.
- `week6-indexing-status`의 `IndexingFailureMessages` 원칙(정제된 사유는 응답, 원본은 로그)과 톤 일관.
- 하드코딩 키/토큰 없음, 신규 의존성 0, `llm_call_log` 스키마 변경 0(purpose는 기존 자유 문자열 컬럼, 길이 제약 없어 `_FAILED` 접미사로 인한 truncation 위험 없음 — 컬럼 정의 직접 확인).

## 3. 비용 회계 정확성 — 대체로 안전, 후속 이슈 1건 발견 (보통)

- 성공 경로 이중 로깅 없음: 제어흐름상 보장(§1 참조). `generateRecordsBothLlmCallLogRowsWithNullEstimatedCostForUnpricedTestModels` 기존 테스트 재활용으로 회귀 확인 — 설계 의도대로.
- usage 없을 때 정직하게 null 유지 — `writeFailedCallLogsWithNothingAvailableWritesNoRows` 테스트로 확인.
- **[보통] `CostReportService`의 `generation`/`indexing` 버킷이 신규 `_FAILED` purpose를 누락함.** `CostReportService.GENERATION_PURPOSES = Set.of("QUERY_EMBEDDING", "GENERATION")`, `INDEXING_PURPOSES`도 마찬가지로 고정 allowlist인데, 이번 슬라이스가 추가한 `QUERY_EMBEDDING_FAILED`/`GENERATION_FAILED`는 이 목록에 없다. 그 결과:
  - `purposeItems`(원본 GROUP BY 결과, `SELECT ... GROUP BY l.purpose`)에는 새 purpose가 별도 행으로 정상적으로 나타남 — 설계 §②C-5가 말한 "완성형"은 이 레벨에서는 맞음.
  - 하지만 `generation.costUsd`/`indexing.costUsd`(이름 붙은 버킷, `avgGenerationCostPerMaterialUsd` 계산에도 쓰임)는 allowlist 필터링이라 `_FAILED` 비용을 **포함하지 않는다**. `totalEstimatedCostUsd`(전체 합)는 `byPurpose` 전체를 순회해 계산하므로 누락 없음 — 즉 "총 비용에서 사라지는" 문제는 아니고, "생성 버킷 이름표가 붙은 부분합"에서만 빠진다.
  - 현재 프론트(`RepositoryDetailPage.tsx`)는 `totalEstimatedCostUsd`/`indexing.costUsd`/`avgGenerationCostPerMaterialUsd`/`totalCalls`만 렌더링하고 `generation.costUsd`는 아예 노출 안 함 — 지금 당장 사용자에게 잘못된 숫자가 보이는 건 아님. `avgGenerationCostPerMaterialUsd`가 실패 비용을 제외하는 것은 오히려 "완성된 자료 1건당 비용"이라는 지표 의미상 맞는 동작.
  - **이 슬라이스 코드(`CostReportService`, `RepositoryDetailPage`)는 건드리지 않았으므로 지금 이 리뷰의 블로킹 사유는 아님.** 다만 설계 문서 §②C-5의 "코드 변경 없이 완성형이 됨" 주장은 절반만 맞다(원본 purpose 리스트는 맞지만, 이름 붙은 버킷은 아님) — 이후 누군가 `generation.costUsd`를 "생성 관련 총 지출"로 오인해 UI에 노출하면 실패 비용이 조용히 빠진 숫자가 나갈 수 있다. **backlog 항목으로 남기길 권고**: `CostReportService`의 `GENERATION_PURPOSES`/`INDEXING_PURPOSES`에 `_FAILED` 변형을 포함할지(또는 별도 "wasted" 버킷을 만들지) 결정하는 후속 슬라이스.

## 4. `_FAILED` 접미사 의미론 — 찬반 의견 (요청하신 판단)

설계 §②C-2 단계 2("`queryEmbedding != null`이면 ... `QUERY_EMBEDDING` 행을 ... 기록")의 표현과 §②C-5("실패 경로 로그는 전부 `_FAILED` 접미사")가 문구상 어긋나 보이는 지점에서, agent-a는 **개별 호출의 성공/실패와 무관하게 `writeFailedCallLogs`가 쓰는 모든 행에 `_FAILED`를 붙이는 쪽**을 택했다.

**찬성한다.** 이유:
1. §②C-5는 번호 매겨진 별도 항목으로 "`purpose` 문자열은 `_FAILED` 접미사로 성공 로그와 분리"라고 **명시적·최종적으로** 규정하고 있고, `LlmUpstreamException.purpose()`의 Javadoc도 "매칭됐을 성공 purpose에 `_FAILED`를 붙인 값"이라고 재확인한다. §②C-2의 "QUERY_EMBEDDING 행"이라는 표현은 "쿼리 임베딩 종류의 로그 항목"을 가리키는 구어적 서술로 읽는 게 더 자연스럽고(§②C-2 자체는 로직 절차 요약이지 purpose 문자열 스펙이 아님), 실제 purpose 문자열 스펙은 §②C-5 하나뿐이다.
2. 이 슬라이스의 목표 자체가 "날린 비용을 리포트에서 분리"다. Voyage 쿼리 임베딩이 개별적으로는 성공했더라도, **그 요청 전체가 자료를 만들어내지 못했으면 그 임베딩 비용도 결과적으로 낭비**다. `QUERY_EMBEDDING`(성공 버킷)에 섞이면 "성공적으로 자료를 만든 임베딩 호출들"의 평균 비용·건수 통계가 오염된다 — 특히 `avgGenerationCostPerMaterialUsd` 같은 "완성된 자료당 비용" 지표를 순수하게 유지하려면 실패 요청에 속한 모든 호출을 분리하는 지금 방식이 맞다.
3. "성공한 호출을 FAILED로 적어서 오해 소지"라는 반대 논리도 일리는 있다 — 예컨대 "Voyage 임베딩 성공률"을 순수 벤더 신뢰성 관점에서 집계하려는 사람에게는 `QUERY_EMBEDDING_FAILED`가 "Voyage가 실패했다"로 오독될 수 있다. 하지만 `llm_call_log.purpose`는 애초에 "이 호출이 벤더 레벨에서 성공했는가"를 추적하는 컬럼이 아니라 "이 호출이 어떤 용도/버킷에 속하는가"를 나타내는 컬럼이었고(비용 리포트가 쓰는 게 이 관점), 벤더 호출 자체의 성공/실패를 구분하는 별도 컬럼은 애초에 없다 — 그 구분이 필요해지면 스키마 변경(새 boolean 컬럼)이 정답이지, purpose 문자열로 두 가지 다른 의미(요청 결과 vs 개별 호출 결과)를 담으려 하면 오히려 더 혼란스럽다.

**결론**: 채택된 구현(요청 전체 실패 관점, 개별 호출 성공 여부 무관하게 `_FAILED`)에 찬성. 다만 §3에서 지적한 대로 `CostReportService`가 이 신규 버킷을 아직 인지하지 못하므로, "실패 비용이 리포트에서 보인다"는 설계 문서의 완성형 주장은 원본 purpose 리스트 레벨에서만 맞다는 점을 backlog에 남겨야 한다.

## 5. 과설계 여부 — 문제 없음

- `LlmUpstreamException`을 범용 이름으로 둔 것: 설계 §③-4에서 "이름만 범용, 실제 재사용은 안 함(비용 0)"이라 명시했고 실제로 이번 슬라이스는 정확히 2곳(Sonnet, Voyage 쿼리 임베딩)에서만 던짐 — Haiku 인덱싱 재사용을 미리 구현하지 않음. 오버엔지니어링 아님.
- `MaterialWriter`의 3단 헬퍼 추출(`logQueryEmbedding`/`logGeneration`/`logCallLog`)은 실제로 `write()`/`writeFailedCallLogs()` 양쪽에서 재사용돼 DRY 목적 달성 — 정당한 리팩터.
- 범위: 설계가 명시한 파일(`SonnetGenerationClient`, `VoyageEmbeddingRestClient.embedQuery`, `GenerationService`, `MaterialWriter`, `ApiExceptionHandler`) + 신규 예외 2개 + 테스트만 변경됨. Haiku 3클라·인덱싱 쪽은 손대지 않음(설계 §②E 권고 그대로 준수, grep으로 확인).

## 6. Hard-rule 체크 (CLAUDE.md §2)

| 규칙 | 상태 |
|---|---|
| `./gradlew test` 통과 | 366 tests, 0 failure — 통과 |
| 신규 LLM 호출 승인 없이 추가 | 없음(설계·구현 모두 "신규 LLM 호출 지점 0" 명시, 코드로도 확인) |
| 원본 소스 DB 저장 안 함 | 해당 없음(이번 슬라이스는 usage/토큰 숫자만 다룸) |
| 신규 의존성/파일 삭제 승인 없이 | 신규 의존성 0, 파일 삭제 0(신설 클래스 3개만) |
| API 키 하드코딩 | 없음 |

## 7. 프로세스 메모 (블로킹 아님)

- **범위 외 변경**: `docs/backlog.md` diff에 이번 슬라이스와 무관한 "CI 플레이키 프론트 테스트(PR #11 관찰)" 섹션이 함께 추가되어 있음(`RepositoryDetailPage.test.tsx`의 간헐 실패 기록). 문서 전용 변경이라 리스크는 낮지만, 이번 기능 커밋에 같이 묶이면 커밋 메시지/리뷰 스코프가 흐려짐 — 별도 커밋으로 분리하거나 최소한 커밋 메시지에 명시할 것을 권고.
- **브랜치**: 현재 작업이 `main` 브랜치에 직접 uncommitted 상태로 있음(기능 브랜치 없음). WORKFLOW상 "기능마다 기능 브랜치 → 완료 시 병합" 규칙이 있으니, 커밋 전에 feature 브랜치를 만들어야 함(예: `fix/generation-failure-handling`). 리뷰 자체는 브랜치와 무관하게 완료했지만 커밋 단계에서 반드시 처리 필요.

## 8. Agent A에게

- 리뷰 결과 블로킹 사유 없음. `_FAILED` 의미론은 §4 판단대로 현재 구현에 동의.
- backlog 후속 항목 제안 문구(§3): "`CostReportService`의 `GENERATION_PURPOSES`/`INDEXING_PURPOSES`가 `_FAILED` purpose 미포함 — `generation.costUsd`/`indexing.costUsd` 버킷과 `avgGenerationCostPerMaterialUsd`는 실패 비용을 배제(총합엔 포함됨). 향후 이 버킷을 UI에 노출할 계획이 생기면 `_FAILED` 처리 방침(포함/별도 버킷)을 먼저 정해야 함."
- backlog.md의 CI 플레이키 항목은 이번 커밋에서 분리하거나 커밋 메시지에 명시 권고.
- 이제 구현 "왜" 로그(design 문서에 append)를 작성해 주기 바람 — 완료되면 커밋 단계 진행.
