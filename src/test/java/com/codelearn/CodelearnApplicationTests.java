package com.codelearn;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

/**
 * Minimal but meaningful Week 1 test against a real pgvector Postgres:
 *  1. the Spring context loads (so Flyway migrations + ddl-auto=validate pass),
 *  2. the /health endpoint answers UP,
 *  3. a code_chunk with a float[] embedding round-trips through the vector(1024) column.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class CodelearnApplicationTests {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Test
    void contextLoadsAndHealthIsUp() {
        ResponseEntity<String> response = restTemplate.getForEntity("/health", String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(response.getBody()).contains("UP");
    }

    @Test
    void codeChunkEmbeddingRoundTripsThroughPgvectorColumn() {
        Repository repo = repositoryRepository.save(
                new Repository("owner/sample", RepositoryStatus.PENDING));
        SourceFile file = sourceFileRepository.save(
                new SourceFile(repo, "src/Main.java", "a".repeat(64), "java"));

        CodeChunk chunk = new CodeChunk(file, "int add(int a, int b){return a+b;}",
                "add", 1, 1);
        float[] embedding = new float[CodeChunk.EMBEDDING_DIM];
        embedding[0] = 0.5f;
        embedding[CodeChunk.EMBEDDING_DIM - 1] = -0.25f;
        chunk.setEmbedding(embedding);

        Long id = codeChunkRepository.save(chunk).getId();
        assertThat(id).isNotNull();

        Optional<CodeChunk> reloaded = codeChunkRepository.findById(id);
        assertThat(reloaded).isPresent();
        float[] stored = reloaded.get().getEmbedding();
        assertThat(stored).hasSize(CodeChunk.EMBEDDING_DIM);
        assertThat(stored[0]).isEqualTo(0.5f);
        assertThat(stored[CodeChunk.EMBEDDING_DIM - 1]).isEqualTo(-0.25f);
    }
}
