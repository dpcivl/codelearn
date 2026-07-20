# Backlog — 아이디어 보관소

즉시 구현하지 않고 검토 후 여기 모아둔다. (WORKFLOW §2, CLAUDE.md §6)

## Phase 1

- **자체 호스팅 코드 특화 임베딩 모델** (예: `jina-embeddings-v2-base-code` / `nomic-embed-code`)
  — 호출당 비용 0 + 코드가 제3자로 전송되지 않음. Voyage API의 대안.
  v0 배포 후 재검토.

## Week 1 리뷰에서 나온 후속(비차단) — `docs/reviews/week1-skeleton-db.md`

- **[W2 시작 전] 엔티티 타임스탬프 자동화** — `Repository`/`SourceFile`의 `created_at/updated_at`이 `insertable=false, updatable=false`인데 `@CreationTimestamp`/`@UpdateTimestamp`나 DB 트리거가 없음 → save 직후 in-memory null, UPDATE 시 `updated_at` 갱신 안 됨. **W2 인덱싱이 `repository.status`를 갱신하기 전에** 처리(엔티티 어노테이션 또는 DB 트리거 중 택1). *(리뷰 보통 #1)*
- **[W3] 임베딩 차원 단일 출처화** — `vector(1024)`가 yml placeholder·마이그레이션·`CodeChunk` 리터럴 3곳에 중복. `ddl-auto: validate`가 드리프트를 잡지만, W3에서 차원 바꿀 때 한 곳만 고치도록 정리. *(리뷰 보통 #2)*
- **[W4 첫 쓰기 전] `learning_material.source_chunk_ids`(`bigint[]`) 왕복 스모크 테스트** — 현재 커버리지 0(반면 `code_chunk.embedding`은 왕복 검증됨). W4가 이 테이블에 쓰기 시작하기 전에 테스트 추가. *(리뷰 보통 #3)*
