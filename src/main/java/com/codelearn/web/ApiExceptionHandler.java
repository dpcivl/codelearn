package com.codelearn.web;

import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.service.DuplicateIndexingException;
import com.codelearn.service.LocalSourceDisabledException;
import com.codelearn.service.MaterialNotFoundException;
import com.codelearn.service.NoIndexedContentException;
import com.codelearn.service.RepositoryDeletionNotAllowedException;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.service.RepositoryNotReadyException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

/**
 * Maps the REST layer's known failure modes to HTTP status codes (design §2.d). Kept
 * deliberately small — only the exception types this slice's controllers can actually
 * throw are handled here; unmapped exceptions fall through to Spring Boot's default
 * error handling (500).
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * Deliberately generic and in Korean (matches the rest of the user-facing surface,
     * design doc generation-failure-handling.md §②D) — never {@code e.getMessage()} for
     * {@link LlmUpstreamException}/{@link RestClientException}: those messages can carry
     * vendor response internals (content-block counts, request URLs, response body
     * fragments) that should stay server-side only. The full exception, with cause chain,
     * still goes to {@link #log} below for operator debugging.
     */
    private static final String UPSTREAM_FAILURE_MESSAGE =
            "학습자료 생성에 필요한 외부 AI 서비스 호출이 실패했습니다. 잠시 후 다시 시도해 주세요.";

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<Map<String, String>> handleInvalidRequest(InvalidRequestException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(RepositoryNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(RepositoryNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(DuplicateIndexingException.class)
    public ResponseEntity<Map<String, String>> handleDuplicateIndexing(DuplicateIndexingException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(RepositoryNotReadyException.class)
    public ResponseEntity<Map<String, String>> handleRepositoryNotReady(RepositoryNotReadyException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(RepositoryDeletionNotAllowedException.class)
    public ResponseEntity<Map<String, String>> handleRepositoryDeletionNotAllowed(
            RepositoryDeletionNotAllowedException e) {
        // Same 409 "repository not currently in a state that can serve this request" family
        // as RepositoryNotReadyException/DuplicateIndexingException/NoIndexedContentException
        // -- fixed Korean sentence + id/status only, safe to expose as-is (design doc
        // repository-deletion.md §②B).
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(MaterialNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleMaterialNotFound(MaterialNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(LocalSourceDisabledException.class)
    public ResponseEntity<Map<String, String>> handleLocalSourceDisabled(LocalSourceDisabledException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(TaskRejectedException.class)
    public ResponseEntity<Map<String, String>> handleTaskRejected(TaskRejectedException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", "Too many concurrent indexing requests in flight, try again shortly"));
    }

    @ExceptionHandler(NoIndexedContentException.class)
    public ResponseEntity<Map<String, String>> handleNoIndexedContent(NoIndexedContentException e) {
        // Same 409 "repository not currently in a state that can serve this request"
        // family as RepositoryNotReadyException/DuplicateIndexingException -- and, like
        // those, the message is safe to expose as-is (just a repository id + fixed
        // sentence, no vendor/internal detail).
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(LlmUpstreamException.class)
    public ResponseEntity<Map<String, String>> handleLlmUpstreamFailure(LlmUpstreamException e) {
        log.warn("LLM upstream call failed (purpose={}, model={})", e.purpose(), e.model(), e);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", UPSTREAM_FAILURE_MESSAGE));
    }

    @ExceptionHandler(RestClientException.class)
    public ResponseEntity<Map<String, String>> handleRestClientFailure(RestClientException e) {
        // Covers vendor 5xx/429 (retries already exhausted) and network-level failures for
        // any RestClient use in this codebase -- today that is exclusively the
        // Anthropic/Voyage LLM clients (design §④ risk table notes this and asks for
        // re-review if a non-LLM RestClient use is ever added).
        log.warn("Upstream REST call failed", e);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", UPSTREAM_FAILURE_MESSAGE));
    }
}
