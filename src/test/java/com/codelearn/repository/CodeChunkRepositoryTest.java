package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Design doc week3-embeddings-rag.md §2.b/§2.c: the HNSW index (opclass
 * vector_cosine_ops, migration V3) and {@link CodeChunkRepository#findNearestByRepository}
 * (which orders by hibernate-vector's cosine_distance(...), compiling to the same
 * {@code <=>} operator) must actually round-trip through real Postgres — this can only be
 * proven against Testcontainers, not by mocking anything.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class CodeChunkRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Test
    void nearestByRepositoryReturnsChunksOrderedByAscendingCosineDistance() {
        Repository repository = newRepository("cosine-order-test");
        SourceFile sourceFile = newSourceFile(repository, "Ordering.java");

        // query points along e0. Constructed so ascending angle from the query (hence
        // ascending cosine distance) is: near < mid < far < opposite.
        float[] query = axisVector(0, 1f);
        CodeChunk near = saveChunk(sourceFile, "near", axisVector(0, 1f, 1, 0.1f));
        CodeChunk mid = saveChunk(sourceFile, "mid", axisVector(0, 1f, 1, 1f));
        CodeChunk far = saveChunk(sourceFile, "far", axisVector(1, 1f));
        CodeChunk opposite = saveChunk(sourceFile, "opposite", axisVector(0, -1f));

        var results = codeChunkRepository.findNearestByRepository(repository.getId(), query, 10);

        assertThat(results).extracting(CodeChunk::getId)
                .containsExactly(near.getId(), mid.getId(), far.getId(), opposite.getId());
    }

    @Test
    void nearestByRepositoryHonoursTheTopKLimit() {
        Repository repository = newRepository("topk-test");
        SourceFile sourceFile = newSourceFile(repository, "Limit.java");
        float[] query = axisVector(0, 1f);
        CodeChunk near = saveChunk(sourceFile, "near", axisVector(0, 1f, 1, 0.1f));
        saveChunk(sourceFile, "mid", axisVector(0, 1f, 1, 1f));
        saveChunk(sourceFile, "far", axisVector(1, 1f));

        var results = codeChunkRepository.findNearestByRepository(repository.getId(), query, 1);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getId()).isEqualTo(near.getId());
    }

    @Test
    void nearestByRepositoryExcludesNullEmbeddingChunksAndOtherRepositories() {
        Repository repositoryA = newRepository("isolation-a");
        Repository repositoryB = newRepository("isolation-b");
        SourceFile fileA = newSourceFile(repositoryA, "A.java");
        SourceFile fileB = newSourceFile(repositoryB, "B.java");
        float[] query = axisVector(0, 1f);

        CodeChunk withEmbedding = saveChunk(fileA, "has-embedding", axisVector(0, 1f));
        CodeChunk nullEmbedding = new CodeChunk(fileA, "no-embedding-yet", null, 1, 1);
        codeChunkRepository.save(nullEmbedding);
        // Same vector as the query (would be the closest possible match), but it belongs
        // to a different repository -- the pre-filter WHERE clause must exclude it (design
        // §2.c: this is a documented/accepted ANN pre-filter limitation for OTHER cases,
        // but an exact repository_id match is not approximate and must be exact).
        saveChunk(fileB, "other-repo", axisVector(0, 1f));

        var results = codeChunkRepository.findNearestByRepository(repositoryA.getId(), query, 10);

        assertThat(results).extracting(CodeChunk::getId).containsExactly(withEmbedding.getId());
    }

    // --- Gap-closing tests added by qa-tester (Week 3 audit) ---

    @Test
    void nearestByRepositoryHandlesTopKGreaterThanAvailableRows() {
        // Adversarial edge case never exercised: every existing test either uses topK
        // large enough to just cover the fixture (coincidentally) or topK=1. Prove
        // explicitly that asking for more rows than exist does not error and simply
        // returns everything available.
        Repository repository = newRepository("topk-overflow-test");
        SourceFile sourceFile = newSourceFile(repository, "Overflow.java");
        float[] query = axisVector(0, 1f);
        saveChunk(sourceFile, "only-one", axisVector(0, 1f));

        var results = codeChunkRepository.findNearestByRepository(repository.getId(), query, 1000);

        assertThat(results).hasSize(1);
    }

    @Test
    void nearestByRepositoryQueryEqualToAStoredVectorRanksItFirstWithZeroDistance() {
        // The "query vector equal to a stored one (distance 0)" case from the task list:
        // cosine_distance(v, v) must be exactly 0 and that chunk must sort first, ahead
        // of every non-identical vector.
        Repository repository = newRepository("exact-match-test");
        SourceFile sourceFile = newSourceFile(repository, "Exact.java");
        float[] query = axisVector(0, 1f, 1, 0.5f);
        CodeChunk exactMatch = saveChunk(sourceFile, "exact", axisVector(0, 1f, 1, 0.5f));
        saveChunk(sourceFile, "somewhat-close", axisVector(0, 1f, 1, 0.9f));
        saveChunk(sourceFile, "far", axisVector(1, 1f));

        var results = codeChunkRepository.findNearestByRepository(repository.getId(), query, 10);

        assertThat(results).isNotEmpty();
        assertThat(results.get(0).getId()).isEqualTo(exactMatch.getId());
    }

    @Test
    void nearestByRepositoryWithTiedIdenticalVectorsReturnsAllOfThemWithoutError() {
        // Multiple chunks sharing the exact same embedding (a plausible real case: two
        // near-duplicate code chunks) must not confuse ORDER BY ... LIMIT -- all tied
        // rows should still come back, just in some order, with no error/duplication/loss.
        Repository repository = newRepository("tie-test");
        SourceFile sourceFile = newSourceFile(repository, "Tied.java");
        float[] query = axisVector(0, 1f);
        CodeChunk tiedA = saveChunk(sourceFile, "tied-a", axisVector(0, 1f));
        CodeChunk tiedB = saveChunk(sourceFile, "tied-b", axisVector(0, 1f));
        CodeChunk tiedC = saveChunk(sourceFile, "tied-c", axisVector(0, 1f));

        var results = codeChunkRepository.findNearestByRepository(repository.getId(), query, 10);

        assertThat(results).extracting(CodeChunk::getId)
                .containsExactlyInAnyOrder(tiedA.getId(), tiedB.getId(), tiedC.getId());
    }

    // --- Week 6 progress endpoint: countByRepositoryId / countEmbeddedByRepositoryId
    // (design doc week6-indexing-status.md §⑥.3) ---

    @Test
    void countByRepositoryIdCountsAllChunksRegardlessOfEmbeddingState() {
        Repository repository = newRepository("count-total");
        SourceFile sourceFile = newSourceFile(repository, "Counted.java");
        saveChunk(sourceFile, "embedded", axisVector(0, 1f));
        CodeChunk pending = new CodeChunk(sourceFile, "no-embedding-yet", "pending", 1, 1);
        codeChunkRepository.save(pending);

        long total = codeChunkRepository.countByRepositoryId(repository.getId());

        assertThat(total).isEqualTo(2);
    }

    @Test
    void countEmbeddedByRepositoryIdCountsOnlyChunksWithAnEmbedding() {
        Repository repository = newRepository("count-embedded");
        SourceFile sourceFile = newSourceFile(repository, "Embedded.java");
        saveChunk(sourceFile, "embedded", axisVector(0, 1f));
        CodeChunk pending = new CodeChunk(sourceFile, "no-embedding-yet", "pending", 1, 1);
        codeChunkRepository.save(pending);

        long embedded = codeChunkRepository.countEmbeddedByRepositoryId(repository.getId());

        assertThat(embedded).isEqualTo(1);
    }

    @Test
    void countMethodsExcludeOtherRepositoriesAndReturnZeroWhenEmpty() {
        Repository repositoryA = newRepository("count-isolation-a");
        Repository repositoryB = newRepository("count-isolation-b");
        SourceFile fileB = newSourceFile(repositoryB, "Other.java");
        saveChunk(fileB, "belongs-to-b", axisVector(0, 1f));

        assertThat(codeChunkRepository.countByRepositoryId(repositoryA.getId())).isZero();
        assertThat(codeChunkRepository.countEmbeddedByRepositoryId(repositoryA.getId())).isZero();
        assertThat(codeChunkRepository.countByRepositoryId(repositoryB.getId())).isEqualTo(1);
    }

    // --- Cost-report-failed-bucket slice: existsEmbeddedByRepositoryId (design doc
    // cost-report-failed-bucket.md §②A) ---

    @Test
    void existsEmbeddedByRepositoryIdIsTrueWhenAtLeastOneChunkHasAnEmbedding() {
        Repository repository = newRepository("exists-true");
        SourceFile sourceFile = newSourceFile(repository, "Has.java");
        saveChunk(sourceFile, "embedded", axisVector(0, 1f));

        assertThat(codeChunkRepository.existsEmbeddedByRepositoryId(repository.getId())).isTrue();
    }

    @Test
    void existsEmbeddedByRepositoryIdIsFalseWhenChunksExistButNoneAreEmbeddedYet() {
        // The exact case the prevention check exists to catch: chunking ran (rows exist)
        // but the embedding backfill pass has not -- must be false, not confused with
        // countByRepositoryId's "any chunk row at all" semantics.
        Repository repository = newRepository("exists-false-unembedded");
        SourceFile sourceFile = newSourceFile(repository, "Pending.java");
        codeChunkRepository.save(new CodeChunk(sourceFile, "no-embedding-yet", "pending", 1, 1));

        assertThat(codeChunkRepository.existsEmbeddedByRepositoryId(repository.getId())).isFalse();
    }

    @Test
    void existsEmbeddedByRepositoryIdIsFalseForARepositoryWithNoChunksAtAll() {
        Repository repository = newRepository("exists-false-empty");

        assertThat(codeChunkRepository.existsEmbeddedByRepositoryId(repository.getId())).isFalse();
    }

    @Test
    void existsEmbeddedByRepositoryIdDoesNotCountAnotherRepositoryEmbeddedChunk() {
        Repository repositoryA = newRepository("exists-isolation-a");
        Repository repositoryB = newRepository("exists-isolation-b");
        SourceFile fileB = newSourceFile(repositoryB, "Other.java");
        saveChunk(fileB, "belongs-to-b", axisVector(0, 1f));

        assertThat(codeChunkRepository.existsEmbeddedByRepositoryId(repositoryA.getId())).isFalse();
        assertThat(codeChunkRepository.existsEmbeddedByRepositoryId(repositoryB.getId())).isTrue();
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:codechunk-repo-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }

    private SourceFile newSourceFile(Repository repository, String path) {
        return sourceFileRepository.save(new SourceFile(repository, path, "0".repeat(64), "java"));
    }

    private CodeChunk saveChunk(SourceFile sourceFile, String symbolName, float[] embedding) {
        CodeChunk chunk = new CodeChunk(sourceFile, "content for " + symbolName, symbolName, 1, 1);
        chunk.setEmbedding(embedding);
        return codeChunkRepository.save(chunk);
    }

    /** A CodeChunk.EMBEDDING_DIM-length vector, all zero except the given (index, value) pairs. */
    private static float[] axisVector(Object... indexValuePairs) {
        float[] vector = new float[CodeChunk.EMBEDDING_DIM];
        for (int i = 0; i < indexValuePairs.length; i += 2) {
            int index = (Integer) indexValuePairs[i];
            float value = (Float) indexValuePairs[i + 1];
            vector[index] = value;
        }
        return vector;
    }
}
