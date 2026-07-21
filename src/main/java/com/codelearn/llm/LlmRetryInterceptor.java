package com.codelearn.llm;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;

/**
 * Retries a single HTTP call on {@code 429} (rate limit) or any {@code 5xx} response,
 * with exponential backoff + full jitter (or the vendor's {@code Retry-After} header when
 * present) — design doc week6-retry-backoff.md §1. Attached to all three vendor-scoped
 * {@code RestClient.Builder} beans in {@link LlmRestClientConfig}; the four LLM client
 * classes ({@code HaikuSummaryClient} etc.) are completely unaware of this — they see only
 * the final response/exception, exactly as before this feature existed (design §1.1's core
 * rationale, and why {@code LlmRestClientConfigTest} — not the four clients' own tests —
 * is where this gets exercised end-to-end via a real {@code RestClient.Builder}).
 *
 * <p>Confirmed against Anthropic's/Voyage's live docs on 2026-07-21 (see design doc
 * "공식 문서 실시간 검증 결과"): Anthropic's {@code 429}/{@code 5xx} (including
 * vendor-specific {@code 529} "overloaded", already covered by
 * {@link HttpStatusCode#is5xxServerError()} without special-casing) responses are the
 * documented retry targets, {@code Retry-After} is sent on Anthropic {@code 429}s, and
 * Voyage does not document a {@code Retry-After} header — hence the header-present /
 * header-absent-or-unparseable split in {@link #computeDelayMillis} is not just a
 * defensive fallback but the expected behavior for at least one of the two vendors this
 * interceptor serves.
 *
 * <p>Only {@code 429} and {@code 5xx} are retried — every other 4xx (401/403/404/409/413,
 * etc.) is returned immediately on the first attempt, so an authentication or
 * request-shape error surfaces right away instead of being masked by a doomed retry loop
 * (design §3 R4).
 *
 * <p>Cost note: this class never touches {@code llm_call_log} itself — that insert only
 * ever happens in the four writer classes, strictly after a client call returns
 * successfully (design §3 R3). A retried-then-successful call is logged exactly once, the
 * same as a call that succeeded on its first attempt; a call that exhausts all attempts is
 * never logged at all (matching today's "failed calls are not logged" behavior).
 */
@Component
public class LlmRetryInterceptor implements ClientHttpRequestInterceptor {

    private static final Logger log = LoggerFactory.getLogger(LlmRetryInterceptor.class);

    private final LlmRetryProperties properties;
    private final LongConsumer sleeper;

    /**
     * Constructor Spring actually uses. The sleeper is pinned to real
     * {@link Thread#sleep(long)} — see {@link #sleepOrPropagateInterrupt(long)} for the
     * interrupt-handling contract (design §1.2: never silently swallow
     * {@link InterruptedException}). Explicitly {@code @Autowired} because this class
     * declares a second, package-private constructor for tests (below) — with two declared
     * constructors, Spring cannot infer which one to autowire without this annotation (it
     * otherwise falls back to a no-arg constructor that does not exist here).
     */
    @Autowired
    public LlmRetryInterceptor(LlmRetryProperties properties) {
        this(properties, LlmRetryInterceptor::sleepOrPropagateInterrupt);
    }

    /**
     * Package-private test seam: lets {@code LlmRetryInterceptorTest} record delay values
     * without any real wall-clock wait (design §5.1) — the production constructor above
     * never exposes this.
     */
    LlmRetryInterceptor(LlmRetryProperties properties, LongConsumer sleeper) {
        this.properties = properties;
        this.sleeper = sleeper;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        int attempt = 1;
        while (true) {
            ClientHttpResponse response = execution.execute(request, body);
            HttpStatusCode status = response.getStatusCode();
            if (attempt >= properties.getMaxAttempts() || !isRetryable(status)) {
                return response;
            }
            long delayMillis = computeDelayMillis(attempt, response.getHeaders());
            log.warn("LLM call returned status {}; retrying (attempt {}/{}) after {}ms",
                    status.value(), attempt, properties.getMaxAttempts(), delayMillis);
            response.close();
            sleeper.accept(delayMillis);
            attempt++;
        }
    }

    private static boolean isRetryable(HttpStatusCode status) {
        return status.value() == 429 || status.is5xxServerError();
    }

    /**
     * Backoff rule (design §1.3): a present, integer-seconds {@code Retry-After} is
     * honored as-is (capped, no jitter — the vendor named an exact time, so jitter would
     * only make us wait longer than asked). Anything else (header absent, or present but
     * not a plain integer — e.g. an HTTP-date, which this deliberately does not parse, R6)
     * falls back to exponential backoff with full jitter. Both paths are always clamped to
     * {@code maxDelayMillis} (R2 — a vendor cannot force an unbounded wait).
     */
    private long computeDelayMillis(int attempt, HttpHeaders headers) {
        Long retryAfterMillis = parseRetryAfterMillis(headers);
        if (retryAfterMillis != null) {
            return Math.min(retryAfterMillis, properties.getMaxDelayMillis());
        }
        double rawCap = properties.getBaseDelayMillis() * Math.pow(properties.getMultiplier(), attempt - 1);
        long cap = (long) Math.min(properties.getMaxDelayMillis(), Math.max(0, rawCap));
        return cap == 0 ? 0 : ThreadLocalRandom.current().nextLong(cap + 1);
    }

    private static Long parseRetryAfterMillis(HttpHeaders headers) {
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null) {
            return null;
        }
        long seconds;
        try {
            seconds = Long.parseLong(value.strip());
        } catch (NumberFormatException notAPlainInteger) {
            return null;
        }
        if (seconds < 0) {
            return null;
        }
        try {
            return Math.multiplyExact(seconds, 1000L);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private static void sleepOrPropagateInterrupt(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry an LLM call", e);
        }
    }
}
