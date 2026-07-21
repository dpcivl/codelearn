# Week 6 — 기능(feature) 기반 section (리뷰)

리뷰 대상: 워킹트리 미커밋 변경 (base = `main` `03afdd4`). 설계: `docs/design/week6-feature-sections.md`
(구현 승인 addendum 포함). 이 슬라이스는 앞서 미커밋이던 `docs/design/week6-generation-ux.md`(section 칩
= 모듈 경로, materialType 드롭다운)를 흡수·진화시켰다. `docs/design/week6-indexing-status.md`는 별개
대기 슬라이스라 리뷰 범위에서 제외.

검증 환경: `./gradlew test` 전체 실행 → **BUILD SUCCESSFUL** (5 actionable tasks, 회귀 없음). 신규
의존성 diff 확인(`build.gradle.kts`/`frontend/package.json` 무변경) → **0건**. 삭제 파일 → **0건**.
하드코딩 키/토큰 grep → **0건**(전부 `properties.getApiKey()` 경유, 환경변수/`application.yml`).

## 1. 신규 LLM 호출 — 입력·출력 안전성 (`HaikuFeatureExtractionClient`)

`src/main/java/com/codelearn/llm/HaikuFeatureExtractionClient.java`

- **입력이 원본 코드가 아님을 코드 레벨로 확인**: `extractFeatures(repositoryIdentifier, repoSummaryText,
  moduleSummaryTexts)` — 호출부(`IndexingService.runHierarchicalSummaryPass`, `RepoFeatureService.backfill`)
  모두 `repository.getRepoSummaryText()`와 `moduleSummaryRepository`가 이미 갖고 있는 `ModuleSummary::getSummaryText`만
  넘긴다. `SourceFile`/`CodeChunk`/파일 원본을 참조하는 경로가 이 클라이언트 어디에도 없다 — CLAUDE.md §4/PROJECT_SPEC §6 준수.
  입력 캡 `FEATURE_EXTRACTION_INPUT_CHAR_LIMIT = 6000`도 기존 계층 요약과 동일 자릿수로 폭주 방지.
- **파싱 견고성**: 코드펜스 스트리핑(`extractJsonArray`: 첫 `[`~마지막 `]`), Jackson 역직렬화 실패·빈 배열·null
  label 모두 예외를 던지지 않고 빈 리스트로 수렴(`parseFeatures`) — 악성/깨진 응답에 크래시 없음, 확인됨.
- **12개 초과 절단**: `MAX_FEATURES = 12`로 루프 중 `break` — 방어 이중화(프롬프트 지시 + 코드) 확인.
- **라벨/설명 트렁케이션**: 200자/500자, `truncate()`로 컬럼 초과 방지(DB `VARCHAR(256)/(512)` 제약과 정합 —
  `RepoFeature.label`은 200 < 256, `description`은 500 < 512로 여유 있음). 문제 없음.
- 로그에 원본 프롬프트 전체를 남기지 않음(`log.warn`은 `repositoryIdentifier`만 포함) — 민감정보 로그 유출 없음.

## 2. 호출 트리거(1차 경로) — 인덱싱 파이프라인 (`IndexingService`/`HierarchicalSummaryIndexWriter`)

- `regenerateRepoSummary` 조건(레포 요약 재생성 필요 여부)을 그대로 재사용해 기능 추출을 트리거 — 완전 무변경
  재인덱싱은 여전히 Haiku 호출 0회. `IndexingServiceTest.completelyUnchangedReindexMakesNoLlmCalls`류 테스트가
  `verify(featureExtractionClient, times(1))`을 첫 인덱싱에만 기대하고 이후 무변경 재인덱싱에서 재검증 — 실제로
  회귀 테스트가 존재함(코드 확인).
- 레포 요약 쓰기 **성공 후**에만 기능 추출 호출(`extractAndWriteFeatures`는 `writeRepositorySummary` 다음 줄) —
  `catch (Exception repoSummaryFailure)`가 상위에서 감싸므로 레포 요약 실패 시 기능 추출은 아예 도달하지 않음.
  `featureExtractionIsNeverCalledWhenTheRepoSummaryCallItselfFails` 테스트로 확인됨.
  기능 추출 자체의 실패는 별도 `try/catch`(`extractAndWriteFeatures` 내부)로 격리 — 레포 요약이 이미 커밋된 뒤이므로
  롤백 없이 인덱싱 전체는 READY로 계속 진행. 확인됨.
  단, 로깅(`logFeatureExtractionCall`)과 저장(`writeRepoFeatures`)이 같은 `try` 블록 안에서 순차 호출되므로,
  `logFeatureExtractionCall`이 던지면(예: DB 순단) 이미 성공한 추출 결과가 저장되지 않고 통째로 스킵된다 — 흔치
  않은 실패 모드이고 인덱싱 자체는 안전하게 계속되므로 **미약**으로만 기록.
- `clearRepositorySummary`/`clearRepoFeatures`가 같은 분기(모듈 0개)에서 함께 호출 — stale 칩 방지 확인.
- 비용 로깅: `logFeatureExtractionCall`이 파싱 성공/실패와 무관하게 항상 `llm_call_log`에 `FEATURE_EXTRACTION`
  purpose로 기록(`HierarchicalSummaryIndexWriterTest.logFeatureExtractionCallAlwaysWritesALlmCallLogRow...`),
  `CostReportService.INDEXING_PURPOSES`에 합류 확인(`CostReportServiceTest` 회귀 케이스, 인덱싱 버킷 합산 검증).
  작업 지시에 언급된 실측(556→557, +$0.0036)과 코드 경로가 일치.
- N+1: `writeRepoFeatures`는 최대 12행 `deleteByRepositoryId` + 루프 `save` — 레포당 상한이 있어 무시 가능한 비용,
  N+1이라 부를 수준 아님(설계에서 이미 이렇게 정당화, 동의).

## 3. 백필(lazy backfill) — `RepoFeatureService.getSections` (핵심 리스크 영역)

### 발견 — 심각(critical) [2026-07-21 재검토로 **해소 확인** — §3-A 참조]

1. **"레포당 정확히 1회"라는 문서상 보장이 추출 실패/빈 결과 케이스에서 깨진다.**
   `getSections()`의 가드는 "`repo_feature` 행이 이미 존재하는가"만 확인한다(`existing.isEmpty()` 체크,
   락 재확인도 동일 조건). 그런데 `backfill()`은 다음 두 경우 모두 **아무 행도 저장하지 않고** 빈 리스트를 반환한다:
   - `featureExtractionClient.extractFeatures(...)`가 예외를 던지는 경우(네트워크 순단, API 요금/쿼터
     초과, Anthropic 5xx 등) — `catch (Exception backfillFailure)`에서 로그만 남기고 `List.of()` 반환.
   - 호출은 성공했지만 `extraction.features()`가 빈 리스트인 경우(파싱 실패 또는 모델이 의도적으로
     "이 레포는 뽑을 기능이 없다"고 반환) — `if (extraction.features().isEmpty()) return List.of();`

   두 경우 모두 `repo_feature`에 아무것도 쓰이지 않으므로, **바로 다음 `GET .../sections` 호출이 다시
   `existing.isEmpty() == true`를 보고 백필을 처음부터 다시 시도한다.** 즉 이 레포에 대해 매 GET 요청마다
   실제 유료 Haiku 호출이 반복된다 — Javadoc이 명시한 "may make exactly one Haiku call per repository,
   ever — never more"(`RepoFeatureService.java` 35행 근처)와 실제 동작이 다르다.
   프론트 주석(`frontend/src/api/repositories.ts`)도 "still idempotent and safe to call repeatedly ...
   no extra cost after the first call"이라고 적어놨는데 이 역시 실패/빈-결과 경로에서는 사실이 아니다.

   **왜 심각인가**: 이번 작업 지시가 명시적으로 요구한 검증 항목("GET이 부작용(과금)을 갖는 설계의 위험 —
   봇·새로고침 남용")이 바로 이 시나리오다. 동시 요청 레이스는 락으로 잘 막혀 있지만(§3-2 확인), **순차
   재요청(새로고침, 헬스체크 봇, 모니터링 크롤러)** 은 락과 무관하게 매번 새 호출을 만든다. 특히 작은/신규
   레포(모듈이 거의 없어 Haiku가 "뽑을 기능 없음"으로 빈 배열을 자주 반환하는 케이스)나 일시적 Anthropic
   장애 중에 사용자가 페이지를 새로고침하면, 그 레포는 사실상 "GET마다 과금"이 되어 버린다 — 이 프로젝트의
   최우선 규칙(CLAUDE.md §2 "토큰 비용이 이 프로젝트의 급소") 정면 위반 가능성.

   테스트 커버리지도 이 갭을 반영한다: `RepoFeatureServiceTest`에 `extractionFailureIsIsolatedAndReturnsEmpty...`,
   `emptyExtractionResultLogsTheCallButPersistsNoFeatures` 둘 다 **단일 호출** 결과만 검증하고, "실패/빈 결과
   후 같은 레포로 `getSections`를 다시 호출하면 두 번째 호출도 `extractFeatures`를 또 부르는지"를 검증하는
   테스트는 없다 — 즉 이 회귀를 잡아줄 안전망도 현재 없음.

   **권고(Agent A로 회송 필요)**: "1회 시도했다"는 사실 자체를 추적할 방법이 필요하다. 예: (a) 실패/빈-결과여도
   센티널 행(예: `display_order = -1`짜리 placeholder, 또는 `repository`에 `features_extracted_at` 타임스탬프
   컬럼)을 남겨 "이미 시도했음"을 표시하고 재시도는 재인덱싱 경로로만 가능하게 하거나, (b) 최소한 재시도 간
   쿨다운(예: 레포당 backoff)을 두어 새로고침 남용의 비용 폭을 제한. 설계 문서(§③-1)가 바로 이 이유
   ("features_computed_at 같은 추가 상태가 필요해져 모델이 복잡해진다")로 lazy 자체를 처음엔 기각했었는데,
   addendum으로 lazy를 다시 승인하면서 그 상태 관리 필요성이 함께 돌아왔다는 점을 짚어야 한다.

### 발견 — 보통(moderate)

2. **`backfillLocks`(`ConcurrentHashMap<Long, Object>`) 무제한 증가** — 이미 `docs/backlog.md`
   (week6-feature-sections.md 섹션)에 기록되어 있음을 확인. v0 스케일에서 무해하다는 판단에 동의하지만,
   위 #1의 "재시도가 반복된다"는 사실과 결합하면 락 자체는 계속 재사용되므로(같은 repositoryId 키) 락 개수
   증가 속도는 백필 "성공" 레포 수가 아니라 "백필을 시도한 서로 다른 레포 수"에 비례 — 백로그 문구를 "백필이
   실행된 레포 수만큼"에서 "백필이 시도된 서로 다른 레포 수만큼"으로 살짝 정정하면 더 정확하다(락은 성공
   여부와 무관하게 `computeIfAbsent`로 항상 생성됨). 사소한 문구 정정, 기능 영향 없음 — 보통으로 낮춰 기록.

### 확인 — 정상 동작 (문제 없음)

3. **동시 요청 레이스**: `ConcurrentHashMap`을 통한 레포별 락 + 락 획득 후 재조회(double-check) 패턴이 실제로
   동작함을 `RepoFeatureServiceTest.concurrentFirstRequestsForTheSameRepositoryTriggerOnlyOneExtractionCall`
   (2-스레드 `CyclicBarrier` 경쟁 테스트, 실 Postgres)로 확인 — `extractFeatures` 호출 1회만 검증됨. 이 부분은
   설계·구현·테스트가 일치.
4. **가드 조건**: READY + `repoSummaryText != null` + `repo_feature` 비어있음 3조건 모두 각각 테스트로 확인
   (`notReadyRepositoryReturnsEmpty...`, `readyRepositoryWithNoRepoSummaryYetReturnsEmpty...`,
   `repositoryThatAlreadyHasFeaturesNeverReextracts`).
5. **레포 간 격리**: `differentRepositoriesAreIsolatedFromEachOther` 테스트로 서로 다른 레포는 서로 블로킹하지
   않음을 확인.

## 3-A. Critical-fix 재검토 (2026-07-21) — §3 발견 #1의 수정본 검증

**대상**: `features_extracted_at` 마커(`V6__add_repo_feature_extraction_marker.sql`,
`domain/Repository.java`), 게이트 로직(`RepoFeatureService.isBackfillEligible`), 마커 세팅 지점
(`HierarchicalSummaryIndexWriter.logFeatureExtractionCall`), 리셋 경로(`clearRepoFeatures`). 전부
git 미추적(untracked, main에 없음) 상태의 워킹트리 변경.

### 판정: **심각 이슈 해소됨 (해소 확인)**

- **가드 전환 확인**: `isBackfillEligible`이 `READY && repoSummaryText != null && featuresExtractedAt == null`
  세 조건으로 바뀌었고(기존 "행 존재 여부"에서 "시도 여부"로), `getSections()`의 빠른 경로(`existing.isEmpty()`
  이면 바로 반환)와 락 내부 재확인(`refreshed.getFeaturesExtractedAt() != null`이면 반환) 둘 다 이 마커를 본다 —
  코드 확인.
- **마커 세팅 지점이 정확히 "응답을 받은 시점"**: `logFeatureExtractionCall`은 `extractFeatures(...)`가 예외
  없이 리턴한 바로 다음 줄에서만 호출된다(`IndexingService.extractAndWriteFeatures`, `RepoFeatureService.backfill`
  양쪽 호출부 모두 동일 패턴). 즉 빈 결과/파싱 실패든 정상 추출이든 "응답을 받았다"는 사실 자체를 마킹 —
  설계 의도와 코드가 일치.
- **하드 실패(예외)만 재시도 허용**: `extractFeatures(...)`가 던지면 `logFeatureExtractionCall`에 도달하지 못하므로
  마커가 세팅되지 않고, 다음 요청은 `featuresExtractedAt == null`을 그대로 보고 재시도한다 — 설계 문서가 명시한
  "일시적 장애는 영구 스타브되면 안 된다"는 의도와 일치.
- **회귀 테스트로 정면 검증됨** (`RepoFeatureServiceTest`, 실 Postgres, Haiku는 목):
  - `emptyExtractionResultIsNotRetriedOnASubsequentGetSectionsCall` — 빈 결과 후 `getSections`를 두 번
    호출해도 `extractFeatures`는 1회만 불림, `featuresExtractedAt`이 non-null인 것까지 확인.
  - `extractionFailureIsRetriedOnASubsequentGetSectionsCall` — 첫 호출은 예외로 실패(마커 null 유지 확인),
    두 번째 호출은 정상 추출 성공(`extractFeatures` 2회 호출 확인) — "예외만 재시도 허용" 비대칭을 정확히 pin.
  - `readyRepositoryWithNoFeaturesYetTriggersOneTimeBackfillAndPersistsTheResult`,
    `repositoryThatAlreadyHasFeaturesNeverReextracts`, `concurrentFirstRequestsForTheSameRepositoryTriggerOnlyOneExtractionCall`
    등 §3 확인-정상 항목들도 전부 그대로 통과 — 회귀 없음.
  이 갭을 정확히 지적했던 이전 리뷰의 "안전망 테스트 없음" 지적이 이번에 정확히 그 이름의 테스트로 메워졌다.
- **동시성 레이스에서도 마커 존중 확인**: 락 재확인 블록이 `repo_feature` 재조회뿐 아니라 `repository`도
  `repositoryRepository.findById`로 다시 읽어(`refreshed`) 마커를 재확인한다 — 락 밖에서 읽은 `repository`
  객체가 stale해도 락 안에서는 최신 마커를 본다. `concurrentFirstRequestsForTheSameRepositoryTriggerOnlyOneExtractionCall`
  테스트(2-스레드 `CyclicBarrier`, 실 DB)가 이 경로로 여전히 `extractFeatures` 1회만 호출됨을 확인.
- **마이그레이션(V6) 건전성**: `ALTER TABLE repository ADD COLUMN features_extracted_at TIMESTAMPTZ;` —
  nullable(기본값 없음)이라 기존 행은 전부 `NULL`로 채워지고, 이는 정확히 "아직 시도 안 함" 상태와 같은 의미이므로
  기존 레포에 대해서도 의미가 자연스럽게 맞아떨어진다(별도 백필 스크립트 불필요). `V1~V5`와 번호 충돌 없음,
  컬럼 추가만이라 기존 스키마·데이터에 파괴적 영향 없음. 문제 없음.
- **재인덱싱 리셋 경로 확인**: `clearRepoFeatures`가 `repo_feature` 삭제와 함께 `featuresExtractedAt = null`로
  리셋 — `deletingAllFilesAlsoClearsAnyPreviouslyExtractedFeatures` 테스트가 리셋까지 확인(단순 행 삭제뿐
  아니라 마커 null 확인까지 assert). 재인덱싱으로 요약이 재생성되는 일반 경로(`extractAndWriteFeatures`)는
  마커 게이트와 무관하게 매번 무조건 재추출하고 그 직후 마커를 최신 시각으로 갱신 — "재인덱싱은 매번 마커
  갱신"이라는 요구사항과 일치, `changedFileRegeneratesRepoSummaryAndReplacesFeaturesWithTheNewSet` 테스트로
  기존 행 전체 교체까지 확인됨.

### 재검토에서 새로 발견된 이슈

#### 미약(minor) — 신규 #1: 락 재확인이 마커만 보고 `status`/`repoSummaryText`는 재확인하지 않음

`getSections()`가 락 밖에서 `isBackfillEligible(repository)`(3조건 모두)로 최초 판단한 뒤, 락 안에서는
`refreshed.getFeaturesExtractedAt() != null` **한 조건만** 재확인하고 바로 `backfill(refreshed)`를 호출한다.
이론적으로, 락 밖에서 최초 통과한 시점과 락을 획득한 시점 사이에 **다른 스레드(예: 이 레포를 "모든 파일 삭제"로
재인덱싱하는 백그라운드 작업)** 가 끼어들어 `clearRepositorySummary`+`clearRepoFeatures`를 실행하면
(`repoSummaryText`를 null로, 마커도 null로 리셋), 이 요청은 락 안에서 마커가 여전히 null임을 보고
`backfill(refreshed)`를 그대로 진행 — `refreshed.getRepoSummaryText()`가 null인 채로
`featureExtractionClient.extractFeatures(identifier, null, moduleSummaryTexts)`를 호출하게 된다. 이 값이
클라이언트 내부에서 어떻게 처리되는지에 따라 불필요한 Haiku 호출(400 등 실패) 또는 예외가 날 수 있다.
실제로는 (a) "정확히 이 좁은 타이밍" + "레포가 모든 파일이 삭제되는 재인덱싱을 동시에 겪는 중" 두 조건이
동시에 맞아야 하는 극히 드문 레이스이고, (b) `catch (Exception backfillFailure)`로 안전하게 격리되어 상태
꼬임이나 반복 재시도로 이어지지 않으며(예외 시 마커도 세팅 안 됨 → 다음 요청은 다시 정상적으로
`repoSummaryText == null` 가드에 걸려 즉시 빈 리스트 반환), (c) 이번 critical-fix가 다루기로 한 범위(마커 도입
자체)를 벗어난, 이 lazy-backfill 설계가 원래부터 갖고 있던 성격의 레이스라 새로 만들어진 결함이라기보다는
기존 패턴의 연장선이다. **미약**으로 기록 — 급하지 않지만, 락 재확인 시 `isBackfillEligible(refreshed)` 전체를
다시 호출하도록 한 줄만 바꾸면 깔끔히 닫힌다. Agent A에게 참고용으로만 전달, 이번 커밋을 막을 사유는 아님.

## 4. 증분 불변식 (재인덱싱)

- 완전 무변경 재인덱싱 → 기능 추출 0회 (`completelyUnchangedReindexMakesNoLlmCalls`류 병렬 케이스, 코드 확인).
- 파일 변경으로 레포 요약이 재생성되는 재인덱싱 → 기능 추출 재호출 + 기존 `repo_feature` 행 전체 교체(오래된
  라벨 잔존 없음) — `changedFileRegeneratesRepoSummaryAndReplacesFeaturesWithTheNewSet` 테스트로 확인.
- 모든 파일 삭제 → `repo_feature`도 함께 비워짐(+ 마커도 리셋, §3-A 확인) —
  `deletingAllFilesAlsoClearsAnyPreviouslyExtractedFeatures` 확인.
- 결론: 인덱싱-시점(1차) 경로는 설계·CLAUDE.md §4 불변식과 완전히 일치. §3의 백필(2차) 경로도 이번 재검토로
  critical 이슈가 해소됨(§3-A).

## 5. 마이그레이션 (`V5__add_repo_feature.sql`, `V6__add_repo_feature_extraction_marker.sql`)

- `V1`~`V4`와 번호 충돌 없음, 신규 테이블이라 기존 스키마 변경 없음.
- `repository_id BIGINT NOT NULL REFERENCES repository(id) ON DELETE CASCADE` — 레포 삭제 시 고아 행 방지,
  기존 `module_summary`와 같은 패턴.
- `label VARCHAR(256) NOT NULL`/`description VARCHAR(512)`(nullable) — 애플리케이션 레벨 트렁케이션(200/500)이
  컬럼 상한보다 작아 여유 있음, 정합성 문제 없음.
- 유니크 제약 의도적 미부여(자연키 없음, 설계 §③-5) — delete-all+insert-all 전략과 일치, 동의.
- 인덱스(`idx_repo_feature_repository`)가 `findByRepositoryIdOrderByDisplayOrder`/`deleteByRepositoryId`
  양쪽 조회 패턴을 모두 지원 — 적절.
- `V6`(critical-fix): §3-A에서 별도 검증 — nullable 컬럼 추가만, 기존 행 영향 없음, 건전함.

## 6. 프론트엔드

- **XSS**: 칩 텍스트(`candidate.label`)는 JSX 자식으로, `title` 속성(`candidate.description`)은 DOM 속성으로
  렌더 — 둘 다 React가 자동 이스케이프하는 경로이고 `dangerouslySetInnerHTML` 사용 0건(grep 확인). LLM이 생성한
  라벨이라도 안전.
- **materialType a11y 수정 흡수 확인**: 이전 리뷰(`docs/reviews/week6-generation-ux.md` §2-1, 미약)가 지적한
  "직접 입력 인풋에 `<label>` 없음"이 `<label htmlFor="material-type-custom">학습자료 스타일 직접 입력</label>`으로
  수정됨 — 해결 확인.
- **백로그 흡수 확인**: 이전 리뷰 §5-1(moderate, `sections` 엔드포인트 인증 잠금 백로그 누락)과 §6-2(미약,
  materialType 분기 백로그 누락) 둘 다 `docs/backlog.md`에 실제로 반영됨(diff 확인) — 해결 확인.
- 칩 클릭 후 자유 입력 유지, 빈 배열 시 칩 영역 미노출, `description` null 시 `title` 미부여 등 기존 UX 계약
  전부 테스트로 커버(`RepositoryDetailPage.test.tsx` §"section candidate chips" 블록).
- 로딩 상태 문구("최초 1회 분석이 걸릴 수 있습니다")가 사용자에게 백필 지연을 알려주는 점은 좋음. §3-A 재검토로
  실패/빈-결과 반복 호출 문제가 해소되어, 이 문구가 매 새로고침마다 재등장해도 실제 과금으로 이어지지 않음
  — 이전 리뷰의 파생 이슈도 원인 해소로 함께 닫힘.

## 7. 오버엔지니어링·기타 하드룰

- 신규 의존성 0건 확인(빌드 파일 diff 없음).
- 파일 삭제 0건.
- `GenerationService`/`SonnetGenerationClient`/`VoyageEmbeddingClient` — critical-fix 재검토 시점에는
  `SonnetGenerationClient`만 별도로 변경됨(§9 Sonnet 500 픽스 참조, 이 기능 슬라이스와는 무관한 별개 버그 수정).
  `GenerationService`/`VoyageEmbeddingClient`는 여전히 무변경 — section이 여전히 RAG 쿼리 문자열이라는 기존
  계약 그대로 재사용, 설계 주장과 일치.
- `ModuleSummaryRepositoryTest.java`의 클래스 Javadoc이 "필터링[root pseudo-module 제외]은 컨트롤러의 책임"이라고
  적어놨는데, 이는 흡수되기 전 `week6-generation-ux.md` 설계(컨트롤러가 `moduleSummaryRepository`를 직접 써서
  모듈 경로를 반환하던 버전)의 서술이 그대로 남은 것 — 지금 `RepositoryController.sections()`는 더 이상
  `moduleSummaryRepository`를 직접 쓰지 않고(`RepoFeatureService`로 완전히 위임) 그런 필터링을 하지도 않는다.
  테스트 자체의 검증 내용(리포지토리 레벨 round-trip)은 여전히 유효하고 실패하지 않지만, Javadoc 서술이 현재
  아키텍처와 어긋나 향후 읽는 사람에게 혼동을 줄 수 있다. **미약** — 문서 문구만 정정하면 됨(코드 변경 없음).
- 나머지는 설계 문서 범위를 벗어나지 않음 — 슬라이스 경계 준수.

## 등급별 요약 (최초 리뷰, 2026-07-21 이전)

- **심각(critical): 1건** — §3 발견 #1, 백필 실패/빈-결과 시 "레포당 1회" 보장이 깨져 GET 새로고침마다
  반복 과금 가능. **→ §3-A에서 해소 확인.**
- **보통(moderate): 1건** — §3 발견 #2, `backfillLocks` 무제한 증가 백로그 문구를 "시도된 레포 수" 기준으로
  정정 권장(이미 백로그에 존재, 문구만 보완). 미해결이나 차단 사유 아님.
- **미약(minor): 2건** — (a) §2 로깅+저장 원자성 아님(드문 실패 모드, 인덱싱 안전성엔 영향 없음),
  (b) §7 `ModuleSummaryRepositoryTest` Javadoc이 흡수 전 설계 서술을 그대로 남겨 현재 아키텍처와 불일치.

## 등급별 요약 (critical-fix 재검토, 2026-07-21)

- **심각(critical): 0건 — 이전 §3 발견 #1 해소 확인.**
- **보통(moderate): 0건 신규.**
- **미약(minor): 1건 신규** — §3-A "락 재확인이 마커만 보고 status/repoSummaryText는 재확인하지 않음"(극히
  드문 레이스, 안전하게 격리됨, 참고용).
- 기존 미약 2건(§2, §7)은 이번 수정 범위 밖이라 그대로 잔존 — 차단 사유 아님.

## 8. 형상관리 관련 확인 사항 (커밋은 이번 태스크 범위 아님)

- 현재 워킹트리는 `main` 브랜치 위에 커밋 없이 변경돼 있음. WORKFLOW §1 "기능마다 기능 브랜치 생성"에 따라
  커밋 전 기능 브랜치 분리가 필요 — 지시대로 이번 리뷰에서는 커밋·푸시를 하지 않았음.
- `./gradlew test` 전체 그린 확인 완료(위 §서두, 및 §3-A 재검토 시점에 `--rerun`으로 재확인 — 캐시된
  UP-TO-DATE가 아닌 실제 재실행 결과로 BUILD SUCCESSFUL).
- **critical-fix 재검토 결론**: §3-1(심각)이 해소되었으므로, 이 기능 슬라이스 자체는 커밋을 막을 이유가 더
  이상 없음. 단, §9(Sonnet 픽스)를 포함해 커밋하려면 그 항목도 함께 확인할 것(아래 §9), 그리고 커밋 전
  기능 브랜치로 분리할 것(이번 태스크에서는 커밋을 수행하지 않음, 사용자 지시로 검토만).

## 9. Sonnet 500 버그 픽스 검토 (`SonnetGenerationClient`, 별개 이슈)

이 기능 슬라이스(feature sections)와는 무관한 별도 프로덕션 버그 수정. `docs/backlog.md`의 "실사용 중 발견 —
Sonnet 생성 500 (NPE) 픽스" 절 참조.

- **결함 재현**: 실제 `claude-sonnet-5` 응답의 `content` 배열에 `type != "text"`이거나 `text == null`인 블록이
  섞여 오는 경우, 기존 코드(`response.content().get(0).text().strip()`)가 첫 블록만 텍스트로 가정해 NPE.
- **수정 방어성 확인**: `response.content().stream().filter(block -> "text".equals(block.type()) && block.text() != null)
  .map(ContentBlock::text).collect(Collectors.joining()).strip()` — non-text/null-text 블록 혼입 시 안전하게
  건너뛰고, 순서 보존(스트림이 원본 리스트 순서를 그대로 순회)하여 여러 개의 유효 텍스트 블록이 있어도 올바르게
  이어붙임. 유효 블록이 **하나도 없는** 경우 `content.isBlank()`가 true가 되어 `IllegalStateException`을
  명시적으로 던짐 — NPE 대신 원인 메시지가 있는 예외로 대체됨. `throwsIllegalStateWhenNoBlockHasUsableTextContent`
  테스트로 확인.
- **기존 회귀 유지 확인**: `sendsExpectedRequestAndParsesContentPlusTokenUsage`(정상 케이스),
  `stillParsesANormalResponseWithCacheUsageFieldsPresentAndIgnored`(캐시 usage 필드 무시),
  `tokenCountsAreNullWhenTheResponseOmitsTheUsageObjectEntirely`(usage 누락 시 토큰 null),
  `throwsWhenApiRespondsWithServerError`(5xx 전파), `throwsIllegalStateWhenContentArrayIsEmpty`(빈 배열) —
  전부 diff에 그대로 남아있고 `./gradlew test`에서 통과 확인. 새 테스트
  `extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText`(text=null 블록 + thinking 블록이 유효 텍스트 앞에
  섞여도 올바르게 필터링·이어붙임)도 통과.
- **예외 타입 일관성**: 같은 메서드의 기존 "content 없음" 분기도 이미 `IllegalStateException`을 쓰고 있어,
  신규 "유효 텍스트 없음" 분기도 같은 타입을 재사용 — 기존 관례와 일치. 다만 `ApiExceptionHandler`에
  `IllegalStateException` 전용 핸들러가 없어(grep 확인, `InvalidRequestException`/`IllegalArgumentException`
  등만 매핑됨) 두 분기 모두 클라이언트에는 제네릭 500으로 나간다 — 이는 코드 변경으로 고치는 문제는 아니고
  이미 백로그의 "[미약] IllegalStateException이 ApiExceptionHandler에 매핑되어 있지 않음" 항목에 정확히
  기록돼 있음, **확인 완료**.
- **잔여 비용-로깅 사각 백로그 기록 확인**: "파싱 실패해도 Anthropic 호출 자체는 이미 과금됐는데
  `llm_call_log`에 기록 안 됨" 잔여 갭이 `docs/backlog.md`의 "[비용 로깅 사각, 잔여]" 항목에 정확히 기록돼
  있음 — **확인 완료**, 이번 수정 범위 밖이라는 판단에 동의(수정 범위를 `SonnetGenerationClient` 단일 파일로
  한정한 것 자체가 타당 — `MaterialWriter`/`GenerationService`까지 건드리는 재설계는 별도 슬라이스감).
- **동류 취약점 백로그 기록 확인**: "Haiku 3개 클라이언트도 같은 패턴 가능성" 항목도 백로그에 기록됨 —
  이번 수정 범위에서 의도적으로 제외한 이유(다른 에이전트가 그 파일들을 별도로 리뷰 중)까지 명시돼 있어
  범위 결정이 타당함.
- **새 이슈**: 없음. 신규 의존성 없음, 신규 LLM 호출 없음(기존 호출의 응답 파싱만 수정), 하드코딩 키 없음.

### 등급 — Sonnet 픽스

- **심각/보통: 0건.**
- **미약: 0건 신규** (기존에 알려진 잔여 갭 2건은 이번 수정 범위 밖으로 이미 백로그에 정확히 기록돼 있음을
  확인만 — 신규 결함 아님).
- **결론**: 이 픽스는 그 자체로 커밋 가능한 상태. 회귀 없음, 방어적 파싱 확인됨.
