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
