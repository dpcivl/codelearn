# Week 3 설계 — 임베딩 + RAG 검색 + 계층 요약 (Phase 0 / Week 3)

> 상태: **승인됨 · 구현 진행 중** (아래 §7 결정 잠금 반영). 이 문서의 §8(구현 로그, as-built)은 Agent B 리뷰 통과 후 추가된다(W1/W2와 동일한 순서).
> 담당: Agent A (agent-a-coder)
> 브랜치: `feat/week3-embeddings-rag`
> 관련 스펙: PROJECT_SPEC §3(데이터 모델), §4(Week 3), CLAUDE.md Hard Rules·§4 아키텍처 불변식, WORKFLOW §3
> 선행 문서: `docs/design/week1-skeleton-db.md`(스키마 as-built, `code_chunk.embedding vector(1024)` NULL), `docs/design/week2-indexing.md`(인덱싱 파이프라인 as-built, `IndexingService`/`FileIndexWriter`/`HaikuSummaryClient` 패턴), `docs/backlog.md`(W3 태그 항목)

이 문서는 **설계만** 담는다. 코드/의존성/임베딩 호출은 아직 만들지 않는다. 이번 주는 **프로젝트 두 번째 외부 LLM(임베딩) API — Voyage**를 도입하므로, CLAUDE.md Hard Rule("LLM 호출을 새로 추가하기 전에 물어볼 것")에 따라 §7의 승인 없이는 구현에 들어가지 않는다.

---

## 1. 이번 주 Scope

PROJECT_SPEC §4 Week 3 그대로:

- 청크 임베딩 생성 → pgvector 저장, 유사도 검색 **쿼리**(SQL/리포지토리 메서드)
- 파일 → 모듈 → 레포 계층 요약(상위 층은 하위 요약을 입력으로 받음)
- 여기까지가 "한 번 분석 후 재사용"의 완성(CLAUDE.md §4 아키텍처 불변식 4개 중 마지막 조각)

### Non-goals (이번 주에 명시적으로 안 하는 것)

- **학습자료 생성(Sonnet)** → W4. 계층 요약은 Haiku(1차 요약과 동일선상)로, Sonnet 최종 생성과는 별개.
- **`@Async` 백그라운드 처리, REST 트리거 엔드포인트, 프롬프트 캐싱** → W4. W2와 동일하게 동기 메서드 호출로 검증한다.
- **`llm_call_log.estimated_cost` 계산** → W4(가격표 상수 도입 시점). W3는 토큰수만 기록(W2와 동일한 최소 기록 원칙, §2.g).
- **런타임 쿼리 임베딩(사용자가 고른 섹션 텍스트를 임베딩해 검색에 쓰는 것)** → W4. W3는 유사도 검색 **쿼리 메서드**(고정/테스트용 벡터를 인자로 받는 형태)만 만들고, "무엇을 검색어로 삼을지"는 학습자료 생성 흐름(W4)이 결정한다. 즉 이번 주에 Voyage를 호출하는 지점은 **인덱싱(문서 임베딩)뿐**이고, 검색 시점 쿼리 임베딩 호출은 W4로 미룬다.
- **GitHub OAuth·private 레포·멀티유저** → Phase 1(CLAUDE.md Non-goals).
- **동시성/병렬 처리** → W2와 동일하게 단일 스레드 순차 처리 유지.
- **ivfflat/hnsw 외의 인덱스 튜닝(파라미터 스윕, 파티셔닝)** → v0엔 기본 파라미터로 시작. 실측 필요성이 확인되면 이후 슬라이스.

---

## 2. 핵심 결정 (선택 · 기각한 대안 · 이유)

### 2.a 임베딩 모델 = Voyage `voyage-code-3` — ⚠️ 열린 결정(신규 외부 LLM 호출, 사용자 승인 필요)

CLAUDE.md Hard Rule: "LLM 호출을 새로 추가하기 전에 물어볼 것." W1에서 이미 `vector(1024)` 컬럼을 Voyage `voyage-code-3` 방향으로 잡아뒀지만(`docs/design/week1-skeleton-db.md` §6.4), **실제로 Voyage API를 호출하는 코드는 아직 없다** — 이번이 그 승인 시점이다.

- **모델:** `voyage-code-3`(코드 특화 임베딩, Anthropic이 권장하는 임베딩 파트너). `voyage-code-3`는 **가변 출력 차원**(`output_dimension` 파라미터, Matryoshka 방식)을 지원 — 요청 시 `output_dimension=1024`를 명시해 기존 `vector(1024)` 컬럼과 일치시킨다(기본값에 의존하지 않음, §2.f/§4 위험 참조).
- **클라이언트 — Spring `RestClient` vs SDK:**

| 후보 | 판정 | 이유 |
|---|---|---|
| **Spring `RestClient`** | ✅ 권장 | W2의 `HaikuSummaryClient`와 동일 패턴. Voyage REST API는 단일 엔드포인트(`POST /v1/embeddings`, 요청: `model`/`input`(배열)/`input_type`/`output_dimension`, 응답: `data[].embedding` + `usage.total_tokens`)라 **신규 Gradle 의존성 0개**로 충분. 재시도·스트리밍 같은 SDK 부가기능은 임베딩 호출엔 애초에 불필요(스트리밍 대상이 아님). |
| Voyage/OpenAI 호환 SDK | ❌ 기각 | 신규 의존성 승인이 필요한데, 단일 엔드포인트 호출에 SDK가 주는 이득이 거의 없음(W2에서 Anthropic SDK를 기각한 논리와 동일). |

- **토큰/비용 함의:** 임베딩은 텍스트 임베딩 전용이라 출력 토큰 개념이 없고(응답은 벡터), Voyage 과금은 입력 토큰 기준. Haiku 요약 호출보다 훨씬 저렴한 축에 속하지만(임베딩 모델은 통상 생성형 모델보다 토큰당 단가가 낮음), **청크 수가 파일 수보다 많다**(파일당 평균 수 개~수십 개 청크)는 점이 핵심 리스크 — §2.d의 배치·증분 재사용이 실질적인 비용 방어선이다.
- **설정:** `voyage.api-key`(`VOYAGE_API_KEY` env var), `voyage.base-url`(기본 `https://api.voyageai.com`), `voyage.model`(기본 `voyage-code-3`), `voyage.output-dimension`(기본 1024) — W2의 `anthropic.*`/`AnthropicProperties`와 동일한 패턴으로 `VoyageProperties`를 만든다. 시크릿 리터럴은 `application.yml`에 절대 넣지 않고 `${VOYAGE_API_KEY:}` 플레이스홀더만, 실키는 env var 또는 `application-local.yml`(gitignore)로.

### 2.b 벡터 인덱스 = **HNSW** (W1에서 연기된 결정)

| 후보 | 판정 | 이유 |
|---|---|---|
| **HNSW**(`vector_cosine_ops`) | ✅ 권장 | **학습(training) 데이터가 필요 없음** — 삽입 즉시 그래프에 반영되는 구조라, 개발 중인 소규모 DB(빈 테이블 또는 데이터 몇 개뿐인 상태)에서 인덱스를 미리 만들어도 문제가 없다. Recall/속도 트레이드오프가 ivfflat보다 전반적으로 우수(pgvector 벤치마크 기준 통설). v0 규모(개인 레포 인덱싱, 청크 수천~수만 개)에서 빌드 시간·메모리 비용이 감당 가능한 수준. |
| ivfflat(`vector_cosine_ops`) | ❌ 기각 | **인덱스 생성 시점에 대표성 있는 데이터가 이미 있어야** 클러스터 품질이 나옴(`lists` 파라미터 튜닝도 데이터 분포에 의존) — 이제 막 채워지기 시작하는 테이블(빈 테이블 또는 첫 레포 인덱싱 직후)엔 구조적으로 불리하다. 데이터가 적을 때 만들면 품질이 나쁘고, 나중에 데이터가 쌓인 뒤 `REINDEX`해야 하는 추가 운영 부담이 생긴다. 삽입 비용도 HNSW보다 낮다는 이점이 있긴 하나(HNSW는 삽입이 상대적으로 무거움), v0의 쓰기 패턴(레포 인덱싱은 이벤트성, 초당 대량 삽입이 아님)에선 이 이점이 크지 않음. |

- **CRITICAL — opclass와 쿼리 연산자 일치:** 인덱스는 `USING hnsw (embedding vector_cosine_ops)`로 만들고, 쿼리는 반드시 **코사인 거리 연산자 `<=>`** 를 사용한다(§2.c). opclass(`vector_cosine_ops`)와 쿼리 연산자(`<=>`)가 어긋나면(예: 인덱스는 `vector_l2_ops`인데 쿼리는 `<=>` 사용) 인덱스가 아예 안 쓰이고 시퀀셜 스캔으로 빠지므로 — 코드 리뷰·테스트에서 이 짝을 명시적으로 확인한다.
- Flyway **V3**로 추가(`V3__add_code_chunk_embedding_index.sql`). 별도 `lists`/`m`/`ef_construction` 파라미터 튜닝은 v0엔 pgvector 기본값 사용(오버엔지니어링 방지 — 실측 필요성이 확인되면 이후 슬라이스).
- NULL embedding 행(아직 임베딩 안 된 청크)은 pgvector 인덱스에서 자동 제외된다는 것이 통상적인 동작이나, 구현 시점에 pgvector 버전 문서로 재확인 필요(가정 명시, W2가 Haiku 모델 id에 했던 것과 동일한 각주 패턴).

### 2.c 유사도 검색 쿼리 — 코사인 거리(`<=>`), top-k, `CodeChunkRepository`에 native query

- **거리 지표 = 코사인(`<=>`)** 채택. 근거: 코드/텍스트 임베딩은 통상 방향(의미적 유사도)이 중요하고 벡터 크기(magnitude)는 의미를 갖지 않는 경우가 많음 — 코사인이 임베딩 검색의 사실상 표준. L2(`<->`)는 크기 차이에 민감해 기각. 내적(`<#>`, `vector_ip_ops`)은 사전 정규화된 벡터에서 코사인과 동치이면서 sqrt 연산이 없어 미세하게 빠르지만, Voyage 응답 벡터가 항상 단위 정규화됨을 보장한다는 문서적 근거 없이 그 가정에 의존하는 건 리스크 — v0엔 안전한 코사인을 그대로 쓴다(성능 이슈가 실측되면 재검토).
- **top-k:** 쿼리 메서드는 `topK` 파라미터를 받는 형태(레포 스코프 내에서 가장 가까운 K개). 기본값은 W4가 실제 RAG 흐름을 만들 때 결정(예: 5~10) — W3는 파라미터화만 해두고 하드코딩하지 않는다.
- **쿼리 메커니즘:** `CodeChunkRepository`에 `@Query(nativeQuery = true)` 메서드 추가. hibernate-vector가 `float[]` 파라미터를 `vector` 타입으로 바인딩하는 것을 그대로 활용(W1에서 이미 검증된 왕복 매핑, `code_chunk` 저장/조회 테스트 참고).
  ```java
  @Query(value = """
      SELECT c.* FROM code_chunk c
      JOIN source_file f ON f.id = c.source_file_id
      WHERE f.repository_id = :repositoryId AND c.embedding IS NOT NULL
      ORDER BY c.embedding <=> CAST(:queryEmbedding AS vector)
      LIMIT :topK
      """, nativeQuery = true)
  List<CodeChunk> findNearestByRepository(Long repositoryId, float[] queryEmbedding, int topK);
  ```
- **어디에 두나:** `repository/`(Spring Data 파생/네이티브 쿼리 — CLAUDE.md §5 파일 구조 그대로). **별도 검색 서비스(`RagSearchService` 류)는 W3에 만들지 않는다** — 이 쿼리의 유일한 소비자(학습자료 생성 흐름)가 W4에 생기기 전까지 서비스 계층을 미리 만드는 건 호출부 없는 추상화(오버엔지니어링). W3는 리포지토리 테스트로 쿼리 자체의 정확성(가장 가까운 청크가 실제로 먼저 나오는지, 다른 레포 청크가 안 섞이는지)만 증명한다.
- **알려진 한계(문서화, v0엔 미해결로 accept):** ANN 인덱스(HNSW) 위에서 `WHERE f.repository_id = :x`처럼 강하게 필터링하면, 근사 탐색이 먼저 후보를 좁힌 뒤 필터링되는 pgvector의 특성상 상위 K개가 부족하게 나올 수 있다(pre-filtering vs post-filtering 문제로 알려진 pgvector 한계). v0 규모(개인 사용자, 레포 몇 개, 청크 수천~수만 개)에선 실질 영향이 낮다고 보고 지금은 최적화하지 않는다 — 레포별 파티셔닝이나 `code_chunk.repository_id` 비정규화 컬럼 추가 같은 대응은 실측 후 Phase 1 후보로 backlog.

### 2.d 임베딩 채우기 방식 — 별도 백필 패스(파일 루프에 인라인하지 않음), 파일 단위 배치

**통합 지점:** W2 파이프라인(`IndexingService.indexRepository`)의 파일별 루프(§3-6, `processFile`)에 **인라인하지 않는다**. 대신 파일 루프가 끝난 뒤 **별도 임베딩 백필 패스**를 추가한다. 이유:

- 파일 루프의 해시-스킵 조건(`existing.get().getContentHash().equals(contentHash)` → 즉시 `return false`)은 "콘텐츠가 안 바뀌었다"만 판단하고 "이 파일의 청크가 이미 임베딩됐다"는 별개의 사실이다. 만약 임베딩 호출을 파일 루프 안에 넣으면, W2 시점에 이미 인덱싱된 레포(청크는 있지만 `embedding IS NULL`)를 재인덱싱해도 해시가 같으므로 **영원히 임베딩이 채워지지 않는 사각지대**가 생긴다.
- 별도 백필 패스는 이 문제를 구조적으로 없앤다: 매 `indexRepository` 실행 끝에서 **"이 레포의 `code_chunk` 중 `embedding IS NULL`인 것"을 소스 파일 단위로 그룹핑해 조회**하고, 그 그룹만 Voyage에 보낸다. 이렇게 하면:
  - 완전히 안 바뀐 재인덱싱(모든 파일 스킵) → 이미 임베딩된 레포는 조회 결과가 0건 → Voyage 호출 0회(핵심 비용 불변식 유지).
  - W2 시점 레거시 데이터(기존 청크, 임베딩 NULL) → 다음 재인덱싱에서 자동으로 채워짐(파일이 안 바뀌었어도).
  - 이번 실행에서 새로 청킹된 파일 → 그 파일의 청크는 방금 insert돼 embedding이 NULL이므로 자연히 포함됨.
- **배치:** 파일 하나의 청크 전체를 한 번의 Voyage 호출로 보낸다(`input`에 텍스트 배열). 파일당 청크 수는 W2 청킹 정책(§2.b, 목표 100~150줄/청크)상 보통 수 개~수십 개 수준이라 대부분 한 번의 호출로 끝난다. Voyage의 배치당 최대 입력 개수/토큰 한도는 구현 시점에 Voyage 문서로 재확인(가정 명시 각주) — 한도를 넘는 드문 대형 파일은 방어적으로 하위 배치(sub-batch)로 나눠 여러 번 호출한다.
- **LLM 호출은 트랜잭션 밖(W2 R9 원칙 재사용):** `code_chunk` 조회(embedding IS NULL) → Voyage 호출(네트워크, 트랜잭션 밖) → 응답으로 받은 벡터를 청크 id에 매핑해 짧은 `@Transactional` 블록에서 UPDATE. `FileIndexWriter`와 동일한 스타일로 별도 빈(예: `EmbeddingIndexWriter`)에 DB-write 메서드를 분리해, W2가 self-invocation 프록시 우회 문제를 피한 방식을 그대로 따른다.
- **차원 검증:** Voyage 응답 벡터 길이가 `CodeChunk.EMBEDDING_DIM`(1024)과 다르면 그 파일의 임베딩 쓰기를 실패로 처리(개별 파일 실패로 격리, 레포 전체 FAILED 아님 — W2의 파일 단위 실패 격리 패턴 재사용). 조용히 잘못된 차원으로 저장하는 것보다 fail-fast가 안전(§4 위험).

### 2.e 계층 요약(파일→모듈→레포) — 모듈 = 파일의 직속 디렉토리, Haiku, 증분 재사용

**모듈 경계 정의 — 파일의 직속 상위 디렉토리(레포 루트 기준 상대 경로).**

| 후보 | 판정 | 이유 |
|---|---|---|
| **파일의 직속 디렉토리**(예: `src/main/java/com/codelearn/domain/CodeChunk.java` → 모듈 `src/main/java/com/codelearn/domain`) | ✅ 채택 | 패키지/폴더 구조와 자연스럽게 일치(Java 패키지, JS/Python 모듈 폴더 관례 모두 이 가정과 잘 맞음). 계산이 결정적이고 단순(경로 문자열에서 파일명만 제거)해 별도 설정 없이 파일 목록만으로 도출 가능. |
| 최상위 디렉토리(depth=1, 예: `src` 전체가 한 모듈) | ❌ 기각 | 흔한 레이아웃(`src/`, `app/`)에서 레포의 사실상 전부가 모듈 하나로 뭉쳐 계층 요약의 의미가 사라짐("파일→모듈→레포"가 사실상 "파일→레포" 2단으로 퇴화). |
| 설정 가능한 depth 파라미터 | ❌ 기각(v0) | 레포마다 적정 depth가 달라 튜닝이 필요해지고, 지금은 쓸 사람도 UI도 없는 설정 항목 — 오버엔지니어링. 필요성이 실측되면(예: 특정 레포에서 모듈이 너무 잘게/굵게 나뉜다는 게 확인되면) 그때 도입. |

- 레포 루트에 직접 있는 파일(디렉토리 없음)은 모듈 경로 `""`(루트 의사-모듈)로 묶는다.
- **입력은 항상 하위 요약 — 원본 재투입 금지(아키텍처 불변식):** 모듈 요약의 입력은 그 모듈에 속한 파일들의 `file_summary.summary_text`를 이어붙인 것이지, 원본 코드가 아니다. 레포 요약의 입력은 모든 모듈 요약을 이어붙인 것이지, 파일 요약도 원본도 아니다. 이 두 계층 모두 W2에서 이미 저장된 요약만 재사용하므로, 이번 주에 원본 파일 내용을 다시 읽어 LLM에 넣는 지점은 없다.
- **모델 = Haiku**(최종 생성 Sonnet과 구분, PROJECT_SPEC §4/CLAUDE.md §3과 일치). 기존 `SummarizationClient`(파일 전용, `summarizeFile(path, language, truncatedContent)`)는 시그니처가 "원본 파일 콘텐츠"를 전제로 하므로 그대로 재사용하지 않는다. 대신 **형제 인터페이스** `HierarchicalSummaryClient`를 `llm/`에 새로 두고, 구현체 `HaikuHierarchicalSummaryClient`가 `HaikuSummaryClient`와 같은 방식(같은 `RestClient` 패턴, 같은 `AnthropicProperties`)으로 `/v1/messages`를 호출하되 시스템 프롬프트만 다르게 쓴다(모듈: "아래 파일 요약들을 보고 이 모듈/디렉토리의 역할을 요약", 레포: "아래 모듈 요약들을 보고 이 레포 전체의 목적/구조를 요약"). HTTP 호출 배관(요청/응답 파싱)이 `HaikuSummaryClient`와 거의 동일해 약간의 코드 중복이 생기지만, 호출 지점이 2곳뿐인 지금 시점에 공유 저수준 클라이언트로 추출하는 건 이르다고 판단(추상화 대상이 3곳 이상 될 때 재검토 — "rule of three"). 과도한 추상화보다 약간의 중복을 택함.
- **저장(스키마 결정):** 현재 `file_summary`만 있고 모듈/레포 요약 저장소가 없다.

| 후보 | 판정 | 이유 |
|---|---|---|
| **신규 `module_summary` 테이블 + `repository`에 레포 요약 컬럼 4개 추가** | ✅ 권장 | 모듈 요약은 레포당 N개(1:N)라 별도 테이블이 자연스럽고, `file_summary`와 대칭적인 구조(`repository_id` FK, `UNIQUE(repository_id, module_path)`). 레포 요약은 레포당 정확히 1개(1:1)이므로 별도 테이블을 만들면 항상 조인 1개가 더 붙는 오버헤드만 생기고 얻는 게 없음 — `repository` 테이블에 nullable 컬럼(`repo_summary_text`/`repo_summary_token_count`/`repo_summary_model`/`repo_summary_generated_at`)으로 직접 추가하는 편이 단순. |
| `summary` 통합 테이블(level enum FILE/MODULE/REPO + nullable module_path) | ❌ 기각 | 기존 `file_summary`(FK가 `source_file_id`, 스키마가 이미 W1/W2에서 확정·리뷰 통과)를 이 통합 테이블로 흡수하려면 기존 데이터/쿼리/엔티티를 재작업해야 함 — 지금 실익 대비 비용이 큼. 계층이 3단(파일/모듈/레포)으로 스펙상 고정돼 있고 더 늘어날 계획이 없는데(비목표: 임의 깊이 계층 확장), "레벨을 유연하게 늘릴 수 있는" 범용 테이블을 지금 만드는 건 쓰이지 않을 유연성을 미리 사는 오버엔지니어링. |
| 레포 요약도 별도 테이블(`repo_summary`, PK=repository_id) | ❌ 기각 | 1:1 관계에 테이블을 분리할 이유가 약함(항상 조인 필요, row 삭제 타이밍도 신경써야 함). `repository`에 직접 컬럼을 두면 레포 조회 시 요약도 같이 오고, `ON DELETE CASCADE` 신경 쓸 일도 없음. |

- 신규 엔티티: `domain/ModuleSummary`(source_file 대신 `repository` FK + `modulePath`), `repository/ModuleSummaryRepository`. `Repository` 엔티티에 4개 필드 추가.

- **증분 재사용(비용 불변식, 이번 주 핵심 리스크):** 계층 요약도 W2의 "해시 같으면 스킵"과 동일한 원칙을 적용해야 한다. 그렇지 않으면 재인덱싱마다 모듈/레포 요약을 매번 다시 만들어 W2가 막은 비용 폭증이 상위 계층에서 재발한다.
  - `IndexingService`의 파일 루프에서 **이번 실행에 실제로 (재)처리된 파일들의 모듈 경로 집합**(`Set<String> changedModules`)을 수집한다(스킵된 파일은 포함 안 함).
  - 모듈 요약: `changedModules`에 속하거나, 혹은 아직 `module_summary` row 자체가 없는(최초 인덱싱) 모듈만 재생성. 그 외 모듈은 기존 `module_summary`를 그대로 둔다(재조회조차 안 함).
  - 레포 요약: `changedModules`가 비어있지 않거나(어떤 모듈이든 갱신됐으면) 혹은 `repository.repo_summary_text`가 아직 null이면(최초 인덱싱) 재생성. 완전히 안 바뀐 재인덱싱(파일 전부 스킵)이면 모듈/레포 요약 둘 다 재생성 없이 Haiku 호출 0회.
  - 삭제된 파일로 인해 모듈이 통째로 사라지는 경우(그 모듈의 마지막 파일이 삭제됨): 해당 `module_summary` row도 함께 삭제한다(모듈 요약이 빈 모듈을 가리키는 고아 상태 방지).

### 2.f 임베딩 차원 단일 출처화 (W1 백로그 "[W3] 임베딩 차원 단일화")

현재 중복 지점 재확인: `application.yml`의 Flyway placeholder(`embedding_dim: 1024`, SQL 마이그레이션 전용), `CodeChunk.EMBEDDING_DIM`(Java 상수), 그리고 `CodeChunk`의 `@Column(columnDefinition = "vector(1024)")`에 **박혀 있는 리터럴 `1024`**(상수를 안 쓰고 별도로 하드코딩돼 있음 — 같은 클래스 안에서도 이미 두 곳). Java 애노테이션 값은 컴파일타임 상수만 허용되므로, YAML(런타임 설정)과 Java 상수를 물리적으로 하나의 소스로 합칠 수는 없다(코드 생성 없이는 불가능하고, 그건 이번 스코프에 과함).

- **채택:** (1) `CodeChunk` 내부의 중복부터 제거 — `columnDefinition`을 `"vector(" + EMBEDDING_DIM + ")"` 형태로 바꿔 `EMBEDDING_DIM` 상수에서 파생시킨다(문자열 리터럴과 `static final int`의 연결은 자바 컴파일타임 상수식이라 애노테이션에 유효). 이제 Java 쪽은 **`EMBEDDING_DIM` 단일 출처**. (2) YAML 쪽(`embedding_dim` placeholder)은 SQL 마이그레이션의 단일 출처로 유지. (3) 두 세계(Java 상수 ↔ YAML 값)가 드리프트하지 않는지는 **컨텍스트 테스트로 강제**: `@Value("${embedding_dim}")`(또는 동등한 방법으로 Flyway placeholder 값을 노출)로 읽은 값과 `CodeChunk.EMBEDDING_DIM`이 같은지 단언하는 테스트를 추가한다. `ddl-auto: validate`가 "엔티티 ↔ 실제 DB 스키마" 드리프트는 이미 잡아주지만, "YAML 설정값 ↔ Java 상수" 드리프트는 잡아주지 않으므로 이 테스트가 그 빈틈을 메운다.
- voyage-code-3의 `output_dimension`을 1024로 명시 요청하므로(§2.a) 컬럼 값 자체는 안 바뀐다 — 이번 주는 "정리"이지 "차원 변경"이 아니다.

### 2.g `llm_call_log` — 임베딩·모듈/레포 요약 호출 기록 (W2 최소 기록 원칙 재사용)

W2가 이미 `llm_call_log`에 토큰수만(비용 NULL) 기록하기 시작했으므로, W3의 신규 호출 종류도 같은 원칙으로 확장한다.

- **`purpose` 신규 값:** `EMBEDDING`(Voyage 호출, 파일 단위 배치 1건 = row 1건, `input_tokens`는 Voyage 응답의 `usage.total_tokens`, `output_tokens`는 NULL — 임베딩엔 출력 토큰 개념이 없음), `MODULE_SUMMARY`(모듈 1개 재생성 = row 1건), `REPO_SUMMARY`(레포 요약 재생성 시 row 1건).
- `estimated_cost`는 W2와 동일하게 W3에서도 **NULL 유지**(W4에서 가격표 도입 시 일괄 계산).
- `repository_id`는 항상 채움(임베딩·모듈·레포 요약 모두 특정 레포에 귀속).

---

## 3. 스키마 변경

Flyway 마이그레이션(현재 최신 `V2`) 2개 추가, `ddl-auto: validate` 계속 통과 유지:

- **`V3__add_code_chunk_embedding_index.sql`** — `CREATE INDEX idx_code_chunk_embedding_hnsw ON code_chunk USING hnsw (embedding vector_cosine_ops);` (§2.b). placeholder 불필요(차원을 명시할 필요 없음, opclass만 지정).
- **`V4__add_hierarchical_summary_storage.sql`** — `module_summary` 테이블 신규 생성(`id`, `repository_id` FK ON DELETE CASCADE, `module_path VARCHAR NOT NULL`, `summary_text TEXT NOT NULL`, `token_count INT`, `model VARCHAR`, `created_at`, `UNIQUE(repository_id, module_path)`, index `repository_id`) + `repository` 테이블에 컬럼 4개 추가(`repo_summary_text TEXT`, `repo_summary_token_count INT`, `repo_summary_model VARCHAR`, `repo_summary_generated_at TIMESTAMPTZ`, 전부 nullable — 최초 인덱싱 전엔 값 없음).

Java 측 대응(엔티티 변경, §2.e/§2.f):
- `domain/ModuleSummary`(신규) + `repository/ModuleSummaryRepository`(신규).
- `domain/Repository`에 4개 필드/getter/setter 추가.
- `domain/CodeChunk`의 `columnDefinition`을 상수 기반으로 정리(§2.f, 스키마 자체는 안 바뀜 — DDL 문자열 결과는 이전과 동일하게 `vector(1024)`).

---

## 4. 처리 흐름

동기(synchronous) 단일 스레드, W2와 동일한 실행 모델(`@Async`는 W4). 아래는 **기존 W2 `IndexingService.indexRepository`의 파일 루프 이후에 이어지는 두 개의 신규 패스**로, W2가 남겨둔 "이 메서드 시그니처는 그대로 두고 이후 슬라이스가 이어붙인다"는 확장 지점(W2 설계 §3-9)을 그대로 사용한다.

**(0) 기존 W2 파일 루프** — 변경 없음(§3 1~7, `docs/design/week2-indexing.md`). 단, 루프 안에서 이번 실행에 실제 (재)처리된 파일의 모듈 경로를 `Set<String> changedModules`에 모아둔다(§2.e).

**(i) 임베딩 백필 패스** (파일 루프 종료 직후, 상태를 `READY`로 바꾸기 전):
1. `CodeChunkRepository`에서 이 레포 소속 `code_chunk` 중 `embedding IS NULL`인 행을 `source_file` 단위로 그룹핑해 조회 — `repository/`.
2. 그룹이 비어 있으면(전부 이미 임베딩됨) 이 패스는 아무 것도 안 하고 종료(Voyage 호출 0회).
3. 그룹마다: 청크 텍스트 리스트를 모아 `VoyageEmbeddingClient.embed(List<String> texts)` 호출(네트워크, 트랜잭션 밖) — `llm/`.
4. 응답 벡터 길이 검증(`== CodeChunk.EMBEDDING_DIM`, 아니면 그 파일만 실패 처리·스킵) → 짧은 `@Transactional` 블록으로 청크별 `embedding` UPDATE + `LlmCallLog`(`purpose=EMBEDDING`) insert — `service/`(신규 `EmbeddingIndexWriter`, `FileIndexWriter`와 같은 분리 이유) + `repository/`.

**(ii) 계층 요약 패스** (임베딩 백필 이후, 상태를 `READY`로 바꾸기 전):
1. 이 레포의 `source_file` 전체를 모듈 경로별로 그룹핑(§2.e, 경로에서 파일명 제거) — `service/`.
2. 재생성 대상 모듈 결정: `changedModules`에 속하거나 `module_summary` row가 없는 모듈만 — `service/` + `repository/`.
3. 대상 모듈마다: 그 모듈에 속한 파일들의 `file_summary.summary_text`를 모아 `HierarchicalSummaryClient.summarizeModule(modulePath, childSummaries)` 호출(네트워크, 트랜잭션 밖) — `llm/`.
4. 짧은 `@Transactional` 블록으로 `module_summary` upsert(`(repository_id, module_path)` 유니크 기준) + `LlmCallLog`(`purpose=MODULE_SUMMARY`) insert — `service/` + `repository/`.
5. 레포 요약 재생성 여부 판단(§2.e: `changedModules` 비어있지 않거나 최초 인덱싱).
6. 필요 시: 이 레포의 모든 `module_summary.summary_text`를 모아 `HierarchicalSummaryClient.summarizeRepository(identifier, moduleSummaries)` 호출(네트워크, 트랜잭션 밖) → 짧은 트랜잭션으로 `repository.repo_summary_*` 갱신 + `LlmCallLog`(`purpose=REPO_SUMMARY`) insert — `service/` + `repository/`.
7. 사라진 모듈(그 모듈의 마지막 파일이 삭제됨)의 `module_summary` row 정리 — `service/` + `repository/`.

**(iii) 이후** — 기존 W2 §3-8과 동일하게 `status=READY`, `last_indexed_at=now()` 저장. (i)/(ii) 중 파이프라인 레벨 예외(개별 파일/모듈 실패가 아닌 인프라성 예외)가 나면 W2와 동일하게 `status=FAILED`.

**W4 확장 지점 재확인:** 위 전체(W2 파일 루프 + (i) + (ii))를 감싸는 `indexRepository` 시그니처는 그대로 두고, W4에서 `@Async` 래퍼 + REST 트리거를 얹는다. 유사도 검색 쿼리(§2.c)는 이번 주엔 `CodeChunkRepository`에만 존재하고 호출부(생성 흐름)는 W4에서 붙는다.

---

## 5. 위험 + 완화

| # | 위험 | 완화 |
|---|---|---|
| R1 | **Voyage rate limit/배치 크기 초과** | 파일 단위 배치(§2.d) + 방어적 하위배치. 실패 시 그 파일만 실패 처리(W2의 파일 단위 실패 격리 패턴 재사용), 레포 전체 FAILED 아님. 자동 재시도 프레임워크는 W2와 동일하게 v0엔 안 만듦(오버엔지니어링 가드) — 빈번해지면 backlog. |
| R2 | **대규모 레포에서 임베딩 비용 폭증**(청크 수가 파일 수보다 훨씬 많음) | 핵심 방어는 §2.d의 **"embedding IS NULL인 것만" 백필** — 안 바뀐 재인덱싱은 호출 0회. 개발 검증은 작은 샘플 레포로(CLAUDE §5). |
| R3 | **임베딩 차원 불일치**(Voyage 응답 차원 ≠ 컬럼 1024) | `output_dimension=1024`를 요청에 명시(기본값에 의존 안 함) + 응답 벡터 길이를 실제로 검증해 다르면 fail-fast(조용히 잘못 저장하지 않음, §2.d). |
| R4 | **HNSW 인덱스 빌드 비용**(레포가 커지면 빌드 시간/메모리 증가) | v0 규모(개인 사용자, 소수 레포)에선 감당 가능. 빈 테이블에도 안전하게 만들 수 있다는 게 HNSW를 고른 이유(§2.b) — ivfflat처럼 데이터 없을 때 품질이 나빠지는 문제가 없음. 실측 후 파라미터 튜닝은 이후 슬라이스. |
| R5 | **코사인 vs 다른 거리 지표 오사용** | opclass(`vector_cosine_ops`)와 쿼리 연산자(`<=>`)를 반드시 짝지어 사용(§2.b/§2.c) — 리뷰·테스트에서 이 조합을 명시적으로 확인. |
| R6 | **모듈 경계 모호성**(루트 파일, 빈 디렉토리 등) | 루트 직속 파일은 모듈 `""`로 흡수(§2.e). 모듈이 사라지면(마지막 파일 삭제) `module_summary`도 함께 삭제(§4-(ii)-7) — 고아 요약 방지. |
| R7 | **재인덱싱 시 계층 요약이 매번 재생성돼 비용 재폭증**(W2가 파일 층에서 막은 문제가 상위 층에서 재발) | §2.e의 `changedModules` 추적 — 변경된 모듈만, 변경이 있을 때만 레포 요약. 완전 무변경 재인덱싱은 Haiku 호출 0회(모듈·레포 층 둘 다). 이번 설계의 핵심 리스크로 취급, §2.e/§4에 명시적으로 반영. |
| R8 | **ANN 인덱스 + 레포 필터링의 recall 저하**(pre-filter/post-filter 알려진 pgvector 한계) | §2.c에서 문서화하고 v0 규모에선 accept — 실측 후 Phase 1 후보로 backlog. |
| R9 | **커넥션 풀 고갈**(임베딩/요약 호출을 트랜잭션 안에서 실행) | W2 R9와 동일 원칙: 네트워크 호출(Voyage/Haiku)은 항상 트랜잭션 **밖**, DB 쓰기만 별도 빈의 짧은 `@Transactional` 메서드로(`EmbeddingIndexWriter`, `FileIndexWriter`와 대칭). 구현·리뷰 단계에서 반드시 확인. |
| R10 | **테스트에서 실제 Voyage 호출 발생 → 토큰 소비** | `HierarchicalSummaryClient`/`VoyageEmbeddingClient`를 인터페이스로 두고 단위 테스트는 mock/stub(W2의 `SummarizationClient`/`HaikuSummaryClient` mock 패턴 그대로). 실네트워크 통합 테스트는 `VOYAGE_API_KEY` 환경변수 존재 여부로 조건부 활성화(`@EnabledIfEnvironmentVariable` 류)해 CI 기본 실행에선 절대 안 돌게 함 — 필요 시 사용자가 수동으로만 실행. |
| R11 | **모듈/레포 요약 입력이 커지는 경우**(파일이 매우 많은 모듈, 모듈이 매우 많은 레포) | Haiku 입력에도 W2와 동일하게 문자수 상한(truncate)을 적용 — 정확한 상한값은 구현 시점에 결정(파일 요약의 6000자 상한과 유사한 수준에서 시작, 실측 후 조정). 레포 전체를 한 번에 넣지 않는다는 아키텍처 불변식은 계층 구조 자체가 이미 지킴(레포 요약 입력은 원본이 아니라 모듈 요약들뿐). |

---

## 6. 구현 체크리스트 + 의존성 추가 예정

- [ ] `VoyageProperties`(`llm/`, `AnthropicProperties`와 동일 패턴) + `application.yml`에 `voyage.*` 플레이스홀더(`api-key`/`base-url`/`model`/`output-dimension`) + `application-local.yml.example`에 안내 주석 추가
- [ ] `llm/VoyageEmbeddingClient`(인터페이스) + `llm/VoyageEmbeddingRestClient`(구현, `RestClient` 기반)
- [ ] `llm/HierarchicalSummaryClient`(인터페이스) + `llm/HaikuHierarchicalSummaryClient`(구현)
- [ ] Flyway `V3__add_code_chunk_embedding_index.sql`(HNSW), `V4__add_hierarchical_summary_storage.sql`(`module_summary` + `repository` 컬럼)
- [ ] `domain/ModuleSummary`(신규) + `repository/ModuleSummaryRepository`(신규)
- [ ] `domain/Repository`에 레포 요약 필드 4개 추가
- [ ] `domain/CodeChunk`의 `columnDefinition`을 `EMBEDDING_DIM` 상수 기반으로 정리(§2.f)
- [ ] `embedding_dim` yml 값 ↔ `CodeChunk.EMBEDDING_DIM` 드리프트 방지 테스트 추가(§2.f)
- [ ] `CodeChunkRepository`에 native 유사도 검색 쿼리 메서드 추가(§2.c) + 정확성 테스트(가까운 청크 우선, 레포 간 미혼입)
- [ ] `service/EmbeddingIndexWriter`(임베딩 백필 DB-write 전담, `FileIndexWriter`와 대칭) + `IndexingService`에 백필 패스 연결
- [ ] `service/`에 계층 요약 패스(모듈 그룹핑, 증분 판단, 모듈/레포 요약 write) 연결
- [ ] `llm_call_log.purpose` 신규 값(`EMBEDDING`/`MODULE_SUMMARY`/`REPO_SUMMARY`) 기록 연결(§2.g)
- [ ] 샘플 레포 픽스처 기반 단위 테스트 — `VoyageEmbeddingClient`/`HierarchicalSummaryClient` mock/stub, 실네트워크·실토큰 0
- [ ] (선택, 승인 시) `VOYAGE_API_KEY` 조건부 실통합 테스트 1~2개
- [ ] `./gradlew test` 그린 확인

### 의존성 — 추가 예정 목록 (Hard Rule: 추가 전 사용자 승인 필요)

현재 설계상 **신규 Gradle 의존성은 없음**:
- Voyage 임베딩 클라이언트 = 이미 있는 `spring-boot-starter-web`의 `RestClient` 사용(§2.a) — Anthropic Haiku 호출과 동일 패턴.
- 계층 요약 클라이언트 = 기존 `AnthropicProperties`/`RestClient` 재사용(신규 아님).

→ 구현 중 이 방식으로 감당 안 되는 지점이 발견되면 별도로 승인 요청한다.

**시크릿 처리:** `VOYAGE_API_KEY`는 `ANTHROPIC_API_KEY`와 동일한 규율 — 코드/`application.yml`에 리터럴 없음, `${VOYAGE_API_KEY:}` 플레이스홀더만, 실키는 env var 또는 `application-local.yml`(gitignore)로.

---

## 7. 결정 — Resolved (사용자 승인 완료, 잠금)

아래 항목은 사용자 승인으로 **확정**되었으며 구현에 그대로 반영됨. 재론의 없음.

1. **Voyage 임베딩 API 호출을 프로젝트에 신규 도입** (Hard Rule 정면 대상, §2.a) — 승인됨. 모델 `voyage-code-3`, 요청에 `output_dimension=1024` 명시(기존 `vector(1024)` 컬럼과 일치, 기본값에 의존 안 함). `input_type=document`(청크는 검색 대상 문서이지 쿼리가 아님).
2. **신규 의존성 없음 + `VOYAGE_API_KEY` 시크릿 처리 방식** 확정 — 클라이언트는 기존 `spring-boot-starter-web`의 `RestClient`(W2 `HaikuSummaryClient`와 동일 패턴), `VOYAGE_API_KEY`는 `ANTHROPIC_API_KEY`와 동일 규율(코드/`application.yml` 리터럴 0, `${VOYAGE_API_KEY:}` 플레이스홀더만, 실키는 env var 또는 `application-local.yml`). connect/read 타임아웃은 `RestClientCustomizer` 방식 재사용(§2.a).
3. **벡터 인덱스 = HNSW + `vector_cosine_ops`**, 쿼리 연산자 `<=>`(코사인)로 일치(§2.b/§2.c) 확정 — ivfflat 대신 HNSW를 v0 기본으로 채택.
4. **모듈 경계 = 파일의 직속 디렉토리**(depth 설정 없음, §2.e) 확정.
5. **모듈/레포 요약 저장 스키마 = 신규 `module_summary` 테이블 + `repository` 컬럼 4개 직접 추가**(통합 `summary` 테이블 기각, §2.e) 확정.
6. **임베딩 차원 단일 출처화 방식 = `CodeChunk` 내부 리터럴 제거(상수 기반) + yml↔Java 드리프트 방지 테스트 추가**(완전한 물리적 단일화는 Java/YAML 경계상 불가능하다는 전제, §2.f) 확정.
7. **임베딩 채우기 = W2 파일 루프에 인라인하지 않고 별도 백필 패스**(embedding IS NULL 기준, 파일 단위 배치, §2.d) 확정 — 이 방식이 W2 시점에 이미 인덱싱된 레거시 데이터(임베딩 NULL 청크)도 다음 재인덱싱 때 자동으로 채운다는 부수 효과를 인지하고 승인됨.
8. **계층 요약의 증분 재사용 규칙**(변경된 모듈만, 레포 요약은 모듈 변경이 있을 때만, §2.e) 확정 — 이 규칙이 없으면 매 재인덱싱마다 계층 요약 비용이 재발한다는 점을 인지하고 승인됨.

§6 체크리스트대로 구현에 들어간다. 이 문서의 §8(구현 로그, as-built)은 Agent B 리뷰 통과 후 추가된다.

---

## 8. 구현 로그 (as-built)

> 리뷰: `docs/reviews/week3-embeddings-rag.md` (PASS, critical 0 / moderate 2 / minor 4). qa-tester 감사: 85/85 그린. 본 절은 그 결과를 전제로 "무엇이 만들어졌고 설계와 왜 갈렸는지"만 기록한다 — 설계 근거(§1~§7)는 반복하지 않는다.

### 8.1 무엇이 만들어졌나 (as-built)

§6 체크리스트 전 항목 완료. 패키지별:

- **`llm/`** — `VoyageEmbeddingClient`(인터페이스) + `VoyageEmbeddingRestClient`(구현, `RestClient`, index 기반 응답 재정렬 포함) + `VoyageProperties` + `VoyageRestClientCustomizer`(§2.a 패턴 그대로) + `EmbeddingBatchResult`(record). `HierarchicalSummaryClient`(인터페이스) + `HaikuHierarchicalSummaryClient`(구현, `HaikuSummaryClient`와 대칭 HTTP 배관, 모듈/레포 시스템 프롬프트만 분리).
- **`domain/`** — `ModuleSummary`(신규, `repository` FK + `modulePath` + `summaryText` + `tokenCount` + `model` + `createdAt`). `Repository`에 `repoSummaryText`/`repoSummaryTokenCount`/`repoSummaryModel`/`repoSummaryGeneratedAt` 4개 필드 추가. `CodeChunk.columnDefinition`을 `"vector(" + EMBEDDING_DIM + ")"`로 정리해 클래스 내부 리터럴 중복 제거(§2.f).
- **`repository/`** — `ModuleSummaryRepository`(신규, `findByRepositoryId`/`findByRepositoryIdAndModulePath`). `CodeChunkRepository`에 `findBySourceFileRepositoryIdAndEmbeddingIsNull`(JOIN FETCH sourceFile, 백필 대상 조회) + `findNearestByRepository`(코사인 유사도 top-k) 추가.
- **`service/`** — `EmbeddingIndexWriter`(임베딩 백필 DB-write 전담, `FileIndexWriter`와 대칭), `HierarchicalSummaryIndexWriter`(모듈/레포 요약 upsert + 고아 모듈 삭제 + `clearRepositorySummary`). `IndexingService`에 임베딩 백필 패스 + 계층 요약 패스 연결, `FileIndexWriter.deleteStaleFiles`가 삭제된 경로 목록을 반환하도록 확장(계층 요약 패스가 `changedModules`에 반영하기 위함).
- **마이그레이션** — `V3__add_code_chunk_embedding_index.sql`(HNSW, `vector_cosine_ops`), `V4__add_hierarchical_summary_storage.sql`(`module_summary` 테이블 + `repository` 컬럼 4개).
- **설정** — `voyage.*`(`api-key`/`base-url`/`model`/`output-dimension`/connect·read timeout) `application.yml`/`application-local.yml.example`에 추가.

§6 체크리스트 전 항목 체크 완료(선택 항목이었던 `VOYAGE_API_KEY` 조건부 실통합 테스트는 미추가 — §8.4 참고).

### 8.2 설계 대비 실제 (편차/보강 + 이유)

- **유사도 검색 쿼리: native SQL → JPQL + `hibernate-vector`의 `cosine_distance()` HQL 함수.** 설계 §2.c는 `@Query(nativeQuery = true)` + `CAST(:queryEmbedding AS vector)`를 명시했으나, 구현 시점에 native query의 `float[]` 파라미터 바인딩 경로가 안전하지 않다고 판단해(타입 매핑이 JPQL 경로만큼 검증되지 않음) JPQL `cosine_distance(c.embedding, :queryEmbedding)`으로 전환했다. 리뷰가 `hibernate-vector-6.5.3.Final-sources.jar`를 직접 풀어 확인한 결과 이 함수는 `?1<=>?2` 패턴으로 컴파일되어 코사인 연산자와 정확히 일치하고, HNSW 인덱스(`vector_cosine_ops`)와 opclass가 맞아 인덱스 적격임을 소스 레벨로 검증했다(리뷰 §1.7). 동작은 설계와 동일, 바인딩 경로만 더 안전한 쪽으로 바꿨다.
- **임베딩 채우기 = `embedding IS NULL` 기준 별도 백필 패스**(설계 §2.d 그대로) — LLM 호출은 항상 트랜잭션 밖, `EmbeddingIndexWriter`의 짧은 `@Transactional` 블록만 DB 쓰기(R9). 이 방식의 부수 효과로 W2 시점 레거시 청크(임베딩 NULL)도 다음 재인덱싱에서 자동 치유된다 — 설계 §7-7에서 사전 인지·승인된 그대로.
- **`changedModules` 집합에 삭제된 파일의 모듈도 포함** — 설계 §2.e/§4-(ii)-7은 "재처리된 파일의 모듈"만 명시했고 삭제 케이스를 §4-(ii)-7(고아 모듈 삭제)에서만 다뤘는데, 구현 단계에서 "삭제-only 재인덱싱"이 `changedModules`를 여전히 비워둬 "무변경"으로 오분류될 수 있음을 발견해 `FileIndexWriter.deleteStaleFiles`가 삭제된 경로를 반환하도록 확장하고 그 모듈도 `changedModules`에 합류시켰다. 결과: 파일을 지우기만 한 재인덱싱도 모듈/레포 요약이 올바르게 재생성된다. 완전 무변경 재인덱싱(추가/수정/삭제 전부 없음)은 여전히 호출 0회.
- **계층 요약 = `SummarizationClient` 재사용 대신 별도 `HierarchicalSummaryClient` 인터페이스** — 설계 §2.e의 "rule of three"(호출 지점 3곳 미만이면 저수준 클라이언트 공유 추출 보류) 그대로 구현. 입력은 항상 자식 요약뿐(파일 요약 → 모듈 입력, 모듈 요약 → 레포 입력), 원본 파일을 읽는 코드 경로 자체가 없음 — 리뷰가 코드 구조로 직접 확인(리뷰 §1.6).
- **저장: `module_summary` 신규 테이블 + `repository` 컬럼 4개**(설계 §2.e 그대로, 통합 `summary` 테이블은 오버엔지니어링으로 기각) — 변경 없음.
- **Stale-repo-summary 수정(qa-tester 발견 반영)**: 레포의 모든 파일이 삭제되어 모듈 집합이 비게 되는 경우, 기존 로직은 `changedModules`가 비어있지 않으면(삭제로 인한 모듈 변경 포함) 레포 요약을 재생성하려 했으나 모듈이 하나도 없어 요약할 입력 자체가 없는 엣지케이스가 있었다. `HierarchicalSummaryIndexWriter.clearRepositorySummary(repository)`를 추가해, 모듈 집합이 빈 상태가 되면 오래된 `repo_summary_text`가 존재하지 않는 코드를 계속 설명하는 상태로 남는 대신 4개 컬럼을 명시적으로 null 처리하도록 `IndexingService`에서 분기했다(`IndexingService.java:301-305`).

### 8.3 검증

`./gradlew test` = **85/85 그린**(구현 완료 시점 baseline 73개 + qa-tester 추가 12개, qa 갭 테스트 1개는 in-place 갱신). 임베딩/계층요약 LLM 호출은 전부 mock(`VoyageEmbeddingClient`/`HierarchicalSummaryClient` 목 또는 `MockRestServiceServer`) — 실네트워크·실토큰 소비 0. 유사도/HNSW 관련 테스트만 Testcontainers 실 Postgres+pgvector로 실행.

핵심 테스트가 증명하는 것:
- **백필 증분성** — `secondUnchangedRunSkipsAllLlmCalls`류: 완전 무변경 재인덱싱은 임베딩/요약 호출 0회. 레거시 NULL 임베딩 청크는 콘텐츠 불변이어도 다음 재인덱싱에서 채워짐.
- **`changedModules` 정확성** — `deletingTheLastFileInAModuleDeletesItsOrphanedModuleSummary`, `changingOnlyOneModuleRegeneratesOnlyThatModulesSummaryNotSiblingModules`(형제 모듈 미터치를 `verify(times(1))`로 증명), `repeatedUnchangedReindexesNeverRepeatModuleOrRepoSummaryCalls`(3회 연속 무변경 재인덱싱에서 모듈/레포 호출이 최초 1회뿐).
- **코사인 유사도** — `CodeChunkRepositoryTest`: 가장 가까운 청크가 실제로 먼저 나오는지(순서), topK 개수 제한, 다른 레포 청크·NULL 임베딩 청크가 절대 섞이지 않는지(레포 격리).
- **차원 가드** — `embeddingDimensionMismatchFailsOnlyThatFileNotTheWholeRepository`: 응답 벡터 차원이 틀리면 그 파일만 실패 처리, 레포 전체 FAILED 아님.
- **원본 미투입 불변식** — `HaikuHierarchicalSummaryClientTest`: `summarizeModule`/`summarizeRepository`의 유일한 입력이 자식 요약 텍스트뿐임을 직접 검증(파일 원본을 참조하는 경로 자체가 없음).

### 8.4 리뷰 결과

리뷰 **PASS**(critical 0). moderate 2건 — `RestClientCustomizer` 무차별 적용 충돌(값이 우연히 동일해 지금은 무해, backlog 이관), `EmbeddingIndexWriter`의 청크별 개별 `save()`가 detached merge라 파일당 2N 쿼리(N+1 성격, 백필 1회성이라 지금은 무해, backlog 이관). minor 4건은 전부 지금 조치 불필요 판정, `docs/backlog.md`에 기록. 상세: `docs/reviews/week3-embeddings-rag.md`.

### 8.5 알려진 후속 (비차단, `docs/backlog.md` 기록됨)

- **[W4 전 필수]** `RestClientCustomizer`가 컨텍스트의 모든 `RestClient.Builder`에 무차별 적용됨(Anthropic/Voyage 커스터마이저가 서로의 `requestFactory`를 덮어씀) — 지금은 두 타임아웃 기본값이 우연히 동일해 무해. 두 프로퍼티 중 하나라도 실제로 튜닝되거나 W4에서 3번째 벤더(Sonnet 등)가 추가되기 전에 소비자별 스코프 분리로 해결 필수.
- **[실레포 규모 시]** `EmbeddingIndexWriter.writeEmbeddings`의 청크별 개별 `save()`가 detached 엔티티 merge라 파일당 청크 수만큼 SELECT+UPDATE(2N 쿼리) 발생. `embedding IS NULL`일 때만(사실상 청크당 평생 1회) 도는 경로라 지금 규모에선 무해 — 대규모 레포 실사용 검증 시 벌크 업데이트/`getReference`로 전환 검토.
- **[minor, 커버리지 갭]** Voyage 응답 개수 자체가 요청과 다른 경우(차원 불일치 아님) 전용 단위 테스트 부재.
- **[minor]** 계층 요약 tail-truncate(6000자)가 마지막 자식 요약을 문장 중간에서 자를 수 있음 — 실측 후 "완전한 요약만 포함" 방식 재검토.
- **[minor, 기존 패턴 반복]** `ModuleSummary.modulePath` `@Column` length 미지정(W1/W2 `SourceFile.path`와 동일 패턴), `ModuleSummary.tokenCount` 명명 모호성(기존 `FileSummary.tokenCount` backlog 항목과 동일 이슈로 통합).

### 8.6 환경/실행 각주

실제 end-to-end 검증은 `VOYAGE_API_KEY` + `ANTHROPIC_API_KEY` 두 환경변수와 `IndexingService`를 직접 구동(테스트 또는 수동 드라이버)해야 한다 — REST 트리거 엔드포인트는 아직 없음(W4 스코프).
