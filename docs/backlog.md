# Backlog — 아이디어 보관소

즉시 구현하지 않고 검토 후 여기 모아둔다. (WORKFLOW §2, CLAUDE.md §6)

## Phase 1

- **자체 호스팅 코드 특화 임베딩 모델** (예: `jina-embeddings-v2-base-code` / `nomic-embed-code`)
  — 호출당 비용 0 + 코드가 제3자로 전송되지 않음. Voyage API의 대안.
  v0 배포 후 재검토.

- **[Phase 1] private 레포 지원 = GitHub App** — v0 Non-goal(CLAUDE.md §1)이던 private 레포 인덱싱을 GitHub App으로 연다. **왜 OAuth App이 아니라 GitHub App인가:** OAuth App은 사용자 계정 전체 스코프(과다 권한)를 받는 반면, GitHub App은 **레포 단위로 설치**되고 **단수명(short-lived) installation 토큰**을 발급받아 최소 권한·자동 만료가 된다 — 프라이버시(PROJECT_SPEC §6 "전송 최소화") 서사와 정합.
  - **구현 훅(작음):** 클론 계층은 이미 추상화돼 있어 침습 최소. `GitCloneSource`가 만드는 clone URL에 `https://x-access-token:<installation_token>@github.com/<owner>/<repo>.git` 형태로 토큰만 끼우면 됨 + 새 `sourceType`(예: `GITHUB_APP`) 추가 + installation 토큰 발급/갱신 서비스.
  - **선결(비차단이지만 필수):** ① installation 토큰은 만료되므로 **로깅·에러메시지에 토큰 유출 금지**(현 `GitCloneSource` 하드닝 항목과 연결), ② private 코드를 다루기 시작하는 순간 **프라이버시 문서(PROJECT_SPEC §6)** 를 실제 사용자향으로 승격 필요, ③ 멀티유저 인증(현재 "단일 신뢰 사용자" 전제)과 함께 설계해야 의미 있음 — 즉 이 항목은 Phase 1의 OAuth/멀티유저 껍데기와 **묶어서** 진행.

## 품질 개선 (Phase 0 세로선 배포 후 검토)

- **[품질] 청킹 tree-sitter(AST) 전환 검토** — 현재 `Chunker`는 **정규식 휴리스틱**으로 함수/클래스 경계를 근사하고(+ 실패 시 크기 기반 폴백), W2에서 tree-sitter는 "v0에 과하다"고 명시적으로 기각했던 사항. 하지만 청크 경계 품질이 곧 **RAG 검색 정밀도 → 학습자료 품질**로 직결되므로, 실사용 자료 품질이 아쉬우면 언어별 **AST(tree-sitter) 기반 청킹**으로 정밀화 검토. 이점: 심볼 경계 정확(중간 절단 없음)·언어 인지·초대형 심볼의 논리적 분할 가능(현 backlog "초대형 단일 심볼 미분할[미약]" 항목도 함께 해소). 비용/리스크: 네이티브 바인딩(신규 의존성 — CLAUDE.md §2 승인 필요) + 언어별 문법 유지보수. **판단 기준:** 정규식 청킹이 실제로 자료 품질을 떨어뜨린다는 관찰이 나온 뒤에만 착수(선제 도입은 오버엔지니어링).

## Week 1 리뷰에서 나온 후속(비차단) — `docs/reviews/week1-skeleton-db.md`

- ~~**[W2 시작 전] 엔티티 타임스탬프 자동화**~~ — **W2에서 해소.** `Repository`/`SourceFile`에 `@CreationTimestamp`/`@UpdateTimestamp` 적용, `insertable=false, updatable=false` 제거(`docs/design/week2-indexing.md` §2.f). *(리뷰 보통 #1)*
- **[W3] 임베딩 차원 단일 출처화** — `vector(1024)`가 yml placeholder·마이그레이션·`CodeChunk` 리터럴 3곳에 중복. `ddl-auto: validate`가 드리프트를 잡지만, W3에서 차원 바꿀 때 한 곳만 고치도록 정리. *(리뷰 보통 #2)*
- ~~**[W4 첫 쓰기 전] `learning_material.source_chunk_ids`(`bigint[]`) 왕복 스모크 테스트**~~ — **W4b에서 해소.** `LearningMaterialRepositoryTest`(Testcontainers)가 `long[] sourceChunkIds`의 `bigint[]` 왕복(값 포함/빈 배열 모두), `findByIdAndRepositoryId`/`findByRepositoryIdOrderByCreatedAtDesc` 스코핑을 검증. *(리뷰 보통 #3)*

## Week 2에서 나온 후속(비차단)

- ~~**[실사용 전] Haiku 모델 id 재확인**~~ — **해소.** 기본값을 최신 **Haiku 4.5(`claude-haiku-4-5-20251001`)**로 갱신(application.yml + `AnthropicProperties`). 실제 키로 첫 호출 시 응답으로 최종 확인만 하면 됨.
- **[W3+] `IndexingService`를 트리거하는 경로가 아직 없음** — REST 컨트롤러/`@Async`는 W4 스코프. 지금은 테스트 또는 수동 드라이버 코드로만 호출 가능(설계 문서 §7.4 참고, 리뷰 후 추가 예정).
- **[W4 REST 트리거 이전 필수] `GitCloneSource` 하드닝** — `repositoryUrl` 검증(선행 `-`로 시작하는 값=인자 주입 거부, `git clone` 인자에 `--` 구분자 추가), 스킴 화이트리스트(외부 사용 시 `file://` 차단 — 단, 현재 hermetic 테스트가 `file://`에 의존하므로 W4 설계 시점에 테스트 전략도 함께 재검토 필요), 클론 프로세스 타임아웃 + `GIT_TERMINAL_PROMPT=0` 추가. (리뷰 보통 #1·#2, `docs/reviews/week2-indexing.md`)
- **[정리] `RepositorySource.cleanup()` 계약 문서화** — `IndexingService`가 `source.resolveLocalDirectory()`에서 예외가 나면 `cleanup()`을 호출하지 않음(그 이전엔 각 구현체가 "자기 실패는 자기가 정리"하는 계약을 암묵적으로 지킴 — `GitCloneSource`는 실제로 그렇게 함). 이 "자기 실패는 자기가 정리" 계약을 `RepositorySource` 인터페이스 Javadoc에 명시하거나, `resolveLocalDirectory()` 호출 자체를 try/finally로 감싸는 방향을 향후 정리. (qa-tester 발견 #1)
- **[정리] `FileSummary.tokenCount` 의미 모호** — 현재 출력(output) 토큰수만 저장하는데 필드명이 이를 명확히 드러내지 않음. 향후 리네이밍 또는 Javadoc 보강. (qa-tester 발견 #2)
- **[미약]** `Chunker`가 목표 크기를 크게 초과하는 단일 심볼(초대형 함수/클래스)을 더 쪼개지 않음(파일 크기 상한 1MB가 최종 방어선). truncate가 UTF-16 char 인덱스 기준이라 이론상 서로게이트 페어 경계에서 잘릴 수 있음. `LlmCallLog` 클래스 Javadoc이 "W4에서 연결"이라 되어 있으나 실제로는 W2부터 씀(문서 드리프트). `GitCloneSource.identifierFor`가 슬래시/콜론 없는 URL을 받으면 `owner/repo` 대신 원본 문자열을 그대로 반환(엣지케이스). (리뷰 미약 발견 전체, `docs/reviews/week2-indexing.md`)
- **[완료, 2026-07-21 인덱싱 실패 비용 회계 슬라이스]** ~~공백 요약을 파일 단위 실패로 던질 때, 이미 성공해 토큰을 소비한 그 Haiku 호출이 `llm_call_log`에 기록되지 않음~~ — `docs/design/indexing-failure-cost-accounting.md` §②D에서 닫음. `IndexingService.processFile`의 공백 체크가 `IllegalStateException` 대신 `LlmUpstreamException("FILE_SUMMARY_FAILED", summary.model()/inputTokens/outputTokens)`을 던지고, 파일 catch가 `FileIndexWriter.writeFailedFileSummary`로 기록한다.
- **[미약]** `AnthropicRestClientCustomizerTest`가 `requestFactory` 호출만 검증하고 실제 타임아웃 값 반영은 미검증. 또 커스터마이저가 컨텍스트의 모든 `RestClient.Builder`에 적용됨(현재 소비자 1개라 무해, 2번째 비-Anthropic 소비자 생기면 스코프 축소 필요). (재검토 미약)

## Week 4c에서 나온 후속(비차단)

- ~~**[실비용 신뢰 전] 가격표 최신화 확인**~~ — **확인 완료(2026-07-21).** `application.yml`의 `llm.pricing.models.*`를 공식 공개가와 대조: **Haiku 4.5 = $1/MTok(입력)·$5/MTok(출력)**, **Sonnet(claude-sonnet-5) = $3/MTok·$15/MTok**, **Voyage voyage-code-3 = $0.18/MTok(무료 200M 토큰 유지)** — 전부 일치. Week 5 첫 실검증의 `llm_call_log.estimated_cost`가 이 단가로 정확히 역산됨(인덱싱 ≈$0.02, 자료 1편 ≈$0.05). 가격은 여전히 실시간 피드가 아닌 스냅샷 리터럴이므로 "verify before trust" 각주(`AnthropicProperties`/`LlmPricingProperties` Javadoc)는 유지 — 향후 벤더가 단가를 바꾸면 다시 대조할 것.
- **[정리]** `SonnetGenerationClient`의 응답 `usage`에 `cache_control` 사용 시 Anthropic이 함께 내려줄 수 있는 `cache_creation_input_tokens`/`cache_read_input_tokens`는 현재 파싱하지 않고 `@JsonIgnoreProperties(ignoreUnknown = true)`로 무시한다(파싱 자체는 안전, 크래시 없음). `llm_call_log`에 이를 담을 별도 컬럼이 없고, Anthropic의 캐시 쓰기/읽기 단가는 일반 입력 단가와 다른 계층 구조라 `LlmCostCalculator`의 단순 input/output 단가 모델로는 정확히 반영 불가 — 캐시가 실제로 히트하는 요청의 `estimated_cost`는 근사치(실제보다 약간 과다 추정 가능)임을 인지. 필요해지면 스키마 확장(`llm_call_log`에 캐시 토큰 컬럼 추가) 후 재검토.
- **[미약]** `GenerationService.buildCacheableContext`가 매번 `"Repository summary:\n"` 접두사 + `repository.getRepoSummaryText()`(또는 미생성 플레이스홀더)를 조합하므로, 레포가 아직 레포 요약이 없는 상태(`repo_summary_text IS NULL`)에서 생성 요청이 오면 캐시 블록이 매번 동일한 짧은 플레이스홀더 문자열이 된다 — 무해하지만(캐시 히트해도 절감 미미) 낭비되는 캐시 쓰기 프리미엄 1회는 발생. 실사용 관찰 후 필요하면 "레포 요약이 없으면 캐시 블록 자체를 생략" 최적화 검토(design §2.e "조건부 캐싱 로직 추가는 오히려 오버엔지니어링" 판단과 동일한 톤으로, 지금은 만들지 않음).

## Week 4a에서 나온 후속(비차단)

- **[정리]** `IndexingAsyncConfig`의 스레드풀이 포화(core+max+queue 전부 참, 기본 2/3/10 → 동시 13개 트리거)되면 `AsyncIndexingRunner.runAsync(...)` 디스패치 자체가 `TaskRejectedException`을 던진다(`web.ApiExceptionHandler`가 503으로 매핑). 그런데 이 시점엔 `IndexingReservationWriter.reserve(...)`가 이미 커밋한 `status=INDEXING`이 되돌려지지 않으므로, 그 레포는 재시도 전까지 영구히 INDEXING으로 멈춘 것처럼 보인다(실제로는 아무 작업도 돌고 있지 않음). v0 단일 사용자 규모(동시 13개 트리거가 필요)에서는 발생 가능성이 낮다고 보고 지금은 되돌리기 로직을 추가하지 않음(design week4-generation-async.md §2.c 스레드풀 크기는 "실측 없는 보수적 여유값"이라는 전제 그대로) — 실사용 중 관찰되면 `IndexingTriggerService`가 `TaskRejectedException`을 잡아 예약을 원래 상태로 되돌리는 보정 추가 검토.
- ~~**[정리]** `IndexingReservationWriter.reserve(...)`의 TOCTOU 잔여 경쟁(design R4에서 이미 accept)이 실제로 존재함을 구현 중 재확인: 신규 identifier에 대한 동시 요청 2건은 `repository.identifier` UNIQUE 제약 위반(`DataIntegrityViolationException`)으로 나타날 수 있고, 이는 `DuplicateIndexingException`(409)이 아니라 500으로 노출된다.~~ — **W4 리뷰 후 해소.** 경쟁 자체(TOCTOU)는 design R4대로 여전히 accept(락 미도입, 의도적)이지만, 500으로 새던 부분은 고쳤다: `IndexingTriggerService.startIndexing`이 `reservationWriter.reserve(...)` 호출을 감싸 `DataIntegrityViolationException`을 `DuplicateIndexingException`(409)으로 번역한다 — `reserve()` 자신의 `@Transactional` 경계 *밖*, 별도 빈으로 분리된 호출부에서 잡아야 하는 이유는 두 클래스 Javadoc 참고. `IndexingTriggerServiceIntegrationTest`의 신규 2-스레드 `CyclicBarrier` 레이스 테스트로 확정 검증. **잔여로 열려 있는 건 스레드풀 포화 시 INDEXING 고착뿐**(바로 위 항목, 별개 문제 — 되돌리기 로직 미도입 그대로).

## Week 4 리뷰에서 나온 후속(비차단) — `docs/reviews/week4-generation-async.md`

- ~~**[W5 배포 전 필수] `sourceType=LOCAL` 소스 경로 무검증**~~ — **W5에서 해소.** `codelearn.local-source.enabled`(prod 프로파일 기본 `false`) + 선택적 `allowed-base-directory`(`toRealPath()` + `Path#startsWith` 컴포넌트 단위 비교, symlink-aware, `@PostConstruct` fail-fast) 2중 방어로 배포 프로파일에서 LOCAL 소스 자체를 끄고, 켜져 있을 때도 베이스 디렉토리 밖·심볼릭 링크 우회를 차단(`docs/design/week5-deployment.md` §0, `docs/reviews/week5-deployment.md`). `RepositoryController.create`는 `sourceType=GIT`일 때만 `RequestValidation.requireAllowedGitUrl(location)`(스킴 화이트리스트, `file://` 차단)을 거치고, `LOCAL`일 때는 `Path.of(location)`으로 아무 검증 없이 `LocalPathSource`를 생성한다 — 서버 프로세스가 읽을 수 있는 모든 로컬 경로(`/etc/passwd`, `~/.ssh/`, `.env` 등)가 그대로 "레포"로 인덱싱 대상이 될 수 있었다. v0 "단일 신뢰 사용자, 인증 없음" 전제로는 무해했지만, Week 5가 이 REST API를 도메인/HTTPS로 VPS에 배포하면(design week4-generation-async.md §1.2 표, Phase 1 이전엔 인증 없음) 인증되지 않은 임의 파일 읽기 프리미티브가 됐을 것. (리뷰 보통 #1, §1.13)
- **[미약, 3건 묶음]** (1) `LearningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회 시 대용량 `content` TEXT 컬럼까지 전부 SELECT한 뒤 `MaterialController.toSummaryResponse`가 DTO 매핑 단계에서만 버림(HTTP 페이로드는 절약되지만 DB 왕복은 비절약) — v0 규모 무해, 자료 개수가 늘면 Spring Data 프로젝션/명시적 `@Query` SELECT로 전환 검토. (2) `AnthropicProperties.sonnetModel` 기본값 `claude-sonnet-5`가 실존 모델 id인지 미검증(실호출 전 확인 필요, 이미 각주로 문서화됨). (3) `SonnetGenerationClient` 응답의 `cache_creation_input_tokens`/`cache_read_input_tokens`를 비용 계산에 반영하지 않아 캐시 히트 요청의 `estimated_cost`가 근사치(과다 추정 가능) — Week 4c 절에 이미 스키마 확장안까지 기록됨, 중복 상세는 생략. 상세는 `docs/reviews/week4-generation-async.md` §3 미약 참조.

## Week 3에서 나온 후속(비차단)

- **[W4 전 필수] `RestClientCustomizer` 무차별 적용 문제가 실제로 발생** — W3가 `VoyageRestClientCustomizer`를 추가하면서 W2 backlog 항목("2번째 비-Anthropic 소비자 생기면 스코프 축소 필요")이 현실화됨. 지금은 `AnthropicProperties`/`VoyageProperties`의 connect/read 타임아웃 기본값이 우연히 동일(5s/30s)해서 무해하지만, 둘 중 하나만 바뀌면 앱의 모든 `RestClient`(Haiku 파일 요약/Haiku 계층 요약/Voyage 임베딩 전부)가 어느 커스터마이저가 마지막에 적용됐는지에 따라 같은 값을 공유하게 됨. Fix: 소비자별로 스코프된(qualified) `RestClient.Builder` 빈으로 분리. **하드 조건: 두 프로퍼티의 타임아웃 값이 실제로 갈라지는 순간, 또는 W4에서 3번째 벤더(예: 학습자료 생성용 Sonnet 호출)가 추가되기 전에는 반드시 해결할 것** — 그 전까지는 값이 동일해 관찰 가능한 버그가 아니므로 서둘러 고치지 않음(`VoyageRestClientCustomizer` Javadoc 참고, 리뷰 보통 #1, `docs/reviews/week3-embeddings-rag.md` §1.4).
- **[실레포 규모 시]** `EmbeddingIndexWriter.writeEmbeddings`의 청크별 개별 `save()`가 detached 엔티티 merge라 파일당 청크 수만큼 SELECT+UPDATE(2N 쿼리)를 발생시킴(N+1 성격). `embedding IS NULL`인 청크에만(사실상 청크당 평생 1회) 도는 경로라 R9(트랜잭션 밖 네트워크 호출)는 그대로 지켜지고, 지금 규모에선 무해. 대안: `entityManager.getReference(...)`로 프록시만 얻어 더티체킹에 맡기거나, `@Modifying @Query`로 벌크 업데이트. 대규모 레포(파일당 청크 수십~파일 수천 개)로 실사용 검증 시점에 실측 후 판단. (리뷰 보통 #2, `docs/reviews/week3-embeddings-rag.md` §1.10)
- **[미약, 4건 요약]** (1) Voyage `embed()` 응답 개수 자체가 요청과 다른 경우(차원 불일치가 아니라 리스트 길이 자체) 전용 단위 테스트 부재 — 방어 코드는 존재·정확함, 커버리지 갭만. (2) `HaikuHierarchicalSummaryClient.buildChildSummariesBlock`의 6000자 tail-truncate가 마지막 자식 요약을 문장 중간에서 자를 수 있음(아래 "완전한 요약만 포함" 항목과 동일 이슈). (3) `ModuleSummary.modulePath`의 `@Column`에 `length` 미지정(Hibernate 메타데이터 기본 255 vs 실제 DB `VARCHAR(1024)`) — W1/W2의 `SourceFile.path`에서 이미 존재하던 기존 패턴 반복, 신규 이슈 아님. (4) `ModuleSummary.tokenCount`가 사실 output 토큰만 가리키는 명명 모호성 — 위 "[정리] `FileSummary.tokenCount` 의미 모호" 항목(Week 2 절)이 이 신규 필드에도 동일하게 적용됨, 별도 항목 불필요. 상세는 `docs/reviews/week3-embeddings-rag.md` §3 미약 참조.
- **[정리]** 계층 요약 모듈/레포 요약 입력 문자수 상한(`HaikuHierarchicalSummaryClient.HIERARCHICAL_INPUT_CHAR_LIMIT`, 현재 6000자, 파일 요약과 동일값으로 시작)은 실측 없이 정한 값 — 실제 레포로 검증 후 조정 필요(design R11).
- **[정리]** 파일이 매우 많은 모듈/모듈이 매우 많은 레포에서 `HaikuHierarchicalSummaryClient`가 자식 요약을 개별 truncate 없이 이어붙인 뒤 전체를 한 번에 자르므로, 마지막 자식 요약이 중간에서 잘릴 수 있음(단순 tail-truncate). 실측 후 "완전한 요약만 포함" 방식으로 개선 검토.

## Week 5에서 나온 후속(비차단) — `docs/reviews/week5-deployment.md`

- **[미약]** `LocalPathSource`가 `RequestValidation.requireWithinAllowedBaseDirectory`의 `toRealPath()` 해석 결과가 아니라 원본(심볼릭 링크일 수 있는) `Path`를 그대로 보관 — 검증 시점(요청 처리)과 `FileCollector`가 실제로 그 경로를 읽는 시점(비동기 인덱싱, 수 초~수십 초 뒤) 사이에 그 심볼릭 링크의 대상이 바뀌면 이론상 TOCTOU 우회가 가능하다. 다만 이 시나리오는 "서버 파일시스템에 심볼릭 링크를 조작할 수 있는 로컬 공격자"를 전제하므로(그런 공격자는 이미 서버 셸 접근이 있는 것과 마찬가지) v0 단일 신뢰 사용자 위협 모델 밖. 멀티유저(Phase 1)로 갈 때 재검토. (리뷰 미약 #1)
- **[미약]** GHCR 패키지가 "private"임을 워크플로우 자체는 보장하지 않고, GitHub의 기본 동작(private 리포에서 `GITHUB_TOKEN`으로 최초 publish 시 기본 private)에 의존 — 리뷰 시점엔 리포가 실제로 private임을 직접 확인했으나(안전), 워크플로우 파일이 가시성을 명시적으로 강제하지는 않는다. `docs/deployment.md`에 최초 publish 후 패키지 가시성을 직접 확인하는 절차를 한 줄 추가함(§0). (리뷰 미약 #2)
- **[미약]** `Dockerfile` 런타임(JRE) 스테이지에 `apt-get install curl`이 들어가 "최소 이미지" 취지를 부분적으로 완화 — 설계 §2.b가 이미 이 트레이드오프를 열어두고 curl 쪽을 명시적으로 채택한 사항이라 재작업 대상 아님, 기록만. (리뷰 미약 #3)

## Week 5 첫 실제 검증에서 나온 후속(비차단) — `docs/debugging/2026-07-21-first-real-validation.md`

- **[W6]** Voyage/Anthropic API 호출의 429(레이트리밋)/5xx에 대한 재시도/백오프가 아직 없음 — 지금까지는 설계 시점 예상(design week4-generation-async.md §2.h, week5-deployment.md R10)이었지만, 첫 실제 검증에서 Voyage 무료 티어(3 RPM/10K TPM)로 실제 429가 다수 발생해 구체적으로 확인됨(이슈 4). v0 규모에선 "결제수단 등록으로 한도 완화 + 증분 재인덱싱으로 NULL 임베딩 자연 치유"라는 우회로 넘겼으나, 재시도 로직 자체는 여전히 W6 스코프.
- **[관찰]** `claude-sonnet-5`는 `temperature`를 deprecated로 거부하는데(이번에 수정 완료), `claude-haiku-4-5-20251001`은 현재 여전히 `temperature`를 받아들인다 — 다만 향후 Haiku 쪽도 같은 이유로 deprecated될 가능성을 배제할 수 없음. `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`는 지금 당장 수정하지 않되, 다음에 Haiku 모델 id를 올릴 때(예: 차기 Haiku 세대) 같은 400을 다시 겪을 수 있다는 점을 미리 인지만 해둔다.

## Week 6에서 나온 후속(비차단) — `docs/reviews/week6-retry-backoff.md`

- **[W6 후속] 인덱싱 async 풀 재시도 점유 실측** — prod 풀(core=1/max=2)에서 재시도 누적 대기(최악 ~60초/호출)가 실제로 인덱싱 처리량을 얼마나 늦추는지 실사용 후 관찰, 필요시 풀 크기 또는 `llm.retry.max-delay-millis`/`max-attempts` 조정. (리뷰 보통 #1)
- **[W6 후속] Sonnet 생성 경로 재시도 UX 관찰** — 동기(Tomcat 요청 스레드) 재시도 누적 대기가 실제로 체감되는 수준인지, 필요시 "재시도 중" 상태를 사용자에게 노출하거나 폴링 방식으로 전환 검토. (리뷰 미약 #1)
- **[W6 후속] 429/5xx 에러 응답 과금 여부 실제 청구서로 확인** — "에러 응답은 과금 안 됨"이라는 현재 가정(design week6-retry-backoff.md §3 R3)을 실제 Anthropic/Voyage 청구 내역과 대조. (리뷰 미약 #2)
- **[W6 후속] `LlmRetryProperties` 값 검증 부재** — `max-attempts`/`base-delay-millis`/`multiplier`/`max-delay-millis`에 음수·0 등 비정상 값이 설정돼도 바인딩 단계에서 막지 않음. 인터셉터 쪽에서 이미 안전하게 캡·방어하고 있어 실질 위험은 없으나, 설정 실수를 조기에 드러내려면 `@ConfigurationProperties` 바인딩 시 범위 체크(예: `@Positive`) 추가 검토. (리뷰 미약 #3)
- 설계 문서가 이미 남긴 후속 후보 재확인(design week6-retry-backoff.md §2.c/§2.d/R7, 지금은 안 만듦): 클라이언트 측 rate limiting(Voyage 낮은 RPM 대응), 타임아웃/네트워크 예외 재시도, 벤더별 재시도 정책 분리.

## Week 6에서 나온 후속(비차단) — `docs/design/week6-cost-report.md`

- **[Phase 1] 인증 붙을 때 `GET /reports/cost`·`GET /repositories/{id}/cost`·`GET /repositories/{id}/sections`·`GET /repositories/{id}/progress`도 함께 잠글 것** — v0는 인증이 전혀 없어(단일 신뢰 사용자 전제) 이 엔드포인트들이 인터넷에 공개된 누구나 호출 가능하고, 토큰 사용량·추정 비용·(이제 기능 라벨까지 포함하는) 코드베이스 구조 정보라는 사업적으로 민감할 수 있는 정보를 노출한다. 이미 `GET /repositories/{id}/materials/{id}`(학습자료 본문 전체)가 같은 이유로 무인증 공개돼 있어 새로운 카테고리의 노출은 아니지만(design week6-cost-report.md §④; `sections`의 노출 판단은 원래 week6-generation-ux.md에서 내려졌고 `docs/reviews/week6-generation-ux.md` §3이 재확인함 — week6-feature-sections.md는 응답 형태[모듈 경로 → 기능 라벨]만 바꿨을 뿐 이 판단 자체를 재론하지 않음; `progress`는 week6-indexing-status.md §④가 같은 논리로 신규 카테고리가 아니라고 판단하며 이 항목에 함께 묶기로 명시함), Phase 1에서 GitHub OAuth/멀티유저 인증을 붙일 때 다른 컨트롤러들과 함께 이 네 엔드포인트를 모두 잠글 것. (`GET /repositories/{id}/sections`는 week6-generation-ux.md 슬라이스에서 처음 노출되고 week6-feature-sections.md에서 응답 형태만 바뀌었을 뿐 이 판단은 그대로 유지됨 — 이 항목이 여기 함께 묶여 있지 않으면 Phase 1 인증 작업 시 빠뜨릴 실질 위험이 있었음, `docs/reviews/week6-generation-ux.md` §5-1 지적.)
- **[정리] `purpose` 문자열 리터럴 기반 분류를 enum 또는 상수 참조로 묶기** — `CostReportService`의 `INDEXING_PURPOSES`/`GENERATION_PURPOSES`가 `Set<String>`이라 향후 새 purpose 추가나 기존 리터럴 오타에 대해 컴파일 타임 보증이 없다(design §③.5에서 이미 인지·기각한 트레이드오프, "미분류 purpose는 조용히 두 버킷에서만 빠지고 죽지 않는다"를 테스트로 커버해 지금 당장 위험하진 않음). 리포트뿐 아니라 4개 writer 클래스(`FileIndexWriter`, `HierarchicalSummaryIndexWriter` ×2, `EmbeddingIndexWriter`, `MaterialWriter` ×2)의 리터럴도 함께 건드리는 리팩터링이라 별도 슬라이스로. *(리뷰 미약 #1)*
- **[정리] `@PathVariable Long id` 비숫자 입력 시 500 → 400 매핑** — `RepositoryController.get`과 `CostReportController`의 `/repositories/{id}/cost`가 공유하는 기존 갭. `ApiExceptionHandler`에 `MethodArgumentTypeMismatchException` 핸들러를 추가하는 작은 별도 슬라이스로 한 번에 처리 가능. *(리뷰 미약 #3)*
- **[테스트 인프라] 테스트 병렬화를 켤 경우 `LlmCallLogRepositoryTest`의 `System.nanoTime()` 라벨 격리 재검증** — 전역(레포 스코프 없는) 집계 테스트들은 다른 테스트가 같은 GROUP BY 키를 오염시키지 않도록 purpose/model 라벨에 `System.nanoTime()` 접미사를 붙여 격리한다(현재는 단일 스레드 실행 전제로 충분). Gradle 테스트 병렬 실행(`maxParallelForks` 등)을 켜는 시점엔 동시 실행 스레드 간 `nanoTime()` 충돌 가능성이 이론상 없는지, 또는 더 강한 격리(예: `UUID`)가 필요한지 다시 확인할 것. (qa-tester 감사 지적)

## Week 6에서 나온 후속(비차단) — `docs/design/week6-frontend-react.md`

- **[Phase 5 이후 후보] `BrowserRouter` 전환 + REST를 `/api/**`로 리네이밍** — 지금은 `HashRouter`(`#/repositories/3`)로 시작(design §②-3-A). 깨끗한 URL(`/repositories/3`)로 가려면 SPA 라우트와 기존 REST 경로(`/repositories/{id}` 등)가 정확히 충돌하므로, 모든 컨트롤러의 `@RequestMapping`을 `/api/**`로 옮기는 리네이밍(기계적이지만 테스트 경로까지 전부 수정)이 선행돼야 한다. 별도 슬라이스로 제안, 사용자 승인 시 착수.
- **[정리] 프론트 데이터 페칭/상태관리 재검토 시점** — 화면·엔드포인트가 지금 규모(6개)를 눈에 띄게 넘어서면(design §②-4가 기각한) TanStack Query/SWR 도입을 재검토. 지금은 `useFetch`/`usePolling` 커스텀 훅으로 충분(오버엔지니어링 금지 원칙 유지).
- **[정리] `GET /reports/cost`(전역 비용 리포트) 프론트 미소비** — 이번 슬라이스는 `GET /repositories/{id}/cost`(레포별 비용 카드)만 소비한다. 여러 레포를 한눈에 비교하는 전역 대시보드가 필요해지면 후속 슬라이스로.
- **[정리] CI `frontend` job의 `npm ci` 중복** — 워크플로우가 명시적으로 `npm ci`(테스트 실행용)를 한 번 돌리고, 뒤이은 `./gradlew bootJar`가 내부적으로 `buildFrontend`←`npmRunBuild`←`npmInstall` 태스크 그래프를 통해 `npm ci`를 다시 실행한다(같은 job 안에서 Gradle 태스크 이력이 없어 up-to-date 판정을 못 받음 — 무해하지만 CI 시간 낭비). 리뷰에서 "미약"으로 지적됨. 손쉬운 수정으로는 `-PskipFrontendNpm=true`를 붙이는 방법이 있으나, 이 플래그는 `npmInstall`뿐 아니라 `npmRunBuild`(vite build)까지 함께 건너뛰게 설계돼 있어(Docker의 "dist가 이미 별도로 빌드됨" 전제 전용) CI에서 그대로 쓰면 실제 프론트 번들이 비어버린다 — `buildFrontend`의 스킵 플래그를 install/build 두 단계로 쪼개는 빌드 로직 변경이 선행돼야 해서 "쉬운 정리"로 보기 어려움(build.gradle.kts 핵심 로직 변경은 사용자 승인 필요). 지금은 건드리지 않고 기록만.

## Week 6에서 나온 후속(비차단) — `docs/design/week6-generation-ux.md`

- **[정리] `materialType` 타입별 프롬프트 하드 분기** — 현재 `materialType`은 어떤 값이든(옵션 4개 + 자유 입력) `GenerationService`/`SonnetGenerationClient`에 손대지 않고 프롬프트에 그대로 얹히는 스타일 지시일 뿐, 타입별로 생성 로직 자체를 분기하지 않는다(design week6-generation-ux.md §②B "옵션 (b)는 지금 구현하지 않음" 결정 그대로 유지). 실사용으로 materialType별 결과 품질 차이가 관찰되면 타입별 프롬프트/파라미터 하드 분기(예: Q&A 형식은 실제로 구조화된 질문-답변 블록을 강제하는 별도 시스템 프롬프트) 도입을 재검토. (`docs/reviews/week6-generation-ux.md` §6-2, 설계가 기록하기로 했으나 누락됐던 항목)

## Week 6에서 나온 후속(비차단) — `docs/design/week6-feature-sections.md`

- **[관찰] 기능(feature) 라벨/설명 품질** — Haiku가 레포 요약+모듈 요약만 보고 뽑는 기능 라벨이 실제로 "무엇을 배울지" 단위로 자연스러운지, 환각(코드에 없는 기능을 지어내는지)이나 과도하게 추상적인 라벨("기타 유틸리티" 류)이 실사용에서 얼마나 나오는지 관찰 필요(design §④ "환각/모호한 라벨" 위험이 이미 인지된 채로 배포됨 — 지금은 프롬프트 지시 + 실패 시 폴백 없음[자유 입력만]으로만 완화). 문제가 관찰되면 프롬프트 개선 또는 few-shot 예시 추가 검토.
- **[정리] 과거(이 슬라이스 배포 이전) 인덱싱된 레포의 소급 백필 배치는 만들지 않음** — design §④ "하위 호환"이 명시적으로 받아들인 트레이드오프: `GET /repositories/{id}/sections`의 lazy 백필(addendum)이 그 레포가 처음 조회될 때 1회 채워주므로 배치 없이도 결국 해소되지만, 조회된 적 없는 레포는 계속 비어 있다. 실사용 중 "재인덱싱도 조회도 안 하는 레포가 많다"는 관찰이 나오면 별도의 일괄 백필 배치(예: 기동 시 1회, 또는 관리용 엔드포인트) 도입을 재검토 — 지금은 lazy 경로만으로 충분하다고 판단(오버엔지니어링 방지).
- **[정리] `RepoFeatureService.backfillLocks`(`ConcurrentHashMap<Long, Object>`)가 무제한 증가** — 락은 `computeIfAbsent`로 성공 여부와 무관하게 항상 생성되므로, 쌓이는 개수는 "백필이 성공한 레포 수"가 아니라 **"백필이 시도된 서로 다른 레포 수"**에 비례한다(entry 제거 없음). v0 레포 개수 규모에서는 무해하지만, 레포 수가 매우 커지면(수만 개 이상) 메모리 사용을 재검토. 간단한 완화책(예: 백필 완료 후 락 제거, 다만 그러면 레이스 윈도우가 다시 열림 — 정확성과 트레이드오프)이 필요해지면 그때 설계. (문구 정정: `docs/reviews/week6-feature-sections.md` §3 발견 #2)

## 실사용 중 발견 — Sonnet 생성 500 (NPE) 픽스에서 나온 후속 (2026-07-21)

- **[완료, 2026-07-21 후속 슬라이스]** ~~`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`도 같은 "첫 블록=텍스트 가정" 취약점 가능성~~ — 확인 결과 셋 다 실제로 `content.get(0).text().strip()`을 쓰고 있어 취약했다(이미 안전한 클라이언트는 없었음). `SonnetGenerationClient`와 동일하게 `type=="text" && text!=null`인 블록만 순서 유지 필터링 + 이어붙이고, 그런 블록이 **하나도 없으면** `IllegalStateException`을 던지도록 세 클래스 모두 하드닝했다. 세부: 빈 여부 판정은 "필터링된 블록 리스트"가 비었는지로 하지, 이어붙인 뒤 `.strip()`한 최종 문자열이 blank인지로 하지 않는다 — `HaikuSummaryClientTest#whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected`가 이미 "텍스트 블록은 있으나 공백뿐"인 응답을 예외 없이 통과시키는 기존 관대한 동작을 문서화해 두고 있었고, `SonnetGenerationClient`의 `content.isBlank()` 방식을 그대로 옮기면 이 기존 테스트를 깨는 회귀가 됐을 것이라 의도적으로 분리. 각 클래스에 회귀 테스트 2개씩(비텍스트/null-text 블록 뒤에 텍스트가 오는 경우 정상 추출, 텍스트 블록 전무 시 명확한 예외) 총 6개 추가, `./gradlew test --max-workers=1` 343 tests 그린. 비용 로깅 사각(호출은 과금됐는데 이 예외 경로에선 `llm_call_log` 미기록)은 `SonnetGenerationClient`와 동일 패턴으로 관찰만 하고 이번 범위에서 고치지 않음 — 바로 아래 항목 참고.
- **[완료, 2026-07-21 후속 슬라이스 — `docs/design/generation-failure-handling.md`]** ~~`SonnetGenerationClient.generate`가 "텍스트 블록 전무"로 `IllegalStateException`을 던지는 경로는... `llm_call_log`에 이 유료 호출이 기록되지 않는다~~ — `SonnetGenerationClient`(usage 추출을 파싱 체크보다 앞으로 이동)와 `VoyageEmbeddingRestClient.embedQuery`의 해당 throw를 usage를 실은 신규 `LlmUpstreamException`으로 교체하고, `GenerationService.generate` 전체를 `try/catch(RuntimeException)`로 감싸 `MaterialWriter.writeFailedCallLogs(...)`(신규, `_FAILED` 접미사 purpose)가 실패 시점까지 확보된 usage를 기록한 뒤 원 예외를 그대로 rethrow하도록 재배선했다. 성공 경로는 `try` 블록 안에서 곧장 반환되어 `catch` 미실행 — 이중 로깅은 제어흐름상 불가.
- **[완료, 2026-07-21 인덱싱 실패 비용 회계 슬라이스 — `docs/design/indexing-failure-cost-accounting.md`]** ~~비용 로깅 사각, 잔여 — Haiku 3종에도 동일 존재 확인~~ — `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient` 셋 다 usage 추출을 파싱 체크보다 앞으로 이동하고, 두 `IllegalStateException` throw를 usage를 실은 `LlmUpstreamException`(`FILE_SUMMARY_FAILED`/`MODULE_SUMMARY_FAILED`/`REPO_SUMMARY_FAILED`/`FEATURE_EXTRACTION_FAILED`)으로 교체했다. `FileIndexWriter.writeFailedFileSummary`/`HierarchicalSummaryIndexWriter.logFailedCall`(신규, 2개) + `IndexingService`의 파일/모듈/레포/기능추출 catch 4곳 + `RepoFeatureService.backfill`의 catch가 `hasUsage()`면 기록한다. `CostReportService`의 `_FAILED` 접미사 자동 버킷(#13)이 코드 변경 없이 그대로 합류.
- **[완료, 2026-07-22 모듈/레포 요약 공백 검증 슬라이스]** ~~모듈/레포 요약에는 `IndexingService.processFile`의 파일 단위 공백 체크에 대응하는 검증이 없다 — `HierarchicalSummaryIndexWriter.writeModuleSummary`/`writeRepositorySummary`는 `summaryText`를 공백 여부와 무관하게 그대로 저장한다~~ — `IndexingService.runHierarchicalSummaryPass`에 파일 단위 체크를 그대로 미러링한 공백 체크 2곳 추가: `summarizeModule` 직후 `writeModuleSummary` 전(공백이면 `LlmUpstreamException("...", "MODULE_SUMMARY_FAILED", model, inputTokens, outputTokens)`), `summarizeRepository` 직후 `writeRepositorySummary` 전(`"REPO_SUMMARY_FAILED"`). 기존 catch(모듈/레포 각각)가 `hasUsage()`면 `logFailedCall`로 그대로 기록 — catch/writer 변경 없음. 레포 공백 시 throw가 `extractAndWriteFeatures` 호출 전에 나므로 빈 요약 기반 기능추출도 자연히 막힘. 기존에 저장된 빈 모듈/레포 요약에 대한 마이그레이션은 하지 않음(신규 인덱싱부터만 방지 — 과거 데이터 백필은 별도 판단 필요 시 재검토).
- **[완료, 2026-07-21 후속 슬라이스 — `docs/design/generation-failure-handling.md`]** ~~`IllegalStateException`이 `ApiExceptionHandler`에 매핑되어 있지 않음~~ — `GenerationService`의 "빈 청크" 체크는 신규 `NoIndexedContentException`(409, 우리 쪽 상태)으로, Sonnet/Voyage 응답 파싱 실패·`GenerationService`의 "공백 콘텐츠" 체크는 신규 `LlmUpstreamException`(502, 업스트림 문제, 고정 한국어 문구 — 원본 메시지는 서버 로그에만)으로 분리했다. `RestClientException`(Anthropic/Voyage 5xx·429·네트워크 장애)도 `ApiExceptionHandler`에서 직접 502로 매핑.

## Week 6 세션 중 신규 제안 (park, 2026-07-21)

- ~~**생성 요청 전 예상 비용(estimated cost) 표시**~~ — **완료(2026-07-22, `docs/design/generation-cost-estimate.md`).**
  `GenerationEstimateService`(신규, LLM/임베딩 클라이언트 미주입 — 구조적으로 새 호출 불가)가 실제 프롬프트 조립을
  그대로 따라가되 미지수(section/materialType 길이, RAG로 뽑힐 module/chunk 집합)를 전부 "실제 가능한 값의 상한"으로
  치환해 진짜 최악 상한(never-exceeded ceiling)을 계산 — 과거 평균이 아님. `GET
  /repositories/{id}/generation-estimate` 신규 엔드포인트, `CostReportResponse`와는 완전히 분리된 별도 DTO(실측 vs
  forward-projection 구분 유지). 프론트는 생성 폼 캡션 + `ConfirmDialog` 경고문 두 곳에 상한을 표시하고, 이미 로드된
  실측 평균(`avgGenerationCostPerMaterialUsd`)을 나란히 보여준다.

## Week 6에서 나온 후속(비차단) — `docs/design/week6-indexing-status.md`

- ~~**[정리] `RepositoryListPage` FAILED 행 1줄 요약 미구현**~~ — **완료(2026-07-22).** `RepositoryListPage.tsx`의 identifier 셀에 FAILED 행에서만(`status === 'FAILED' && errorMessage`) `errorMessage`를 서브텍스트로 렌더(CSS ellipsis, `title` 속성으로 전문 hover 확인). 백엔드·신규 의존성 변경 0. 상세는 `docs/design/week6-indexing-status.md` 구현 로그 §6 참고.
- ~~**[정리] 상시(always-on) JaCoCo 커버리지 태스크 부재**~~ — **완료(2026-07-22).** `build.gradle.kts`에 Gradle 코어 `jacoco` 플러그인(외부 Maven 좌표 없음, Gradle 8.10.2 번들 버전 0.8.12 그대로 사용) 적용. `tasks.test { finalizedBy(jacocoTestReport) }`로 `./gradlew test` 실행 시 HTML+XML 리포트가 자동 생성되고, `finalizedBy`라 테스트 실패해도 리포트는 나온다. `CodelearnApplication`(부트스트랩, 로직 없음)과 `web/dto/**`(레코드 DTO, 로직 없음)만 가볍게 제외 — 그 외 전 패키지는 그대로 리포트에 포함. **커버리지 임계값/`jacocoTestCoverageVerification` 게이트는 의도적으로 추가하지 않음**(리포트 전용, 빌드를 커버리지로 실패시키지 않음). `./gradlew test --dry-run`으로 프론트(`npm`/`buildFrontend`) 태스크 그래프에 영향 없음 확인. 산출물은 `build/`(기존 `.gitignore` 커버) 하위라 커밋 안 됨.
- **[미약]** `RepositoryDetailPage`의 상태 폴링(`repoState`)과 진행률 폴링(`progressState`)은 각각 독립된 `usePolling`/`setInterval`이라, `progressState`의 인터벌이 `isPolling`이 `false→true`로 바뀐 시점(즉 `repoState`가 첫 응답을 받은 후)에야 시작돼 두 틱 사이에 약간의 위상차가 생길 수 있다. 기능적으로는 문제없음(둘 다 계속 4초 간격으로 폴링) — 설계가 이미 "폴링 부하 2배"를 인지·수용했으므로 이 위상차 자체는 결함이 아니라 참고 기록. (`docs/reviews/week6-indexing-status.md` §5 미약 #1)

## Week 6에서 나온 후속(비차단) — `docs/design/week6-material-display.md`

- ~~**[품질] 코드블록 구문강조(syntax highlighting)**~~ — **완료(2026-07-22, `docs/design/code-syntax-highlighting.md`).** `rehype-highlight@^7.0.2`(승인됨)를 `ReactMarkdown`의 `rehypePlugins`에 추가(`detect:true`+`ignoreMissing:true`), `MaterialDetailPage.module.css`에 `:global(.hljs-*)`로 토큰 색상 직접 정의(라이트/다크 대응). `rehype-raw`는 여전히 미추가 — AST 텍스트 토큰에 className만 부여할 뿐 원시 HTML을 파싱/주입하지 않아 기존 XSS 방어 전제가 그대로 유지됨(회귀 테스트로 실증). 번들 gzip 기준 +53kB(+40%, 132→185kB) 증가는 감수.

## 인덱싱 UX 개선 슬라이스에서 나온 후속 (2026-07-22) — `docs/design/indexing-ux-elapsed.md`

- **[검토 후보] 인덱싱 ETA(예상 완료 시각)** — 이번 슬라이스에서 사용자가 명시적으로 배제(경과
  시간만, ETA 없음 — 인덱싱 초반엔 전체 파일 수 자체가 미확정이라 부정확한 숫자가 나오고,
  "가짜 숫자를 보여주지 않는다"는 프로젝트 원칙과 충돌). 다만 "수집(COLLECTING) 단계가 끝나
  `filesCollected`가 사실상 확정된 이후부터는 대략치를 보여줄 수 있지 않을까"라는 여지는 남아
  있어 후보로 남긴다. 재검토 조건: 실사용 중 "얼마나 더 걸리는지" 요구가 반복 관찰될 때. 착수
  시 반드시 "이 숫자는 대략치다"임을 UI에서 명확히 표시(설계 §③-2의 우려를 그대로 승계).

## Phase 2 — 수익화 (park, 2026-07-21)

- **크레딧 충전 기반 BM** — 요청당 실변동비(LLM 토큰) pass-through 모델. 계측(`llm_call_log.estimated_cost` + `GET /reports/cost` 비용 리포트)은 이미 있음. 선결 조건: 인증/멀티유저(Phase 1), 결제 PG 연동(Toss/Stripe 등, PCI 컴플라이언스는 PG에 위임), 크레딧 원장 reserve→settle(생성 실패 시 환불) 트랜잭션 설계, 가격/마진 정책, 청구·세금·환불 정책. 수익화는 실제 수요 확인 후 착수 — 지금은 설계·기록만 하고 v0 로드맵(UI→배포→포트폴리오)은 그대로 유지한다. (사용자 2026-07-21 제안, park 결정.)

## 비용 리포트 개선(failed 버킷)에서 나온 후속 (2026-07-21) — `docs/reviews/cost-report-failed-bucket.md`

- ~~**[정리] `existsEmbeddedByRepositoryId`와 `countEmbeddedByRepositoryId` WHERE절 중복**~~ — **완료 (2026-07-22)**. `CodeChunkRepository.existsEmbeddedByRepositoryId` 메서드와 그 Javadoc을 삭제하고, `GenerationService`/`GenerationEstimateService`의 두 호출부를 `countEmbeddedByRepositoryId(id) == 0`로 교체해 WHERE절을 하나로 통합(위 후보 (b) 채택). `CodeChunkRepositoryTest`의 exists 4종 엣지 테스트는 `countEmbeddedByRepositoryId` 기반으로 재타겟해 커버리지 보존. 동작·HTTP 상태 불변, 신규 의존성/LLM/스키마 0.

## 레포 삭제 기능에서 나온 후속(비차단) — `docs/design/repository-deletion.md` R3

- **삭제와 동시 생성 요청 레이스** — `GenerationService`가 이미 읽어온 `Repository`/`source_file`/
  `code_chunk`로 학습자료 생성 중인데 그 사이 같은 레포가 삭제되면, RAG 검색 + Sonnet 호출(수 초
  ~수십 초, 이미 비용 발생) 뒤 `learning_material` insert 시점에 레포가 없어 FK 위반으로 실패할
  수 있다. 확률이 낮고(같은 레포에 삭제·생성을 동시에 트리거하는 경우는 v0 1인 사용자 스케일에서
  드묾) 완전 차단하려면 생성 경로에 "삭제 중" 락이 필요해 이번 삭제 슬라이스 범위를 넘는
  오버엔지니어링으로 판단, 설계 단계에서 완화 없이 문서화만 하기로 결정했다. 필요해지면
  `RepositoryDeletionService.delete`에 생성 진행 중 여부 체크를 추가하는 후속 슬라이스로 분리.

## 배치 API 인덱싱 — 설계 완료·구현 보류 (park, 2026-07-21)

- **`docs/design/batch-api-indexing.md`** 설계 완료. 정량 근거로 **지금 구현 안 함** 결정(`docs/decisions.md` "배치 API 인덱싱: 정량 근거로 보류" 참조). 파일별 Haiku 요약을 Message Batches API(입출력 50% 할인)로 전환하는 슬라이스지만, 인덱싱 레포당 1회 재사용이라 절감액이 작고(추정 레포당 ≈$0.33) 파이프라인 2단계 재구조화·스레드풀 점유·`/progress`/하트비트 설계 충돌 등 복잡도가 크다. 다시 꺼낼 조건: 멀티유저 볼륨 증가 / 대형 레포 / `/progress` 재설계. 착수 시 설계 §②~§⑦ 그대로 사용.

## 실사용 중 발견 — CI 플레이키 프론트 테스트 (2026-07-21, PR #11에서 관찰)

- ~~**[플레이키] `RepositoryDetailPage.test.tsx` — `disables the "생성" button while not READY`**~~ — ✅ **해결(2026-07-22)**. 근본 원인 확정: 생성 버튼은 **로딩 렌더에서도** 존재(폼이 항상 렌더, 버튼은 `repoState.data?.status !== 'READY'`로 disabled)해서 `findByRole('button')`이 `repoState.data` 로드 **전에** resolve되는데, 헬퍼 텍스트("레포가 READY...")는 `repoState.data && ...` 조건이라 데이터 로드 후에만 렌더 → 그 사이 동기 `getByText`가 실행되면 실패(CI 느릴 때 간헐 발생). 수정: 데이터 의존 헬퍼 텍스트를 `await findByText`(재시도)로 먼저 기다린 뒤 버튼 disabled 단언 → race 원인 제거. 로컬 25회 반복 0실패. 사이드 스캔 결과 동일 안티패턴 없음(다른 `getByText`들은 앞선 `await findByText`나 fake-timer `act`로 이미 데이터 게이팅됨).

## 생성 실패 처리에서 파생된 후속 (2026-07-21, PR 리뷰에서 발견)

- ~~**[리포팅] `CostReportService` 명명 버킷에 `_FAILED` purpose 미포함**~~ — **완료(2026-07-21, `docs/design/cost-report-failed-bucket.md`).** `CostReportService.bucketFor`를 `Predicate<String>` 기반으로 일반화하고 `failed`(=`purpose.endsWith("_FAILED")`) 버킷을 신설, `CostReportResponse`에 `failed` 필드 additive로 추가. 이제 `indexing`+`generation`+`failed` = `totalEstimatedCostUsd`가 항상 성립. 프론트 비용 카드에도 `failed.calls > 0`일 때만 "실패로 날린 비용" 조건부 노출. 원 문제("생성 실패 슬라이스가 실패한 유료 호출을 `llm_call_log`에 `QUERY_EMBEDDING_FAILED`/`GENERATION_FAILED`로 기록하지만 명명 버킷엔 안 잡힘")는 완전히 해소됨. (리뷰 `docs/reviews/generation-failure-handling.md` 보통 발견 #1)

## 구문강조 슬라이스에서 나온 후속 (2026-07-22, 비차단)

- **[성능] 구문강조 번들 +40%(gzip 132→185KB)** — `rehype-highlight`(highlight.js common 서브셋)가 언어 정의를 다수 포함해 번들이 커짐. v0에선 수용. 실사용 체감 지연이 관찰되면 (a) 자료 상세 라우트 lazy-import(현재 프로젝트에 코드 스플리팅 패턴 없음) 또는 (b) lowlight에 실제 필요한 언어만 수동 등록(`detect:true`+common 전체 대신)으로 축소 검토. (리뷰 `docs/reviews/code-syntax-highlighting.md` 미약)
- **[품질] 언어 자동감지 오검출** — 언어 태그 없는 짧은 코드는 highlight.js 휴리스틱이 가끔 엉뚱한 언어로 감지(QA 실측: 짧은 JS 함수→CSS). 렌더는 안 깨지고 색만 틀림(회귀 테스트로 고정됨). 거슬리면 (a) `detect:false`로 언어 태그 있는 블록만 강조 또는 (b) 생성 프롬프트가 코드펜스에 언어 태그를 넣도록 유도 검토. 지금은 수용.
