package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withRawStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withTooManyRequests;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Verifies {@link LlmRetryInterceptor} in isolation, using {@code MockRestServiceServer} —
 * NO real network call is ever made and no wall-clock wait ever happens (a fake
 * {@code LongConsumer} sleeper records requested delays instead of sleeping), so this test
 * spends zero tokens, needs no API keys, and runs in milliseconds (design doc
 * week6-retry-backoff.md §5.1).
 */
class LlmRetryInterceptorTest {

    private static final String URI = "https://api.example.com/v1/messages";

    @Test
    void retriesOnceAfter429ThenReturnsTheSuccessfulResponse() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests());
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        Map<?, ?> body = harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(body.get("ok")).isEqualTo(true);
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(0L, 500L);
    }

    @Test
    void retriesOnceAfter500ThenReturnsTheSuccessfulResponse() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withServerError());
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        Map<?, ?> body = harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(body.get("ok")).isEqualTo(true);
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(0L, 500L);
    }

    @Test
    void exhaustsMaxAttemptsOn429ThenThrowsAndSleptOneFewerTimeThanAttempts() {
        List<Long> delays = new ArrayList<>();
        LlmRetryProperties properties = new LlmRetryProperties(); // default maxAttempts=4
        Harness harness = harness(properties, delays);
        for (int i = 0; i < properties.getMaxAttempts(); i++) {
            harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests());
        }

        assertThatThrownBy(() -> harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class))
                .isInstanceOf(HttpClientErrorException.class)
                .satisfies(ex -> assertThat(((HttpClientErrorException) ex).getStatusCode().value()).isEqualTo(429));

        harness.server.verify();
        assertThat(delays).hasSize(properties.getMaxAttempts() - 1);
    }

    @Test
    void retriesThroughAMixOf429And5xxBeforeSucceeding() {
        // Adversarial case flagged in the QA audit: consecutive failures of DIFFERENT
        // retryable kinds (429 then 500) in the same call. The two "retries once after X"
        // tests above only ever see one status value repeated, so they can't catch a bug
        // where the loop's retryable-status check is (incorrectly) sticky to whichever
        // status triggered the first retry.
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests());
        harness.server.expect(requestTo(URI)).andRespond(withServerError());
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        Map<?, ?> body = harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(body.get("ok")).isEqualTo(true);
        assertThat(delays).hasSize(2);
    }

    @Test
    void retriesVendorSpecific529OverloadedStatusThenSucceeds() {
        // Design doc §0.3 explicitly names Anthropic's 529 "overloaded_error" as a retry
        // target covered "for free" by HttpStatusCode#is5xxServerError() without
        // special-casing -- worth pinning down with an actual non-enum status code, since
        // every other 5xx test above (withServerError/withBadGateway-style helpers) only
        // ever produces the handful of codes HttpStatus defines named constants for.
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withRawStatus(529));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        Map<?, ?> body = harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(body.get("ok")).isEqualTo(true);
        assertThat(delays).hasSize(1);
    }

    @Test
    void neverRetriesWhenMaxAttemptsIsConfiguredToOne() {
        // Config boundary explicitly requested by the audit: maxAttempts=1 means "no
        // retries at all" -- the very first response already satisfies
        // attempt >= maxAttempts regardless of its status, so the sleeper must never be
        // invoked and only one request must ever go out.
        List<Long> delays = new ArrayList<>();
        LlmRetryProperties properties = new LlmRetryProperties();
        properties.setMaxAttempts(1);
        Harness harness = harness(properties, delays);
        harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests());

        assertThatThrownBy(() -> harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class))
                .isInstanceOf(HttpClientErrorException.class);

        harness.server.verify();
        assertThat(delays).isEmpty();
    }

    @Test
    void doesNotRetryPlain400() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withBadRequest());

        assertThatThrownBy(() -> harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class))
                .isInstanceOf(RestClientException.class);

        harness.server.verify();
        assertThat(delays).isEmpty();
    }

    @Test
    void doesNotRetry401_soAnAuthErrorIsNeverMaskedByADoomedRetryLoop() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withUnauthorizedRequest());

        assertThatThrownBy(() -> harness.restClient.post().uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class))
                .isInstanceOf(RestClientException.class);

        harness.server.verify();
        assertThat(delays).isEmpty();
    }

    @Test
    void honorsRetryAfterHeaderInSecondsWithoutJitter() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andRespond(withTooManyRequests().header("Retry-After", "2"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).containsExactly(2000L);
    }

    @Test
    void capsAnOversizedRetryAfterHeaderAtMaxDelayMillis() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andRespond(withTooManyRequests().header("Retry-After", "999999"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).containsExactly(20000L); // LlmRetryProperties default maxDelayMillis
    }

    @Test
    void fallsBackToExponentialBackoffWhenRetryAfterIsNotAPlainInteger() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andRespond(withTooManyRequests().header("Retry-After", "not-a-number"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(0L, 500L); // attempt-1 exponential cap, not the header value
    }

    @Test
    void retryAfterZeroSecondsMeansAnImmediateNoDelayRetry() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests().header("Retry-After", "0"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).containsExactly(0L);
    }

    @Test
    void fallsBackToExponentialBackoffWhenRetryAfterIsNegative() {
        // parseRetryAfterMillis explicitly rejects negative values ("seconds < 0 ->
        // null") as a separate check from the parse-failure path -- the pre-existing
        // "not-a-number" test only exercises the NumberFormatException branch and cannot
        // catch a regression in this distinct validity check.
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI)).andRespond(withTooManyRequests().header("Retry-After", "-5"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(0L, 500L);
    }

    @Test
    void fallsBackToExponentialBackoffWhenRetryAfterIsAnHttpDate() {
        // R6 names this exact scenario: the RFC 7231 HTTP-date form of Retry-After is
        // deliberately unsupported and must silently fall back, not throw or misparse a
        // date fragment as an integer. The generic "not-a-number" test uses garbage text
        // that happens to also fail parsing, but doesn't prove the specific,
        // design-called-out HTTP-date case behaves the same way.
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andRespond(withTooManyRequests().header("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT"));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).hasSize(1);
        assertThat(delays.get(0)).isBetween(0L, 500L);
    }

    @Test
    void capsAnOverflowingRetryAfterValueAtMaxDelayMillis() {
        // A syntactically valid long that overflows once multiplied by 1000ms/second --
        // distinct from the existing "999999" cap test, which is well within long range
        // and only exercises the ordinary min()-cap path, never the multiplyExact
        // overflow branch (ArithmeticException -> Long.MAX_VALUE -> still capped).
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andRespond(withTooManyRequests().header("Retry-After", String.valueOf(Long.MAX_VALUE)));
        harness.server.expect(requestTo(URI)).andRespond(withSuccess("""
                {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
        assertThat(delays).containsExactly(20000L); // LlmRetryProperties default maxDelayMillis
    }

    @Test
    void concurrentCallsThroughTheSameInterceptorInstanceDoNotInterfereWithEachOther() throws Exception {
        // The interceptor is a Spring singleton shared by all 3 vendor RestClient
        // builders and, in production, invoked concurrently from IndexingService's
        // bounded async pool. `attempt` is a purely local variable inside intercept(),
        // so there should be no cross-thread interference -- the design doc (§5.4)
        // argues this analytically and deliberately skips a test; this closes that gap
        // with an empirical check instead of relying on code inspection alone.
        int threadCount = 8;
        List<Long> delays = Collections.synchronizedList(new ArrayList<>());
        LlmRetryInterceptor sharedInterceptor = new LlmRetryInterceptor(new LlmRetryProperties(), delays::add);

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threadCount; i++) {
                results.add(pool.submit(() -> {
                    RestClient.Builder builder = RestClient.builder().requestInterceptor(sharedInterceptor);
                    MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
                    server.expect(requestTo(URI)).andRespond(withTooManyRequests());
                    server.expect(requestTo(URI)).andRespond(withSuccess("""
                            {"ok": true}""", MediaType.APPLICATION_JSON));
                    RestClient client = builder.baseUrl("https://api.example.com").build();
                    Map<?, ?> body = client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON)
                            .body(Map.of("foo", "bar")).retrieve().body(Map.class);
                    server.verify();
                    return Boolean.TRUE.equals(body.get("ok"));
                }));
            }
            for (Future<Boolean> result : results) {
                try {
                    assertThat(result.get(5, TimeUnit.SECONDS)).isTrue();
                } catch (ExecutionException | TimeoutException e) {
                    throw new AssertionError("Concurrent retry call failed", e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(delays).hasSize(threadCount); // exactly 1 retry recorded per thread, none lost/duplicated
    }

    @Test
    void baseDelayZeroAlwaysProducesZeroDelayRegardlessOfAttemptOrMultiplier() {
        // Config boundary explicitly requested by the audit: base-delay-millis=0.
        LlmRetryProperties properties = new LlmRetryProperties();
        properties.setBaseDelayMillis(0);
        properties.setMultiplier(3.0); // exaggerated multiplier must not matter when base is 0
        LlmRetryInterceptor interceptor = new LlmRetryInterceptor(properties, ignored -> { });

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThat(computeDelay(interceptor, attempt)).isZero();
        }
    }

    @Test
    void multiplierOfOneKeepsTheBackoffCapConstantAcrossAttempts() {
        // Config boundary explicitly requested by the audit: multiplier=1.0 means "no
        // growth". Attempt 1 alone can't distinguish "multiplier ignored" from
        // "multiplier correctly applied as 1" (multiplier^0 == 1 regardless of the
        // configured multiplier), so this must be checked at attempt >= 2 too.
        LlmRetryProperties properties = new LlmRetryProperties();
        properties.setBaseDelayMillis(1000);
        properties.setMultiplier(1.0);
        properties.setMaxDelayMillis(1_000_000); // large enough to never be the binding cap here
        LlmRetryInterceptor interceptor = new LlmRetryInterceptor(properties, ignored -> { });

        for (int attempt = 1; attempt <= 4; attempt++) {
            for (int sample = 0; sample < 200; sample++) {
                // A hard upper-bound check, not a "did we observe growth" statistical
                // check: ANY single sample exceeding baseDelayMillis already proves the
                // multiplier leaked in despite being configured to 1.0 -- deterministic
                // failure mode, so this cannot be flaky regardless of the RNG.
                assertThat(computeDelay(interceptor, attempt)).isBetween(0L, 1000L);
            }
        }
    }

    @Test
    void jitterNeverEscapesTheComputedExponentialBackoffCapAcrossManySamples() {
        // Property-style check explicitly requested by the audit: repeat many times to
        // gain confidence that full-jitter (ThreadLocalRandom.nextLong(cap + 1)) never
        // returns a value outside [0, cap] for any attempt. A single sample (as the
        // pre-existing "isBetween(0, 500)" assertions elsewhere in this file do) cannot
        // catch a subtle off-by-one such as nextLong(cap) instead of nextLong(cap + 1)
        // (an exclusive-vs-inclusive bug would only occasionally be hit by chance).
        LlmRetryProperties properties = new LlmRetryProperties(); // base=500, multiplier=2.0, maxDelay=20000
        LlmRetryInterceptor interceptor = new LlmRetryInterceptor(properties, ignored -> { });

        for (int attempt = 1; attempt <= 6; attempt++) {
            long expectedCap = Math.min(properties.getMaxDelayMillis(),
                    (long) (properties.getBaseDelayMillis() * Math.pow(properties.getMultiplier(), attempt - 1)));
            for (int sample = 0; sample < 300; sample++) {
                assertThat(computeDelay(interceptor, attempt)).isBetween(0L, expectedCap);
            }
        }
    }

    private static long computeDelay(LlmRetryInterceptor interceptor, int attempt) {
        return ReflectionTestUtils.invokeMethod(interceptor, "computeDelayMillis", attempt, new HttpHeaders());
    }

    @Test
    void retriedRequestCarriesTheExactSameBodyAsTheFirstAttempt() {
        List<Long> delays = new ArrayList<>();
        Harness harness = harness(delays);
        harness.server.expect(requestTo(URI))
                .andExpect(jsonPath("$.foo").value("bar"))
                .andRespond(withTooManyRequests());
        harness.server.expect(requestTo(URI))
                .andExpect(jsonPath("$.foo").value("bar"))
                .andRespond(withSuccess("""
                        {"ok": true}""", MediaType.APPLICATION_JSON));

        harness.restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().body(Map.class);

        harness.server.verify();
    }

    @Test
    void interruptedSleepIsNotSwallowed_interruptFlagRestoredAndExceptionPropagated() throws InterruptedException {
        // Uses the PRODUCTION constructor (real Thread.sleep) deliberately, not the fake
        // sleeper harness above -- this is the one test that exercises the actual
        // interrupt-handling contract (design §1.2). A Retry-After-driven wait is used
        // (rather than the jittered exponential-backoff path) so the sleep duration is
        // deterministic (capped exactly at maxDelayMillis, no randomness) instead of
        // possibly landing near 0ms and racing the interrupt below.
        LlmRetryProperties properties = new LlmRetryProperties(); // default maxDelayMillis=20000
        LlmRetryInterceptor interceptor = new LlmRetryInterceptor(properties);

        RestClient.Builder builder = RestClient.builder().requestInterceptor(interceptor);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(URI)).andRespond(withTooManyRequests().header("Retry-After", "30"));
        RestClient restClient = builder.baseUrl("https://api.example.com").build();

        AtomicReference<Throwable> caught = new AtomicReference<>();
        AtomicBoolean interruptFlagObservedInsideCatch = new AtomicBoolean(false);
        Thread worker = new Thread(() -> {
            try {
                restClient.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).body(Map.of("foo", "bar")).retrieve().toBodilessEntity();
            } catch (Throwable t) {
                caught.set(t);
                interruptFlagObservedInsideCatch.set(Thread.currentThread().isInterrupted());
            }
        });
        worker.start();
        // Deterministic replacement for the previous fixed Thread.sleep(200) margin
        // (flagged by agent-a-coder as timing-dependent): actively poll the worker's
        // thread state and only interrupt once it is OBSERVED to be inside
        // Thread.sleep(20_000) (TIMED_WAITING). This removes the race entirely instead
        // of just making it less likely -- a slow/loaded CI box can no longer cause the
        // interrupt to land before the worker reaches the sleep call.
        awaitTimedWaiting(worker);
        worker.interrupt();
        worker.join(5_000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(caught.get())
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(interruptFlagObservedInsideCatch.get()).isTrue();
    }

    /**
     * Busy-polls (1ms park interval, no fixed sleep) until {@code worker} is observed in
     * {@link Thread.State#TIMED_WAITING} -- i.e. definitely already blocked inside the
     * production {@code Thread.sleep(...)} call under test -- or fails the test outright
     * if that never happens within a generous 5s safety-net budget (which would indicate
     * the test setup itself is broken, e.g. the mocked response stopped triggering a
     * retry). The 5s figure is a ceiling for detecting a broken test, not a wait budget:
     * in the passing case this loop typically returns within a few milliseconds.
     */
    private static void awaitTimedWaiting(Thread worker) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadlineNanos) {
            Thread.State state = worker.getState();
            if (state == Thread.State.TIMED_WAITING) {
                return;
            }
            if (state == Thread.State.TERMINATED) {
                throw new AssertionError(
                        "Worker thread terminated before ever entering Thread.sleep(...) -- test setup is broken");
            }
            LockSupport.parkNanos(1_000_000L); // 1ms
        }
        throw new AssertionError("Worker thread never reached TIMED_WAITING within the 5s safety-net budget");
    }

    private static Harness harness(List<Long> delays) {
        return harness(new LlmRetryProperties(), delays);
    }

    private static Harness harness(LlmRetryProperties properties, List<Long> delays) {
        LlmRetryInterceptor interceptor = new LlmRetryInterceptor(properties, delays::add);
        RestClient.Builder builder = RestClient.builder().requestInterceptor(interceptor);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.baseUrl("https://api.example.com").build();
        return new Harness(server, restClient);
    }

    private record Harness(MockRestServiceServer server, RestClient restClient) {
    }
}
