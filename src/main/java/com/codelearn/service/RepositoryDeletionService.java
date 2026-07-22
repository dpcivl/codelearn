package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.repository.RepositoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Deletes a repository and, via DB cascade, everything derived from it (design doc
 * repository-deletion.md §②C). Deliberately does NOT delete any child row itself —
 * {@code source_file}/{@code code_chunk}/{@code file_summary}/{@code module_summary}/
 * {@code learning_material}/{@code repo_feature}/{@code llm_call_log} all carry
 * {@code ON DELETE CASCADE} FKs to {@code repository(id)} already (V2/V4/V5 migrations).
 * A single {@code repositoryRepository.delete(repository)} is the entire operation.
 */
@Service
public class RepositoryDeletionService {

    private final RepositoryRepository repositoryRepository;

    public RepositoryDeletionService(RepositoryRepository repositoryRepository) {
        this.repositoryRepository = repositoryRepository;
    }

    /**
     * @throws RepositoryNotFoundException      no such repository
     * @throws RepositoryDeletionNotAllowedException status is PENDING or INDEXING (design §②B/§④R1)
     */
    @Transactional
    public void delete(Long id) {
        Repository repository = repositoryRepository.findById(id)
                .orElseThrow(() -> new RepositoryNotFoundException(id));
        RepositoryStatus status = repository.getStatus();
        if (status == RepositoryStatus.PENDING || status == RepositoryStatus.INDEXING) {
            throw new RepositoryDeletionNotAllowedException(id, status);
        }
        repositoryRepository.delete(repository);
    }
}
