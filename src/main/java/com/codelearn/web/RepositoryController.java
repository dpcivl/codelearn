package com.codelearn.web;

import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.GenerationEstimateService;
import com.codelearn.service.IndexingProgressService;
import com.codelearn.service.IndexingTriggerService;
import com.codelearn.service.LocalSourceProperties;
import com.codelearn.service.RepoFeatureService;
import com.codelearn.service.RepositoryDeletionService;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.web.dto.FeatureSectionResponse;
import com.codelearn.web.dto.GenerationEstimateResponse;
import com.codelearn.web.dto.IndexingProgressResponse;
import com.codelearn.web.dto.RepositoryCreateRequest;
import com.codelearn.web.dto.RepositoryResponse;
import com.codelearn.web.dto.RepositorySourceType;
import java.nio.file.Path;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Triggers background indexing and reports its status (design §2.d/§4.i). No business
 * logic here — validation is delegated to {@link RequestValidation}, orchestration to
 * {@link IndexingTriggerService}. Generation endpoints ({@code POST/GET
 * /repositories/{id}/materials...}) live in {@code web.MaterialController} (Week 4b).
 */
@RestController
@RequestMapping("/repositories")
public class RepositoryController {

    private final IndexingTriggerService indexingTriggerService;
    private final RepositoryRepository repositoryRepository;
    private final LocalSourceProperties localSourceProperties;
    private final RepoFeatureService repoFeatureService;
    private final IndexingProgressService indexingProgressService;
    private final GenerationEstimateService generationEstimateService;
    private final RepositoryDeletionService repositoryDeletionService;

    public RepositoryController(IndexingTriggerService indexingTriggerService,
                                 RepositoryRepository repositoryRepository,
                                 LocalSourceProperties localSourceProperties,
                                 RepoFeatureService repoFeatureService,
                                 IndexingProgressService indexingProgressService,
                                 GenerationEstimateService generationEstimateService,
                                 RepositoryDeletionService repositoryDeletionService) {
        this.indexingTriggerService = indexingTriggerService;
        this.repositoryRepository = repositoryRepository;
        this.localSourceProperties = localSourceProperties;
        this.repoFeatureService = repoFeatureService;
        this.indexingProgressService = indexingProgressService;
        this.generationEstimateService = generationEstimateService;
        this.repositoryDeletionService = repositoryDeletionService;
    }

    @PostMapping
    public ResponseEntity<RepositoryResponse> create(@RequestBody RepositoryCreateRequest request) {
        RepositorySourceType sourceType = RequestValidation.parseSourceType(request.sourceType());
        String location = RequestValidation.requireNonBlankLocation(request.location());

        RepositorySource source;
        String identifier;
        if (sourceType == RepositorySourceType.GIT) {
            RequestValidation.requireAllowedGitUrl(location);
            source = new GitCloneSource(location);
            identifier = hasText(request.identifier())
                    ? request.identifier()
                    : GitCloneSource.identifierFor(location);
        } else {
            RequestValidation.requireLocalSourceEnabled(localSourceProperties);
            Path directory = Path.of(location);
            RequestValidation.requireWithinAllowedBaseDirectory(directory, localSourceProperties);
            source = new LocalPathSource(directory);
            identifier = hasText(request.identifier())
                    ? request.identifier()
                    : LocalPathSource.identifierFor(directory);
        }
        identifier = RequestValidation.requireNonBlankIdentifier(identifier);

        Repository repository = indexingTriggerService.startIndexing(identifier, source);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(toResponse(repository));
    }

    @GetMapping("/{id}")
    public ResponseEntity<RepositoryResponse> get(@PathVariable Long id) {
        Repository repository = repositoryRepository.findById(id)
                .orElseThrow(() -> new RepositoryNotFoundException(id));
        return ResponseEntity.ok(toResponse(repository));
    }

    /**
     * Deletes a repository and (via DB cascade) everything derived from it -- source files,
     * chunks, summaries, learning materials, feature sections, and LLM call log rows
     * (design doc repository-deletion.md §②A/C). No response body: the deleted resource has
     * no meaningful representation. PENDING/INDEXING repositories are rejected with 409
     * ({@code RepositoryDeletionNotAllowedException}, design §②B) -- deleting mid-index would
     * let the background indexing thread keep spending LLM calls against a row that no
     * longer exists, with no observable failure anywhere.
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        repositoryDeletionService.delete(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * Candidate section (feature label + description) list for the generation form (design
     * doc week6-feature-sections.md §②F, evolving week6-generation-ux.md §②A's original
     * module-path version). <b>Not purely read-only</b>: for a repository that is READY but
     * has no {@code repo_feature} rows yet (a pre-existing repo indexed before this slice, or
     * simply the first call after a fresh index), this triggers {@link
     * RepoFeatureService#getSections} to do a one-time, guarded Haiku feature-extraction
     * backfill and persist the result — see that class's Javadoc for the exact guard. Not
     * READY / no repo summary yet / repository not found are all handled there too (empty
     * list or 404, never a 500).
     */
    @GetMapping("/{id}/sections")
    public ResponseEntity<List<FeatureSectionResponse>> sections(@PathVariable Long id) {
        List<RepoFeature> features = repoFeatureService.getSections(id);
        List<FeatureSectionResponse> response = features.stream()
                .map(f -> new FeatureSectionResponse(f.getLabel(), f.getDescription()))
                .toList();
        return ResponseEntity.ok(response);
    }

    /**
     * INDEXING-progress heartbeat (design doc week6-indexing-status.md §②B) — read-only
     * counter/heartbeat aggregation, deliberately kept separate from {@code GET
     * /repositories/{id}} (see {@link IndexingProgressService} Javadoc for the cost
     * rationale). Not found -> the same {@code RepositoryNotFoundException} (404) as every
     * other by-id lookup on this controller.
     */
    @GetMapping("/{id}/progress")
    public ResponseEntity<IndexingProgressResponse> progress(@PathVariable Long id) {
        return ResponseEntity.ok(indexingProgressService.buildProgress(id));
    }

    /**
     * Pre-generation "worst-case ceiling" cost for one {@code POST
     * /repositories/{id}/materials} call on this repository (design doc
     * generation-cost-estimate.md §②) -- shown to the user BEFORE they trigger the real,
     * actually-billed Sonnet call. Read-only: {@link GenerationEstimateService} computes
     * this entirely from already-stored DB rows and config, spending no LLM/embedding
     * call. Same preconditions/exceptions as the real generation call
     * ({@code RepositoryNotFoundException}/404, {@code RepositoryNotReadyException}/409,
     * {@code NoIndexedContentException}/409) since a ceiling for a generation that would
     * itself be rejected is meaningless.
     */
    @GetMapping("/{id}/generation-estimate")
    public ResponseEntity<GenerationEstimateResponse> generationEstimate(@PathVariable Long id) {
        return ResponseEntity.ok(generationEstimateService.estimate(id));
    }

    /**
     * Repository list for the Week 6 minimal UI's landing screen (design doc
     * week6-minimal-ui.md §2 "신규 백엔드: GET /repositories 1개만 추가"). Plain
     * {@code findAll()} -- no pagination, no new query method, no LLM call; safe at v0's
     * single-developer repo-count scale (see design doc §4 risk table).
     */
    @GetMapping
    public ResponseEntity<List<RepositoryResponse>> list() {
        List<RepositoryResponse> repositories = repositoryRepository.findAll().stream()
                .map(RepositoryController::toResponse)
                .toList();
        return ResponseEntity.ok(repositories);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static RepositoryResponse toResponse(Repository repository) {
        return new RepositoryResponse(
                repository.getId(), repository.getIdentifier(),
                repository.getStatus().name(), repository.getLastIndexedAt(), repository.getErrorMessage());
    }
}
