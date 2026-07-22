package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepoFeatureRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Real-DB proof of design doc repository-deletion.md §②C/§⑥: {@link
 * RepositoryDeletionService#delete} must actually cascade-delete every child table (not
 * just "the schema says so on paper") for a READY/FAILED repository, must reject
 * PENDING/INDEXING with {@link RepositoryDeletionNotAllowedException} while leaving every
 * row untouched (§④R1), and must 404 on an unknown id. No manual child-deletion code is
 * exercised here on purpose -- the whole point is proving the DB's {@code ON DELETE
 * CASCADE} FKs do the work alone.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RepositoryDeletionServiceTest {

    @Autowired
    private RepositoryDeletionService repositoryDeletionService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Autowired
    private FileSummaryRepository fileSummaryRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Autowired
    private LearningMaterialRepository learningMaterialRepository;

    @Autowired
    private RepoFeatureRepository repoFeatureRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Test
    void deletingAReadyRepositoryCascadesEveryChildTable() {
        Repository repository = newRepository("cascade-ready", RepositoryStatus.READY);
        Long id = repository.getId();
        seedFullChildData(repository);

        repositoryDeletionService.delete(id);

        assertThat(repositoryRepository.findById(id)).isEmpty();
        assertThat(sourceFileRepository.findByRepositoryId(id)).isEmpty();
        assertThat(codeChunkRepository.countByRepositoryId(id)).isZero();
        assertThat(fileSummaryRepository.countByRepositoryId(id)).isZero();
        assertThat(moduleSummaryRepository.findByRepositoryId(id)).isEmpty();
        assertThat(learningMaterialRepository.countByRepositoryId(id)).isZero();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(id)).isEmpty();
        assertThat(llmCallLogRepository.aggregateByPurpose(id)).isEmpty();
    }

    @Test
    void deletingAFailedRepositorySucceeds() {
        Repository repository = newRepository("cascade-failed", RepositoryStatus.FAILED);
        Long id = repository.getId();

        repositoryDeletionService.delete(id);

        assertThat(repositoryRepository.findById(id)).isEmpty();
    }

    // Gap-closing test added by qa-tester: a READY repository with zero child rows (e.g.
    // indexing produced no files, or every file failed and none were persisted) must not
    // choke -- the DB cascade simply has nothing to propagate to. Distinct code path from
    // deletingAFailedRepositorySucceeds (that one is FAILED status; this proves READY with
    // no children also succeeds, closing the "empty repo" edge case).
    @Test
    void deletingAReadyRepositoryWithNoChildRowsAtAllSucceeds() {
        Repository repository = newRepository("cascade-ready-empty", RepositoryStatus.READY);
        Long id = repository.getId();

        repositoryDeletionService.delete(id);

        assertThat(repositoryRepository.findById(id)).isEmpty();
    }

    // Gap-closing test added by qa-tester: the original cascade test seeds exactly one row
    // per child table, which cannot distinguish "cascade deletes the matching row" from a
    // coincidental "cascade deletes everything in the table". Seed two files (each with its
    // own chunk/summary) under the SAME repository and assert both are gone -- proves the
    // cascade follows the FK, not just clears the table.
    @Test
    void deletingARepositoryCascadesEveryMatchingChildRowNotJustTheFirstOne() {
        Repository repository = newRepository("cascade-multi", RepositoryStatus.READY);
        Long id = repository.getId();
        SourceFile fileA = sourceFileRepository.save(new SourceFile(repository, "A.java", "hash-a", "java"));
        SourceFile fileB = sourceFileRepository.save(new SourceFile(repository, "B.java", "hash-b", "java"));
        codeChunkRepository.save(new CodeChunk(fileA, "class A {}", "A", 1, 10));
        codeChunkRepository.save(new CodeChunk(fileB, "class B {}", "B", 1, 10));
        fileSummaryRepository.save(new FileSummary(fileA, "summary of A", 12, "haiku-test"));
        fileSummaryRepository.save(new FileSummary(fileB, "summary of B", 12, "haiku-test"));

        repositoryDeletionService.delete(id);

        assertThat(sourceFileRepository.findByRepositoryId(id)).isEmpty();
        assertThat(codeChunkRepository.countByRepositoryId(id)).isZero();
        assertThat(fileSummaryRepository.countByRepositoryId(id)).isZero();
    }

    // Gap-closing test added by qa-tester (audit item: "레포 격리" -- deleting one
    // repository must never touch another's data). Seeds full child data for TWO
    // repositories, deletes only the first, and proves the second repository and every one
    // of its child rows survive untouched. This is the single most important adversarial
    // case for a cascade-delete feature: a wrong FK/join or an accidental DELETE-without-
    // WHERE would only be caught by a multi-repository test like this one.
    @Test
    void deletingOneRepositoryDoesNotAffectAnotherRepositoryOrItsChildren() {
        Repository target = newRepository("cascade-isolation-target", RepositoryStatus.READY);
        Long targetId = target.getId();
        seedFullChildData(target);

        Repository other = newRepository("cascade-isolation-other", RepositoryStatus.READY);
        Long otherId = other.getId();
        seedFullChildData(other);

        repositoryDeletionService.delete(targetId);

        assertThat(repositoryRepository.findById(targetId)).isEmpty();

        assertThat(repositoryRepository.findById(otherId)).isPresent();
        assertThat(sourceFileRepository.findByRepositoryId(otherId)).hasSize(1);
        assertThat(codeChunkRepository.countByRepositoryId(otherId)).isEqualTo(1);
        assertThat(fileSummaryRepository.countByRepositoryId(otherId)).isEqualTo(1);
        assertThat(moduleSummaryRepository.findByRepositoryId(otherId)).hasSize(1);
        assertThat(learningMaterialRepository.countByRepositoryId(otherId)).isEqualTo(1);
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(otherId)).hasSize(1);
        assertThat(llmCallLogRepository.aggregateByPurpose(otherId)).isNotEmpty();
    }

    // Gap-closing test added by qa-tester: double-delete / "concurrent delete request"
    // proxy. The service has no idempotency guard by design (findById().orElseThrow()) --
    // a second delete of an id that a first call already removed must behave exactly like
    // deleting any other unknown id (404-mapped RepositoryNotFoundException), never a raw
    // JPA/Hibernate exception (e.g. EmptyResultDataAccessException) leaking past the
    // service boundary. This is the closest a single-threaded Testcontainers test can get
    // to proving the "two DELETE requests race for the same repository" scenario is safe.
    @Test
    void deletingTheSameRepositoryTwiceThrowsNotFoundOnTheSecondCall() {
        Repository repository = newRepository("cascade-double-delete", RepositoryStatus.READY);
        Long id = repository.getId();

        repositoryDeletionService.delete(id);

        assertThatThrownBy(() -> repositoryDeletionService.delete(id))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void deletingAnUnknownIdThrowsRepositoryNotFoundException() {
        assertThatThrownBy(() -> repositoryDeletionService.delete(-1L))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void deletingAPendingRepositoryIsRejectedAndLeavesEverythingIntact() {
        Repository repository = newRepository("cascade-pending", RepositoryStatus.PENDING);
        Long id = repository.getId();
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "hash-1", "java"));

        assertThatThrownBy(() -> repositoryDeletionService.delete(id))
                .isInstanceOf(RepositoryDeletionNotAllowedException.class)
                .hasMessageContaining("삭제할 수 없습니다");

        assertThat(repositoryRepository.findById(id)).isPresent();
        // Entities have no equals()/hashCode() override (default identity equality) and
        // save/find each run in their own transaction here (no @Transactional on this test
        // method) -- compare by id/path rather than object identity.
        assertThat(sourceFileRepository.findByRepositoryId(id))
                .extracting(SourceFile::getId, SourceFile::getPath)
                .containsExactly(org.assertj.core.api.Assertions.tuple(file.getId(), file.getPath()));
    }

    @Test
    void deletingAnIndexingRepositoryIsRejectedAndLeavesEverythingIntact() {
        Repository repository = newRepository("cascade-indexing", RepositoryStatus.INDEXING);
        Long id = repository.getId();
        // Gap-closing: the original version of this test only seeded/checked the repository
        // row itself, unlike its PENDING sibling which also proves a child row survives.
        // Seed full child data here too so a 409 rejection is proven to leave every child
        // table untouched, not just the parent row (audit item: "409 거부 시 무결성").
        seedFullChildData(repository);

        assertThatThrownBy(() -> repositoryDeletionService.delete(id))
                .isInstanceOf(RepositoryDeletionNotAllowedException.class);

        assertThat(repositoryRepository.findById(id)).isPresent();
        assertThat(sourceFileRepository.findByRepositoryId(id)).hasSize(1);
        assertThat(codeChunkRepository.countByRepositoryId(id)).isEqualTo(1);
        assertThat(fileSummaryRepository.countByRepositoryId(id)).isEqualTo(1);
        assertThat(moduleSummaryRepository.findByRepositoryId(id)).hasSize(1);
        assertThat(learningMaterialRepository.countByRepositoryId(id)).isEqualTo(1);
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(id)).hasSize(1);
        assertThat(llmCallLogRepository.aggregateByPurpose(id)).isNotEmpty();
    }

    private void seedFullChildData(Repository repository) {
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "hash-1", "java"));
        codeChunkRepository.save(new CodeChunk(file, "class A {}", "A", 1, 10));
        fileSummaryRepository.save(new FileSummary(file, "summary of A", 12, "haiku-test"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "", "root module summary", 20, "haiku-test"));
        learningMaterialRepository.save(new LearningMaterial(
                repository, "intro", "explainer", "content", new long[0], "sonnet-test"));
        repoFeatureRepository.save(new RepoFeature(repository, "Feature A", "desc", 0));
        llmCallLogRepository.save(new LlmCallLog(
                repository, "claude-haiku-test", 100, 20, new BigDecimal("0.001000"), "FILE_SUMMARY"));
    }

    private Repository newRepository(String identifierSuffix, RepositoryStatus status) {
        return repositoryRepository.save(new Repository(
                "local:repo-deletion-test-" + identifierSuffix + "-" + System.nanoTime(), status));
    }
}
