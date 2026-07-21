# Week 6 — 인덱싱 상태 투명성 (리뷰)

리뷰 대상: main HEAD `a9eede8` 기준 미커밋 워킹트리 (design: `docs/design/week6-indexing-status.md`). 커밋/푸시 없음 — 리뷰 보고서만.

## 0. 검증 결과 요약

- `./gradlew test`: **PASS** (39개 테스트 클래스, 331개 테스트, 실패/에러 0). 참고: 샌드박스 하에서 첫 실행은 JUnit XML 리포트 쓰기 단계에서 "Could not write XML test results" 오류로 빌드가 실패했으나, 이는 테스트 자체의 실패가 아니라 병렬 XML 파일 쓰기가 샌드박스 파일시스템 제약과 충돌한 환경 아티팩트였다. 샌드박스 해제 후 재실행하면 `BUILD SUCCESSFUL`, 모든 XML 리포트에 `failures="0" errors="0"`. 향후 이 에이전트로 같은 증상이 재현되면 "테스트 실패"로 오판하지 말 것.
- 신규 LLM 호출: **0** (설계·코드 전부 확인, `IndexingProgressService`/`IndexingFailureMessages` 모두 순수 DB 읽기/문자열 매칭).
- 신규 의존성: **없음**.
- 파일 삭제: **없음**.
- 하드코딩된 키/토큰: **없음**.

## 1. 실패 사유 유출 방지 (최우선 검증 항목) — 판정: 안전

`IndexingFailureMessages.java`를 라인 단위로 확인했다.

- `forFailure(Throwable)` 리턴 경로는 세 가지뿐: `NOT_FOUND_OR_PRIVATE`/`TIMEOUT`/`NETWORK_UNREACHABLE`/`FALLBACK` 4개 `private static final String` 상수 중 하나, 그리고 500자 방어적 truncate. 문자열 결합(`+`)이나 `String.format`으로 `failure`의 메시지·`getCause()` 텍스트를 리턴값에 끼워 넣는 코드는 어디에도 없다 — `matchCauseChain`은 `message.toLowerCase().contains(...)`로만 원문을 사용하고, 매칭 결과에 따라 상수를 고르기만 한다.
- 원인 체인 순회: `for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause())` — `MAX_CAUSE_DEPTH=5`로 유한 루프, `current`가 자기 자신을 원인으로 가리키는 병적인 경우에도 깊이 상한 때문에 무한루프 불가능. `message == null`은 `continue`로 건너뛰어 NPE 없음(`toLowerCase()` 호출 전에 null 체크).
- 실제 위협 모델 검증: `GitCloneSource.resolveLocalDirectory()`를 읽어 확인한 결과, exit code 비정상 종료 시 `"git clone failed (exit " + exitCode + ") for " + repositoryUrl + ": " + outputBuilder...`로 **git의 stderr 원문(임시 디렉토리 경로를 포함할 수 있는 "Cloning into '...'" 류 출력 포함)이 예외 메시지에 실제로 섞인다** — 설계 문서가 예로 든 유출 시나리오가 이론이 아니라 실제 코드 경로에서 재현 가능함을 확인했다. `IndexingFailureMessages`가 이 원문을 절대 리턴값에 넣지 않는 구조라는 게 핵심 방어선이고, 코드 리딩으로 이 방어선이 실제로 지켜지고 있음을 확인했다.
- 테스트(`IndexingFailureMessagesTest`)에 보안 회귀 테스트 2개가 명시적으로 존재: `resultNeverContainsAnySubstringOfTheOriginalExceptionMessage` (URL/exit code 조각 미포함 검증), `resultNeverContainsAServerTempDirectoryPath` (`/var/folders`, `codelearn-clone` 미포함 검증). 원인 체인 깊이 경계(4단계 vs 5단계 초과)도 양방향으로 테스트됨.
- DB 저장 경로(`IndexingService`)도 확인: catch 블록에서 `IndexingFailureMessages.forFailure(pipelineFailure)`의 리턴값만 `setErrorMessage`에 넣고, `log.warn(...)`에는 원본 `pipelineFailure`를 그대로 넘긴다 — "정제된 사유는 DB/API, 원본은 서버 로그" 이원화가 코드로 지켜지고 있다.

**결론: 유출 벡터 없음.** 등급 매길 이슈 자체가 발견되지 않았다.

## 2. 에러 세팅/클리어 정합성 — 판정: 정확

- `IndexingService.indexRepository` 시작부(파이프라인 catch보다 먼저): `setStatus(INDEXING)` 직후 `setErrorMessage(null)` 후 같은 `save()`. non-REST 직접 호출자(테스트 등)도 커버.
- `IndexingReservationWriter.reserve()`: `setStatus(INDEXING)` 직후 `setErrorMessage(null)`, 같은 트랜잭션·같은 `save()`.
- 파이프라인 catch: `setStatus(FAILED)` + `setErrorMessage(forFailure(...))`를 같은 `save()` 호출 하나에 묶어서 커밋 — "FAILED인데 errorMessage가 비어 있는" 또는 그 반대의 중간 상태가 DB에 관측될 여지가 없다(단일 `save()`이므로 원자적).
- READY 성공 경로(158~163줄)는 `errorMessage`를 전혀 건드리지 않는다 — 시작 시점에 이미 null로 클리어했으므로 READY 상태에서 `errorMessage`가 non-null로 샐 경로가 없다. 테스트(`aSuccessfulReindexAfterAFailureClearsThePreviousErrorMessage`, `reservingAFailedRepositoryClearsItsPreviousErrorMessage`)가 이 불변식을 직접 검증.

이슈 없음.

## 3. 진행률 쿼리 (`IndexingProgressService` + 4개 리포지토리 메서드) — 판정: 설계대로

- `SourceFileRepository.countByRepositoryId`(파생 메서드, `idx_source_file_repository`), `FileSummaryRepository.countByRepositoryId`(`sourceFile.repository.id` 조인 `@Query`), `CodeChunkRepository.countByRepositoryId`/`countEmbeddedByRepositoryId`(동일 조인 패턴), `LlmCallLogRepository.findMaxCreatedAtByRepositoryId`(`MAX`, `Optional` 래핑) — 전부 확인. 각 메서드가 단일 집계 쿼리이고 컬렉션을 순회하며 추가 쿼리를 내는 지점이 없어 N+1 없음.
- `IndexingProgressService.buildProgress`: `findById` 1개 + 집계 5개 = 고정 6개, 레포 크기와 무관 — 설계·코드 일치.
- `status != INDEXING`이면 `phase = null` (line 70-72) — 정확히 구현됨. phase 5분기 휴리스틱(`phaseFor`)도 설계 표와 1:1 대응하며 단위 테스트(`IndexingProgressServiceTest`)가 5분기 전부 커버.
- 퍼센트/분모 필드 없음 — `IndexingProgressResponse` record에 `filesCollected/filesSummarized/chunksTotal/chunksEmbedded/lastActivityAt`만 존재, `progressPercent`류 필드 없음. 오해 방지 요구사항 충족.
- 리포지토리 테스트(`SourceFileRepositoryTest`/`FileSummaryRepositoryTest`/`CodeChunkRepositoryTest`/`LlmCallLogRepositoryTest`)가 레포 격리·빈 상태(0 또는 `Optional.empty()`)·부분 진행 상태를 각각 커버.

이슈 없음.

## 4. 마이그레이션 V7 — 판정: 정상

`ALTER TABLE repository ADD COLUMN error_message VARCHAR(500);` nullable, 기본값 없음. 기존 마이그레이션 확인 결과 V1~V6이 이미 존재(`V5__add_repo_feature.sql`, `V6__add_repo_feature_extraction_marker.sql`) — 설계 문서 초안엔 "V5"로 적혀 있었지만 실제 구현은 올바르게 **V7**로 넘버링되어 있어 충돌 없음. nullable 컬럼 추가라 기존 행에 영향 없음, 롤백/백필 불필요.

## 5. 프론트엔드 — 판정: 이상 없음, 미약 이슈 1건

- FAILED 상태: `ErrorState` 재사용, `errorMessage ?? '알 수 없는 오류로 인덱싱이 실패했습니다.'` 폴백 확인. `ErrorState`는 `<p>오류: {message}</p>`로 JSX 텍스트 노드에 직접 바인딩되므로 React가 자동 이스케이프한다 — `dangerouslySetInnerHTML` 없음, XSS 벡터 없음. 서버 측 `errorMessage`도 고정 상수뿐이라 이중으로 안전.
- INDEXING 진행률/하트비트: `progressState`가 `isPolling`이 아닐 때 `Promise.resolve(null)`로 단락 처리되어 불필요한 요청이 없다. `usePolling(progressState.refetch, POLL_INTERVAL_MS, isPolling)`이 `repoState`의 폴링과 같은 `isPolling` 게이트·같은 4초 간격을 공유 — 설계·테스트(`polls getRepositoryProgress on the same interval ... and stops once READY`) 일치. `formatEmbeddingProgress`가 `chunksTotal === 0`일 때 "임베딩 대기 중"으로 분기해 "0/0"을 "0% 완료"로 오독할 여지를 막음. `formatHeartbeat`는 폴링 틱마다 재계산되고 별도 1초 타이머 없음 — 설계 §③-7과 일치.
- 스피너는 순수 CSS `@keyframes`, 신규 이미지/라이브러리 없음.
- **[미약] 두 폴링 타이머의 비동기성**: `repoState`용 `usePolling`과 `progressState`용 `usePolling`은 각각 독립된 `setInterval`이다. `progressState`의 이펙트는 `isPolling`이 `false→true`로 바뀐 시점(즉 `repoState`가 처음 응답을 받은 후)에야 시작되므로, 두 인터벌의 틱이 정확히 동시에 발화하지 않고 약간의 위상차가 생길 수 있다. 기능적으로는 문제없음(각자 4초 간격으로 계속 폴링) — 설계도 "폴링 부하 2배"를 이미 인지·수용했으므로 이 위상차 자체는 이슈가 아니라 참고 사항.
- `RepositoryListPage.tsx`는 설계에서 "선택 사항"으로 명시한 대로 이번 슬라이스에서 변경되지 않았다(테스트 픽스처만 `errorMessage` 필드 추가로 타입 동기화) — 스코프 축소이지 결함 아님.

## 6. 오버엔지니어링 점검 — 판정: 없음

- 신규 파일은 설계가 예고한 3개(`IndexingFailureMessages`, `IndexingProgressService`, `IndexingProgressResponse`) + 마이그레이션 1개 + 대응 테스트뿐. 그 외는 전부 기존 파일에 필드/메서드 추가.
- `IndexingProgressService`가 컨트롤러에 로직을 흘리지 않고 `CostReportService`와 같은 배치를 그대로 따름.
- WebSocket/SSE, phase DB 컬럼화, 퍼센트 필드 등 설계가 명시적으로 기각한 대안들이 실제로 구현되지 않았음을 확인.

## 7. 하드룰 준수 체크리스트

| 규칙 | 판정 |
|---|---|
| `./gradlew test` 통과 | PASS (331/331) |
| 신규 LLM 호출 사전 승인 없이 추가 | 해당 없음 (신규 호출 0) |
| 원본 소스코드 DB 저장 | 해당 없음 (이 슬라이스는 원본 소스 대상이 아님) |
| 신규 의존성 무단 추가 | 없음 |
| 기존 파일 무단 삭제 | 없음 |
| API 키/토큰 하드코딩 | 없음 |

## 8. 등급별 이슈 목록

- 심각(critical): 0건
- 보통(moderate): 0건
- 미약(minor): 1건 — §5의 두 폴링 인터벌 위상차 (기능 결함 아님, 참고용 기록)

## 9. 비차단 후속 backlog 후보

이번 리뷰에서 커밋을 막을 정도의 이슈는 없었으나, 다음은 향후 별도 슬라이스로 검토할 만한 항목이다(지금 backlog.md에 추가하지 않음 — Agent A/사용자 판단 필요):

1. `/progress` 엔드포인트가 `docs/backlog.md`의 "[Phase 1] 인증 붙을 때 함께 잠글 것" 항목에 이미 잘 추가되어 있음을 확인 — 별도 조치 불필요, 그대로 유지.
2. `phaseFor`의 "FINALIZING" 단계는 계층 요약 패스 전체(모듈+레포+기능추출)를 뭉뚱그리므로, 대형 레포에서 이 구간이 오래 걸리면 사용자에게 "멈춘 것처럼" 보일 수 있음 — 설계가 이미 인지한 한계(무침습 우선)이므로 지금 손대지 않는 게 맞고, 실사용 중 체감 문제가 생기면 그때 재검토.

## 10. 다음 단계

리뷰 결과 커밋을 막을 이슈가 없다. Agent A에게 구현 "왜" 로그 작성을 요청한다. 로그 작성 후 사용자에게 커밋 승인을 받고(현재는 커밋 자체가 이번 태스크 범위 밖 — "커밋·푸시 금지, 리뷰 보고서만" 지시를 따랐다), 이후 커밋 → 푸시 승인 요청 → 푸시 순서로 진행한다.
