package com.codelearn.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.DuplicateIndexingException;
import com.codelearn.service.IndexingTriggerService;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

/**
 * REST-layer tests for POST/GET /repositories (design §2.d, 4a scope only -- materials
 * endpoints are Week 4b). {@code IndexingTriggerService}/{@code RepositoryRepository} are
 * mocked so this is a pure web-layer test: no DB, no async thread pool, no LLM.
 */
@WebMvcTest(RepositoryController.class)
class RepositoryControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private IndexingTriggerService indexingTriggerService;

    @MockBean
    private RepositoryRepository repositoryRepository;

    @Test
    void createWithGitSourceTypeDerivesIdentifierAndReturns202InIndexingStatus() throws Exception {
        Repository reserved = repositoryWithId(1L, "octocat/hello-world", RepositoryStatus.INDEXING, null);
        when(indexingTriggerService.startIndexing(eq("octocat/hello-world"), any(GitCloneSource.class)))
                .thenReturn(reserved);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": "https://github.com/octocat/hello-world.git"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.identifier").value("octocat/hello-world"))
                .andExpect(jsonPath("$.status").value("INDEXING"));
    }

    @Test
    void createWithLocalSourceTypeAndExplicitIdentifierUsesThatIdentifier() throws Exception {
        Repository reserved = repositoryWithId(2L, "my-custom-id", RepositoryStatus.INDEXING, null);
        when(indexingTriggerService.startIndexing(eq("my-custom-id"), any(LocalPathSource.class)))
                .thenReturn(reserved);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier": "my-custom-id", "sourceType": "local", "location": "/tmp/some-repo"}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.identifier").value("my-custom-id"));

        ArgumentCaptor<RepositorySource> sourceCaptor = ArgumentCaptor.forClass(RepositorySource.class);
        verify(indexingTriggerService).startIndexing(eq("my-custom-id"), sourceCaptor.capture());
        assertThatSourceIsLocalPathFor(sourceCaptor.getValue(), "/tmp/some-repo");
    }

    @Test
    void createWithBlankLocationReturns400() throws Exception {
        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": ""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("location")));
    }

    @Test
    void createWithInvalidSourceTypeReturns400() throws Exception {
        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "FTP", "location": "https://example.com/repo.git"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("sourceType")));
    }

    @Test
    void createWithGitLocationOutsideTheSchemeAllowlistReturns400() throws Exception {
        // file:// is deliberately disallowed at this validation layer (design §0.5) --
        // GitCloneSourceTest's own hermetic file:// tests bypass this controller entirely.
        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": "file:///etc/passwd"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("location must start with")));
    }

    // --- Gap-closing tests added by qa-tester (Week 4 audit) ---

    @Test
    void createWithLocationOverTheMaxLengthReturns400() throws Exception {
        // RequestValidation's "exceeds max length" branch (location cap = 2048) was never
        // exercised by any prior test -- only the blank-location branch was.
        String oversizedLocation = "https://example.com/" + "a".repeat(2048);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceType\": \"GIT\", \"location\": \"" + oversizedLocation + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("exceeds max length")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithExplicitIdentifierOverTheMaxLengthReturns400() throws Exception {
        String oversizedIdentifier = "a".repeat(513);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier": "%s", "sourceType": "LOCAL", "location": "/tmp/some-repo"}
                                """.formatted(oversizedIdentifier)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("identifier")));
    }

    @Test
    void createWithGitSshLocationIsAcceptedByTheSchemeAllowlist() throws Exception {
        // requireAllowedGitUrl's other allowed prefix (git@, SSH) was never exercised by
        // any prior test -- only https:// (accepted) and file:// (rejected) were.
        Repository reserved = repositoryWithId(3L, "octocat/hello-world", RepositoryStatus.INDEXING, null);
        when(indexingTriggerService.startIndexing(eq("octocat/hello-world"), any(GitCloneSource.class)))
                .thenReturn(reserved);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": "git@github.com:octocat/hello-world.git"}
                                """))
                .andExpect(status().isAccepted());
    }

    @Test
    void createWhenAlreadyIndexingReturns409() throws Exception {
        when(indexingTriggerService.startIndexing(eq("octocat/hello-world"), any(GitCloneSource.class)))
                .thenThrow(new DuplicateIndexingException("Repository 'octocat/hello-world' is already being indexed"));

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": "https://github.com/octocat/hello-world.git"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("already being indexed")));
    }

    @Test
    void createWhenTheAsyncPoolRejectsTheDispatchReturns503() throws Exception {
        when(indexingTriggerService.startIndexing(eq("octocat/hello-world"), any(GitCloneSource.class)))
                .thenThrow(new TaskRejectedException("pool exhausted"));

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "GIT", "location": "https://github.com/octocat/hello-world.git"}
                                """))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void getByIdReturnsTheCurrentStatus() throws Exception {
        Repository repository = repositoryWithId(5L, "octocat/hello-world", RepositoryStatus.READY,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        when(repositoryRepository.findById(5L)).thenReturn(Optional.of(repository));

        mockMvc.perform(get("/repositories/5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(5))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.lastIndexedAt").exists());
    }

    @Test
    void getByIdReturns404WhenNotFound() throws Exception {
        when(repositoryRepository.findById(999L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/repositories/999"))
                .andExpect(status().isNotFound());
    }

    private static void assertThatSourceIsLocalPathFor(RepositorySource source, String expectedPath) {
        org.assertj.core.api.Assertions.assertThat(source).isInstanceOf(LocalPathSource.class);
        Object directory = ReflectionTestUtils.getField(source, "directory");
        org.assertj.core.api.Assertions.assertThat(directory.toString()).isEqualTo(expectedPath);
    }

    private static Repository repositoryWithId(Long id, String identifier, RepositoryStatus status,
                                                 OffsetDateTime lastIndexedAt) {
        Repository repository = new Repository(identifier, status);
        ReflectionTestUtils.setField(repository, "id", id);
        if (lastIndexedAt != null) {
            repository.setLastIndexedAt(lastIndexedAt);
        }
        return repository;
    }
}
