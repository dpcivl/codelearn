package com.codelearn.web;

import com.codelearn.service.DuplicateIndexingException;
import com.codelearn.service.LocalSourceDisabledException;
import com.codelearn.service.MaterialNotFoundException;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.service.RepositoryNotReadyException;
import java.util.Map;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps the REST layer's known failure modes to HTTP status codes (design §2.d). Kept
 * deliberately small — only the exception types this slice's controllers can actually
 * throw are handled here; unmapped exceptions fall through to Spring Boot's default
 * error handling (500).
 */
@RestControllerAdvice
public class ApiExceptionHandler {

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
}
