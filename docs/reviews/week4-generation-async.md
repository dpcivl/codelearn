# Week 4 리뷰 — 학습자료 생성(Sonnet) + 비동기 인덱싱 + REST API (Phase 0 / Week 4)

> 담당: Agent B (agent-b-reviewer)
> 대상: `feat/week4-generation-async` 브랜치, `docs/design/week4-generation-async.md` §7 승인 사항 기준 4a+4b+4c 전체 구현분
> 검증 상태: 사용자/CI 확인 **143/143 PASS**(전 LLM/임베딩 호출 mock). qa-tester가 동시에 테스트 스위트를 감사 중이라는 지시에 따라 본 리뷰는 `./gradlew test`를 재실행하지 않고 정적으로 코드·테스트를 읽어 검증함(W3 리뷰와 동일한 절차).

## 결론 (요약)

- **심각(critical): 0건**
- **보통(moderate): 2건** — (1) `sourceType=LOCAL`이 파일시스템 경로에 대해 어떤 화이트리스트/샌드박싱도 없이 임의 로컬 경로를 그대로 인덱싱 대상으로 받아들임 — GIT 쪽만 `file://`를 막고 LOCAL 쪽은 완전히 열려 있어 같은 목적(로컬 파일 유출 방지)의 방어가 편향 적용됨. (2) `IndexingReservationWriter`의 TOCTOU 잔여 경쟁과 스레드풀 포화 시 INDEXING 고착 문제 — 둘 다 코더가 이미 발견해 `docs/backlog.md`(Week 4a 절)에 정확히 기록·판단해뒀음, 재확인 결과 판단 타당.
- **미약(minor): 3건** — (1) `LearningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회 시 `content`(대용량 TEXT) 컬럼까지 전부 SELECT한 뒤 DTO 매핑 단계에서만 버림(쿼리 레벨 프로젝션 아님), (2) `AnthropicProperties.sonnetModel` 기본값 `claude-sonnet-5`가 실존 모델 id인지 미검증(코더가 이미 각주로 인지·문서화), (3) 캐시 사용량 필드(`cache_creation_input_tokens` 등) 미반영으로 `estimated_cost`가 캐시 히트 시 근사치가 됨(코더가 이미 backlog에 기록).
- Hard Rule 체크: 신규 LLM 호출 2건(Sonnet 생성, Voyage 쿼리 임베딩) 모두 설계 §7에서 사전 승인됨. 신규 Gradle 의존성 없음(`git diff main -- build.gradle.kts` 빈 diff 확인). 파일 삭제 2건(`AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer`)은 설계 §7 결정 9번으로 사전 승인된 리팩터의 일부. 하드코딩 시크릿 없음(그렙 확인). 원본 소스코드 DB 신규 저장 없음(생성 프롬프트 조립을 코드로 직접 추적해 "요약+RAG 청크만" 원칙이 구조적으로 지켜짐을 확인).
- **`RestClientCustomizer` 무차별 적용 버그(W3 리뷰 보통 #1) 실제로 해소됨** — 벤더별 큐얼리파이드 `RestClient.Builder` 빈으로 구조적 충돌 불가능하게 전환, `LlmRestClientConfigTest`가 실제 값 검증까지 포함해 재작성됨.
- **판정: PASS.** 커밋 진행 가능. 보통 2건은 즉시 조치 불필요(근거는 아래 §1 각 항목 참조), 다만 §4의 사용자 확인 요청 참고.

---

## 1. 파일별 walkthrough

### 1.1 `llm/LlmRestClientConfig.java` (신규) — 이상 없음, §0 회귀 수정 핵심 확인

3개의 독립된 `@Bean` 팩토리 메서드(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`)가 각각 자기 벤더의 프로퍼티만 읽어 `RestClient.builder()`를 새로 만들고 자신의 timeout만 적용 — 서로 참조하지 않는 별도 빈 인스턴스라 순서 의존성이 구조적으로 없음. `RestClientBuilderConfigurer`를 통해 메시지 컨버터 등 앱 공통 설정은 그대로 유지하면서, Boot의 원시 `restClientBuilder`(prototype) 빈을 직접 주입하지 않아 `@ConditionalOnMissingBean` 충돌도 회피 — Javadoc이 이 메커니즘을 정확히 설명함. `RestClientCustomizer` 빈이 이제 컨텍스트에 전혀 없으므로(그렙 확인: `grep -rn "implements RestClientCustomizer"` 결과 없음) 전역 적용 메커니즘 자체가 제거됨 — "구조적으로 충돌 불가능"이라는 설계 주장이 실제 코드로 확인됨.

### 1.2 `llm/LlmRestClientConfigTest.java` (신규, `*CustomizerTest` 대체) — 이상 없음

`anthropicBuilderAppliesOnlyAnthropicPropertiesTimeouts`/`voyageBuilderAppliesOnlyVoyagePropertiesTimeouts`/`sonnetBuilderUsesAnthropicPropertiesSonnetSpecificTimeoutsNotTheHaikuOnes`가 각 빈 메서드를 직접 호출해 반환된 `RestClient.Builder`의 `requestFactory` 리플렉션으로 실제 timeout 값을 검증 — W2 backlog가 지적했던 "구 `AnthropicRestClientCustomizerTest`가 `requestFactory` 호출만 검증하고 실제 값 반영은 미검증"이라는 갭이 이번에 정확히 메워짐. `anthropicAndVoyageBuildersRemainIndependentWhenConfiguredDifferently`가 Voyage를 먼저 호출한 뒤에도 Anthropic 값이 오염되지 않음을 증명 — 회귀의 핵심(순서 무관성)을 직접 실증.

### 1.3 소비자 3+1곳(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`VoyageEmbeddingRestClient`/`SonnetGenerationClient`) — 이상 없음

전부 생성자 파라미터에 정확한 `@Qualifier(LlmRestClientConfig.XXX_REST_CLIENT_BUILDER)`가 붙어 있고(그렙으로 4곳 모두 확인), `.requestFactory(...)`를 클라이언트 쪽에서 다시 호출하지 않음(timeout은 오직 `LlmRestClientConfig` 쪽 빈에서만 설정) — 이중 설정/재정의 경로가 없음. 각 클라이언트 생성자가 여전히 순수 `RestClient.Builder`를 받는 시그니처라 `MockRestServiceServer`를 손으로 바인딩하는 기존 단위 테스트(`SonnetGenerationClientTest` 포함)가 Spring 컨텍스트/큐얼리파이어를 전혀 거치지 않고 그대로 동작함을 재확인.

### 1.4 `llm/SonnetGenerationClient.java` (신규) — 정확함, 캐싱 배치 직접 검증

`generate(systemPrompt, cacheableContext, userMessage)`가 콘텐츠 블록을 `[cacheableContext(cache_control 포함), userMessage(cache_control 없음)]` 순서로 정확히 조립 — Anthropic 프리픽스 기반 캐시 매칭에 필요한 "안정적인 프리픽스가 먼저" 요구사항과 정확히 일치. `SonnetGenerationClientTest.sendsExpectedRequestAndParsesContentPlusTokenUsage`가 이 순서와 `cache_control.type=ephemeral`이 오직 0번 블록에만 존재함을 `jsonPath`로 직접 단언 — 설계 §2.e의 "캐시 브레이크포인트 딱 하나"가 코드로 실증됨. `stillParsesANormalResponseWithCacheUsageFieldsPresentAndIgnored` 테스트가 `cache_creation_input_tokens`/`cache_read_input_tokens`가 응답에 섞여도 파싱이 깨지지 않음을 증명 — `@JsonIgnoreProperties(ignoreUnknown = true)`가 실제로 방어함. API 키는 `x-api-key` 헤더로만 전송되고, 예외 메시지(`"Anthropic API returned no content..."`)에 키나 프롬프트 원문이 포함되지 않음(코드 직접 확인) — 시크릿/소스 유출 없음.

`max_tokens`/`temperature`/`model`이 전부 `AnthropicProperties`의 `sonnet-*` 필드에서 오고 하드코딩 리터럴이 없음(그렙 확인).

### 1.5 `llm/VoyageEmbeddingRestClient.java`/`VoyageEmbeddingClient.java` — `embedQuery` 확장 정확함

`embed(texts)`는 여전히 `input_type="document"`로 하드코딩(W3 그대로, 회귀 없음), 신규 `embedQuery(text)`는 `input_type="query"`로 별도 메서드 — 두 메서드가 공통 `callEmbeddingsApi(texts, inputType)` private 헬퍼를 공유하되 `inputType` 파라미터만 다르게 넘기는 구조라 "문서/쿼리 입력 타입 혼용" 실수가 코드 구조상 불가능(호출부가 상수 문자열을 직접 못 건드림). `GenerationServiceTest.generateUsesTheQueryInputTypeEmbeddingNeverTheDocumentBatchOne`이 `embedQuery`만 호출되고 `embed`는 절대 호출되지 않음을 `verify(..., never())`로 직접 증명 — 설계 R7("쿼리/문서 임베딩 혼용 실수") 방어가 실측됨.

### 1.6 `service/GenerationService.java` (신규) — 핵심 파일, 정확함, RAG "레포 전체 미투입" 원칙 코드로 직접 확인

`generate(...)`의 유일한 원본에 가까운 입력은 `codeChunkRepository.findNearestByRepository(repositoryId, queryEmbedding, topK)`가 반환한 top-k(설정값 8) 청크뿐 — `relevantModuleSummaries`가 그 청크들이 속한 모듈 집합으로만 필터링(레포 전체 모듈 아님, `LinkedHashSet`으로 중복 제거)하고, `buildCacheableContext`는 레포 요약 텍스트 하나만 별도 블록으로 분리. `GenerationServiceTest.generateAssemblesPromptFromRepoSummaryRelevantModuleSummariesAndTopKChunksOnlyNotTheWholeRepo`가 top-k=2로 고정한 뒤 "검색 안 된 모듈 요약(`Module B summary text.`)과 검색 안 된 청크(`FAR_CONTENT_EXCLUDED`)가 프롬프트 어디에도 없다"를 직접 `doesNotContain`으로 단언 — CLAUDE.md §4 아키텍처 불변식이 문서 주장이 아니라 실행 결과로 검증됨. 이 흐름 어디에도 원본 파일을 다시 읽는 코드 경로가 없음(그렙 확인 — `Files.read`/`resolveLocalDirectory` 호출 없음).

**R9(트랜잭션 밖 네트워크 호출) 확인**: 클래스에 `@Transactional` 없음. `voyageEmbeddingClient.embedQuery(...)`와 `generationClient.generate(...)` 두 네트워크 호출 모두 이 서비스 메서드 본문에서 직접 실행되고, 그 결과만 들고 `MaterialWriter.write(...)`(별도 빈, 짧은 `@Transactional`)를 호출 — W2/W3가 확립한 패턴 그대로 재사용됨.

**409/404 확인**: `repository.getStatus() != READY`면 `RepositoryNotReadyException`(409), 존재하지 않으면 `RepositoryNotFoundException`(404) — 두 경우 모두 어떤 LLM 클라이언트도 호출되지 않음(`GenerationServiceTest`의 `verifyNoInteractions` 2건으로 직접 증명, 인덱싱 전/실패 레포에 대한 생성 요청이 비용을 전혀 발생시키지 않음이 실측됨).

빈 RAG 결과(`chunks.isEmpty()`)는 `IllegalStateException`으로 fail-fast, Sonnet 호출 이전에 막힘(`generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet` 테스트로 확인) — 빈 컨텍스트로 Sonnet을 호출해 낭비하는 경로가 없음.

### 1.7 `service/MaterialWriter.java` (신규) — 이상 없음

`@Transactional write(...)`이 DB 쓰기만(네트워크 호출 없음, R9 재확인) — `learning_material` 1건 + `llm_call_log` 2건(`QUERY_EMBEDDING`, `GENERATION`)을 한 트랜잭션에서 저장. 두 로그 모두 `LlmCostCalculator.estimate(...)`를 거쳐 `estimatedCost`를 채우고, 미가격 모델(테스트에서 쓰는 `-test` 접미사 모델)은 `null`로 정직하게 남음 — `GenerationServiceTest`의 두 테스트(미가격 케이스/실가격 케이스)가 둘 다 실측으로 확인.

### 1.8 `llm/LlmCostCalculator.java`/`LlmPricingProperties.java` (신규) — 정확함, "unknown model = null" 계약 실측됨

순수 함수, config 기반 가격표(하드코딩 매직넘버 없음, 그렙 확인 — `LlmCostCalculator` 본문에 리터럴 숫자 없음, `ONE_MILLION`/`RESULT_SCALE`만 상수). `estimate(model, input, output)`이 `model == null` 또는 `pricingProperties.getModels()`에 키가 없으면 즉시 `null` 반환 — 절대 추정치를 조작하지 않음. `LlmCostCalculatorTest`가 6개 케이스(정상 계산, output null, 둘 다 null, 미지원 모델, model null, 두 모델 가격 차이)를 전부 실측 — 커버리지 우수. `application.yml`의 `llm.pricing.models`가 정확히 `anthropic.haiku-model`/`sonnet-model`/`voyage.model` 기본값 문자열과 키가 일치함(직접 대조 확인) — config 드리프트 없음.

**"6개 목적 전부에 연결" 확인**: `FileIndexWriter`(FILE_SUMMARY), `HierarchicalSummaryIndexWriter`(MODULE_SUMMARY, REPO_SUMMARY), `EmbeddingIndexWriter`(EMBEDDING), `MaterialWriter`(QUERY_EMBEDDING, GENERATION) — 6개 쓰기 지점 전부 `llmCostCalculator.estimate(...)`를 호출한 뒤 그 결과를 `LlmCallLog`에 저장하는 코드를 직접 확인. 소급(backfill) 없음(`git diff`에 UPDATE 마이그레이션/배치 코드 없음) — 설계 §2.f 결정 7번과 정확히 일치.

### 1.9 `repository/CodeChunkRepository.java` — `findNearestByRepository`에 `JOIN FETCH` 추가, 정확함

Week 4b가 추가한 `JOIN FETCH c.sourceFile`은 단일값(`@ManyToOne`) 연관이라 `LIMIT :topK`와 함께 써도 행 중복/페이지네이션 왜곡이 없음(Javadoc이 이 점을 정확히 짚음, 직접 검증 — 컬렉션 fetch join과 LIMIT를 함께 쓸 때 생기는 유명한 함정과 다른 경우). `GenerationService.relevantModuleSummaries`/`buildUserMessage`가 `chunk.getSourceFile().getPath()`를 호출하는데 이 필드가 이미 즉시 로딩되어 있어 청크 수만큼 추가 SELECT가 나가지 않음 — N+1 없음 재확인.

### 1.10 `repository/LearningMaterialRepository.java` — 대체로 이상 없음, **미약 1건**

`findByIdAndRepositoryId(id, repositoryId)`가 자료 조회를 항상 `repositoryId`로 스코핑 — 다른 레포 소속 자료 id를 넣으면 조용히 404(`empty` → `MaterialNotFoundException`)로 처리되어 레포 간 데이터 누수(IDOR)가 구조적으로 불가능. 좋은 설계.

> **[미약] `findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회(`GET /repositories/{id}/materials`)에서 `LearningMaterial` 엔티티 전체(대용량 `content TEXT` 포함)를 SELECT한 뒤, `MaterialController.toSummaryResponse`가 DTO 매핑 단계에서 `content`만 버린다.** 설계 §2.d의 "본문 제외 — 페이로드 절약" 의도는 **HTTP 응답** 페이로드 절약에는 정확히 도달하지만(`MaterialSummaryResponse`에 `content` 필드 자체가 없음, 실제로 확인), **DB→애플리케이션 왕복**은 절약되지 않는다 — 목록에 자료가 여러 건(각각 최대 `sonnet-max-tokens`=2000 토큰 분량, 대략 수 KB) 있으면 그만큼의 텍스트가 매번 통째로 조회된다. 영향은 작다(v0 규모의 레포 하나당 자료 개수가 수십 건을 넘기 어렵고, 이 엔드포인트가 폴링처럼 반복 호출되는 경로도 아님) — **커밋을 막을 사유는 아님.** 개선하려면 Spring Data 프로젝션(`interface LearningMaterialSummaryView { Long getId(); String getSection(); ... }`)이나 `@Query`의 명시적 SELECT 절로 전환 가능, 실사용 중 자료 개수가 늘어날 때 재검토 권장.

### 1.11 `indexing/GitCloneSource.java` — 하드닝 정확함, 클론 데드락 방지 실증됨

- **인자 주입 방지**: 생성자가 `repositoryUrl.startsWith("-")`를 즉시 거부(`IllegalArgumentException`) + `ProcessBuilder` 명령줄에 `"--"` 구분자를 URL 앞에 배치(`"git", "clone", "--depth", "1", "--", repositoryUrl, tempDir`) — 방어가 이중화(검증 우회 시에도 `--`가 최종 방어선). `GitCloneSourceTest.constructorRejectsRepositoryUrlsStartingWithADash`로 직접 확인.
- **타임아웃**: `process.waitFor(cloneTimeout.toSeconds(), SECONDS)` + 초과 시 `destroyForcibly()`. **파이프 버퍼 데드락 방지**: stdout/stderr를 별도 데몬 스레드로 `waitFor()`와 동시에 드레인 — Javadoc이 "read-then-wait이면 큰 출력에서 파이프 버퍼가 차 데드락"이라는 고전적 함정을 정확히 짚고 회피함. `GitCloneSourceTest.cloneTimesOutAndKillsTheProcessWhenTheRemoteNeverResponds`가 실제 TCP 서버를 열어(연결은 받되 응답 없음) 진짜 `git` 바이너리가 행에 걸리는 상황을 재현하고, 타임아웃이 실제로 발동해 20초 이내(설정된 2초 근처)에 실패로 끝남을 실측 — 목이 아닌 진짜 hang 시나리오로 검증된 점이 신뢰도를 높임.
- **`GIT_TERMINAL_PROMPT=0`**: 자격증명 프롬프트 무한 대기 방지, `processBuilder.environment().put(...)`으로 정확히 설정됨.
- **스킴 화이트리스트는 여기 없음**(설계 §0.5 의도대로 — `web.RequestValidation`에 위치). 기존 `file://` 기반 hermetic 테스트(`GitCloneSourceTest`, `IndexingServiceTest`)가 `GitCloneSource`를 직접 생성해 컨트롤러 검증을 우회하므로 그대로 통과 — 회귀 없음 확인.

### 1.12 `web/RequestValidation.java`/`RepositoryController.java` — **보통 1건(§1.13에서 상술), 그 외 이상 없음**

`ALLOWED_GIT_URL_PREFIXES = ["https://", "git@"]` — `file://`(로컬 파일 유출)와 `ext::`류(git의 임의 명령 실행 벡터, 이 화이트리스트 자체가 명시적으로 배제) 모두 GIT 경로에서 차단됨. `RepositoryControllerTest.createWithGitLocationOutsideTheSchemeAllowlistReturns400`이 `file:///etc/passwd`가 400으로 막히는 것을 직접 검증. `startsWith("-")` 검증은 `GitCloneSource` 생성자 쪽에 있어 컨트롤러 레벨에서 한 번 더 검증되진 않지만, 어차피 생성자가 방어하므로 이중 검증 누락이 실질적 구멍은 아님(경로가 하나뿐이라 통과).

### 1.13 `sourceType=LOCAL` — **보통(moderate) 1건, 신규 발견**

`RepositoryController.create`에서 `sourceType == GIT`일 때만 `RequestValidation.requireAllowedGitUrl(location)`을 거치고, `LOCAL`일 때는 `Path.of(location)`으로 **아무 검증 없이** `LocalPathSource`를 생성한다. `RepositoryControllerTest.createWithLocalSourceTypeAndExplicitIdentifierUsesThatIdentifier`가 `location: "/tmp/some-repo"`를 그대로 통과시키는 것으로 실측 확인됨 — 이는 GIT 경로에서 `file://`를 명시적으로 배제한 것과 같은 우려(로컬 파일 유출)를 정확히 재현하는 다른 경로다. 서버 프로세스가 읽을 수 있는 **모든** 로컬 경로(`/etc/passwd`, 서버 프로세스 소유자의 `~/.ssh/`, `.env` 파일 등)를 `sourceType=LOCAL`로 지정하면 그대로 "레포"로 인덱싱 대상이 되어 (a) Haiku에 그 파일 내용이 요약을 위해 전송되고 (b) 생성된 요약/청크가 DB에 저장되며 (c) `learning_material`로 조회 가능한 형태까지 만들어질 수 있다.

**판정 — 지금 커밋을 막을 사유는 아니라고 보되, 반드시 인지해야 할 항목으로 기록.** 근거: (1) 설계 문서(§1.2 Non-goals 표)가 "Rate limiting/사용자 인증... v0은 단일 사용자 도구"를 명시적으로 전제하고 있고, `LOCAL` 소스 타입 자체의 존재 이유가 "이 도구를 실행하는 사용자 자신의 로컬 레포를 가리키는 것"이라 그 사용자가 자기 자신의 임의 경로를 지정하는 건 위협 모델 밖이다. (2) 그러나 이 REST API가 **네트워크로 열린 엔드포인트**라는 사실 자체는 변하지 않고, Week 5가 이 서비스를 VPS에 배포한다(design §1.2 표) — 그 시점에 인증이 없는 상태로 배포되면(현재 계획상 인증은 Phase 1) `sourceType=LOCAL`은 "이 서버가 읽을 수 있는 모든 파일"에 대한 인증되지 않은 읽기 프리미티브가 된다. GIT 쪽에서 `file://`를 굳이 막은 것과 대비하면, 같은 위협에 대한 방어가 소스 타입에 따라 비대칭적으로 적용된 상태다. **권고: Week 5 배포(도메인/HTTPS) 전에, 혹은 늦어도 W5 설계 단계에서 `LOCAL` 경로에도 최소한의 화이트리스트(예: 서버에 마운트된 특정 작업 디렉토리 하위로 제한)를 두는 결정을 명시적으로 내려달라 — 지금 W4 스코프에서 즉시 고치라는 요구는 아니며, 설계 문서에 "왜 지금은 괜찮은지" 근거가 없어 backlog 항목으로 반드시 남겨야 한다는 뜻.**

### 1.14 `service/IndexingReservationWriter.java`/`AsyncIndexingRunner.java`/`IndexingTriggerService.java`/`IndexingAsyncConfig.java` — 정확함, 동시성 설계 실측 확인, **보통 항목은 기존 인지분 재확인**

- **순서 보장**: `IndexingTriggerService.startIndexing`이 `reservationWriter.reserve(...)`(짧은 `@Transactional`, 커밋 완료까지 프록시가 블록)를 먼저 호출한 **다음** `asyncIndexingRunner.runAsync(...)`를 디스패치 — 커밋 전에 비동기 스레드가 미완료 행을 읽는 경쟁이 구조적으로 불가능. `IndexingTriggerServiceIntegrationTest.startIndexingReturnsImmediatelyInIndexingStatusAndEventuallyReachesReady`가 이 순서(즉시 `INDEXING` 관찰 → 이후 `READY` 도달)를 실측.
- **중복 트리거 가드**: `IndexingReservationWriter.reserve`가 이미 `INDEXING`인 레포에 대해 `DuplicateIndexingException`을 던짐 — `IndexingTriggerServiceIntegrationTest.secondTriggerWhileFirstIsStillIndexingIsRejectedWithDuplicateIndexingException`이 `CountDownLatch`로 진짜 동시 진행 중임을 보장한 뒤 두 번째 트리거가 즉시 거부됨을 증명(레이스 흉내가 아니라 결정적 테스트).
- **`@Async` 실제 배경 스레드 확인**: `AsyncIndexingRunnerTest.runAsyncExecutesOnABackgroundThreadFromTheIndexingPool`이 실행 스레드 이름이 `indexing-`로 시작하고 호출 스레드와 다름을 직접 확인 — self-invocation 문제(별도 빈으로 분리한 이유)가 실제로 해결됐음을 증명.
- **실패 격리**: `AsyncIndexingRunner.runAsync`의 `catch (Exception)`이 로깅만 하고 삼킴(백그라운드 스레드라 HTTP 응답으로 전파할 곳이 없음) — `IndexingService` 내부가 이미 `FAILED` 상태를 커밋한 뒤 재던짐이라는 전제를 코드로 재확인(그렙: `IndexingService.indexRepository`가 catch 블록에서 `status=FAILED` 저장 후 rethrow).
- **스레드풀 설정**: `ThreadPoolTaskExecutor`(core 2/max 3/queue 10) + `AbortPolicy` — 포화 시 `TaskRejectedException`이 호출 스레드(Tomcat 요청 스레드)로 동기 전파되고 `ApiExceptionHandler`가 503 매핑 — `RepositoryControllerTest.createWhenTheAsyncPoolRejectsTheDispatchReturns503`로 확인.

> **[보통, 코더가 이미 인지·backlog 기록 — 재확인 결과 타당]** `docs/backlog.md`의 "Week 4a에서 나온 후속" 절에 이미 정확히 기록된 두 항목을 재검토함:
> 1. **스레드풀 포화로 `TaskRejectedException`이 던져지면, 그 이전에 이미 커밋된 `reserve(...)`의 `status=INDEXING`이 되돌려지지 않아 그 레포가 재시도 전까지 영구히 "인덱싱 중"처럼 보이는 문제.** 코드로 재확인: `IndexingTriggerService.startIndexing`에 이 경우를 되돌리는 로직이 없음(그렙 확인). 단일 사용자 v0에서 동시 13개 트리거가 필요해 발생 가능성이 낮다는 코더의 판단에 동의 — 실사용 관찰 후 보정 검토가 합리적.
> 2. **`IndexingReservationWriter.reserve`의 TOCTOU 잔여 경쟁** — 신규 identifier에 대한 동시 요청 2건이 `repository.identifier` UNIQUE 제약 위반(`DataIntegrityViolationException`)으로 500이 될 수 있음(409가 아니라). `ApiExceptionHandler`에 `DataIntegrityViolationException` 매핑이 없음을 직접 확인 — 코더의 분석과 일치. 단일 사용자 v0에서 실질 발생 가능성이 낮고, design R4가 "완전한 분산 락은 오버엔지니어링"이라 명시적으로 판단한 부분이라 지금 조치 불필요.
>
> 둘 다 **커밋을 막지 않음** — 이미 backlog에 기록되어 있고, 재검토 트리거(재시도 프레임워크 도입 시점 = W6)도 명확함.

### 1.15 `AnthropicProperties.java`/`application.yml` — 이상 없음, timeout 분리 확인

`sonnet-connect-timeout-seconds`(5)/`sonnet-read-timeout-seconds`(90)가 `connect-timeout-seconds`(5)/`read-timeout-seconds`(30, Haiku)와 별도 필드 — `LlmRestClientConfigTest.sonnetBuilderUsesAnthropicPropertiesSonnetSpecificTimeoutsNotTheHaikuOnes`가 "같은 `AnthropicProperties` 객체 안에서도 Sonnet 필드만 읽힌다"를 직접 단언. `sonnet-model` 기본값 `claude-sonnet-5`는 설계가 명시한 대로 실호출 전 검증 필요(각주로 문서화됨, 모든 자동 테스트는 mock이라 지금은 비용 0).

### 1.16 테스트 전반 — CI에 실 네트워크/실 토큰 경로 없음, 재확인

`grep -rln "@EnabledIfEnvironmentVariable"` 결과 없음(W3가 언급했던 opt-in 통합 테스트 패턴이 이번 W4엔 아예 추가되지 않음 — 설계 §6.1 4c 체크리스트의 "선택, 승인 시"였던 실Sonnet 통합 테스트를 코더가 만들지 않기로 한 것으로 판단됨, 스코프 최소화 관점에서 타당). `.github/workflows/ci.yml`에 `ANTHROPIC_API_KEY`/`VOYAGE_API_KEY` 등 시크릿 주입이 전혀 없음 — CI에서 실 LLM 호출 경로 자체가 존재하지 않음. `GenerationServiceTest`/`SonnetGenerationClientTest`/`LlmCostCalculatorTest`/`AsyncIndexingRunnerTest`/`IndexingReservationWriterTest`/`IndexingTriggerServiceIntegrationTest`/`RepositoryControllerTest`/`MaterialControllerTest` 전부 `@MockBean` 또는 `MockRestServiceServer` 기반.

---

## 2. 항목별 하드룰/리뷰 관점 체크

| 관점 | 결과 |
|---|---|
| 하드코딩된 키/토큰 | 없음. `application.yml`은 전부 `${ENV:default}` 플레이스홀더, 리터럴 키 없음(그렙 확인). |
| 로그/예외를 통한 시크릿·소스 유출 | 없음. `SonnetGenerationClient`/`VoyageEmbeddingRestClient`의 예외 메시지가 프롬프트 원문/API 키를 포함하지 않음(§1.4/§1.5). 서비스 계층 예외(`RepositoryNotReadyException` 등)는 id/status만 포함(§1.14 인접 확인). |
| 신규 LLM 호출 | **2건 — Sonnet 생성, Voyage 쿼리 임베딩. 둘 다 설계 §7 결정 1·2번으로 사전 승인.** 승인 범위(top-k 상한, max_tokens 상한, 전부 mock 테스트) 그대로 구현됨. |
| 원본 소스 DB 저장 | 없음. `GenerationService`의 프롬프트 조립 경로가 저장된 요약 + RAG top-k 청크(이미 W1/W2가 최소 단위로 저장해두던 것)만 사용함을 §1.6에서 코드로 직접 확인, 원본 파일 재읽기 경로 없음. `MaterialResponse`도 `sourceChunkIds`(프로버넌스 메타데이터)를 노출하지 않음(§1.13 인접 DTO 확인). |
| 입력 검증 / 남용 표면 | GIT URL 스킴 화이트리스트(§1.12) + 인자 주입 방지·클론 타임아웃(§1.11) 확인. **LOCAL 경로는 무검증(§1.13, 보통 1건)** — v0 단일사용자 전제로는 수용 가능하나 W5 배포 전 재검토 필요. `section`/`materialType`/`identifier`/`location` 길이 상한 전부 확인됨. |
| N+1/트랜잭션 경계 | R9(트랜잭션 밖 네트워크 호출) `GenerationService`/`AsyncIndexingRunner`에서 재확인, 위반 없음. `findNearestByRepository`의 `JOIN FETCH` 추가로 N+1 없음(§1.9). `findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회 시 큰 `content` 컬럼까지 매번 로드(미약, §1.10). |
| 타임아웃/hang 방지 | Sonnet 90s read timeout 분리 확인(§1.15). `GitCloneSource` 클론 타임아웃 + 파이프 데드락 회피 실측(§1.11). |
| 동시성/스레드풀/Hikari | `@Async` 실제 배경 스레드 확인, 중복 가드 실측, 포화 시 503 확인(§1.14). Hikari 20 상향은 실측 없는 보수적 값이라는 전제를 코드/문서 양쪽에서 정직하게 명시(설계와 일치). |
| 신규 의존성 | 없음(`git diff main -- build.gradle.kts` 빈 diff 재확인). |
| 파일 삭제 | 2건(`AnthropicRestClientCustomizer.java`, `VoyageRestClientCustomizer.java`) — 설계 §7 결정 9번으로 사전 승인된 리팩터 일부, 대체 테스트(`LlmRestClientConfigTest`)로 커버리지 유지 확인. |
| 오버엔지니어링 | 없음. 배포(W5)/재시도 프레임워크·UI(W6)/OAuth·멀티유저(Phase1)/`GET /repositories` 목록 전부 스코프 밖으로 정확히 유지(그렙 확인 — 해당 기능 코드 없음). `materialType`을 enum화하지 않음(설계 §2.d와 일치). 생성 흐름을 동기로 유지(폴링 인프라 이중화 안 함). 캐시 브레이크포인트 1곳만(§1.4). `spring-boot-starter-validation` 미도입, 수동 검증 채택(설계 §7 결정 3번과 일치). |
| `estimated_cost` 정확성 | 6개 목적(FILE_SUMMARY/MODULE_SUMMARY/REPO_SUMMARY/EMBEDDING/QUERY_EMBEDDING/GENERATION) 전부 연결 확인(§1.8). 미가격 모델 = null, 조작된 숫자 없음(실측). 소급 없음(forward-only, 확인). |
| 프롬프트 캐싱 정확성 | 캐시 블록 1곳, 안정적 프리픽스 순서, `cache_control: ephemeral`이 그 블록에만 존재 — 실측(§1.4). 캐시 사용량 필드는 무시하되 파싱은 깨지지 않음(미약 3번, 코더가 이미 backlog에 한계 기록). |
| `RestClientCustomizer` 회귀 수정 | **해소 확인(§1.1/§1.2).** 구조적으로 재발 불가능한 설계로 전환, 테스트가 실제 값까지 검증. |

---

## 3. 등급별 발견 사항 총정리

### 심각(critical) — 0건

없음.

### 보통(moderate) — 2건

1. **`sourceType=LOCAL`이 임의 로컬 파일시스템 경로를 검증 없이 인덱싱 대상으로 받아들임** — GIT 쪽만 `file://`를 명시적으로 차단하고 LOCAL 쪽엔 대응하는 방어가 전혀 없어, 같은 "로컬 파일 유출" 위협에 비대칭적으로 대응하고 있음. v0 "단일 신뢰 사용자, 인증은 Phase 1" 전제로는 수용 가능하나, Week 5가 이 API를 인증 없이 VPS에 배포할 계획이라 그 시점부터는 인증되지 않은 임의 파일 읽기 프리미티브가 된다. **권고: Week 5 설계 단계에서 LOCAL 경로 화이트리스트(작업 디렉토리 제한 등) 여부를 명시적으로 결정하고 backlog에 남길 것.** (§1.13, 신규 발견)
2. **`IndexingReservationWriter`의 TOCTOU 잔여 경쟁(신규 identifier 동시 생성 시 500) + 스레드풀 포화 시 INDEXING 고착** — 둘 다 코더가 이미 발견해 `docs/backlog.md`(Week 4a 절)에 원인·영향·재검토 트리거까지 정확히 기록했고, 재확인 결과 판단이 타당함(design R4의 명시적 accept 범위 안). **권고: 지금 조치 불필요, backlog 유지.** (§1.14)

### 미약(minor) — 3건

1. `LearningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회 시 대용량 `content` 컬럼까지 전부 SELECT한 뒤 DTO 매핑 단계에서만 버림 — HTTP 페이로드는 절약되지만 DB 왕복은 절약 안 됨. v0 규모에선 무해, 자료 개수가 늘어나면 프로젝션 전환 검토. (§1.10, 신규 발견)
2. `AnthropicProperties.sonnetModel` 기본값(`claude-sonnet-5`)이 실존 모델 id인지 미검증 — 코더가 이미 각주로 "실호출 전 검증 필요"를 명시, 모든 자동 테스트는 mock이라 지금 비용 영향 없음. (§1.15, 기존 인지분 재확인)
3. Sonnet 응답의 캐시 사용량 필드(`cache_creation_input_tokens`/`cache_read_input_tokens`)를 비용 계산에 반영하지 않아, 캐시가 실제로 히트하는 요청의 `estimated_cost`가 근사치(과다 추정 가능)임 — 코더가 이미 `docs/backlog.md`(Week 4c 절)에 스키마 확장 옵션까지 포함해 정확히 기록. (§1.4, 기존 인지분 재확인)

---

## 4. Agent A에게

리뷰 결과 **PASS**이며 커밋을 막는 항목이 없습니다. 확인/논의해주실 사항:

1. **보통 #1(§1.13, `sourceType=LOCAL` 무검증)은 이번 신규 발견입니다.** 설계 문서 §2.d/§0.5 어디에도 LOCAL 경로 검증이 논의되지 않았고, GIT 쪽 `file://` 차단과 대비되는 비대칭이라 판단해 이번 리뷰에서 처음 짚었습니다. 지금 W4 스코프에서 고치라는 요구는 아니지만, `docs/backlog.md`에 "[W5 배포 전 검토] `sourceType=LOCAL` 경로 화이트리스트/샌드박싱 여부 결정" 항목을 추가해주시면 좋겠습니다 — Week 5가 인증 없이 배포하는 계획이라 이 항목이 그 설계의 입력이 되어야 합니다.
2. 보통 #2(§1.14, TOCTOU/스레드풀 포화 고착)는 이미 정확히 파악·기록하신 대로 지금 조치가 필요 없다고 동의합니다.
3. 미약 3건 모두 이미 인지하셨거나(2, 3번) 무해한 신규 발견(1번)이라 별도 조치 없이 넘어가도 됩니다. 원하시면 미약 #1(목록 조회 프로젝션)을 backlog에 한 줄 추가해주셔도 좋습니다(선택 사항).
4. 이제 **구현 로그("why" 로그) 작성**으로 넘어가주세요 — 완료되면 다시 알려주시면 커밋을 진행하겠습니다.

**커밋은 로그 작성 완료 확인 후 진행합니다.**
