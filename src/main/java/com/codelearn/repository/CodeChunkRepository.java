package com.codelearn.repository;

import com.codelearn.domain.CodeChunk;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CodeChunkRepository extends JpaRepository<CodeChunk, Long> {
    /** Removes chunks of a file being re-chunked (content changed since last index). */
    void deleteBySourceFileId(Long sourceFileId);

    /**
     * Chunks still awaiting an embedding, for the Week 3 backfill pass (design §2.d/§4-i).
     * {@code JOIN FETCH} loads {@code sourceFile} eagerly in this one query so the caller
     * can group results by file (and read the file's path for logging) without a further
     * per-chunk query once this repository-method-scoped transaction has closed.
     */
    @Query("""
            SELECT c FROM CodeChunk c JOIN FETCH c.sourceFile sf
            WHERE sf.repository.id = :repositoryId AND c.embedding IS NULL
            """)
    List<CodeChunk> findBySourceFileRepositoryIdAndEmbeddingIsNull(@Param("repositoryId") Long repositoryId);

    /**
     * Nearest chunks to {@code queryEmbedding} within one repository, ordered by cosine
     * distance (design §2.c). Uses hibernate-vector's {@code cosine_distance(a, b)} HQL
     * function — contributed by {@code PGVectorFunctionContributor}, it compiles to the
     * same {@code <=>} operator the {@code idx_code_chunk_embedding_hnsw} index (opclass
     * {@code vector_cosine_ops}) is built for, so this query is index-eligible. Using the
     * HQL function (rather than a native query with a manually-cast parameter) lets
     * Hibernate resolve the {@code :queryEmbedding} parameter's SQL type from
     * {@code c.embedding}'s own mapping, which is the safe/documented way to bind a raw
     * {@code float[]} to a {@code vector} column parameter.
     *
     * <p>{@code JOIN FETCH c.sourceFile} (added in Week 4b for {@code GenerationService},
     * which needs each result's {@code sourceFile.path} to compute the RAG-relevant
     * module set) eagerly loads the association in this same query — same N+1-avoidance
     * rationale as {@link #findBySourceFileRepositoryIdAndEmbeddingIsNull}. Safe with
     * {@code LIMIT} because {@code sourceFile} is a single-valued (@ManyToOne)
     * association, not a collection — no row-duplication/pagination hazard.
     */
    @Query("""
            SELECT c FROM CodeChunk c JOIN FETCH c.sourceFile sf
            WHERE sf.repository.id = :repositoryId AND c.embedding IS NOT NULL
            ORDER BY cosine_distance(c.embedding, :queryEmbedding)
            LIMIT :topK
            """)
    List<CodeChunk> findNearestByRepository(@Param("repositoryId") Long repositoryId,
                                             @Param("queryEmbedding") float[] queryEmbedding,
                                             @Param("topK") int topK);

    /**
     * Week 6 progress endpoint (design doc week6-indexing-status.md §②B) —
     * {@code chunksTotal}: every chunk of every file in the repository, regardless of
     * embedding state. Joins through {@code sourceFile.repository.id}, covered by
     * {@code idx_code_chunk_source_file} + {@code idx_source_file_repository}.
     */
    @Query("SELECT COUNT(c) FROM CodeChunk c WHERE c.sourceFile.repository.id = :repositoryId")
    long countByRepositoryId(@Param("repositoryId") Long repositoryId);

    /** Same scope as {@link #countByRepositoryId}, restricted to chunks with an embedding. */
    @Query("SELECT COUNT(c) FROM CodeChunk c WHERE c.sourceFile.repository.id = :repositoryId "
            + "AND c.embedding IS NOT NULL")
    long countEmbeddedByRepositoryId(@Param("repositoryId") Long repositoryId);

    /**
     * Cheap existence check (design doc cost-report-failed-bucket.md §②A) — used by
     * {@code GenerationService} BEFORE spending a Voyage query-embedding call to find out
     * whether this repository has any RAG content at all. Mirrors
     * {@link #findNearestByRepository}'s own {@code WHERE} clause ({@code embedding IS NOT
     * NULL}) so a {@code true} here guarantees that query can find at least one candidate
     * (barring a concurrent re-index deleting chunks in between — see the caller's own
     * comment on why the post-query empty-list check is kept as a defensive backstop
     * despite this). Returns a boolean directly since callers only need existence, not a
     * count — but this is a plain readability choice, not a performance one: HQL
     * {@code COUNT(c) > 0} still counts every matching row under the hood, it is not a true
     * SQL {@code EXISTS} short-circuit. A real short-circuiting rewrite (or reusing
     * {@link #countEmbeddedByRepositoryId}) is tracked as follow-up cleanup, see
     * docs/backlog.md.
     */
    @Query("SELECT COUNT(c) > 0 FROM CodeChunk c WHERE c.sourceFile.repository.id = :repositoryId "
            + "AND c.embedding IS NOT NULL")
    boolean existsEmbeddedByRepositoryId(@Param("repositoryId") Long repositoryId);

    /**
     * Content *lengths* only, not the content itself (design doc
     * generation-cost-estimate.md §②) -- the pre-generation cost ceiling only needs how
     * many characters the top-K largest chunks would contribute to the prompt, never the
     * text, so this deliberately avoids pulling large text blobs into the application just
     * to call {@code .length()} on them. Same {@code LIMIT :param} JPQL pattern as
     * {@link #findNearestByRepository}, and the same {@code embedding IS NOT NULL} filter
     * (only embedded chunks are ever RAG-eligible, so only they can appear in a real
     * generation prompt).
     */
    @Query("""
            SELECT LENGTH(c.content) FROM CodeChunk c
            WHERE c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL
            ORDER BY LENGTH(c.content) DESC
            LIMIT :limit
            """)
    List<Integer> findLargestEmbeddedContentLengths(@Param("repositoryId") Long repositoryId,
                                                      @Param("limit") int limit);
}
