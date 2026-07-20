package com.codelearn.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import org.hibernate.annotations.Array;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Minimal RAG unit: a chunk of source text plus its embedding.
 * The embedding column is vector(EMBEDDING_DIM); mapped natively via hibernate-vector as
 * a float[]. It stays nullable — new chunks are inserted with a null embedding (Week 2's
 * chunking step) and filled in by Week 3's separate embedding backfill pass, which also
 * heals any pre-existing null-embedding rows on the next reindex.
 */
@Entity
@Table(name = "code_chunk")
public class CodeChunk {

    /** Embedding dimension. Matches Flyway placeholder embedding_dim (voyage-code-3). */
    public static final int EMBEDDING_DIM = 1024;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "source_file_id", nullable = false)
    private SourceFile sourceFile;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @JdbcTypeCode(SqlTypes.VECTOR)
    @Array(length = EMBEDDING_DIM)
    @Column(columnDefinition = "vector(" + EMBEDDING_DIM + ")")
    private float[] embedding;

    @Column(name = "symbol_name")
    private String symbolName;

    @Column(name = "start_line")
    private Integer startLine;

    @Column(name = "end_line")
    private Integer endLine;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected CodeChunk() {
    }

    public CodeChunk(SourceFile sourceFile, String content, String symbolName,
                     Integer startLine, Integer endLine) {
        this.sourceFile = sourceFile;
        this.content = content;
        this.symbolName = symbolName;
        this.startLine = startLine;
        this.endLine = endLine;
    }

    public Long getId() {
        return id;
    }

    public SourceFile getSourceFile() {
        return sourceFile;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public float[] getEmbedding() {
        return embedding;
    }

    public void setEmbedding(float[] embedding) {
        this.embedding = embedding;
    }

    public String getSymbolName() {
        return symbolName;
    }

    public void setSymbolName(String symbolName) {
        this.symbolName = symbolName;
    }

    public Integer getStartLine() {
        return startLine;
    }

    public void setStartLine(Integer startLine) {
        this.startLine = startLine;
    }

    public Integer getEndLine() {
        return endLine;
    }

    public void setEndLine(Integer endLine) {
        this.endLine = endLine;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
