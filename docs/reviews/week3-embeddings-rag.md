# Week 3 리뷰 — 임베딩 + RAG 검색 쿼리 + 계층 요약 (Phase 0 / Week 3)

> 담당: Agent B (agent-b-reviewer)
> 대상: `feat/week3-embeddings-rag` 브랜치, `docs/design/week3-embeddings-rag.md` §7 승인 사항 기준 구현분
> 검증 상태: 사용자/CI 확인 **73/73 PASS**(전 임베딩/LLM 호출 mock). 본 리뷰는 그 결과를 신뢰하고 `./gradlew test`를 재실행하지 않았음(qa-tester와의 Gradle 데몬 충돌 방지 지시에 따름) — 정적으로 코드를 읽고, `hibernate-vector` 소스(sources jar)를 직접 풀어 `cosine_distance` 함수 컨트리뷰터를 확인하는 등 의심되는 지점은 직접 근거를 찾아 검증함.

## 결론 (요약)

- **심각(critical): 0건**
- **보통(moderate): 2건** — (1) `RestClientCustomizer` 무차별 적용 충돌(코더가 스스로 발견·문서화·backlog 이관한 항목, 재확인 결과 분석 타당), (2) `EmbeddingIndexWriter.writeEmbeddings`의 청크별 개별 `save()`가 detached 엔티티 merge라서 파일당 청크 수만큼 SELECT+UPDATE가 발생(N+1 성격, 신규 패턴).
- **미약(minor): 4건** — Voyage `embed()` 응답 개수 불일치(차원 아님) 시나리오 테스트 부재, `ModuleSummary.modulePath` `@Column` length 미지정(기존 W1/W2 패턴과 동일해 신규 이슈는 아님, 재확인 차원 기록), `HaikuHierarchicalSummaryClient`의 tail-truncate가 마지막 자식 요약을 중간에 자를 수 있음(코더가 이미 backlog 인지), `ModuleSummary.tokenCount`가 사실 output 토큰만 가리키는 명명 모호성(W2의 `FileSummary.tokenCount`와 동일한 기존 패턴 반복).
- Hard Rule 체크: 신규 LLM 호출 2건(Voyage 임베딩, Haiku 계층 요약) 모두 설계 §7에서 사전 승인됨. 하드코딩 시크릿 없음(그렙 확인). 신규 Gradle 의존성 없음(`git diff main -- build.gradle.kts` 빈 diff). 파일 삭제 없음. 원본 소스 DB 저장 없음(계층 요약 입력이 항상 자식 요약이지 원본이 아님을 코드로 직접 확인).
- **HNSW 인덱스 사용 가능성:** `CodeChunkRepository.findNearestByRepository`는 HQL의 `cosine_distance(a, b)` 함수를 쓰는데, `hibernate-vector` sources jar를 직접 풀어 `PGVectorFunctionContributor`를 확인한 결과 이 함수는 정확히 `?1<=>?2` 패턴(코사인 연산자)으로 컴파일됨 — `idx_code_chunk_embedding_hnsw`의 opclass(`vector_cosine_ops`)와 정확히 짝이 맞아 **쿼리 형태 자체는 인덱스 적격**. 테스트 테이블이 작아 플래너가 실제로는 시퀀셜 스캔을 택할 수 있다는 건 별개 문제이고 여기선 판단 대상이 아님.
- **판정: PASS.** 커밋 진행 가능.

---

## 1. 파일별 walkthrough

### 1.1 `llm/VoyageProperties.java` — 이상 없음

`AnthropicProperties`와 동일 패턴. `apiKey` 기본값이 빈 문자열(리터럴 시크릿 아님), `application.yml`은 `${VOYAGE_API_KEY:}` 플레이스홀더만 사용(그렙 확인 — `api-key: ${VOYAGE_API_KEY:}`, 리터럴 없음). `outputDimension` 기본값 1024가 `CodeChunk.EMBEDDING_DIM`과 일치.

### 1.2 `llm/VoyageEmbeddingClient.java`, `EmbeddingBatchResult.java` — 이상 없음

인터페이스/레코드 모두 설계 그대로. `EmbeddingBatchResult`가 Voyage 응답의 `index` 필드로 순서를 복원한다는 계약이 Javadoc에 명시되어 있고, 실제로 `VoyageEmbeddingRestClient`가 그렇게 구현함(§1.3에서 확인).

### 1.3 `llm/VoyageEmbeddingRestClient.java` — 대체로 이상 없음, **미약 1건**

`RestClient` 기반 단건 POST `/v1/embeddings`, `input_type=document`/`output_dimension` 명시 — 설계 §2.a/§4-i와 정확히 일치. 응답 파싱이 `EmbeddingData.index`로 정렬(`Comparator.comparingInt`)한 뒤 `float[]`로 변환 — "응답이 순서를 보장하지 않을 수 있다"는 설계 우려를 실제로 방어함. `VoyageEmbeddingRestClientTest`가 응답을 일부러 순서를 뒤섞어 보내고(`index: 1` 먼저, `index: 0` 나중) 결과가 입력 순서로 복원되는지 직접 검증 — 좋은 테스트.

빈 응답(`data` 비어있음)은 `IllegalStateException`으로 fail-fast — 테스트로 확인됨. 비-2xx 응답은 `RestClient` 기본 예외(`RestClientException`)로 전파 — `IndexingService.runEmbeddingBackfill`의 파일 단위 `catch (Exception)`으로 격리됨(§1.9 확인).

예외 메시지(`"Voyage API returned no embeddings for a batch of " + texts.size()`)에 청크 원문이나 API 키가 포함되지 않음 — 로그를 통한 소스/시크릿 유출 없음 확인.

> **[미약] 응답 개수가 요청 개수와 다른 경우(차원 불일치가 아니라 리스트 길이 자체가 다른 경우)에 대한 전용 단위 테스트가 없음.** `IndexingService.runEmbeddingBackfill`이 `result.embeddings().size() != chunks.size()`를 직접 검사해 `IllegalStateException`을 던지는 방어 코드는 있고(§1.9), `embeddingDimensionMismatchFailsOnlyThatFileNotTheWholeRepository` 테스트는 "차원이 틀린 벡터 1개"만 검증한다 — "벡터 개수 자체가 청크 개수보다 적게/많이 온 경우"는 테스트되지 않음. 코드 경로는 존재하고 로직상 맞아 보이므로 커밋을 막을 사유는 아니며, qa-tester가 커버리지 감사에서 다루면 충분함.

### 1.4 `llm/VoyageRestClientCustomizer.java` + `llm/AnthropicRestClientCustomizer.java` (기존, W2) — **보통(moderate) 1건, 코더가 이미 인지·문서화**

두 `@Component RestClientCustomizer` 빈이 컨텍스트에 공존. Spring Boot `RestClientAutoConfiguration`은 프로토타입 `RestClient.Builder`를 만들 때 등록된 **모든** `RestClientCustomizer`를 실행한다 — "이 빌더는 Anthropic 전용", "이 빌더는 Voyage 전용" 같은 구분이 없음. 실제로 그렙 확인한 결과 두 커스터마이저 모두 `@Component`로 등록되어 컨텍스트 전역에 적용되고, `.requestFactory(...)`를 무조건 덮어쓴다 — 나중에 적용되는 쪽이 이긴다(Spring bean 초기화/호출 순서는 보장된 우선순위가 없음).

> **[보통] 현재는 두 프로퍼티의 connect/read 타임아웃 기본값(5s/30s)이 우연히 동일해서 실질적 영향이 없지만, 값이 갈라지는 순간(예: Voyage 배치 호출이 더 크므로 read timeout을 60s로 늘리는 등 현실적으로 나올 결정) 앱의 모든 `RestClient`(Haiku 파일 요약, Haiku 계층 요약, Voyage 임베딩 전부)가 "마지막에 적용된 커스터마이저의 값"을 공유하게 되는, 조용히 잘못된 타임아웃이 적용되는 잠복 버그.** `VoyageRestClientCustomizer`의 Javadoc이 이 문제를 정확하고 상세하게 스스로 문서화했고(원인·영향 범위·해법까지), `docs/backlog.md`의 "Week 3에서 나온 후속" 절에도 동일 내용이 기록됨 — W2 리뷰가 이미 "관찰(조치 불필요)"로 예견했던 항목이 W3에서 실제로 현실화된 것.
>
> **판정 — 지금 고칠 필요 없음, backlog 유지가 맞음.** 근거: (1) 지금 이 순간 타임아웃 값이 실제로 같아 런타임 동작에 아무 차이가 없다(관찰 가능한 버그가 아니라 잠재적 버그) — 지금 고쳐도 테스트로 그 차이를 증명할 방법이 없어 회귀 방지 효과가 낮다. (2) 근본 해법(소비자별로 스코프된 `RestClient.Builder` qualified 빈 분리)은 세 번째(`HaikuHierarchicalSummaryClient`, 이미 Anthropic 커스터마이저를 공유 중)가 추가된 지금 시점에 "언제 손대도 비슷한 리팩터링 규모"라 지금 서둘러야 할 절박함이 없다. (3) 값이 실제로 갈라지는 순간(예: Voyage 타임아웃을 조정해야 할 실측 필요가 생기는 순간) 자연스럽게 이 코드를 건드리게 되므로, 그때 스코프를 좁히는 편이 "쓰이지 않을 방어부터 먼저 만드는" 오버엔지니어링을 피한다는 CLAUDE.md 원칙에도 맞는다. **다만 W4에서 세 번째 벤더(예: Sonnet 생성 호출)가 추가되기 전, 혹은 두 프로퍼티 중 하나라도 실제로 튜닝되기 전에는 반드시 해결해야 한다** — W2 리뷰가 `GitCloneSource` 하드닝에 붙였던 것과 동일한 조건부 유예.

### 1.5 `llm/HierarchicalSummaryClient.java` — 이상 없음, 아키텍처 불변식 직접 확인

인터페이스 계약이 "입력은 항상 이미 생성된 자식 요약, 원본 아님"을 Javadoc에 명시. `SummarizationClient`를 재사용하지 않고 형제 인터페이스로 분리한 이유(시그니처가 원본 파일 콘텐츠를 전제)도 명시 — 설계 §2.e와 정확히 일치.

### 1.6 `llm/HaikuHierarchicalSummaryClient.java` — 대체로 이상 없음, **미약 1건(코더가 이미 backlog 인지)**

`HaikuSummaryClient`와 거의 동일한 HTTP 배관(요청/응답 shape)을 의도적으로 중복 — "rule of three"(호출 지점 3곳 미만이면 공유 추출 보류) 근거가 설계 §2.e와 일치하고 타당함. 모듈/레포 시스템 프롬프트가 서로 다르고(`HaikuHierarchicalSummaryClientTest.moduleAndRepositorySystemPromptsDiffer`로 검증), 응답 파싱(`content[0].text`, `usage`)도 W2 패턴 그대로.

**아키텍처 불변식 직접 확인**: `summarizeModule`/`summarizeRepository`의 유일한 입력은 `childSummaries`/`moduleSummaries` 파라미터(호출부에서 `FileSummary.summaryText`/`ModuleSummary.summaryText`만 전달, §1.9에서 재확인)뿐이고, 이 클래스 내부 어디에도 원본 파일을 읽거나 참조하는 코드가 없음 — CLAUDE.md §4 "상위 층은 원본이 아니라 하위 요약을 입력으로" 불변식이 코드 구조상 지켜짐(우회 경로 자체가 존재하지 않음).

타임아웃은 `AnthropicRestClientCustomizer`를 그대로 재사용(신규 커스터마이저 만들지 않음) — 이 클래스가 §1.4의 "세 번째 소비자" 역할을 하고 있음을 재확인.

> **[미약] `buildChildSummariesBlock`의 6000자 상한이 개별 자식 요약이 아니라 이어붙인 전체 블록에 대한 tail-truncate라, 상한 근처에서 마지막 자식 요약이 문장 중간에서 잘릴 수 있음.** 설계 R11이 "정확한 상한값은 실측 후 조정"이라고 명시했고, 코더가 `docs/backlog.md`에 이미 "완전한 요약만 포함하는 방식으로 개선 검토"를 남겨둠 — 지금 조치 불필요.

### 1.7 `repository/CodeChunkRepository.java` — 이상 없음, **핵심 정합성 항목 직접 검증**

`findBySourceFileRepositoryIdAndEmbeddingIsNull`: `JOIN FETCH c.sourceFile`로 `sourceFile`을 즉시 로딩 — `IndexingService.runEmbeddingBackfill`이 이후 파일 단위로 그룹핑(`chunks.get(0).getSourceFile()`, `sourceFile.getPath()` 로깅)할 때 추가 쿼리 없이 접근 가능함을 직접 확인. **N+1 없음.**

`findNearestByRepository`: HQL `cosine_distance(c.embedding, :queryEmbedding)`을 `ORDER BY`에 사용. **`hibernate-vector-6.5.3.Final-sources.jar`를 직접 풀어 `PGVectorFunctionContributor.java`를 읽어 확인한 결과**, `cosine_distance`는 `functionRegistry.patternDescriptorBuilder("cosine_distance", "?1<=>?2")`로 등록되어 정확히 Postgres의 코사인 거리 연산자 `<=>`로 컴파일됨 — `euclidean_distance`(`<->`)나 `negative_inner_product`(`<#>`)가 아니라 코사인이 맞다는 설계 주장(§2.b/§2.c)이 문서가 아니라 실제 라이브러리 소스로 검증됨. `idx_code_chunk_embedding_hnsw ON code_chunk USING hnsw (embedding vector_cosine_ops)`(V3)와 opclass·연산자가 정확히 짝이 맞아 **쿼리 형태는 인덱스 적격**(프로덕션 규모 테이블에서 planner가 이 인덱스를 탈 자격이 있음). 작은 테스트 테이블에서 실제로 이 인덱스를 타는지는 플래너의 비용 추정 문제라 이번 리뷰의 판단 대상이 아니며, `CodeChunkRepositoryTest`도 이를 `EXPLAIN`으로 검증하지 않음(합리적 — v0 규모에서 과한 테스트).

`WHERE c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL` — 레포 스코프 필터와 NULL 임베딩 배제가 정확히 설계 §2.c와 일치. `CodeChunkRepositoryTest.nearestByRepositoryExcludesNullEmbeddingChunksAndOtherRepositories`가 "다른 레포의 동일 벡터(가장 가까운 후보)가 절대 섞이지 않는다"는 걸 직접 증명 — 좋은 테스트(§2.c에서 문서화한 pre-filter/ANN 한계와는 별개로, exact repository_id 매치는 근사가 아니라 정확해야 한다는 요구를 정확히 짚음).

### 1.8 `repository/FileSummaryRepository.java`, `ModuleSummaryRepository.java` — 이상 없음, N+1 방어 확인

`findBySourceFileIdIn`이 파일별 개별 조회 대신 벌크 IN 조회 — `IndexingService.runHierarchicalSummaryPass`에서 실제로 이 방식으로 호출됨(§1.9에서 확인, 파일 수만큼 쿼리가 나가지 않음). `ModuleSummaryRepository.findByRepositoryId`도 모듈 수만큼이 아니라 레포당 1쿼리.

### 1.9 `service/IndexingService.java` — 핵심 파일, 전체적으로 정확함, **위에서 다룬 미약/보통 외 신규 발견 없음**

**R9(트랜잭션 밖 네트워크 호출) 직접 확인**: 클래스/메서드 어디에도 `@Transactional`이 없음(그렙 확인). `runEmbeddingBackfill`의 `voyageEmbeddingClient.embed(texts)` 호출과 `runHierarchicalSummaryPass`의 `hierarchicalSummaryClient.summarizeModule(...)`/`summarizeRepository(...)` 호출 모두 어떤 트랜잭션 범위에도 감싸이지 않고, 그 결과만 들고 각각 `EmbeddingIndexWriter`/`HierarchicalSummaryIndexWriter`의 `@Transactional` 메서드를 호출 — W2 R9 패턴 그대로 재사용됨.

**임베딩 백필 (`runEmbeddingBackfill`) 정확성**:
- `embedding IS NULL` 조회 결과가 비어있으면 즉시 return — 완전 무변경 재인덱싱은 Voyage 호출 0회(설계 R2/§4-i와 일치, `IndexingServiceTest.secondUnchangedRunSkipsAllLlmCalls`류 테스트로 확인).
- 파일 단위 그룹핑(`Collectors.groupingBy(..., LinkedHashMap::new, ...)`)이 `LinkedHashMap`을 명시해 순서 결정성을 확보 — 사소하지만 좋은 디테일(재현 가능한 테스트/로그 순서).
- 응답 개수 불일치(`result.embeddings().size() != chunks.size()`)와 차원 불일치(`vector.length != CodeChunk.EMBEDDING_DIM`) 둘 다 파일 단위 `IllegalStateException`으로 fail-fast, 바깥의 `catch (Exception embeddingFailure)`가 그 파일만 스킵 — 레포 전체 `FAILED`로 안 감(설계 R3/§4-i와 정확히 일치). **차원 검증이 저장(embeddingIndexWriter 호출) *이전*에 이루어져 잘못된 차원 벡터가 DB에 조용히 들어갈 경로 자체가 없음** — `embeddingDimensionMismatchFailsOnlyThatFileNotTheWholeRepository` 테스트로 직접 증명됨(§1.3 미약 참고, 개수 불일치 쪽만 전용 테스트가 없을 뿐 로직은 동일 경로).

**계층 요약 패스 (`runHierarchicalSummaryPass`) 정확성 — 이번 주 핵심 리스크(R7)를 코드로 직접 추적**:
- `changedModules`는 `indexRepository`의 파일 루프에서 `processFile`이 `true`(재처리됨)를 반환한 파일들의 모듈만 채움(스킵된 파일은 미포함) + `deleteStaleFiles`가 반환한 삭제 경로의 모듈도 추가(§3-6/§4-(ii)-7 대응) — **삭제-만-있는 재인덱싱도 "무변경"으로 오분류되지 않음**을 코드로 확인. `deletingTheLastFileInAModuleDeletesItsOrphanedModuleSummary` 테스트가 이 경로를 직접 증명.
- 모듈 재생성 조건 `changedModules.contains(modulePath) || !existingModuleSummaryPaths.contains(modulePath)` — "변경됐거나 최초"만 재생성, 그 외 모듈은 조회조차 다시 안 함(기존 `module_summary` row 그대로 방치) — 설계 §2.e와 정확히 일치. `changingOnlyOneModuleRegeneratesOnlyThatModulesSummaryNotSiblingModules` 테스트가 형제 모듈이 절대 재호출되지 않음을 `verify(..., times(1))`로 직접 증명 — 이 리뷰가 요청받은 "형제 미터치" 요구사항을 정확히 충족.
- 레포 요약 재생성 조건 `!changedModules.isEmpty() || repository.getRepoSummaryText() == null` — "모듈 중 하나라도 바뀌었거나 최초"만 재생성. `repeatedUnchangedReindexesNeverRepeatModuleOrRepoSummaryCalls`가 3회 연속 무변경 재인덱싱에서도 모듈/레포 요약 호출이 정확히 1회(최초분)뿐임을 증명 — **완전 무변경 재인덱싱의 Haiku 호출 0회**라는 R7 핵심 방어가 실측으로 확인됨.
- `deleteOrphanedModuleSummaries` 호출이 모듈 루프 *이후*, 레포 요약 재생성 판단 *이전*에 위치 — 순서가 설계 §4-(ii)-5,7과 일치(고아 모듈 요약이 레포 요약 입력에 섞여 들어가지 않음).
- 모듈 요약 실패(`moduleSummaryFailure` catch)가 그 모듈만 스킵하고 나머지 모듈/레포 전체 흐름을 막지 않음 — `moduleSummaryFailureIsIsolatedAndDoesNotAbortTheRun` 테스트로 직접 증명(레포 상태 `READY`, 실패 모듈은 `module_summary` row 없음, 성공 모듈은 있음 — 3중 확인).

**N+1 없음 재확인**: `findBySourceFileIdIn(allFiles.stream().map(SourceFile::getId).toList())`로 파일 요약을 한 번에 벌크 조회(§1.8) — 파일 수만큼 쿼리가 나가지 않음. `moduleSummaryRepository.findByRepositoryId`도 모듈 수와 무관하게 호출 2회(사전 존재 여부 확인용 1회, 레포 요약 조립용 1회) — 둘 다 필요한 시점이 다르고(전자는 갱신 *전*, 후자는 갱신 *후*) 중복 호출이 아니라 서로 다른 스냅샷을 의도적으로 읽는 것임을 확인(후자가 먼저 쓰인 최신 module_summary를 반영해야 레포 요약 입력이 정확함).

### 1.10 `service/EmbeddingIndexWriter.java` — 동작함, **보통(moderate) 1건**

`@Transactional public void writeEmbeddings(...)`이 네트워크 호출 없이 순수 DB 쓰기만 — R9 재확인. `LlmCallLog`에 `outputTokens=null`, `estimatedCost=null`, `purpose="EMBEDDING"` — 설계 §2.g와 정확히 일치.

> **[보통] `for (... ) { chunks.get(i).setEmbedding(...); codeChunkRepository.save(chunks.get(i)); }`가 파일당 청크 수만큼 개별 `save()`를 호출하는데, 이 `chunks`는 이 메서드가 실행되는 트랜잭션과 **다른**(먼저 커밋되어 이미 닫힌) 트랜잭션에서 조회된 detached 엔티티다.** `open-in-view: false`(application.yml 확인)라 `IndexingService.runEmbeddingBackfill`의 `codeChunkRepository.findBySourceFileRepositoryIdAndEmbeddingIsNull(...)` 호출이 끝나는 순간(Spring Data 리포지토리 메서드 자체의 짧은 트랜잭션이 커밋되는 순간) 그 결과 엔티티들은 영속성 컨텍스트를 잃고 detached 상태가 된다. 이 detached 엔티티에 대해 (ID가 이미 있으므로) `JpaRepository.save(...)`는 내부적으로 `entityManager.merge(...)`를 호출하는데, Hibernate의 `merge`는 인자로 받은 detached 인스턴스를 그대로 쓰지 않고 **현재 DB 상태를 다시 SELECT로 로드한 뒤 그 위에 변경 필드를 복사**한다 — 즉 청크 하나당 SELECT 1회 + (flush 시) UPDATE 1회가 나간다. 파일 하나에 청크 N개가 있으면 이 백필 한 번에 2N개의 쿼리가 발생하는, N+1과 사실상 동형인 패턴이다.
>
> W2의 `FileIndexWriter.writeFileResult`도 청크 수만큼 `save()`를 반복하지만 그건 전부 **신규(ID 없는) 엔티티라 `persist()`로 처리돼 SELECT가 없다** — 이번 W3 패턴(기존 행을 다른 트랜잭션에서 읽어와 갱신)은 성격이 다른, 이번 주에 처음 등장한 이슈다. 다만 **영향 범위는 작다**: 설계상 파일당 청크 수는 "보통 수 개~수십 개"(design §2.d)이고, 이 백필은 `embedding IS NULL`인 청크에 대해서만(즉 최초 인덱싱이나 레거시 힐링 시에만) 도는 것이라 재인덱싱 정상 경로에서는 거의 발생하지 않는 1회성 비용이다. 하드 룰(트랜잭션/커넥션풀) 위반은 아니고(§1.9에서 R9 재확인 — 이 SELECT/UPDATE들은 짧은 트랜잭션 안에서만 일어나 커넥션을 오래 잡지 않음), N+1이 흔히 문제 되는 "요청마다 반복" 패턴도 아니다(백필은 파일당 1회, 무변경 재인덱싱에선 아예 안 돎). **커밋을 막을 사유는 아니라고 판단하되, 최적화 여지가 명확하므로 기록한다.** 대안: (a) `entityManager.getReference(CodeChunk.class, id)`로 프록시만 얻어 필드를 세팅하고 Hibernate 더티체킹에 맡겨 SELECT 없이 UPDATE만 나가게 하거나, (b) `@Modifying @Query("UPDATE CodeChunk c SET c.embedding = :embedding WHERE c.id = :id")` 벌크 업데이트로 전환. 대규모 레포(파일당 청크 수십~파일 수천 개)로 실사용 검증 시점에 실측 후 판단 권장 — backlog 이관 권장.

### 1.11 `service/HierarchicalSummaryIndexWriter.java` — 이상 없음

`writeModuleSummary`: 기존 upsert(`findByRepositoryIdAndModulePath`로 조회 후 존재 여부에 따라 update-in-place 또는 insert) — `SourceFile`의 W2 update-in-place 패턴과 일관됨. `writeRepositorySummary`: 1:1 컬럼 갱신, 설계 §2.e와 일치. `deleteOrphanedModuleSummaries`: 존재하는 모듈 요약 중 `currentModulePaths`에 없는 것만 개별 삭제 — 대상 수가 "사라진 디렉토리 수"로 자연히 작아 W2의 `deleteStaleFiles`와 동일한 논리로 무해(개별 delete 반복이 N+1스럽지만 스코프상 무해).

각 메서드가 `@Transactional`이고 네트워크 호출이 전혀 없음 — R9 재확인.

### 1.12 `domain/ModuleSummary.java` — 이상 없음, **미약 1건(기존 패턴 재확인, 신규 아님)**

`repository` FK가 `optional = false`/`nullable = false`로 항상 채워짐(1:N, 설계와 일치). `createdAt`이 `insertable=false, updatable=false` + DB `DEFAULT now()` — W1/W2가 `@CreationTimestamp` 없이 시작했던 지점과 달리 이 엔티티는 업데이트가 없는(불변) row라 `updatedAt` 자체가 없음(설계에 없던 필드라 애초에 정확함 — upsert 시 `summary_text` 등은 갱신되지만 `created_at`은 최초 생성 시각을 그대로 유지하는 게 의미상 맞고, 실제로 `writeModuleSummary`가 update-in-place 시 `createdAt`을 건드리지 않음을 확인).

> **[미약, 재확인] `@Column(name = "module_path", nullable = false)`에 `length`가 지정되지 않아 Hibernate 메타데이터 기본값(255)과 실제 DB 컬럼(`VARCHAR(1024)`, V4 마이그레이션)이 다르다.** `ddl-auto: validate`가 이걸 걸러내지 못한 채 테스트가 그린인 것을 확인했는데, 이는 **W1/W2의 `SourceFile.path`(`@Column(nullable = false)`만, DB는 `VARCHAR(1024)`)에서 이미 존재하던 동일 패턴**이라 W3가 새로 만든 문제가 아니라 기존 컨벤션을 그대로 따른 것 — 신규 발견이 아니라 "이번에도 동일 패턴이 반복됐다"는 재확인 차원의 기록. 지금 조치 불필요.

### 1.13 `domain/Repository.java` — 이상 없음

4개 필드(`repoSummaryText`/`TokenCount`/`Model`/`GeneratedAt`) 전부 nullable, getter/setter 대칭 — 설계 §3/§6과 정확히 일치. `HierarchicalSummaryIndexWriter.writeRepositorySummary`가 이 필드들을 직접 세팅하는 유일한 지점(그렙 확인) — 다른 어디서도 이 필드들에 값이 채워지지 않아 "레포 요약이 실제로 생성된 시점"과 컬럼 값이 항상 일치함.

### 1.14 `domain/CodeChunk.java` — 이상 없음, 드리프트 방지 실효성 확인

`columnDefinition = "vector(" + EMBEDDING_DIM + ")"` — 컴파일타임 상수식이라 애노테이션에 유효, 실제 DDL 문자열 결과는 이전과 동일(`vector(1024)`)해서 `ddl-auto: validate`가 깨지지 않음(테스트 그린으로 간접 확인). `EmbeddingDimensionConfigTest`가 Flyway placeholder 값(`spring.flyway.placeholders.embedding_dim`)과 `CodeChunk.EMBEDDING_DIM`을 직접 비교 — 설계 §2.f가 요구한 "물리적 단일화는 불가능하니 테스트로 강제"를 정확히 구현. **드리프트 방지 실효성 확인**: 둘 중 하나만 바뀌면(예: `application.yml`의 `embedding_dim: 2048`로 변경) 이 테스트가 즉시 실패한다 — `@Value`가 Spring 컨텍스트 부팅 시점에 YAML 값을 읽어오므로 우회 불가능.

### 1.15 마이그레이션 `V3__add_code_chunk_embedding_index.sql`, `V4__add_hierarchical_summary_storage.sql` — 이상 없음

V3: `CREATE INDEX ... USING hnsw (embedding vector_cosine_ops)` — opclass가 §1.7에서 검증한 쿼리 연산자와 정확히 짝이 맞음. 파라미터(m/ef_construction) 튜닝 없이 기본값 — 설계 §2.b(오버엔지니어링 방지)와 일치.

V4: `module_summary` 테이블(FK `ON DELETE CASCADE`, `UNIQUE(repository_id, module_path)`, `repository_id` 인덱스) + `repository`에 nullable 컬럼 4개 — 설계 §3과 1:1 매칭. `ON DELETE CASCADE`가 실제로 필요한지: 레포 자체가 삭제되는 경로가 W3엔 아직 없지만(레포 삭제 API 없음), W1의 `source_file`/`file_summary`/`code_chunk`도 동일하게 레포 FK에 CASCADE를 걸어둔 기존 컨벤션을 그대로 따른 것 — 일관성 있음, 오버엔지니어링 아님.

### 1.16 `application.yml`, `application-local.yml.example` — 이상 없음

`voyage.*` 6개 프로퍼티 전부 `${ENV:default}` 패턴, `api-key`는 `${VOYAGE_API_KEY:}`(리터럴 없음, 그렙 재확인). `application-local.yml.example`의 신규 주석 블록도 실키 없이 안내뿐(`# api-key: pa-...`는 주석 처리된 예시 포맷일 뿐 실제 값 아님) — W2와 동일한 패턴 유지.

### 1.17 테스트 전반 — 커버리지 우수, 이번 리뷰가 요청받은 시나리오 전부 실측으로 확인됨

`IndexingServiceTest`의 신규 8개 테스트(§git diff 확인)가 이번 리뷰 요청의 핵심 항목(임베딩 백필 파일당 1콜, 레거시 NULL 임베딩 힐링, 차원 불일치 파일 단위 격리, 모듈 그룹핑, 형제 모듈 미터치, 고아 모듈 삭제, 모듈 실패 격리, 반복 무변경 재인덱싱 0콜)을 전부 직접 증명 — 설계 문서의 주장이 아니라 실행 결과로 검증됐다는 점에서 신뢰도가 높음. `CodeChunkRepositoryTest`는 Testcontainers 실 Postgres로 코사인 순서/topK/레포 격리를 검증. `VoyageEmbeddingRestClientTest`/`HaikuHierarchicalSummaryClientTest`/`VoyageRestClientCustomizerTest`는 전부 `MockRestServiceServer`/순수 목 기반 — 실네트워크 0회, 토큰 소비 0(그렙 확인 — `VOYAGE_API_KEY` 환경변수를 요구하는 테스트 없음).

---

## 2. 항목별 하드룰/리뷰 관점 체크

| 관점 | 결과 |
|---|---|
| 하드코딩된 키/토큰 | 없음. `application.yml`/`.example` 모두 env 플레이스홀더뿐(그렙 확인). |
| 로그를 통한 시크릿/소스 유출 | 없음. `IndexingService`/`*IndexWriter`/`Voyage*`/`HaikuHierarchical*`의 모든 로그·예외 메시지가 파일 경로/모듈 경로/레포 식별자만 포함, 요청 바디(청크 원문·요약 원문)나 헤더(API 키)는 없음(직접 코드 확인). |
| 신규 LLM 호출 | **2건 — Voyage 임베딩, Haiku 계층 요약. 둘 다 설계 §7.1로 사전 승인됨.** 승인 범위(모델 프로퍼티화, `output_dimension` 명시, 트렁케이트, 시크릿 규율) 그대로 구현됨. |
| 원본 소스 DB 저장 | 없음. 계층 요약(모듈/레포) 입력이 항상 이미 저장된 `file_summary`/`module_summary` 텍스트뿐임을 §1.6/§1.9에서 코드로 직접 확인 — 원본 파일을 다시 읽는 지점 자체가 W3 코드에 없음. |
| 입력 검증 | 임베딩 차원(§1.9, R3 fail-fast), 응답 개수(§1.9), 빈 응답(§1.3) 전부 검증됨. |
| N+1/트랜잭션 경계 | R9(트랜잭션 밖 네트워크 호출) 직접 확인, 위반 없음. `findBySourceFileRepositoryIdAndEmbeddingIsNull`(JOIN FETCH)·`findBySourceFileIdIn`(벌크 IN)로 조회 단계 N+1 없음 확인. **다만 `EmbeddingIndexWriter`의 청크별 개별 merge가 SELECT+UPDATE N+1 성격(보통 #2, §1.10)** — 커밋은 막지 않음. |
| 타임아웃/hang 방지 | `VoyageEmbeddingRestClient`/`HaikuHierarchicalSummaryClient` 둘 다 기존 커스터마이저(각각 신규/재사용)로 타임아웃 적용됨 확인. |
| 신규 의존성 | 없음(`git diff main -- build.gradle.kts` 빈 diff 확인). |
| 파일 삭제 | 없음. |
| 오버엔지니어링 | 없음. `RagSearchService`(그렙: 존재하지 않음), `@Async`(실제 애노테이션 사용 없음, 텍스트 언급뿐), `estimated_cost` 계산 로직(전부 NULL 유지), REST 트리거 전부 스코프 밖으로 정확히 유지. `HierarchicalSummaryClient`를 `SummarizationClient`와 별도 인터페이스로 둔 것, `HaikuHierarchicalSummaryClient`가 저수준 클라이언트를 공유 추출하지 않은 것 모두 "rule of three" 근거로 타당함. |
| RestClientCustomizer 충돌 | **보통 #1(§1.4). 커밋 차단 아님, backlog 유지 권장, 조건부 재검토 시점 명시.** |
| 설정 일관성 | `voyage.*` 6개 프로퍼티, `application.yml` 기본값과 `VoyageProperties` 기본값 완전 일치. `embedding_dim` yml↔Java 드리프트 방지 테스트 실효성 확인(§1.14). |

---

## 3. 등급별 발견 사항 총정리

### 심각(critical) — 0건

없음.

### 보통(moderate) — 2건

1. **`RestClientCustomizer` 무차별 적용 충돌** — `AnthropicRestClientCustomizer`와 `VoyageRestClientCustomizer` 둘 다 컨텍스트의 모든 `RestClient.Builder`에 적용되고 서로의 `requestFactory(...)`를 덮어씀. 현재는 두 프로퍼티의 타임아웃 기본값(5s/30s)이 동일해 무해하지만, 값이 갈라지는 순간 잘못된 타임아웃이 조용히 적용되는 잠복 버그. 코더가 `VoyageRestClientCustomizer` Javadoc과 `docs/backlog.md`에 이미 원인·영향·해법을 정확히 문서화함. **권고: 지금 고치지 않고 backlog 유지 — 단, 두 프로퍼티 중 하나라도 실제로 튜닝되거나 세 번째 벤더(Sonnet 등)가 추가되기 전에는 반드시 해결.** (§1.4)
2. **`EmbeddingIndexWriter.writeEmbeddings`의 청크별 개별 `save()`가 detached 엔티티 merge라 파일당 청크 수만큼 SELECT+UPDATE(2N 쿼리) 발생** — W2의 순수 insert 루프와 성격이 다른, W3에서 새로 생긴 패턴. 백필은 `embedding IS NULL`일 때만(사실상 1회성) 돌고 트랜잭션도 짧아 하드 룰 위반은 아님. **권고: 지금 고치지 않아도 되나, 대규모 레포 실사용 검증 시점에 벌크 업데이트/`getReference` 방식으로 최적화 검토 — backlog 이관 권장.** (§1.10)

### 미약(minor) — 4건

1. Voyage `embed()` 응답이 "개수 자체가 다른" 경우(차원 불일치가 아니라)에 대한 전용 단위 테스트 없음 — 방어 코드는 존재·정확함, 테스트 커버리지만 갭. qa-tester 감사 권장. (§1.3)
2. `HaikuHierarchicalSummaryClient.buildChildSummariesBlock`의 tail-truncate가 마지막 자식 요약을 문장 중간에서 자를 수 있음 — 코더가 이미 backlog에 "완전한 요약만 포함"으로 개선 검토를 남겨둠. (§1.6)
3. `ModuleSummary.modulePath`의 `@Column`에 `length` 미지정(Hibernate 메타데이터 기본 255 vs 실제 DB `VARCHAR(1024)`) — W1/W2의 `SourceFile.path`에서 이미 존재하던 동일 패턴을 그대로 따른 것이라 신규 이슈 아님, 재확인 기록. (§1.12)
4. `ModuleSummary.tokenCount`가 사실 output 토큰만 가리키는 명명 모호성 — W2의 `FileSummary.tokenCount`와 동일한 기존 패턴 반복, `docs/backlog.md`에 이미 있는 "[정리] `FileSummary.tokenCount` 리네이밍/Javadoc 검토" 항목이 이 신규 필드에도 그대로 적용됨(별도 항목 추가 불필요, 기존 backlog 항목의 범위를 넓혀 인지만 하면 됨).

---

## 4. Agent A에게

리뷰 결과 **PASS**이며 커밋을 막는 항목이 없습니다. 확인해주실 사항:

1. 위 미약 #4(`ModuleSummary.tokenCount` 명명 모호성)는 새 backlog 줄을 추가하기보다, 기존 "[정리] `FileSummary.tokenCount` 필드명이 사실 output 토큰수만 가리켜 의미가 모호" 항목(`docs/backlog.md`, W2 유래)이 `ModuleSummary.tokenCount`에도 동일하게 적용된다는 점만 인지해주시면 충분합니다(원하시면 backlog 문구에 한 줄 추가해도 좋습니다, 선택 사항).
2. 보통 #1(`RestClientCustomizer` 충돌)과 보통 #2(`EmbeddingIndexWriter` merge 패턴)는 이미 파악하신 대로 지금 조치가 필요 없다고 판단합니다 — 각각 §1.4/§1.10에 남긴 조건(타임아웃 분기/대규모 실사용 검증)이 재검토 트리거입니다. `docs/backlog.md`에 보통 #2("`EmbeddingIndexWriter` 청크별 merge가 SELECT+UPDATE N+1 성격")를 한 줄 추가해주시면 좋겠습니다 — 보통 #1은 이미 기록되어 있습니다.
3. 이제 **구현 로그("why" 로그) 작성**으로 넘어가주세요 — 완료되면 다시 알려주시면 `./gradlew test` 그린 재확인(사용자 보고 기준) 후 커밋을 진행하겠습니다.

**커밋은 로그 작성 완료 확인 후 진행합니다.**
