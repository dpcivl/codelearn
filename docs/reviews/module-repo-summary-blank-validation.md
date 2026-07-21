# 리뷰: 모듈/레포 요약 공백 검증 (설계 `docs/design/indexing-failure-cost-accounting.md` §⑨)

리뷰 대상: main `0331933` 위 미커밋 워킹트리 diff
(`docs/backlog.md`, `docs/design/indexing-failure-cost-accounting.md`,
`src/main/java/com/codelearn/service/IndexingService.java`,
`src/test/java/com/codelearn/service/IndexingServiceTest.java`). `./gradlew test --max-workers=1`을
직접 재실행 — `TEST-*.xml` 집계로 `402 tests, failures=0, errors=0` 확인, 설계 문서가 주장한 수치(398→402,
+4)와 일치. `IndexingServiceTest` 단독도 46/46 통과.

## 1. 대칭성 — `processFile` 가드와 동일 패턴인지

`IndexingService.java:320-329`(모듈)과 `:372-381`(레포) 둘 다 `processFile:214-226`의 파일 단위
가드와 문자 그대로 같은 구조: `result.summaryText() == null || result.summaryText().isBlank()` →
`writeXxxSummary` 호출 **전**에 `LlmUpstreamException(message, purpose, model, inputTokens,
outputTokens)` throw. `LlmUpstreamException` 생성자 시그니처(`purpose, model, inputTokens,
outputTokens` 순)와도 정확히 일치 — 인자 뒤바뀜 없음.

purpose 매칭도 뒤바뀜 없음: 모듈 블록은 `"MODULE_SUMMARY_FAILED"`(319행 `summarizeModule` 바로
아래), 레포 블록은 `"REPO_SUMMARY_FAILED"`(371행 `summarizeRepository` 바로 아래) — grep으로
직접 확인.

- **판정: 심각 없음.**

## 2. catch 재사용 — 기존 인프라가 새 throw를 정말 잡는지

모듈 catch(331-339행)와 레포 catch(387-395행) **둘 다 diff에 없음** — grep 결과 기존
`if (x instanceof LlmUpstreamException lue && lue.hasUsage()) writer.logFailedCall(...)` 분기가
그대로다. `SummaryResult`는 레코드라 `model()`/`inputTokens()`/`outputTokens()`가 항상 채워진
상태로 새 throw에 실리므로 `hasUsage()`는 true → `logFailedCall`이 실제로 실행됨. 이걸 새
테스트 4개가 직접 증명(`failedLogs.get(0).getInputTokens()`가 스텁한 토큰수와 일치).
`HierarchicalSummaryIndexWriter`/`writeModuleSummary`/`writeRepositorySummary` 자체도 diff에
없음 — 무변경 확인.

- **판정: 심각 없음.**

## 3. 상호작용 (설계가 명시한 4개 항목)

**(a) 레포 공백 → 기능추출 차단**: 레포 공백 throw(377-380행)가 `extractAndWriteFeatures` 호출
(386행)보다 코드상 앞이고, 둘 다 같은 `try` 블록 안이라 throw 즉시 `catch`로 빠져
`extractAndWriteFeatures`는 실행되지 않음. `repositorySummaryBlankSummaryIsRecordedAsA...` 테스트가
`verifyNoInteractions(featureExtractionClient)`로 직접 증명 — 목킹된 “호출이 없었다”는 최강 단언.

**(b) 재인덱싱 시 기존 값 유지**: throw가 `writeModuleSummary`/`writeRepositorySummary` 호출 **전**에
발생하므로 write 자체가 스킵됨 → DB의 기존 행이 안 건드려짐. 두 회귀 테스트
(`moduleSummaryBlankOnReindex...`, `repositorySummaryBlankOnReindex...`)가 1차 성공 인덱싱 후
파일을 변경해 재생성을 강제하고, 2차 응답을 공백으로 스텁해 기존 텍스트(`"module A summary v1"`,
`"repo summary v1"`)가 그대로 남는지 직접 확인. 레포 케이스는 `extractFeatures`가 `times(1)`
(최초 성공 시 1회뿐)임도 검증 — 재인덱싱에서 재호출되지 않았음을 증명.

**(c) 격리**: `moduleSummaryBlankSummaryIsRecordedAsA...` 테스트가 moduleA 공백/moduleB 정상
2개 모듈로 형제 모듈 격리를 직접 검증(moduleB summary present). 기존 catch 구조(모듈 루프 내부
try/catch, per-module)를 그대로 재사용했으므로 당연한 결과지만 테스트로 명시적으로 고정됨.

**(d) 레포 공백에도 파이프라인 READY 유지**: 두 신규 테스트 모두
`repository.getStatus()).isEqualTo(RepositoryStatus.READY)`를 직접 단언. 파이프라인 레벨 catch
(`repository.status=FAILED`)는 diff에 없고, `runHierarchicalSummaryPass`의 catch가 예외를
삼켜(rethrow 없음) 상위로 전파되지 않으므로 논리적으로도 일치.

- **판정: 심각 없음.** 설계가 요구한 4개 상호작용 전부 코드 확인 + 테스트 단언 이중으로 커버됨.

## 4. 회귀

정상(비공백) 경로: 기존 `repositorySummaryFailureWithUsageIsRecordedAsA...` 등 usage 없는 실패
케이스(#14 회귀 대상) 테스트는 diff에서 손대지 않았고 여전히 통과 — 그대로 402건에 포함.
공백 가드가 `if` 블록으로 삽입만 됐을 뿐 기존 성공 경로 코드(`writeModuleSummary`/
`writeRepositorySummary` 호출부)는 순서·인자 무변경.

- **판정: 심각 없음.**

## 5. 과설계 여부

변경 파일은 `IndexingService.java` 1곳(+20줄, if 블록 2개)과 테스트뿐. `HierarchicalSummaryIndexWriter`,
`LlmUpstreamException`, 스키마, 신규 의존성, 신규 LLM 호출 전부 0 — grep/diff로 직접 확인. backlog
항목을 정확히 그 범위(§③-4가 이미 지정한 패턴)로만 닫았고, "과거 저장된 빈 요약 마이그레이션"은
의도적으로 범위 밖으로 남겨 별도 backlog 판단으로 미룸 — 적절한 스코프 절제.

- **판정: 미약도 없음.**

## 결론

차단 사유 없음. 등급: 전 항목 **심각/보통 없음**, 미약 0건. 대칭성·catch 재사용·설계가 요구한
4개 상호작용(기능추출 차단/기존값 보존/격리/READY 유지) 모두 코드 확인과 테스트 단언으로
이중 검증됨. `./gradlew test` 402 green 직접 재확인. CLAUDE.md §2 하드룰(신규 의존성/예외/스키마/
LLM 호출 0) 위반 없음. backlog 이관 불필요 — 이번 슬라이스로 완전히 닫힘. agent-a-coder에게
구현 "왜" 로그 작성 요청으로 넘김.
