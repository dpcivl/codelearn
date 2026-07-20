package com.codelearn.web;

import com.codelearn.service.LocalSourceDisabledException;
import com.codelearn.service.LocalSourceProperties;
import com.codelearn.web.dto.RepositorySourceType;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Manual input validation for the REST layer (design §2.d — {@code spring-boot-starter-
 * validation} was deliberately not added; these checks are few and simple enough that a
 * new dependency was not worth it). Every check here throws {@link InvalidRequestException},
 * mapped to 400 by {@link ApiExceptionHandler}.
 *
 * <p>The GIT-scheme allowlist in {@link #requireAllowedGitUrl(String)} is the controller-
 * side half of {@code GitCloneSource}'s Week 4 hardening (design §0.5): it deliberately
 * lives here, not inside {@code GitCloneSource} itself, specifically so that
 * {@code GitCloneSourceTest}'s hermetic {@code file://}-based tests (which construct
 * {@code GitCloneSource} directly) are unaffected by it — only requests that flow through
 * this REST validation layer are scheme-restricted.
 */
public final class RequestValidation {

    private static final int MAX_LOCATION_LENGTH = 2048;
    private static final int MAX_IDENTIFIER_LENGTH = 512;

    /** {@code file://} is deliberately excluded: it would let a caller read arbitrary local paths. */
    private static final List<String> ALLOWED_GIT_URL_PREFIXES = List.of("https://", "git@");

    private RequestValidation() {
    }

    public static String requireNonBlank(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new InvalidRequestException(fieldName + " must not be blank");
        }
        if (value.length() > maxLength) {
            throw new InvalidRequestException(fieldName + " exceeds max length of " + maxLength);
        }
        return value;
    }

    public static String requireNonBlankLocation(String value) {
        return requireNonBlank(value, "location", MAX_LOCATION_LENGTH);
    }

    public static String requireNonBlankIdentifier(String value) {
        return requireNonBlank(value, "identifier", MAX_IDENTIFIER_LENGTH);
    }

    public static RepositorySourceType parseSourceType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidRequestException("sourceType must not be blank");
        }
        try {
            return RepositorySourceType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("sourceType must be one of LOCAL, GIT (got: " + raw + ")");
        }
    }

    /** Rejects any GIT {@code location} not starting with an allowed scheme (design §0.5). */
    public static void requireAllowedGitUrl(String location) {
        boolean allowed = ALLOWED_GIT_URL_PREFIXES.stream().anyMatch(location::startsWith);
        if (!allowed) {
            throw new InvalidRequestException(
                    "GIT location must start with one of " + ALLOWED_GIT_URL_PREFIXES + " (got: " + location + ")");
        }
    }

    /**
     * First line of defense for LOCAL sources (design doc week5-deployment.md §0.2/§0.4):
     * rejects every LOCAL request when {@code codelearn.local-source.enabled=false}
     * (the default in {@code application-prod.yml}), regardless of the base-directory
     * setting below. The default local-dev profile leaves this {@code true}, so this
     * check is a no-op there.
     */
    public static void requireLocalSourceEnabled(LocalSourceProperties properties) {
        if (!properties.isEnabled()) {
            throw new LocalSourceDisabledException();
        }
    }

    /**
     * Second, optional line of defense for LOCAL sources (design §0.2/§0.4): when
     * {@code codelearn.local-source.allowed-base-directory} is configured, {@code
     * directory} must resolve under it. Resolution uses {@link Path#toRealPath()} —
     * symlink- and {@code ..}-aware, not a string {@code startsWith} comparison — the
     * same lesson {@code FileCollector}'s symlink filter already applied in Week 2: a
     * symlink that appears to live inside the allowed base directory can still point
     * outside it, and a naive prefix check would miss that.
     *
     * <p>When no base directory is configured (the local-dev default), this is a no-op —
     * matches today's unrestricted behavior exactly.
     */
    public static void requireWithinAllowedBaseDirectory(Path directory, LocalSourceProperties properties) {
        Path allowedBase = properties.getResolvedAllowedBaseDirectory();
        if (allowedBase == null) {
            return;
        }
        Path real;
        try {
            real = directory.toRealPath();
        } catch (IOException e) {
            // Deliberately the same message/status regardless of *why* resolution failed
            // (missing vs. unreadable) -- no need to hand a caller a existence oracle for
            // paths on this server.
            throw new InvalidRequestException("location does not exist or is not readable: " + directory);
        }
        if (!real.startsWith(allowedBase)) {
            throw new InvalidRequestException("location must be within the allowed base directory");
        }
    }
}
