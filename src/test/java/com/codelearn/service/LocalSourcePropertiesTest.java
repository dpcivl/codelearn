package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link LocalSourceProperties}'s startup-time resolution of {@code
 * allowedBaseDirectory} (design doc week5-deployment.md §0.2/§0.4). Plain JUnit, no
 * Spring context -- {@link LocalSourceProperties#resolveAllowedBaseDirectory()} is called
 * directly, the same {@code @PostConstruct} Spring would invoke at startup.
 */
class LocalSourcePropertiesTest {

    @Test
    void defaultsToEnabledWithNoBaseDirectoryRestriction() {
        LocalSourceProperties properties = new LocalSourceProperties();

        properties.resolveAllowedBaseDirectory();

        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.getResolvedAllowedBaseDirectory()).isNull();
    }

    @Test
    void treatsABlankBaseDirectoryTheSameAsAnUnsetOne() {
        // Distinct branch from the default-null case above: allowedBaseDirectory is
        // non-null but blank, so the `allowedBaseDirectory.isBlank()` half of the
        // short-circuited `null || isBlank()` condition is what actually fires here.
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory("   ");

        properties.resolveAllowedBaseDirectory();

        assertThat(properties.getResolvedAllowedBaseDirectory()).isNull();
    }

    @Test
    void resolvesAConfiguredBaseDirectoryToItsRealPath(@TempDir Path base) throws IOException {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory(base.toString());

        properties.resolveAllowedBaseDirectory();

        assertThat(properties.getResolvedAllowedBaseDirectory()).isEqualTo(base.toRealPath());
    }

    @Test
    void resolvesThroughASymlinkToTheRealTargetDirectory(@TempDir Path outside, @TempDir Path linkParent)
            throws IOException {
        Path link = linkParent.resolve("base-link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory(link.toString());

        properties.resolveAllowedBaseDirectory();

        // Resolved to the symlink's real target, not the link path itself -- this is what
        // makes RequestValidation.requireWithinAllowedBaseDirectory's startsWith
        // comparison symlink-safe on both sides.
        assertThat(properties.getResolvedAllowedBaseDirectory()).isEqualTo(outside.toRealPath());
    }

    @Test
    void failsFastAtStartupWhenTheConfiguredBaseDirectoryDoesNotExist() {
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory("/this/path/almost-certainly-does-not-exist-anywhere");

        assertThatThrownBy(properties::resolveAllowedBaseDirectory)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    void failsFastAtStartupWhenTheConfiguredBaseDirectoryIsARegularFileNotADirectory(@TempDir Path base)
            throws IOException {
        Path regularFile = base.resolve("not-a-directory.txt");
        Files.writeString(regularFile, "content");
        LocalSourceProperties properties = new LocalSourceProperties();
        properties.setAllowedBaseDirectory(regularFile.toString());

        assertThatThrownBy(properties::resolveAllowedBaseDirectory)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not a directory");
    }
}
