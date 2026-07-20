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
 * A Week 3 hierarchical summary one level above {@link FileSummary}: the summary of one
 * module (a source directory, design §2.e), generated from its files' summaries — never
 * from raw source (CLAUDE.md §4 architecture invariant). One row per (repository,
 * modulePath); "" is the pseudo-module for files directly at the repository root.
 */
@Entity
@Table(name = "module_summary")
public class ModuleSummary {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private Repository repository;

    @Column(name = "module_path", nullable = false)
    private String modulePath;

    @Column(name = "summary_text", nullable = false, columnDefinition = "text")
    private String summaryText;

    @Column(name = "token_count")
    private Integer tokenCount;

    @Column
    private String model;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected ModuleSummary() {
    }

    public ModuleSummary(Repository repository, String modulePath, String summaryText,
                          Integer tokenCount, String model) {
        this.repository = repository;
        this.modulePath = modulePath;
        this.summaryText = summaryText;
        this.tokenCount = tokenCount;
        this.model = model;
    }

    public Long getId() {
        return id;
    }

    public Repository getRepository() {
        return repository;
    }

    public String getModulePath() {
        return modulePath;
    }

    public String getSummaryText() {
        return summaryText;
    }

    public void setSummaryText(String summaryText) {
        this.summaryText = summaryText;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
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
