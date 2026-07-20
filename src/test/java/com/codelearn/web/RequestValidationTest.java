package com.codelearn.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codelearn.service.LocalSourceDisabledException;
import com.codelearn.service.LocalSourceProperties;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Direct, hermetic unit tests for {@link RequestValidation#requireLocalSourceEnabled} and
 * {@link RequestValidation#requireWithinAllowedBaseDirectory} (design doc
 * week5-deployment.md §0). Deliberately does NOT go through {@code @WebMvcTest}/{@code
 * MockMvc} and does NOT mock {@link LocalSourceProperties} -- every test here wires a real
 * {@link LocalSourceProperties} instance through its real {@code @PostConstruct}
 * ({@link LocalSourceProperties#resolveAllowedBaseDirectory()}) so the full resolve-then-
 * validate pipeline is exercised end to end, not just the two halves independently
 * (RepositoryControllerTest stubs {@code getResolvedAllowedBaseDirectory()} directly, which
 * is fine for HTTP-status-mapping coverage but never proves the two classes compose
 * correctly). Symlink tests mirror {@code FileCollectorTest}'s style:
 * {@code Assumptions.abort} when the filesystem can't create symlinks.
 */
class RequestValidationTest {

    // --- requireLocalSourceEnabled ---

    @Test
    void requireLocalSourceEnabledIsANoOpWhenEnabled() {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setEnabled(true);

        assertThatCode(() -> RequestValidation.requireLocalSourceEnabled(properties))
                .doesNotThrowAnyException();
    }

    @Test
    void requireLocalSourceEnabledThrowsWhenDisabled() {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setEnabled(false);

        assertThatThrownBy(() -> RequestValidation.requireLocalSourceEnabled(properties))
                .isInstanceOf(LocalSourceDisabledException.class);
    }

    // --- requireWithinAllowedBaseDirectory: no restriction configured ---

    @Test
    void requireWithinAllowedBaseDirectoryIsANoOpWhenNoBaseDirectoryIsConfigured(@TempDir Path anywhere) {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.resolveAllowedBaseDirectory(); // allowedBaseDirectory unset -> null, unrestricted

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(anywhere, properties))
                .doesNotThrowAnyException();
    }

    // --- inside / outside / boundary ---

    @Test
    void requireWithinAllowedBaseDirectoryAcceptsAPathInsideTheBase(@TempDir Path base) throws IOException {
        Path inside = Files.createDirectory(base.resolve("repo"));
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(inside, properties))
                .doesNotThrowAnyException();
    }

    @Test
    void requireWithinAllowedBaseDirectoryAcceptsTheBaseDirectoryItself(@TempDir Path base) {
        // Boundary: requesting the allowed base directory exactly (not a subdirectory of
        // it) must not be spuriously rejected -- Path.startsWith(self) is true.
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(base, properties))
                .doesNotThrowAnyException();
    }

    @Test
    void requireWithinAllowedBaseDirectoryRejectsAPathOutsideTheBase(@TempDir Path base, @TempDir Path outside) {
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(outside, properties))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("allowed base directory");
    }

    @Test
    void requireWithinAllowedBaseDirectoryRejectsASiblingDirectoryWhoseNameMerelyStringPrefixesTheBase(
            @TempDir Path parent) throws IOException {
        // Locks in that the comparison is Path#startsWith (path-SEGMENT aware), not
        // String#startsWith: "/parent/base-evil" must NOT be considered "within"
        // "/parent/base" even though the raw string "/parent/base-evil" starts with the
        // raw string "/parent/base". A naive String.startsWith would wrongly accept this.
        Path base = Files.createDirectory(parent.resolve("base"));
        Path sibling = Files.createDirectory(parent.resolve("base-evil"));
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(sibling, properties))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("allowed base directory");
    }

    // --- ".." traversal: escaping vs. normalizing back inside ---

    @Test
    void requireWithinAllowedBaseDirectoryRejectsADotDotTraversalThatEscapesTheBase(
            @TempDir Path base, @TempDir Path outside) throws IOException {
        // A literal ".." in the path string (not just "a structurally different
        // directory") -- proves toRealPath()'s normalization is what's actually being
        // relied on, per design §0.2's ".. traversal is normalized by toRealPath()" claim.
        Path subdir = Files.createDirectory(base.resolve("subdir"));
        Path traversal = subdir.resolve(subdir.relativize(outside));
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(traversal, properties))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("allowed base directory");
    }

    @Test
    void requireWithinAllowedBaseDirectoryAcceptsADotDotTraversalThatNormalizesBackInsideTheBase(
            @TempDir Path base) throws IOException {
        // The inverse of the previous test: a ".." that never actually leaves the base
        // directory must not be over-rejected just because the raw string contains "..".
        Path subdir = Files.createDirectory(base.resolve("subdir"));
        Path actualTarget = Files.createDirectory(base.resolve("actual-repo"));
        Path traversal = subdir.resolve(subdir.relativize(actualTarget));
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(traversal, properties))
                .doesNotThrowAnyException();
    }

    // --- symlink escape (the critical W2 lesson) and the accepting counterpart ---

    @Test
    void requireWithinAllowedBaseDirectoryRejectsASymlinkInsideTheBaseThatPointsOutsideIt(
            @TempDir Path base, @TempDir Path outside) throws IOException {
        Path link = base.resolve("link-to-outside");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }
        LocalSourceProperties properties = withResolvedBase(base);

        // Sanity: a naive String.startsWith on the UNRESOLVED path would have accepted
        // this (the link's own path string does live under base) -- assert the real
        // decision logic (toRealPath()-based) rejects it anyway.
        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(link, properties))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("allowed base directory");
    }

    @Test
    void requireWithinAllowedBaseDirectoryAcceptsASymlinkWhoseTargetIsTheBaseDirectoryItself(
            @TempDir Path base, @TempDir Path linkParent) throws IOException {
        Path link = linkParent.resolve("link-to-base");
        try {
            Files.createSymbolicLink(link, base);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(link, properties))
                .doesNotThrowAnyException();
    }

    @Test
    void requireWithinAllowedBaseDirectoryWorksWhenTheConfiguredBaseDirectoryItselfIsASymlink(
            @TempDir Path realBase, @TempDir Path linkParent, @TempDir Path outside) throws IOException {
        // Combines LocalSourcePropertiesTest's "base directory config is itself a
        // symlink" case with request-time validation, end to end -- LocalSourcePropertiesTest
        // only proves resolution; this proves the resolved value still validates requests
        // correctly afterward.
        Path baseLink = linkParent.resolve("base-link");
        try {
            Files.createSymbolicLink(baseLink, realBase);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory(baseLink.toString());
        properties.resolveAllowedBaseDirectory();
        Path insideRealBase = Files.createDirectory(realBase.resolve("repo"));

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(insideRealBase, properties))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(outside, properties))
                .isInstanceOf(InvalidRequestException.class);
    }

    // --- nonexistent path: must be a clean 4xx-mapped exception, not a raw IOException/500 ---

    @Test
    void requireWithinAllowedBaseDirectoryThrowsInvalidRequestExceptionNotAnUncheckedIOExceptionWhenThePathDoesNotExist(
            @TempDir Path base) {
        Path doesNotExist = base.resolve("does-not-exist");
        LocalSourceProperties properties = withResolvedBase(base);

        // toRealPath() throws IOException (checked) for a nonexistent path -- assert it's
        // caught and translated to InvalidRequestException (-> 400 via ApiExceptionHandler),
        // not left to propagate as some unchecked wrapper that would fall through to
        // Spring's default 500 handling.
        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(doesNotExist, properties))
                .isInstanceOf(InvalidRequestException.class)
                .isNotInstanceOf(IOException.class)
                .hasMessageContaining("does not exist or is not readable");
    }

    // --- relative path / trailing slash normalization ---

    @Test
    void requireWithinAllowedBaseDirectoryRejectsARelativePathThatDoesNotResolveUnderTheBase(
            @TempDir Path base) {
        // A relative Path resolves against the JVM's current working directory (the
        // project root during `./gradlew test`), not against the configured base -- assert
        // this is cleanly rejected (400) rather than crashing or, worse, being silently
        // accepted because of some relative-path special case.
        Path relative = Path.of("some-relative-repo-dir-that-should-not-exist-here");
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatThrownBy(() -> RequestValidation.requireWithinAllowedBaseDirectory(relative, properties))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void requireWithinAllowedBaseDirectoryAcceptsAPathWithATrailingSlashInsideTheBase(@TempDir Path base)
            throws IOException {
        Path inside = Files.createDirectory(base.resolve("repo"));
        Path withTrailingSlash = Path.of(inside + File.separator);
        LocalSourceProperties properties = withResolvedBase(base);

        assertThatCode(() -> RequestValidation.requireWithinAllowedBaseDirectory(withTrailingSlash, properties))
                .doesNotThrowAnyException();
    }

    private static LocalSourceProperties withResolvedBase(Path base) {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory(base.toString());
        properties.resolveAllowedBaseDirectory();
        return properties;
    }
}
