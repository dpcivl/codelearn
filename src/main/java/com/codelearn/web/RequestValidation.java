package com.codelearn.web;

import com.codelearn.web.dto.RepositorySourceType;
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
}
