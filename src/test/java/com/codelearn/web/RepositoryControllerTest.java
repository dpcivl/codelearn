package com.codelearn.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.DuplicateIndexingException;
import com.codelearn.service.IndexingTriggerService;
import com.codelearn.service.LocalSourceProperties;
import com.codelearn.service.RepoFeatureService;
import com.codelearn.service.RepositoryNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    @MockBean
    private LocalSourceProperties localSourceProperties;

    @MockBean
    private RepoFeatureService repoFeatureService;

    // Default stub matching application.yml's local-dev defaults (enabled=true, no base
    // directory restriction) -- design §0.5's "existing LOCAL test stays green" claim
    // relies on this being the implicit default for every test that doesn't override it.
    @BeforeEach
    void defaultLocalSourceProperties() {
        when(localSourceProperties.isEnabled()).thenReturn(true);
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(null);
    }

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

    // --- Week 6: GET /repositories/{id}/sections (feature-based section suggestions,
    // design doc week6-feature-sections.md §②F) ---
    //
    // The controller's own responsibility here is now just "call RepoFeatureService, map
    // RepoFeature -> FeatureSectionResponse" -- the READY/no-summary/backfill-guard logic
    // this endpoint used to implement directly (module-path version) now lives in
    // RepoFeatureService and is covered by RepoFeatureServiceTest instead.

    @Test
    void sectionsReturnsFeaturesInDisplayOrderAsLabelAndDescription() throws Exception {
        Repository repository = repositoryWithId(7L, "octocat/hello-world", RepositoryStatus.READY, null);
        when(repoFeatureService.getSections(7L)).thenReturn(java.util.List.of(
                new RepoFeature(repository, "User Authentication", "Login and session handling", 0),
                new RepoFeature(repository, "Webhook Processing", "Incoming webhook handlers", 1)));

        mockMvc.perform(get("/repositories/7/sections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].label").value("User Authentication"))
                .andExpect(jsonPath("$[0].description").value("Login and session handling"))
                .andExpect(jsonPath("$[1].label").value("Webhook Processing"))
                .andExpect(jsonPath("$[1].description").value("Incoming webhook handlers"));
    }

    @Test
    void sectionsRendersANullDescriptionAsJsonNullNotAnError() throws Exception {
        Repository repository = repositoryWithId(11L, "octocat/hello-world", RepositoryStatus.READY, null);
        when(repoFeatureService.getSections(11L)).thenReturn(java.util.List.of(
                new RepoFeature(repository, "No Description Feature", null, 0)));

        mockMvc.perform(get("/repositories/11/sections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].label").value("No Description Feature"))
                .andExpect(jsonPath("$[0].description").doesNotExist());
    }

    @Test
    void sectionsReturns404WhenRepositoryDoesNotExist() throws Exception {
        when(repoFeatureService.getSections(999L)).thenThrow(new RepositoryNotFoundException(999L));

        mockMvc.perform(get("/repositories/999/sections"))
                .andExpect(status().isNotFound());
    }

    @Test
    void sectionsReturnsEmptyArrayWhenTheRepositoryHasNoFeaturesYet() throws Exception {
        when(repoFeatureService.getSections(8L)).thenReturn(java.util.List.of());

        mockMvc.perform(get("/repositories/8/sections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    // --- Week 6 minimal-UI: GET /repositories (list) ---

    @Test
    void listReturns200WithAnEmptyArrayWhenNoRepositoriesExist() throws Exception {
        when(repositoryRepository.findAll()).thenReturn(java.util.List.of());

        mockMvc.perform(get("/repositories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void listReturnsEveryRepositoryWithItsFieldsMapped() throws Exception {
        Repository first = repositoryWithId(1L, "octocat/hello-world", RepositoryStatus.READY,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        Repository second = repositoryWithId(2L, "my-repo", RepositoryStatus.INDEXING, null);
        when(repositoryRepository.findAll()).thenReturn(java.util.List.of(first, second));

        mockMvc.perform(get("/repositories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(1))
                .andExpect(jsonPath("$[0].identifier").value("octocat/hello-world"))
                .andExpect(jsonPath("$[0].status").value("READY"))
                .andExpect(jsonPath("$[0].lastIndexedAt").exists())
                .andExpect(jsonPath("$[1].id").value(2))
                .andExpect(jsonPath("$[1].status").value("INDEXING"))
                .andExpect(jsonPath("$[1].lastIndexedAt").doesNotExist());
    }

    // --- Week 6: React frontend served alongside the REST layer ---

    @Test
    void staticIndexPageIsServedAt200WhenTheFrontendHasBeenBuilt() throws Exception {
        // The React build output (frontend/dist -> build/frontend-dist ->
        // classpath:/static/, see build.gradle.kts's "Week 6" section) is produced by
        // the `buildFrontend` task, which is deliberately NOT wired into `test`'s
        // dependency graph (CLAUDE.md hard rule: `./gradlew test` must stay green with
        // no Node installed -- design doc week6-frontend-react.md §②-3-B). So this
        // assertion only runs when that build output happens to already be present on
        // the classpath (e.g. a prior `./gradlew bootJar`/`build` in the same
        // workspace); otherwise it skips rather than failing, since "index.html
        // missing" is the *expected* state of a fresh, Node-less `./gradlew test` run.
        // Response body content is intentionally not asserted (design §⑥ "React 빌드
        // 산출물 내용에 의존하지 않게").
        Assumptions.assumeTrue(getClass().getClassLoader().getResource("static/index.html") != null,
                "React build output not present on the classpath (buildFrontend was not run) -- skipping");

        mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));
    }

    // --- Week 5 §0: sourceType=LOCAL security hardening ---

    @Test
    void createWithLocalSourceTypeReturns403WhenLocalSourceIsDisabled() throws Exception {
        // The application-prod.yml default (design doc week5-deployment.md §0.2) -- once
        // this API is on a public host, LOCAL must be rejected outright.
        when(localSourceProperties.isEnabled()).thenReturn(false);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "/tmp/some-repo"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("disabled")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithLocalSourceOutsideTheAllowedBaseDirectoryReturns400(
            @TempDir Path allowedBase, @TempDir Path outsideBase) throws Exception {
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "%s"}
                                """.formatted(outsideBase.toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value(org.hamcrest.Matchers.containsString("allowed base directory")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithLocalSourceViaSymlinkEscapingTheAllowedBaseDirectoryReturns400(
            @TempDir Path allowedBase, @TempDir Path outsideBase) throws Exception {
        // Regression-style test mirroring FileCollectorTest's symlink coverage (design
        // §0.2/§0.4): a symlink that lives *inside* the allowed base directory but whose
        // target resolves *outside* it must still be rejected -- a naive startsWith on the
        // unresolved path would have missed this.
        Path linkInsideBase = allowedBase.resolve("link-to-outside");
        try {
            Files.createSymbolicLink(linkInsideBase, outsideBase);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "%s"}
                                """.formatted(linkInsideBase.toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value(org.hamcrest.Matchers.containsString("allowed base directory")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithLocalSourceWithinTheAllowedBaseDirectoryStillSucceeds(@TempDir Path allowedBase)
            throws Exception {
        Path insideBase = allowedBase.resolve("my-repo");
        Files.createDirectories(insideBase);
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());
        Repository reserved = repositoryWithId(6L, "my-repo", RepositoryStatus.INDEXING, null);
        when(indexingTriggerService.startIndexing(eq("my-repo"), any(LocalPathSource.class)))
                .thenReturn(reserved);

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"identifier": "my-repo", "sourceType": "LOCAL", "location": "%s"}
                                """.formatted(insideBase.toString())))
                .andExpect(status().isAccepted());
    }

    @Test
    void createWithLocalSourceThatDoesNotExistWhenBaseDirectoryIsRestrictedReturns400(
            @TempDir Path allowedBase) throws Exception {
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());
        String nonexistentLocation = allowedBase.resolve("does-not-exist").toString();

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "%s"}
                                """.formatted(nonexistentLocation)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value(org.hamcrest.Matchers.containsString("does not exist")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithLocalSourceTypeReturns403WhenDisabledEvenIfABaseDirectoryIsConfigured(
            @TempDir Path allowedBase) throws Exception {
        // Precedence check (design §0.2 "the two checks are independent, not AND'ed"):
        // the location below is legitimately INSIDE the configured base directory, so if
        // requireWithinAllowedBaseDirectory ran first/instead, this would be a 202. A 403
        // here proves requireLocalSourceEnabled short-circuits before the base-directory
        // check is ever reached.
        when(localSourceProperties.isEnabled()).thenReturn(false);
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "%s"}
                                """.formatted(allowedBase.toString())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("disabled")));

        verifyNoInteractions(indexingTriggerService);
    }

    @Test
    void createWithLocalSourceUsingDotDotTraversalThatEscapesTheAllowedBaseDirectoryReturns400(
            @TempDir Path allowedBase, @TempDir Path outsideBase) throws Exception {
        // Same intent as createWithLocalSourceOutsideTheAllowedBaseDirectoryReturns400, but
        // with a literal ".." in the request's location string (rather than a structurally
        // different directory) to prove the REST layer's rejection survives real path
        // normalization, not just a prefix mismatch on two unrelated paths.
        Path subdir = Files.createDirectory(allowedBase.resolve("subdir"));
        Path traversalLocation = subdir.resolve(subdir.relativize(outsideBase));
        when(localSourceProperties.getResolvedAllowedBaseDirectory()).thenReturn(allowedBase.toRealPath());

        mockMvc.perform(post("/repositories")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceType": "LOCAL", "location": "%s"}
                                """.formatted(traversalLocation.toString())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value(org.hamcrest.Matchers.containsString("allowed base directory")));

        verifyNoInteractions(indexingTriggerService);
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
