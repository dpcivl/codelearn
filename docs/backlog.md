# Backlog — 아이디어 보관소

즉시 구현하지 않고 검토 후 여기 모아둔다. (WORKFLOW §2, CLAUDE.md §6)

## Phase 1

- **자체 호스팅 코드 특화 임베딩 모델** (예: `jina-embeddings-v2-base-code` / `nomic-embed-code`)
  — 호출당 비용 0 + 코드가 제3자로 전송되지 않음. Voyage API의 대안.
  v0 배포 후 재검토.

## Week 1 리뷰에서 나온 후속(비차단) — `docs/reviews/week1-skeleton-db.md`

- ~~**[W2 시작 전] 엔티티 타임스탬프 자동화**~~ — **W2에서 해소.** `Repository`/`SourceFile`에 `@CreationTimestamp`/`@UpdateTimestamp` 적용, `insertable=false, updatable=false` 제거(`docs/design/week2-indexing.md` §2.f). *(리뷰 보통 #1)*
- **[W3] 임베딩 차원 단일 출처화** — `vector(1024)`가 yml placeholder·마이그레이션·`CodeChunk` 리터럴 3곳에 중복. `ddl-auto: validate`가 드리프트를 잡지만, W3에서 차원 바꿀 때 한 곳만 고치도록 정리. *(리뷰 보통 #2)*
- **[W4 첫 쓰기 전] `learning_material.source_chunk_ids`(`bigint[]`) 왕복 스모크 테스트** — 현재 커버리지 0(반면 `code_chunk.embedding`은 왕복 검증됨). W4가 이 테이블에 쓰기 시작하기 전에 테스트 추가. *(리뷰 보통 #3)*

## Week 2에서 나온 후속(비차단)

- ~~**[실사용 전] Haiku 모델 id 재확인**~~ — **해소.** 기본값을 최신 **Haiku 4.5(`claude-haiku-4-5-20251001`)**로 갱신(application.yml + `AnthropicProperties`). 실제 키로 첫 호출 시 응답으로 최종 확인만 하면 됨.
- **[W3+] `IndexingService`를 트리거하는 경로가 아직 없음** — REST 컨트롤러/`@Async`는 W4 스코프. 지금은 테스트 또는 수동 드라이버 코드로만 호출 가능(설계 문서 §7.4 참고, 리뷰 후 추가 예정).
- **[W4 REST 트리거 이전 필수] `GitCloneSource` 하드닝** — `repositoryUrl` 검증(선행 `-`로 시작하는 값=인자 주입 거부, `git clone` 인자에 `--` 구분자 추가), 스킴 화이트리스트(외부 사용 시 `file://` 차단 — 단, 현재 hermetic 테스트가 `file://`에 의존하므로 W4 설계 시점에 테스트 전략도 함께 재검토 필요), 클론 프로세스 타임아웃 + `GIT_TERMINAL_PROMPT=0` 추가. (리뷰 보통 #1·#2, `docs/reviews/week2-indexing.md`)
- **[정리] `RepositorySource.cleanup()` 계약 문서화** — `IndexingService`가 `source.resolveLocalDirectory()`에서 예외가 나면 `cleanup()`을 호출하지 않음(그 이전엔 각 구현체가 "자기 실패는 자기가 정리"하는 계약을 암묵적으로 지킴 — `GitCloneSource`는 실제로 그렇게 함). 이 "자기 실패는 자기가 정리" 계약을 `RepositorySource` 인터페이스 Javadoc에 명시하거나, `resolveLocalDirectory()` 호출 자체를 try/finally로 감싸는 방향을 향후 정리. (qa-tester 발견 #1)
- **[정리] `FileSummary.tokenCount` 의미 모호** — 현재 출력(output) 토큰수만 저장하는데 필드명이 이를 명확히 드러내지 않음. 향후 리네이밍 또는 Javadoc 보강. (qa-tester 발견 #2)
- **[미약]** `Chunker`가 목표 크기를 크게 초과하는 단일 심볼(초대형 함수/클래스)을 더 쪼개지 않음(파일 크기 상한 1MB가 최종 방어선). truncate가 UTF-16 char 인덱스 기준이라 이론상 서로게이트 페어 경계에서 잘릴 수 있음. `LlmCallLog` 클래스 Javadoc이 "W4에서 연결"이라 되어 있으나 실제로는 W2부터 씀(문서 드리프트). `GitCloneSource.identifierFor`가 슬래시/콜론 없는 URL을 받으면 `owner/repo` 대신 원본 문자열을 그대로 반환(엣지케이스). (리뷰 미약 발견 전체, `docs/reviews/week2-indexing.md`)
- **[W4 비용]** 공백 요약을 파일 단위 실패로 던질 때, 이미 성공해 토큰을 소비한 그 Haiku 호출이 `llm_call_log`에 기록되지 않음(insert가 `writeFileResult` 안에 있어 도달 못 함). 희귀 엣지지만 W4 비용 추적 시 이 사각 인지. (재검토 미약)
- **[미약]** `AnthropicRestClientCustomizerTest`가 `requestFactory` 호출만 검증하고 실제 타임아웃 값 반영은 미검증. 또 커스터마이저가 컨텍스트의 모든 `RestClient.Builder`에 적용됨(현재 소비자 1개라 무해, 2번째 비-Anthropic 소비자 생기면 스코프 축소 필요). (재검토 미약)

## Week 3에서 나온 후속(비차단)

- **[W4 전 필수] `RestClientCustomizer` 무차별 적용 문제가 실제로 발생** — W3가 `VoyageRestClientCustomizer`를 추가하면서 W2 backlog 항목("2번째 비-Anthropic 소비자 생기면 스코프 축소 필요")이 현실화됨. 지금은 `AnthropicProperties`/`VoyageProperties`의 connect/read 타임아웃 기본값이 우연히 동일(5s/30s)해서 무해하지만, 둘 중 하나만 바뀌면 앱의 모든 `RestClient`(Haiku 파일 요약/Haiku 계층 요약/Voyage 임베딩 전부)가 어느 커스터마이저가 마지막에 적용됐는지에 따라 같은 값을 공유하게 됨. Fix: 소비자별로 스코프된(qualified) `RestClient.Builder` 빈으로 분리. **하드 조건: 두 프로퍼티의 타임아웃 값이 실제로 갈라지는 순간, 또는 W4에서 3번째 벤더(예: 학습자료 생성용 Sonnet 호출)가 추가되기 전에는 반드시 해결할 것** — 그 전까지는 값이 동일해 관찰 가능한 버그가 아니므로 서둘러 고치지 않음(`VoyageRestClientCustomizer` Javadoc 참고, 리뷰 보통 #1, `docs/reviews/week3-embeddings-rag.md` §1.4).
- **[실레포 규모 시]** `EmbeddingIndexWriter.writeEmbeddings`의 청크별 개별 `save()`가 detached 엔티티 merge라 파일당 청크 수만큼 SELECT+UPDATE(2N 쿼리)를 발생시킴(N+1 성격). `embedding IS NULL`인 청크에만(사실상 청크당 평생 1회) 도는 경로라 R9(트랜잭션 밖 네트워크 호출)는 그대로 지켜지고, 지금 규모에선 무해. 대안: `entityManager.getReference(...)`로 프록시만 얻어 더티체킹에 맡기거나, `@Modifying @Query`로 벌크 업데이트. 대규모 레포(파일당 청크 수십~파일 수천 개)로 실사용 검증 시점에 실측 후 판단. (리뷰 보통 #2, `docs/reviews/week3-embeddings-rag.md` §1.10)
- **[미약, 4건 요약]** (1) Voyage `embed()` 응답 개수 자체가 요청과 다른 경우(차원 불일치가 아니라 리스트 길이 자체) 전용 단위 테스트 부재 — 방어 코드는 존재·정확함, 커버리지 갭만. (2) `HaikuHierarchicalSummaryClient.buildChildSummariesBlock`의 6000자 tail-truncate가 마지막 자식 요약을 문장 중간에서 자를 수 있음(아래 "완전한 요약만 포함" 항목과 동일 이슈). (3) `ModuleSummary.modulePath`의 `@Column`에 `length` 미지정(Hibernate 메타데이터 기본 255 vs 실제 DB `VARCHAR(1024)`) — W1/W2의 `SourceFile.path`에서 이미 존재하던 기존 패턴 반복, 신규 이슈 아님. (4) `ModuleSummary.tokenCount`가 사실 output 토큰만 가리키는 명명 모호성 — 위 "[정리] `FileSummary.tokenCount` 의미 모호" 항목(Week 2 절)이 이 신규 필드에도 동일하게 적용됨, 별도 항목 불필요. 상세는 `docs/reviews/week3-embeddings-rag.md` §3 미약 참조.
- **[정리]** 계층 요약 모듈/레포 요약 입력 문자수 상한(`HaikuHierarchicalSummaryClient.HIERARCHICAL_INPUT_CHAR_LIMIT`, 현재 6000자, 파일 요약과 동일값으로 시작)은 실측 없이 정한 값 — 실제 레포로 검증 후 조정 필요(design R11).
- **[정리]** 파일이 매우 많은 모듈/모듈이 매우 많은 레포에서 `HaikuHierarchicalSummaryClient`가 자식 요약을 개별 truncate 없이 이어붙인 뒤 전체를 한 번에 자르므로, 마지막 자식 요약이 중간에서 잘릴 수 있음(단순 tail-truncate). 실측 후 "완전한 요약만 포함" 방식으로 개선 검토.
