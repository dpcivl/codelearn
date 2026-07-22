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

    // Indexing UX slice (V8 migration, design doc indexing-ux-elapsed.md §②B): when the
    // *current* indexing run was reserved -- set by IndexingReservationWriter.reserve() on
    // every reservation (including reindex, so this always reflects "this run" rather than
    // "the first ever run"). Null for repositories never (re)indexed since this migration.
    // Display-only (frontend elapsed-time UI); nothing else in the pipeline reads it.
    @Column(name = "indexing_started_at")
    private OffsetDateTime indexingStartedAt;

    // Week 6 indexing-status-transparency (V7 migration, design doc
    // week6-indexing-status.md §②A): a short, pre-sanitized (never raw exception text --
    // see service.IndexingFailureMessages) reason for the most recent FAILED indexing
    // attempt. Null whenever status is not FAILED -- cleared on every reindex attempt
    // (IndexingReservationWriter.reserve / IndexingService's own redundant flip) so a
    // stale reason never survives past a subsequent successful run.
    @Column(name = "error_message", length = 500)
    private String errorMessage;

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

    // Week 6 critical-fix (V6 migration, review week6-feature-sections.md §3): marks that a
    // feature-extraction attempt has completed for the *current* repo_summary_text -- set
    // regardless of whether that attempt produced any repo_feature rows. Null means "not yet
    // attempted since the summary last changed" and is the only state in which
    // RepoFeatureService's lazy backfill is allowed to call the extraction client.
    @Column(name = "features_extracted_at")
    private OffsetDateTime featuresExtractedAt;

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

    public OffsetDateTime getIndexingStartedAt() {
        return indexingStartedAt;
    }

    public void setIndexingStartedAt(OffsetDateTime indexingStartedAt) {
        this.indexingStartedAt = indexingStartedAt;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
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

    public OffsetDateTime getFeaturesExtractedAt() {
        return featuresExtractedAt;
    }

    public void setFeaturesExtractedAt(OffsetDateTime featuresExtractedAt) {
        this.featuresExtractedAt = featuresExtractedAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
