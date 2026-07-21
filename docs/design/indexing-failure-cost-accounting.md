# 인덱싱 Haiku 3클라 실패 비용 회계 (설계)

design-only 슬라이스. **구현·커밋 금지, 설계 문서만.** main HEAD `1482254` 기준.
`docs/design/generation-failure-handling.md`(#12)/`docs/design/cost-report-failed-bucket.md`(#13)의
인덱싱 버전 — 그 인프라(`LlmUpstreamException`, `CostReportService`의 `_FAILED` 자동 버킷)를
그대로 재사용한다. WORKFLOW §3 형식.

## ① 기능

PROJECT_SPEC Week 6 "안정화 + 비용 리포트" 스코프. `docs/backlog.md`에 두 개로 흩어져 있던 관찰을
닫는다:

- 105행(완료 항목 각주): "비용 로깅 사각(호출은 과금됐는데 이 예외 경로에선 `llm_call_log`
  미기록)은 `SonnetGenerationClient`와 동일 패턴으로 관찰만 하고 이번 범위에서 고치지 않음" — 그
  "바로 아래 항목"이 108행, #12가 **생성(generation) 경로**만 고쳤다(§②E에서 인덱싱은 명시적으로
  범위 제외, 이유: "파일 단위 격리 재구조화가 필요"). 이번 슬라이스가 그 재구조화다.
- 33행: "공백 요약을 파일 단위 실패로 던질 때, 이미 성공해 토큰을 소비한 그 Haiku 호출이
  `llm_call_log`에 기록되지 않음" — `IndexingService.processFile` 자체의 공백 체크(클라이언트가
  아니라 호출자 쪽)가 원인인 **별개의 동일 클래스 사각**. §②D에서 같이 닫는다(§⑦ 권고 근거 포함).

**대상**: `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`
(3개 Haiku 클라) + `IndexingService`의 파일/모듈/레포/기능추출 4개 catch 지점 +
`RepoFeatureService`의 lazy 백필 catch 1곳. `runEmbeddingBackfill`(Voyage)은 **의도적으로 범위
밖**(§③-1에서 근거).

**신규 LLM 호출 지점 0.** 순수 예외 분류·회계 재배선 — #12/#13과 동일 성격.

## ② 방법

### A. 실패 지점별 usage 표 (3클라 + 호출자 1곳, #12 §A와 같은 형식)

| # | 지점 | 현재 예외 | 이 시점까지 알 수 있는 usage | 현재 기록 |
|---|---|---|---|---|
| 1 | `HaikuSummaryClient` — `response==null｜content 비어있음`("no content") | `IllegalStateException` | `response==null`이면 전무; `content`만 빈 배열이면 `response`는 있으므로 model/usage 있음(현재 두 체크 뒤에서야 추출돼 버려짐) | 미기록 |
| 2 | `HaikuSummaryClient` — `textBlocks.isEmpty()`("no usable text content") | `IllegalStateException` | `response` 있음 → model/usage 있음 | 미기록 |
| 3 | `IndexingService.processFile` — `summary.summaryText().isBlank()` (클라이언트 자체는 공백뿐인 텍스트를 관대하게 통과시킴, §HaikuSummaryClientTest#whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected) | `IllegalStateException` | `SummaryResult`가 이미 `model`/`inputTokens`/`outputTokens` 보유(생성자에서 항상 채워짐, 클라이언트가 두 체크를 통과해야만 여기 도달하므로 **100% 있음**) | 미기록 |
| 4 | `HaikuHierarchicalSummaryClient.call()`(module+repo 공용) — "no content" | `IllegalStateException` | #1과 동일 | 미기록 |
| 5 | `HaikuHierarchicalSummaryClient.call()` — "no usable text content" | `IllegalStateException` | #2와 동일 | 미기록 |
| 6 | `HaikuFeatureExtractionClient` — "no content" | `IllegalStateException` | #1과 동일 | 미기록 |
| 7 | `HaikuFeatureExtractionClient` — "no usable text content" | `IllegalStateException` | #2와 동일 | 미기록 |
| — | `HaikuFeatureExtractionClient.parseFeatures` (JSON 파싱 실패/배열 없음) | **던지지 않음** (설계상 의도, `parseFeatures` Javadoc) | 있음 — 이미 `FeatureExtractionResult`로 정상 반환되어 `logFeatureExtractionCall`이 항상 기록 | **이미 기록됨**(손댈 것 없음) |
| — | `RestClientException`(벤더 5xx/429/네트워크, 3클라 공용) | `RestClientException` | 없음(응답 바디 자체를 못 받음) | 해당 없음(잃을 게 없음, #12 §A #5·#6와 동일 결론) |

`RestClientException`은 **그대로 감싸지 않는다** — #12가 이미 확인한 원칙("정보가 없으면 감싸도
얻을 게 없다") 그대로. `parseFeatures`는 애초에 예외를 던지지 않으므로(빈 리스트 반환) 이번 표에
있지만 수정 대상이 아니다 — `logFeatureExtractionCall`이 이미 항상 기록한다(design doc
week6-feature-sections.md §②E, "성공 시 항상 기록").

### B. 4개 `_FAILED` purpose

`FILE_SUMMARY_FAILED` / `MODULE_SUMMARY_FAILED` / `REPO_SUMMARY_FAILED` /
`FEATURE_EXTRACTION_FAILED`. 전부 `_FAILED`로 끝나므로 `CostReportService.bucketFor`의 접미사
술어(`purpose.endsWith("_FAILED")`, #13에서 이미 일반화됨)에 **코드 변경 없이** 자동 합류—
#13의 "미래에 Haiku `*_FAILED`가 추가되면 자동 합류" 예측이 실현되는 지점이다. `CostReportService`/
`CostReportResponse`/프론트 어느 것도 건드리지 않는다(리포트 변경 0, §⑥에서 회귀 테스트로 확인).

### C. 3 Haiku 클라 수정 — usage 추출을 파싱 체크 앞으로

`SonnetGenerationClient`가 이미 쓰는 정확히 같은 패턴(#12 §②C-1)을 3클라에 적용:

```java
AnthropicMessageResponse response = restClient.post()...body(AnthropicMessageResponse.class);

// usage 추출이 두 체크보다 먼저 (SonnetGenerationClient와 동일 위치)
String responseModel = response != null ? response.model() : null;
Integer inputTokens = response != null && response.usage() != null ? response.usage().inputTokens() : null;
Integer outputTokens = response != null && response.usage() != null ? response.usage().outputTokens() : null;

if (response == null || response.content() == null || response.content().isEmpty()) {
    throw new LlmUpstreamException("...", FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
}
List<ContentBlock> textBlocks = ...;
if (textBlocks.isEmpty()) {
    throw new LlmUpstreamException("...", FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
}
```

- **`HaikuSummaryClient`**: `private static final String FAILURE_PURPOSE = "FILE_SUMMARY_FAILED";`
  (호출 지점 1곳뿐이라 파라미터 불필요).
- **`HaikuHierarchicalSummaryClient`**: `call()`이 `summarizeModule`/`summarizeRepository` 공용이므로
  purpose를 파라미터로 받는다 — `call(systemPrompt, userMessage, contextLabel, "MODULE_SUMMARY_FAILED")`
  / `call(..., "REPO_SUMMARY_FAILED")`. 상수 2개(`MODULE_FAILURE_PURPOSE`/`REPO_FAILURE_PURPOSE`)로
  호출부에서 넘김.
- **`HaikuFeatureExtractionClient`**: `private static final String FAILURE_PURPOSE = "FEATURE_EXTRACTION_FAILED";`
  (호출 지점 1곳).

`RestClientException`(위 표의 `RestClientException` 행)은 손대지 않는다.

### D. 호출자 쪽 공백 요약 체크도 동일 예외로 (§A #3, 스코프 포함 권고)

`IndexingService.processFile`:

```java
SummaryResult summary = summarizationClient.summarizeFile(path, language, truncatedContent);
if (summary.summaryText() == null || summary.summaryText().isBlank()) {
    throw new LlmUpstreamException(
            "Summarization returned a blank summary for file: " + path,
            "FILE_SUMMARY_FAILED", summary.model(), summary.inputTokens(), summary.outputTokens());
}
```

`SummaryResult`는 레코드라 `model`/`inputTokens`/`outputTokens`가 생성자에서 항상 채워져 있다
(클라이언트가 §A #1·#2의 두 체크를 이미 통과해야 이 지점에 도달) — **클라이언트를 전혀 건드리지
않고** 예외 타입만 바꾸는 1줄짜리 변경으로 backlog 33행이 완전히 닫힌다. 새 writer 메서드도
필요 없다 — §E의 파일 catch가 §A #1·#2(클라이언트 던짐)와 §A #3(이 지점)을 **같은 catch, 같은
purpose**로 함께 받는다.

**모듈/레포 요약에는 대응하는 공백 체크가 원래 없다**(`HierarchicalSummaryIndexWriter.writeModuleSummary`/
`writeRepositorySummary`는 `summaryText`를 검증 없이 그대로 저장) — 이건 이번 슬라이스가 만든 게
아니라 기존부터 있던 별개의 비대칭이다. "실패 시 비용 미기록"과는 다른 종류의 문제(오히려 반대:
빈 문자열이 성공으로 저장됨)라 이번 스코프에 넣지 않고 `docs/backlog.md`에 관찰만 남긴다(§⑦).

### E. catch 지점 5곳(IndexingService 4 + RepoFeatureService 1) — 기록 로직

공통 패턴, 모든 지점 동일:

```java
} catch (Exception xFailure) {
    if (xFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
        <writer>.<method>(repository, llmFailure);
    }
    log.warn(...); // 기존 그대로, 격리 유지 — rethrow 없음
}
```

새 writer 메서드는 **2개뿐**(4개가 아님) — `purpose`가 이미 예외 안에 실려 있으므로(§C/§D에서
호출부가 정확한 `_FAILED` 문자열을 넣어 던짐) 메서드가 그 값을 그대로 읽어 쓰면 되고, 목적별로
분기할 이유가 없다(`MaterialWriter.writeFailedCallLogs`의 `else` 분기가 이미 쓰는 패턴과 동일).

- **`FileIndexWriter.writeFailedFileSummary(Repository, LlmUpstreamException)`** — 파일 catch
  1곳에서 사용(§A #1·#2·#3 모두 이 catch로 수렴, 전부 `FILE_SUMMARY_FAILED`).
- **`HierarchicalSummaryIndexWriter.logFailedCall(Repository, LlmUpstreamException)`** — 모듈
  catch(`MODULE_SUMMARY_FAILED`)/레포 catch(`REPO_SUMMARY_FAILED`)/`IndexingService`의 기능추출
  catch/`RepoFeatureService.backfill`의 catch(둘 다 `FEATURE_EXTRACTION_FAILED`) 총 4곳에서 재사용
  — `RepoFeatureService`는 이미 `hierarchicalSummaryIndexWriter`를 주입받고 있어 새 의존성 추가
  없음.

둘 다 구현은 동일(계산 로직도 기존 성공 경로와 동일 — `LlmCostCalculator.estimate` +
`llmCallLogRepository.save(new LlmCallLog(repository, failure.model(), failure.inputTokens(),
failure.outputTokens(), estimatedCost, failure.purpose()))`), `@Transactional`, 네트워크 호출 없음
(R9 그대로).

**`runEmbeddingBackfill`(임베딩 catch)은 의도적으로 미변경** — §③-1에서 근거.

### F. `IndexingReservationWriter`/트랜잭션 경계 영향

없음. 새 writer 메서드 2개는 기존 `FileIndexWriter`/`HierarchicalSummaryIndexWriter` 빈에
추가되는 짧은 `@Transactional` 메서드일 뿐 — `IndexingService.indexRepository` 자체는 여전히
비트랜잭션이고(R9), 파이프라인 레벨 catch(`repository.status=FAILED`, `IndexingException`)의
동작도 무변경(파일/모듈/레포/기능추출 각 단계는 지금처럼 격리된 채로 계속 진행 — 이번 변경은
"기록을 추가"할 뿐 "격리를 깨거나 rethrow를 추가"하지 않는다).

## ③ 대안과 기각 이유

1. **임베딩 백필 catch(`runEmbeddingBackfill`)도 같은 패턴으로 계측** — 기각. `VoyageEmbeddingClient.embed()`
   (배치)는 이번 스코프의 3 Haiku 클라가 아니고, `LlmUpstreamException`을 던지도록 바꾸는 것도
   이번 요청 범위 밖이다(#12 §②E가 이미 같은 이유로 `VoyageEmbeddingRestClient.callEmbeddingsApi`의
   "no response body" 체크를 명시적으로 미변경 처리한 전례와 동일 판단). 지금 이 catch에 "만약
   `LlmUpstreamException`이면"이라는 분기를 넣어도 `embed()`가 그 타입을 던질 일이 절대 없으므로
   **영원히 실행되지 않는 죽은 분기**가 된다 — CLAUDE.md의 "오버엔지니어링 금지"에 정면으로
   위배. 이 catch는 손대지 않는다. (참고: 작업 지시서의 "5개 catch 지점" 문구는 `IndexingService`에
   현재 존재하는 catch 블록 개수를 배경 설명한 것으로 읽었고, 실제로 usage를 기록하는 지점은
   파일/모듈/레포/기능추출 4곳 + `RepoFeatureService` 1곳 = 5곳이다. "5+1"의 정확한 셈은 §⑦
   핵심 결정 요약에서 명시.)
2. **목적별 writer 메서드 4개(`writeFailedFileSummary`/`writeFailedModuleSummary`/
   `writeFailedRepoSummary`/`writeFailedFeatureExtraction`)** — 기각. `purpose`가 이미 예외
   안에 있으므로 writer가 그 값을 그대로 쓰면 되고, 목적별로 나눠봤자 로직이 완전히 동일한 4개
   메서드가 생길 뿐이다(중복). `MaterialWriter`가 이미 "예외에서 purpose를 읽어 쓰는" 이 패턴을
   증명했다 — `HierarchicalSummaryIndexWriter`에 1개(`logFailedCall`)로 모듈/레포/기능추출 3목적을
   모두 커버.
3. **`IndexingService.processFile`의 공백 요약 체크를 이번 스코프에서 제외(원래 배정된 "판단"
   지점)** — 기각(§②D에서 포함 쪽으로 판단). 근거: (a) 클라이언트 수정이 전혀 필요 없는 1줄
   변경, (b) 새 writer 메서드도 필요 없이 기존 파일 catch가 그대로 커버, (c) backlog 33행이
   정확히 이 사각을 지목하고 있어 "같은 클래스의 사각을 반쪽만 닫는다"는 어색함을 피할 수 있다.
   포함 비용이 사실상 0에 가까워 기각할 이유가 없었다.
4. **모듈/레포 요약에도 공백 체크를 새로 추가(§②D에서 발견한 기존 비대칭 해소)** — 기각, 이번
   슬라이스 범위 밖. "실패 시 비용 미기록"이 아니라 "빈 문자열이 성공으로 잘못 저장됨"이라는
   **다른 버그 클래스**다. 섞으면 리뷰 범위가 흔들린다 — `docs/backlog.md`에 관찰만 남긴다.
5. **`RestClientException`도 `LlmUpstreamException`으로 감싸기** — 기각, #12 §③-5와 동일 근거
   재확인(정보 자체가 없어 감싸도 얻을 게 없음).

## ④ 위험 · 완화

| 위험 | 영향 | 완화 |
|---|---|---|
| **#11 테스트가 `IllegalStateException`을 기대** | `HaikuSummaryClientTest`(97/175행 부근, `throwsIllegalStateWhenContentArrayIsEmpty`/`throwsIllegalStateWhenNoBlockHasUsableTextContent`), `HaikuHierarchicalSummaryClientTest`(148/240행 부근), `HaikuFeatureExtractionClientTest`(237/454행 부근) — 총 6개 테스트가 타입 변경으로 실패 | 회귀가 아니라 **의도된 갱신**(#13이 #12의 테스트 픽스처를 갱신한 것과 같은 성격, §⑥에 반영). `isInstanceOf(IllegalStateException.class)` → `isInstanceOf(LlmUpstreamException.class)` + `purpose()`/`model()`/`inputTokens()`/`outputTokens()` 어서션 추가로 갱신 |
| **파일 catch가 §A #1·#2(클라이언트)와 #3(호출자)을 구분 못 함** | 둘 다 `FILE_SUMMARY_FAILED`로 같이 기록되므로, 리포트만 봐서는 "클라이언트가 응답을 못 줬는지" "응답은 왔는데 공백이었는지" 구분 불가 | 의도된 단순화 — #12 §②C-5가 이미 "개별 호출 중 어떤 게 근본 원인인지 굳이 추론하지 않는다"는 선례를 세웠다. 서버 로그(`log.warn`)에는 원 메시지가 그대로 남아 필요하면 구분 가능 |
| **격리가 깨질 가능성** | 새 writer 호출이 예외를 던지면(예: DB 순간 장애) catch 블록 자체가 실패해 그 파일/모듈만 실패하는 게 아니라 파이프라인 전체가 죽을 수 있음 | 기존 `MaterialWriter.writeFailedCallLogs` 호출도 같은 성격의 리스크를 이미 안고 있고(#12에서 별도 방어 없이 수용), `@Transactional` 짧은 쓰기라 실패 확률 자체가 낮음 — 이번 슬라이스에서 추가 방어(예: try/catch 이중화)는 오버엔지니어링으로 판단, 발생 시 서버 로그로 드러남 |
| **`HaikuHierarchicalSummaryClient.call()`에 purpose 파라미터 추가가 두 호출부(`summarizeModule`/`summarizeRepository`) 중 하나를 실수로 반대로 넘길 위험** | `MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED`가 뒤바뀌면 리포트 버킷은 여전히 `failed`로 잡히지만(둘 다 `_FAILED` 접미사) 어느 계층인지 착오 | 구현 시 각 호출부 옆에 상수명을 그대로 대응시키는 단위 테스트로 확인(§⑥) — 리포트 총합엔 영향 없어 낮은 위험 |
| **임베딩 백필 catch를 안 건드리기로 한 결정이 향후 "Voyage도 마찬가지 아니냐"는 질문을 받을 수 있음** | 문서화 부족 시 재작업 요청 가능 | §③-1에 근거를 명시(죽은 분기 방지) — Voyage 배치 임베딩을 `LlmUpstreamException`화하는 건 완전히 별도 슬라이스(클라이언트 자체 수정 필요, 이번 요청 범위 밖) |
| **공백 요약 스코프 포함(§②D)이 "요청받은 기능만" 원칙을 넘는지** | 사용자가 별도 슬라이스를 원했을 수 있음 | §③-3에서 포함 근거 명시(비용 0에 가까움, 같은 backlog 항목) — 그래도 최종 판단은 사용자 승인 대상으로 남김(§⑦ 요약에서 명시적으로 재확인 요청) |
| 신규 LLM 호출 지점? | 없음 | 해당 없음 |

## ⑤ 신규 의존성

**0.** 새 클래스 없음(`LlmUpstreamException`은 #12에서 이미 존재하고 범용으로 설계됨,
Javadoc이 "이 슬라이스 오늘의 호출자는 2곳뿐이지만 개념은 인덱싱에도 적용 가능"이라고 이미 예고).
`FileIndexWriter`/`HierarchicalSummaryIndexWriter`에 메서드 2개 추가, 3 Haiku 클라 수정,
`IndexingService`/`RepoFeatureService`의 5개 catch 수정뿐. 스키마 변경 0(`llm_call_log.purpose`는
이미 자유 문자열). `CostReportService`/`CostReportResponse`/프론트 변경 0.

## ⑥ 테스트 계획 (전부 mock/인메모리, 실토큰 0)

**`HaikuSummaryClientTest` 갱신**
- `throwsIllegalStateWhenContentArrayIsEmpty` → `LlmUpstreamException` 기대로 갱신, `purpose()=="FILE_SUMMARY_FAILED"` 검증, usage는 응답에 있던 `input_tokens=5`가 실리는지(있으면).
- `throwsIllegalStateWhenNoBlockHasUsableTextContent` → 동일 갱신, `model`/`inputTokens=123`/`outputTokens=17` 그대로 실리는지.
- 신규: `response` 자체가 없는 극단 케이스(RestClient가 `null` 바디를 준 경우) — usage 필드 전부 null인 채로 예외가 던져지는지.
- 기존 성공 케이스(`extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText`, `whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected`)는 리팩터 후에도 그대로 통과해야 함(회귀 기준, 응답 파싱 로직 자체는 안 바뀜).

**`HaikuHierarchicalSummaryClientTest` 갱신**
- 모듈/레포 각각의 "no content"/"no usable text content" 테스트를 `LlmUpstreamException`으로 갱신, `purpose()`가 `MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED`로 정확히 갈리는지(§④ 위험표의 "뒤바뀜" 리스크를 직접 검증).
- 기존 성공 케이스 회귀 확인.

**`HaikuFeatureExtractionClientTest` 갱신**
- "no content"/"no usable text content" → `LlmUpstreamException`(`purpose()=="FEATURE_EXTRACTION_FAILED"`)로 갱신.
- `parseFeatures`가 JSON 파싱에 실패하는 기존 케이스(빈 리스트 반환, 예외 없음)는 **무변경으로 통과해야 함**(이 슬라이스가 건드리지 않는 정상 경로, §A 표의 "이미 기록됨" 행 확인).

**`IndexingServiceTest` 갱신 + 신규**
- `perFileFailureIsSkippedWithoutFailingTheWholeRepository`(현재 `RuntimeException` mock, usage 없음) — 무변경 회귀: usage 없는 실패는 여전히 `llm_call_log`에 아무것도 안 남는지.
- `blankSummaryIsTreatedAsAPerFileFailureAndDoesNotAbortTheRun` — 기존 어서션(파일 미저장, `failed=1`) 유지 + 신규: `llm_call_log`에 `FILE_SUMMARY_FAILED` 행 1개가 `summary.model()`/`inputTokens`/`outputTokens`와 일치하는 값으로 남는지 검증 추가(§②D의 핵심 목표).
- 신규: `summarizationClient.summarizeFile(...)`이 직접 `LlmUpstreamException`(usage 포함)을 던지도록 mock — `FILE_SUMMARY_FAILED` 1행 기록 + 파일은 여전히 미저장 + repository는 여전히 READY(격리 유지).
- `moduleSummaryFailureIsIsolatedAndDoesNotAbortTheRun`, 레포 레벨 동급 테스트 각각에 usage 포함 `LlmUpstreamException` 변형 추가 — `MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED` 기록 + 격리(다른 모듈/기존 module summary는 무영향) 검증.
- 기능추출 실패 격리 테스트에 usage 포함 변형 추가 — `FEATURE_EXTRACTION_FAILED` 기록 + repo summary/module summary는 롤백되지 않는지(design week6-feature-sections.md §②E의 기존 보장 재확인).
- 신규: 임베딩 백필 실패는 여전히 아무 `_FAILED` 행도 안 남기는지(§③-1 결정의 회귀 방지 — "죽은 분기 없음"을 실제로 증명).

**`RepoFeatureServiceTest` 갱신**
- `featureExtractionClient.extractFeatures(...)`가 usage 포함 `LlmUpstreamException`을 던지도록 mock → `FEATURE_EXTRACTION_FAILED` 1행 기록 + `getSections`는 여전히 빈 리스트 반환(rethrow 없음, 기존 동작 무변경) + `features_extracted_at`는 여전히 null(재시도 허용 유지, 기존 로직과 동일 — `logFailedCall`은 `logFeatureExtractionCall`과 달리 마커를 찍지 않으므로 다음 GET이 재시도할 수 있음을 명시적으로 검증).

**`FileIndexWriterTest`/`HierarchicalSummaryIndexWriterTest`(신규 메서드 단위 테스트)**
- `writeFailedFileSummary`/`logFailedCall` 각각: 주어진 `LlmUpstreamException`의 model/tokens/purpose가 그대로 `llm_call_log` 행에 반영되는지, `LlmCostCalculator.estimate`와 동일한 계산인지(기존 성공 경로 메서드와 비교).

**`CostReportServiceTest` — 무변경 회귀만 확인**
- 기존 "임의 `X_FAILED` purpose도 `failed` 버킷에 합류"(#13에서 이미 추가된 테스트)가 이번 4개 실제 purpose에도 성립함을 재확인(신규 테스트 불필요 — 이미 술어 기반이라 자동 커버, 회귀로만 확인).

## ⑦ 구현 스케치 · 단계 (승인 후)

1. `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`: usage
   추출을 파싱 체크 앞으로 이동, 두 `IllegalStateException` throw를 `LlmUpstreamException`으로
   교체(purpose 상수 추가, 계층 클라는 `call()`에 purpose 파라미터 추가).
2. `IndexingService.processFile`의 공백 요약 체크를 `LlmUpstreamException`으로 교체(§②D).
3. `FileIndexWriter.writeFailedFileSummary(Repository, LlmUpstreamException)` 신설.
4. `HierarchicalSummaryIndexWriter.logFailedCall(Repository, LlmUpstreamException)` 신설.
5. `IndexingService`의 파일/모듈/레포/기능추출 4개 catch에 "LlmUpstreamException+hasUsage()면
   기록" 분기 추가(§②E). 임베딩 백필 catch는 미변경.
6. `RepoFeatureService.backfill`의 catch에 동일 분기 추가.
7. §⑥ 테스트 전부 작성/갱신, `./gradlew test --max-workers=1` 그린 확인.
8. `docs/backlog.md` 33행/105행 각주를 이번 슬라이스로 닫힌 것으로 갱신, §②D에서 발견한
   모듈/레포 요약의 "공백도 성공으로 저장됨" 비대칭을 신규 backlog 항목으로 추가.
9. 구현 로그는 리뷰(agent-b-reviewer) 통과 후 이 문서에 append.

---

## 핵심 결정 요약 (사용자 검토용)

- **재사용 인프라**: `LlmUpstreamException`(#12에서 이미 범용으로 설계됨, 오늘 처음으로 두 번째
  호출자군을 얻음)과 `CostReportService`의 `_FAILED` 접미사 자동 버킷(#13)을 그대로 씀 —
  `CostReportService`/`CostReportResponse`/프론트/스키마 변경 전부 0.
- **4개 purpose**: `FILE_SUMMARY_FAILED`/`MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED`/
  `FEATURE_EXTRACTION_FAILED`. 새 writer 메서드는 목적별 4개가 아니라 **2개**(`FileIndexWriter`
  1개, `HierarchicalSummaryIndexWriter` 1개) — purpose를 예외에서 그대로 읽어 재사용.
- **기록 지점**: `IndexingService`의 파일/모듈/레포/기능추출 catch 4곳 + `RepoFeatureService`
  lazy 백필 catch 1곳 = **5곳**. 임베딩 백필 catch(Voyage)는 의도적으로 제외 — 손대면 절대
  실행되지 않는 죽은 분기가 생겨 오버엔지니어링이 되기 때문(§③-1).
- **공백 요약 사각(backlog 33행)도 이번 스코프에 포함 권고**: `IndexingService.processFile`의
  자체 공백 체크를 같은 `LlmUpstreamException`으로 바꾸면 클라이언트 수정도 새 writer 메서드도
  필요 없이 파일 catch가 그대로 커버한다 — 포함 비용이 사실상 0이라 별도 슬라이스로 미룰 이유가
  약함. 단, 모듈/레포 요약에는 애초에 대응하는 공백 체크가 없다는 **별개의(반대 방향) 비대칭**을
  같이 발견했는데, 이건 "실패 비용 미기록"이 아니라 "빈 문자열이 성공으로 저장됨"이라는 다른
  버그 클래스라 이번 스코프에서 제외하고 backlog에만 남기도록 권고.
- **#11 테스트 갱신**: 3클라의 6개 기존 테스트가 `IllegalStateException`을 기대 중이라 타입
  변경으로 실패함 — 회귀가 아니라 #13이 #12 테스트를 갱신한 것과 같은 성격의 의도된 갱신.
- **신규 LLM 호출 0, 신규 의존성 0, 스키마 변경 0.**

승인해 주시면 §⑦ 순서대로 구현하겠습니다. 특히 (a) 공백 요약 사각을 이번 스코프에 포함할지,
(b) 임베딩 백필 catch를 정말 제외해도 될지 이 두 가지만 확인 부탁드립니다 — 나머지는 #12/#13
전례를 그대로 따르는 기계적 확장이라 이견 여지가 적습니다.

---

## ⑧ 구현 로그 (완료, 리뷰·QA 통과 후 작성)

main `1482254` 위에서 §⑦ 순서대로 설계 그대로 구현했다. `LlmUpstreamException`/`_FAILED` 접미사
버킷을 그대로 재사용해 이번 슬라이스에서 신규 예외·리포트·스키마는 **0** — #12/#13 인프라가
두 번째 호출자군(인덱싱)을 얻는다는 설계 시점 예측이 그대로 실현됐다.

- 3 Haiku 클라(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`):
  usage 추출을 두 파싱 체크(`content` 비어있음/`textBlocks` 비어있음) 앞으로 옮기고, 두
  `IllegalStateException`을 4개 purpose로 나뉜 `LlmUpstreamException`으로 교체. 계층 클라
  `call()`에 purpose 파라미터를 추가해 `summarizeModule`/`summarizeRepository`가 각각
  `MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED`를 넘기도록 했다(§④ "뒤바뀜" 위험은 단위
  테스트로 각 호출부의 purpose를 직접 검증해 방어).
- writer는 설계대로 **2개**만 신설(`FileIndexWriter.writeFailedFileSummary`,
  `HierarchicalSummaryIndexWriter.logFailedCall`) — purpose를 예외에서 그대로 읽어 쓰므로
  목적별로 4개를 따로 만들 이유가 없었다(중복 회피, `MaterialWriter`가 이미 증명한 패턴).
  `logFailedCall` 하나가 모듈/레포/기능추출 3목적(`IndexingService` 2곳 + `RepoFeatureService`
  1곳)을 모두 커버.
- `IndexingService` 4개 catch(파일/모듈/레포/기능추출) + `RepoFeatureService.backfill` 1개
  catch에 `hasUsage()` 분기를 추가했지만, **임베딩 백필(`runEmbeddingBackfill`, Voyage) catch는
  손대지 않았다** — `VoyageEmbeddingClient.embed()`는 절대 `LlmUpstreamException`을 던지지
  않으므로 여기에 분기를 넣으면 영원히 실행되지 않는 죽은 분기가 될 뿐이라 §③-1 판단을 그대로
  실행했다.
- `IndexingService.processFile`의 공백 요약 체크(backlog 33행)도 같은 `FILE_SUMMARY_FAILED`
  purpose의 `LlmUpstreamException`으로 바꿔 **같은 파일 catch**에 흡수시켰다 — `SummaryResult`가
  이미 model/tokens를 보유하고 있어 클라이언트도 새 writer 메서드도 건드릴 필요가 없었고, 이
  변경 하나로 backlog 33행이 완전히 닫혔다.
- #11이 추가한 6개 테스트(`HaikuSummaryClientTest`/`HaikuHierarchicalSummaryClientTest`/
  `HaikuFeatureExtractionClientTest`의 "no content"/"no usable text content" 케이스)는
  `IllegalStateException` 기대를 `LlmUpstreamException`+purpose/usage 어서션으로 갱신했다 —
  회귀가 아니라 #13이 #12 테스트를 갱신했던 것과 같은 성격의 의도된 갱신(파싱 로직 자체나 기존
  성공 케이스 어서션은 그대로 유지해 회귀 여부를 구분).
- 리뷰(agent-b-reviewer): 등급 A, 차단 0 — 격리 유지·죽은 분기 회피·원본 소스 미저장 확인.
  QA는 멀티파일 실패 시 나머지 파일이 계속 처리되는지, 레포 레벨 실패가 이미 저장된 모듈 요약을
  롤백하지 않는지 두 격리 어서션을 추가로 보강했다.
- §②D에서 발견한 "모듈/레포 요약에는 대응하는 공백 체크가 아예 없어 빈 문자열이 성공으로
  저장될 수 있다"는 관찰은 이번 슬라이스와 반대 방향(실패 회계가 아니라 잘못된 성공)의 별개
  버그 클래스라 스코프에 넣지 않고 `docs/backlog.md`에 신규 항목으로 분리 등록했다(기존 33행/
  105-108행 각주는 이번 슬라이스로 닫힘 처리).
- `./gradlew clean test --max-workers=1` 398 green. 신규 의존성·신규 LLM 호출·스키마 변경 전부 0.

## ⑨ 후속 슬라이스 — 모듈/레포 요약 공백 검증 (완료, 2026-07-22)

§③-4에서 이번 슬라이스 범위 밖으로 명시적으로 미룬 "반대 방향 비대칭"(빈 문자열이 성공으로
저장됨)을 별도 슬라이스로 닫았다. 설계는 §③-4가 이미 제시한 대로: `processFile`의 파일 단위
공백 체크를 그대로 미러링해 `IndexingService.runHierarchicalSummaryPass`에 2곳 추가.

- **모듈**: `summarizeModule` 호출 직후, `writeModuleSummary` 호출 **전**에 `result.summaryText()`가
  null/blank면 `LlmUpstreamException("...", "MODULE_SUMMARY_FAILED", result.model(),
  result.inputTokens(), result.outputTokens())`를 던진다.
- **레포**: `summarizeRepository` 직후, `writeRepositorySummary` 전에 동일 패턴, purpose
  `"REPO_SUMMARY_FAILED"`. 이 throw가 `extractAndWriteFeatures` 호출(바로 다음 줄)보다 먼저
  나므로, 빈 레포 요약을 입력으로 기능추출 Haiku 호출이 나가는 낭비도 코드 변경 없이 자연히
  막힌다 — 설계 의도였던 부수 효과.
- 기존 catch(모듈/레포 각각)와 `HierarchicalSummaryIndexWriter`는 **전혀 손대지 않았다** —
  `LlmUpstreamException && hasUsage()`면 `logFailedCall`로 `_FAILED` 행을 기록하는 #14 인프라가
  이미 이 새 throw 경로를 그대로 받아준다(설계가 예측한 대로 재사용 100%).
- 신규 테스트 4개(`IndexingServiceTest`): (1) 모듈 공백 → `MODULE_SUMMARY_FAILED` 1행 + 해당
  모듈 미저장 + 형제 모듈 격리, (2) 재인덱싱 시 기존에 저장돼 있던 모듈 요약이 공백 응답에
  덮어써지지 않고 유지(신규 회귀 방지 — throw가 write 호출 자체를 막으므로), (3) 레포 공백 →
  `REPO_SUMMARY_FAILED` 1행 + `repoSummaryText` 미변경 + `featureExtractionClient`
  `verifyNoInteractions`(기능추출 호출 자체가 없었음을 직접 증명), (4) 재인덱싱 시 기존 레포
  요약이 공백 응답에 덮어써지지 않고 유지 + 그 재인덱싱에서 `extractFeatures`가 다시 호출되지
  않음(총 호출 1회 = 최초 성공 시 1회뿐).
- 신규 의존성·신규 예외·스키마·신규 LLM 호출 전부 0(`LlmUpstreamException` 재사용).
- 기존에 이미 DB에 저장된 빈 모듈/레포 요약(과거 버그로 저장된 데이터)에 대한 마이그레이션/
  백필은 하지 않는다 — 이번 슬라이스는 앞으로의 인덱싱만 방지. 과거 데이터 정리가 필요해지면
  별도 판단.
- `./gradlew test --max-workers=1` 413 green (398 → +4 구현 시점 + QA 보강 11 = 413). QA가 공백 4종(null/""/공백/개행) 파라미터라이즈, model=null이면 `_FAILED` 미기록·NPE 없음(방어 경로), 모듈 공백이 레포 요약 입력을 오염 안 시킴(ArgumentCaptor)까지 보강.
