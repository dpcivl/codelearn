package com.codelearn.web;

import com.codelearn.domain.Repository;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.IndexingTriggerService;
import com.codelearn.service.LocalSourceProperties;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.web.dto.RepositoryCreateRequest;
import com.codelearn.web.dto.RepositoryResponse;
import com.codelearn.web.dto.RepositorySourceType;
import java.nio.file.Path;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    public RepositoryController(IndexingTriggerService indexingTriggerService,
                                 RepositoryRepository repositoryRepository,
                                 LocalSourceProperties localSourceProperties) {
        this.indexingTriggerService = indexingTriggerService;
        this.repositoryRepository = repositoryRepository;
        this.localSourceProperties = localSourceProperties;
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
                repository.getStatus().name(), repository.getLastIndexedAt());
    }
}
