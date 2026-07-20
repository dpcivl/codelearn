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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "learning_material")
public class LearningMaterial {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private Repository repository;

    @Column
    private String section;

    @Column(name = "material_type")
    private String materialType;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    /** Provenance: ids of chunks used to generate this material (bigint[]). */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "source_chunk_ids", columnDefinition = "bigint[]")
    private long[] sourceChunkIds;

    @Column
    private String model;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected LearningMaterial() {
    }

    public LearningMaterial(Repository repository, String section, String materialType,
                            String content, long[] sourceChunkIds, String model) {
        this.repository = repository;
        this.section = section;
        this.materialType = materialType;
        this.content = content;
        this.sourceChunkIds = sourceChunkIds;
        this.model = model;
    }

    public Long getId() {
        return id;
    }

    public Repository getRepository() {
        return repository;
    }

    public String getSection() {
        return section;
    }

    public void setSection(String section) {
        this.section = section;
    }

    public String getMaterialType() {
        return materialType;
    }

    public void setMaterialType(String materialType) {
        this.materialType = materialType;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public long[] getSourceChunkIds() {
        return sourceChunkIds;
    }

    public void setSourceChunkIds(long[] sourceChunkIds) {
        this.sourceChunkIds = sourceChunkIds;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
