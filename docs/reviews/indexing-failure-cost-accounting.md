# 리뷰: 인덱싱 Haiku 3클라 실패 비용 회계 (설계 `docs/design/indexing-failure-cost-accounting.md`)

리뷰 대상: main `1482254` 위 미커밋 워킹트리 diff. `./gradlew clean test --max-workers=1` 재실행 결과
`398 tests, failures=0, errors=0` (테스트 XML 집계로 직접 확인) — 설계 문서가 주장한 수치와 일치.

## 코드 경로별 확인

### 1. 3 Haiku 클라 (`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`)
usage 추출(`responseModel`/`inputTokens`/`outputTokens`, null-safe)을 두 검증(`content` 비어있음 /
`textBlocks` 비어있음)보다 앞으로 옮기고, 두 `throw new IllegalStateException(...)`를
`throw new LlmUpstreamException(msg, FAILURE_PURPOSE, responseModel, inputTokens, outputTokens)`로
교체 — 설계 §②C 그대로. 계층 클라는 `call()`에 `failurePurpose` 파라미터를 추가해
`summarizeModule`→`MODULE_FAILURE_PURPOSE`, `summarizeRepository`→`REPO_FAILURE_PURPOSE`를 넘긴다.
**뒤바뀜 없음** — `HaikuHierarchicalSummaryClientTest`에 module/repo 각각의 "no content"/"no usable
text" 4개 신규 테스트가 `purpose()`를 직접 검증(설계 §④ 위험 항목이 실제로 커버됨). `RestClientException`,
`parseFeatures`는 diff에 손댄 흔적 없음 — 설계 §③-5와 일치.

- **판정: 심각 없음.** `response.usage()`가 null인 경우도 삼항으로 방어돼 있어 NPE 위험 없음.

### 2. `IndexingService` — 4개 catch + 공백 요약 체크
`processFile`의 공백 요약 체크가 `LlmUpstreamException("FILE_SUMMARY_FAILED", summary.model(),
summary.inputTokens(), summary.outputTokens())`로 교체됐고(`SummaryResult`는 레코드라 3필드가 항상
채워짐 — 클라이언트가 두 검증을 통과해야 도달), 파일/모듈/레포/기능추출 4개 catch 모두
`if (x instanceof LlmUpstreamException lue && lue.hasUsage()) writer.log(...)` 뒤에 기존
`log.warn(...)`이 그대로 이어지고 **rethrow 없음** — 격리 유지 확인. 파이프라인 레벨 catch
(`repository.status=FAILED`, `IndexingException`)는 diff에 나타나지 않음 — 무변경 확인.
`runEmbeddingBackfill`의 catch는 grep으로 직접 확인 — 여전히 순수 `IllegalStateException`이고
`LlmUpstreamException` 분기 없음, writer 호출 없음. 회귀 테스트
(`llmCallLogRepository.findAll()...purpose().endsWith("_FAILED")` → empty)가 이 무변경을 실제로 증명함
— 설계 §③-1이 죽은 분기를 피하려 한 결정이 코드·테스트 양쪽에서 일관됨.

- **판정: 심각 없음.**

### 3. `RepoFeatureService.backfill`
동일 패턴의 catch 추가. `logFailedCall`은 `features_extracted_at`을 찍지 않아 재시도 허용 유지 —
신규 테스트 `extractionFailureWithUsageIsRecordedAsAFailedFeatureExtractionCallAndStillAllowsRetry`가
`getFeaturesExtractedAt()==null`을 직접 검증. `logFeatureExtractionCall`(성공 경로, 마커 찍음)과의
비대칭이 의도대로 유지됨.

- **판정: 심각 없음.**

### 4. writer 2개 신설
`FileIndexWriter.writeFailedFileSummary` / `HierarchicalSummaryIndexWriter.logFailedCall` 둘 다
`LlmCostCalculator.estimate(model, inputTokens, outputTokens)` → `llmCallLogRepository.save(new
LlmCallLog(...))` 형태로, 성공 경로(`writeFileResult`/`writeModuleSummary` 등)와 **완전히 동일한
계산 로직**을 재사용 — 중복 산식·불일치 없음. `@Transactional`, 네트워크 호출 없음. purpose는
예외에서 그대로 읽어 하드코딩하지 않음.

- **판정: 미약.** 두 메서드의 본문이 문자 그대로 동일(각 5줄)한데 클래스가 달라 공통화가 불가능한
  구조 — 지금은 중복이라 부를 정도는 아니고, 억지로 합치면 두 writer 간 새 의존성이 생겨 오히려
  과설계가 되므로 **현행 유지가 맞는 판단**. 그냥 기록.

### 5. #11 테스트 6개 갱신 정당성 — 핵심 확인 사항
6개 전부 `isInstanceOf(IllegalStateException.class)` → `isInstanceOf(LlmUpstreamException.class)` +
`purpose()`/`model()`/`inputTokens()`/`outputTokens()` 어서션 **추가**로 바뀌었을 뿐, `hasMessageContaining(...)`
(파일/컨텍스트 이름 포함 여부)는 그대로 남아 있어 **메시지 내용 검증이 약화되지 않음**. #11이 지키려던
"필터링(text 타입+non-null만)·이어붙임·전무 시 명확한 예외로 하드-fail"이라는 본질적 동작은 파싱 로직
자체가 diff에서 전혀 안 바뀌었으므로(타입만 감싸는 wrapper 교체) 그대로 검증됨 — NPE 방지라는 #11의
목적은 손상 없음. 오히려 새 `null` 바디 극단 케이스(`throwsLlmUpstreamExceptionWithNullUsageWhenTheResponseBodyItselfIsMissing`)가
추가되어 커버리지가 늘었다. **정당한 갱신으로 판정** — 검증 의도 약화 아님.

### 6. backlog.md
33행·105행 각주가 정확히 이번 슬라이스로 닫힘 처리됐고, §②D에서 발견한 "모듈/레포 요약 공백 미검증"
비대칭이 신규 항목으로 별도 이관됨(별개 버그 클래스라 스코프 제외한 판단 타당) — backlog 이관 적절.

## 하드룰 점검 (CLAUDE.md §2)
- 신규 LLM 호출: **0**(diff에 `restClient.post`/`.retrieve` 등 신규 호출 지점 없음, 기존 3개 호출 지점의
  예외 처리만 재배선).
- 신규 의존성/스키마: **0**(`build.gradle*` diff 없음, `llm_call_log.purpose`는 기존 자유 문자열 컬럼).
- 파일 삭제: 없음.
- API 키/토큰 하드코딩: grep 결과 없음.
- 원본 소스코드 DB 미저장: `writeFailedFileSummary`/`logFailedCall` 둘 다 `llm_call_log`행만 쓰고
  요약/청크/소스 저장 없음 — 신규 테스트(`writeFailedFileSummaryWritesNoSourceFileRow`)로 직접 확인.

## 결론
차단 사유 없음. 등급: **A (그대로 승인)**. 설계 문서의 각 결정(§③-1 임베딩 제외, §③-2 writer 2개,
§②D 공백 체크 스코프 포함)이 코드·테스트에 1:1로 반영됐고, 회귀 테스트가 "무변경이어야 할 지점이
실제로 무변경"임을 증명하는 방식(죽은 분기 부재, usage-없는 실패는 여전히 0행)까지 갖춰 리뷰 관점에서
지적할 결함을 찾지 못함. Agent A에게 구현 "why" 로그 작성을 요청한다.
