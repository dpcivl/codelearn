package com.codelearn;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.domain.CodeChunk;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Design doc week3-embeddings-rag.md §2.f: the embedding dimension cannot be physically
 * unified across the Java/YAML boundary (annotation values must be compile-time
 * constants), so this test is the guard against the two drifting apart. It reads the
 * exact same Flyway placeholder value ({@code spring.flyway.placeholders.embedding_dim})
 * that {@code V2__create_core_tables.sql}'s {@code vector(${embedding_dim})} column
 * definition is generated from, and compares it against {@link CodeChunk#EMBEDDING_DIM}
 * — the single source of truth on the Java side after §2.f's cleanup.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EmbeddingDimensionConfigTest {

    @Value("${spring.flyway.placeholders.embedding_dim}")
    private int configuredEmbeddingDim;

    @Test
    void ymlFlywayPlaceholderMatchesCodeChunkEmbeddingDimConstant() {
        assertThat(configuredEmbeddingDim).isEqualTo(CodeChunk.EMBEDDING_DIM);
    }
}
