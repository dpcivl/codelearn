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

/**
 * A Week 6 "feature/topic" candidate extracted from a repository's already-generated repo +
 * module summaries (never raw source, CLAUDE.md §4) — the thing {@code GET
 * /repositories/{id}/sections} now returns as clickable candidates for the generation form's
 * {@code section} field (design doc week6-feature-sections.md §②D). Up to 12 rows per
 * repository, replaced wholesale (delete-all + insert-all) on every regeneration since the
 * label has no stable natural key across LLM calls (design §③ 5) — unlike {@link
 * ModuleSummary}, which upserts on {@code modulePath}.
 */
@Entity
@Table(name = "repo_feature")
public class RepoFeature {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private Repository repository;

    @Column(nullable = false, length = 256)
    private String label;

    @Column(length = 512)
    private String description;

    @Column(name = "display_order", nullable = false)
    private Integer displayOrder;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected RepoFeature() {
    }

    public RepoFeature(Repository repository, String label, String description, Integer displayOrder) {
        this.repository = repository;
        this.label = label;
        this.description = description;
        this.displayOrder = displayOrder;
    }

    public Long getId() {
        return id;
    }

    public Repository getRepository() {
        return repository;
    }

    public String getLabel() {
        return label;
    }

    public String getDescription() {
        return description;
    }

    public Integer getDisplayOrder() {
        return displayOrder;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
