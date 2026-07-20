package com.codelearn.web;

/**
 * A request failed manual input validation (design §2.d — no
 * {@code spring-boot-starter-validation}, plain {@code if} checks instead). Mapped to a
 * 400 response by {@link ApiExceptionHandler}.
 */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
