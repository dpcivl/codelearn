package com.codelearn.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "repository")
public class Repository {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String identifier;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private RepositoryStatus status;

    @Column(name = "last_indexed_at")
    private OffsetDateTime lastIndexedAt;

    // Week 3 hierarchical summary, repo level (design §2.e). 1:1 with this row, so it is
    // stored directly here rather than in a separate table (see design's rejected-table
    // rationale) — always null until the first successful repository-summary pass.
    @Column(name = "repo_summary_text", columnDefinition = "text")
    private String repoSummaryText;

    @Column(name = "repo_summary_token_count")
    private Integer repoSummaryTokenCount;

    @Column(name = "repo_summary_model")
    private String repoSummaryModel;

    @Column(name = "repo_summary_generated_at")
    private OffsetDateTime repoSummaryGeneratedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected Repository() {
    }

    public Repository(String identifier, RepositoryStatus status) {
        this.identifier = identifier;
        this.status = status;
    }

    public Long getId() {
        return id;
    }

    public String getIdentifier() {
        return identifier;
    }

    public void setIdentifier(String identifier) {
        this.identifier = identifier;
    }

    public RepositoryStatus getStatus() {
        return status;
    }

    public void setStatus(RepositoryStatus status) {
        this.status = status;
    }

    public OffsetDateTime getLastIndexedAt() {
        return lastIndexedAt;
    }

    public void setLastIndexedAt(OffsetDateTime lastIndexedAt) {
        this.lastIndexedAt = lastIndexedAt;
    }

    public String getRepoSummaryText() {
        return repoSummaryText;
    }

    public void setRepoSummaryText(String repoSummaryText) {
        this.repoSummaryText = repoSummaryText;
    }

    public Integer getRepoSummaryTokenCount() {
        return repoSummaryTokenCount;
    }

    public void setRepoSummaryTokenCount(Integer repoSummaryTokenCount) {
        this.repoSummaryTokenCount = repoSummaryTokenCount;
    }

    public String getRepoSummaryModel() {
        return repoSummaryModel;
    }

    public void setRepoSummaryModel(String repoSummaryModel) {
        this.repoSummaryModel = repoSummaryModel;
    }

    public OffsetDateTime getRepoSummaryGeneratedAt() {
        return repoSummaryGeneratedAt;
    }

    public void setRepoSummaryGeneratedAt(OffsetDateTime repoSummaryGeneratedAt) {
        this.repoSummaryGeneratedAt = repoSummaryGeneratedAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
