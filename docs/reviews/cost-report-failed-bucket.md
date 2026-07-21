# 리뷰: 비용 리포트 개선 — 예방(청크 없음 낭비 차단) + 가시화(failed 버킷)

- 리뷰 대상: 미커밋 diff (main `4672850` 기준, agent-a-coder 구현). PR #12(생성 실패 처리)의 직접 후속.
- 설계 문서: `docs/design/cost-report-failed-bucket.md`
- 리뷰어: agent-b-reviewer
- 검증: `./gradlew test --max-workers=1 --rerun` — **380 tests, 0 failures/errors** (`--rerun`으로 캐시 재사용이 아닌 실제 재실행 확인). 프론트 `npx vitest run` — **87 tests, 0 failures**. `npx tsc --noEmit` — 오류 0.

## 등급: **승인 가능 (블로킹 없음)**. 미약 2건.

---

## 1. 코드별 동작 예측 및 이상 여부

### `CodeChunkRepository.existsEmbeddedByRepositoryId` (신설)
- HQL: `SELECT COUNT(c) > 0 FROM CodeChunk c WHERE c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL`.
  `findNearestByRepository`의 WHERE절(`sf.repository.id = :repositoryId AND c.embedding IS NOT NULL`)과 **글자 그대로 동일** — "exists=true인데 nearest가 못 찾는다"류 불일치 없음. 확인됨.
- `CodeChunkRepositoryTest`에 4개 케이스(임베딩 있음/청크는 있지만 미임베딩/청크 자체 없음/타 레포 격리) 신설 — 특히 "청크 row는 있지만 embedding IS NULL"을 별도로 검증해 `countByRepositoryId`(모든 청크)와 혼동하지 않음을 실증. 통과 확인.
- **[미약]** 이미 존재하는 `countEmbeddedByRepositoryId`(Week 6 indexing-status용, 동일 WHERE절의 `COUNT(c)` 버전)와 조건이 100% 겹친다. `existsEmbeddedByRepositoryId`를 새로 추가하는 대신 `codeChunkRepository.countEmbeddedByRepositoryId(repositoryId) > 0`를 자바 쪽에서 쓰는 선택지도 있었다. 설계 문서(§②A 주석)는 "`COUNT(c) > 0`가 쿼리 자체에서 short-circuit되어 매칭 행 전체를 세는 것보다 싸다"고 근거를 대는데, 이 HQL은 `EXISTS`나 `LIMIT 1`이 아니라 여전히 `count(*) > 0`로 컴파일되므로(PostgreSQL이 이 형태를 semi-join으로 자동 재작성하지 않는 한) 실제로는 `countEmbeddedByRepositoryId`와 DB에서 하는 일이 사실상 같다 — 성능상 이점 주장은 근거가 약하다. 기능은 정확하고 테스트로 실증됐으니 **블로킹 아님**, 다만 두 메서드가 사실상 같은 일을 하는 코드 중복이므로 후속 정리(하나로 합치거나 주석에서 short-circuit 주장 삭제) 권고.

### `GenerationService.generate` — 예방 체크
- `RepositoryNotReadyException` 체크 직후, `try` 블록(=첫 네트워크 호출) **전**에 삽입된 것을 코드로 직접 확인. `existsEmbeddedByRepositoryId`가 false면 `NoIndexedContentException`을 던지고 `voyageEmbeddingClient`/`generationClient` 어느 쪽도 호출되지 않는 경로 — Voyage 낭비 호출이 실제로 제거됨(`GenerationServiceTest`에서 `verifyNoInteractions(voyageEmbeddingClient)` + `logsFor(repository)`가 빈 리스트임을 검증, 통과).
- `generate()`는 클래스/메서드 어디에도 `@Transactional`이 없음(grep 확인) — 예방 체크와 `findNearestByRepository` 사이에 Voyage 네트워크 호출이 끼어 있어 두 쿼리를 하나의 트랜잭션으로 묶을 수 없다는 설계 근거가 코드와 일치.
- **사후 `chunks.isEmpty()` throw 유지 판정: 타당함.** 두 조회 사이에 트랜잭션이 없고 그 사이 느린 Voyage 호출이 끼어 있어, 동시에 같은 레포의 재인덱싱이 `deleteBySourceFileId`로 청크를 지우면 존재 체크는 통과했는데 nearest가 빈 리스트를 반환하는 진짜 레이스가 가능 — 죽은 코드가 아니라 실질적 방어선. 두 throw 모두 동일 예외/409라 사용자 영향도 없음. 근거 주석도 코드에 남겨져 있음(확인).

### `CostReportService.bucketFor` 일반화
- `Set<String> classification` → `Predicate<String> classifier`로 시그니처 변경, 호출부는 `INDEXING_PURPOSES::contains`/`GENERATION_PURPOSES::contains`/`purpose -> purpose.endsWith("_FAILED")` 세 곳. 로직(purpose 순회 → 매칭되면 `purposes`/`calls`/`cost` 누적)은 무변경, 조건만 외부화 — 오버로드 두 개로 쪼개지 않은 것도 정당(로직이 완전히 동일하므로).
- **세 버킷 상호배타 확인**: `INDEXING_PURPOSES = {FILE_SUMMARY, MODULE_SUMMARY, REPO_SUMMARY, EMBEDDING, FEATURE_EXTRACTION}`, `GENERATION_PURPOSES = {QUERY_EMBEDDING, GENERATION}` — 코드로 직접 읽어 확인, 어느 것도 `_FAILED`로 끝나지 않음. `MaterialWriter`가 실제로 쓰는 실패 purpose는 `QUERY_EMBEDDING_FAILED`/`GENERATION_FAILED` 둘뿐(grep 확인) — `endsWith("_FAILED")`와 정확매칭 Set이 절대 겹치지 않음.
- `CostReportServiceTest`의 신규 테스트 3개(`failedSuffixedPurposesAreClassifiedIntoTheFailedBucketNotIndexingOrGeneration`, `anArbitraryFutureFailedSuffixPurposeJoinsTheFailedBucketBySuffixNotAnExplicitSet`, `failedBucketIsEmptyNotNullWhenNoFailedCallsHaveEverBeenLogged`)가 배타성·미래 purpose 자동 합류·빈 버킷 상태를 각각 직접 검증 — 통과 확인.
- `totalEstimatedCostUsd = 0.180000`(= 0.02+0.01+0.15, `QUERY_EMBEDDING` 성공분 포함) — 테스트로 직접 확인, `_FAILED` 비용이 이미 총합에 포함돼 있었다는 설계 주장과 일치. "총합 = 명명 버킷 합" 등식이 이제 성립(indexing+generation+failed = total, 미분류 purpose가 없는 한).

### `CostReportResponse` / 프론트
- `record`에 `failed` 필드가 `generation` 바로 뒤에 additive로 추가됨. 포지셔널 생성자를 직접 호출하는 소비자 4곳(`CostReportService.build()`, `CostReportControllerTest` 기존 4개 테스트)이 전부 갱신돼 컴파일됨 — 빠뜨린 호출부 없음(컴파일이 곧 grep 역할).
- `frontend/src/api/types.ts`의 `CostReportResponse` 인터페이스에 `failed: CostBucket`을 동일 위치에 추가, `RepositoryDetailPage.test.tsx`의 `readyCost` 픽스처도 갱신 — 백엔드/프론트 동시 갱신이라 배포 시차 이슈(단일 배포물이라 실질적으로 없음) 우려도 설계대로 해소됨.
- `RepositoryDetailPage.tsx`는 `failed.calls > 0`일 때만 렌더 — 기존 `costItem`/`costLabel`/`costValue` 클래스 재사용, 새 CSS 없음. `errorMessage`가 `status==='FAILED'`일 때만 보이는 기존 패턴과 일관. 과설계 아님.

---

## 2. 직전 슬라이스(PR #12) 테스트 갱신 검증 — **정당한 조정, 커버리지 증발 아님**

핵심 질문: 예방 체크로 "청크 없음 → Voyage 성공 → `QUERY_EMBEDDING_FAILED` 비용 기록" 경로 자체가 사라졌는데, 이 경로가 검증하던 "실패 비용 기록" 동작이 다른 곳에서 여전히 커버되는가.

- **`generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet` → `...WithoutCallingVoyageOrSonnet`로 개명·재작성**: 예방 체크가 생긴 이상 이 시나리오에서 Voyage 호출 자체가 더는 일어나지 않으므로(설계상 의도된 동작), 기존 단언(`QUERY_EMBEDDING_FAILED` 로그 1건 존재)은 지금 코드에서 물리적으로 불가능해진 상태를 검증하던 것 — 갱신하지 않으면 오히려 이 테스트가 거짓으로 실패한다. 새 버전은 `verifyNoInteractions(voyageEmbeddingClient)` + `logsFor(repository)`가 비어있음을 검증 — **"실패 비용 0건"이 되는 낭비-제거 자체가 새 단언 대상**이라 정당한 방향 전환.
- **"실패 시 비용 기록" 동작 자체의 커버리지는 증발하지 않음**: `generateWhenQueryEmbeddingItselfThrowsAnLlmUpstreamExceptionRecordsOnlyThatRowAndNeverCallsGeneration`가 여전히 존재하고, 이번에 임베딩된 청크 1개를 픽스처에 추가해 예방 체크를 통과시킨 뒤, Voyage가 `LlmUpstreamException(purpose=QUERY_EMBEDDING_FAILED)`을 던지는 시나리오에서 `logsFor(repository)`가 정확히 그 purpose/model/inputTokens로 1건 기록됨을 그대로 검증(라인 351-354 부근, 변경 없음). 즉 PR #12가 지키려던 "실패해도 그때까지의 usage는 비용 기록에 남는다"는 동작은 **벤더 5xx/업스트림 실패라는 더 현실적인 트리거로 이관되어 그대로 검증되고 있다** — 픽스처만 바꿔 통과시킨 게 아니라 검증 의도가 유지된 채 자리를 옮긴 것.
- **추가된 신규 케이스**: `generateOnARepositoryWithOnlyUnembeddedChunksAlsoFailsFastWithoutCallingVoyage`(청크 row는 있지만 전부 미임베딩) — `existsEmbeddedByRepositoryId`의 `embedding IS NOT NULL` 조건이 실제로 이 케이스를 놓치지 않는지 직접 검증, 기존엔 없던 엣지케이스. 순수 증분.
- `generateWhenQueryEmbeddingItselfThrowsA(n LlmUpstream|RawRestClient)Exception...` 두 테스트도 동일한 이유(예방 체크가 먼저 걸려 원래 의도한 "Voyage 자체 실패" 시나리오에 도달 못 함)로 임베딩된 청크 1개 픽스처를 추가 — 각각 목적을 그대로 유지한 채 전제조건만 보강한 정당한 수정.

**결론: 픽스처 변경 4건 모두 "커버리지를 죽인" 것이 아니라 "예방 체크 도입으로 원래 테스트가 의도했던 시나리오에 도달하지 못하게 된 것을 재발견해 전제조건을 보강"한 경우다.** 검증 대상 동작(실패 시 usage 기반 비용 기록)은 벤더 실패 케이스로 여전히 100% 커버됨.

---

## 3. 비용 회계 일관성 — 문제 없음

- `failed`가 `indexing`/`generation`과 배타적임을 §1에서 코드·테스트 양쪽으로 확인.
- `totalEstimatedCostUsd`는 무변경(`byPurpose` 전체 순회) — `_FAILED` 행이 이미 포함돼 있었다는 설계 주장과 테스트 결과 일치.
- `Predicate` 일반화 자체가 기존 인덱싱/제네레이션 버킷 분류를 바꾸지 않았음: 기존 `CostReportServiceTest`의 인덱싱/제네레이션 버킷 테스트가 리팩터 이후에도 무변경으로 통과(회귀 기준 충족, 380 tests green에 포함).

## 4. API 계약 — 안전

- `record` 필드 추가는 additive. Jackson 직렬화는 필드 순서에 의존하지 않으므로(JSON은 키-값), `failed`를 어느 위치에 추가하든 기존 소비자가 이미 알고 있는 필드엔 영향 없음.
- 포지셔널 레코드 생성자를 직접 호출하는 4개 테스트 호출부 전부 갱신 확인(컴파일 자체가 누락 여부를 강제).
- 신규 컨트롤러 테스트(`repositoryReportSurfacesTheFailedBucketWhenThereAreFailedCalls`)가 `failed`가 실제 JSON 응답 바디에 노출됨을 직접 검증.

## 5. 과설계 여부 — 문제 없음

- `Predicate<String>` 일반화는 표준 라이브러리, 로직 중복 제거가 실질적 목적이며 새 추상화 계층을 만들지 않음. 정당.
- 프론트 조건부 렌더(`calls > 0`)는 기존 컨벤션(`errorMessage`)과 일관, 새 CSS 없음.
- 변경 범위가 설계 문서에 명시된 파일(`CodeChunkRepository`, `GenerationService`, `CostReportService`, `CostReportResponse`, 프론트 2개)과 그 테스트로 정확히 한정됨 — `docs/backlog.md`/`docs/decisions.md`에 이번 슬라이스와 무관한 변경 섞여있지 않음(git status로 직접 확인, PR #12 리뷰 때 지적했던 "무관한 변경 혼입" 문제 재발 없음).

## 6. Hard-rule 체크 (CLAUDE.md §2)

| 규칙 | 상태 |
|---|---|
| `./gradlew test` 통과 | `--rerun`으로 실제 재실행, 380 tests 0 failure — 통과 |
| 신규 LLM 호출 승인 없이 추가 | 없음. 오히려 청크 없는 레포에 대한 Voyage 호출 1건이 **줄어듦**(코드·테스트로 확인) |
| 원본 소스 DB 저장 안 함 | 해당 없음(이번 슬라이스는 존재 체크 쿼리 + 비용 집계 로직만) |
| 신규 의존성/파일 삭제 승인 없이 | `java.util.function.Predicate`는 표준 라이브러리, 신규 의존성 0. 파일 삭제 0 |
| API 키 하드코딩 | 없음(diff 전체 grep으로 재확인) |
| 스키마 변경 | 0(`code_chunk`/`llm_call_log` 테이블 구조 무변경, `purpose`는 기존 자유 문자열 컬럼) |

## 7. 발견 사항 요약

| # | 내용 | 등급 |
|---|---|---|
| 1 | `existsEmbeddedByRepositoryId`가 기존 `countEmbeddedByRepositoryId`와 WHERE절이 완전히 겹치는 중복 쿼리. `COUNT(c) > 0`가 `count(*)`보다 싸다는 주석 근거는 이 형태(EXISTS/LIMIT 아님)에서는 실제로 성립하지 않을 가능성이 높음 — 기능은 정확하지만 후속 정리(메서드 통합 또는 주석 수정) 권고 | 미약 |
| 2 | `docs/backlog.md` 143행(이 슬라이스가 정확히 해결하는 "failed 버킷 미포함" 항목)이 아직 완료 표시가 안 됨 — 106행 항목처럼 `[완료, ...]` 마킹 권고(커밋/로그 단계에서 처리) | 미약 |

## 8. 프로세스 메모 (블로킹 아님)

- 현재도 `main` 브랜치 위 uncommitted 상태(기능 브랜치 없음) — 직전 리뷰(`generation-failure-handling.md`)에서 지적했던 것과 동일한 상황이 반복됨. 커밋 전 기능 브랜치 생성 필요(예: `feat/cost-report-failed-bucket`).
- 이번 태스크 지시대로 **커밋·푸시는 수행하지 않음**(리뷰 리포트만 산출).

## 9. Agent A에게

- 리뷰 결과 블로킹 사유 없음. 직전 슬라이스 테스트 4건 갱신 모두 정당한 것으로 판정(§2).
- 미약 2건(§7)은 급하지 않음 — 원하면 이번 로그에 언급만 하고 다음 슬라이스로 넘겨도 됨. 특히 #2(backlog 143행 완료 표시)는 로그 작성 시 같이 처리해줄 것을 권고.
- 이제 구현 "왜" 로그를 `docs/design/cost-report-failed-bucket.md`에 append해 주기 바람. 로그 완료 후에도 **커밋은 사용자 지시 없이는 진행하지 않음**(이번 태스크 범위가 리뷰로 한정됨).
