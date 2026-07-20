-- Vector similarity index (deferred from Week 1, design week3-embeddings-rag.md §2.b).
-- HNSW needs no training data (unlike ivfflat), so it is safe to create even on an
-- empty/small table. The opclass here (vector_cosine_ops) MUST match the distance
-- operator used by queries (<=>, i.e. cosine) — see CodeChunkRepository's
-- findNearestByRepository, which uses hibernate-vector's cosine_distance(...) HQL
-- function (compiles to <=>). Mismatched opclass/operator falls back to a sequential
-- scan silently, so this pairing is called out explicitly for reviewers.
CREATE INDEX idx_code_chunk_embedding_hnsw ON code_chunk USING hnsw (embedding vector_cosine_ops);
