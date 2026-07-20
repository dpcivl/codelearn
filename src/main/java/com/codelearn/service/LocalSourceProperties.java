package com.codelearn.service;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds {@code codelearn.local-source.*} (design doc week5-deployment.md §0). Two
 * independent defenses against a LOCAL-source request reading arbitrary files once this
 * API is reachable on a public VPS without authentication (design §0.1):
 *
 * <ul>
 *   <li>{@link #isEnabled()} (default {@code true}) — set {@code false} in
 *       {@code application-prod.yml} to reject every LOCAL request outright; local dev
 *       keeps today's unrestricted behavior unchanged.</li>
 *   <li>{@link #getResolvedAllowedBaseDirectory()} (optional, unset by default) — when
 *       {@code allowedBaseDirectory} is configured, a LOCAL {@code location} must resolve
 *       under it. Resolved exactly once at application startup via
 *       {@link Path#toRealPath} (symlink- and {@code ..}-aware — same lesson
 *       {@code FileCollector}'s symlink filter already learned in Week 2: a plain
 *       {@code startsWith} string comparison would be bypassable via a symlink) and
 *       cached here; a misconfigured base directory (missing, or not a directory) fails
 *       application startup rather than silently rejecting every LOCAL request forever
 *       (fail-fast, no request-time surprise).</li>
 * </ul>
 *
 * <p>The two checks are independent, not AND'ed: {@code enabled=false} rejects
 * regardless of the base directory setting; {@code enabled=true} with no base directory
 * configured is unrestricted (today's dev behavior, unchanged).
 */
@Component
@ConfigurationProperties(prefix = "codelearn.local-source")
public class LocalSourceProperties {

    private boolean enabled = true;
    private String allowedBaseDirectory;
    private Path resolvedAllowedBaseDirectory;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getAllowedBaseDirectory() {
        return allowedBaseDirectory;
    }

    public void setAllowedBaseDirectory(String allowedBaseDirectory) {
        this.allowedBaseDirectory = allowedBaseDirectory;
    }

    /**
     * The symlink-resolved, real form of {@link #getAllowedBaseDirectory()}, or
     * {@code null} if no base directory is configured (unrestricted). Populated once by
     * {@link #resolveAllowedBaseDirectory()}.
     */
    public Path getResolvedAllowedBaseDirectory() {
        return resolvedAllowedBaseDirectory;
    }

    /**
     * Resolves and validates {@link #allowedBaseDirectory} once at startup. Public (not
     * package-private) so unit tests can invoke it directly without needing a Spring
     * context (same "small, hermetic unit test" preference as the rest of this codebase's
     * indexing/validation tests).
     */
    @PostConstruct
    public void resolveAllowedBaseDirectory() {
        if (allowedBaseDirectory == null || allowedBaseDirectory.isBlank()) {
            resolvedAllowedBaseDirectory = null;
            return;
        }
        Path real;
        try {
            real = Path.of(allowedBaseDirectory).toRealPath();
        } catch (IOException e) {
            throw new IllegalStateException(
                    "codelearn.local-source.allowed-base-directory '" + allowedBaseDirectory
                            + "' does not exist or is not readable", e);
        }
        if (!Files.isDirectory(real)) {
            throw new IllegalStateException(
                    "codelearn.local-source.allowed-base-directory '" + allowedBaseDirectory
                            + "' is not a directory");
        }
        resolvedAllowedBaseDirectory = real;
    }
}
