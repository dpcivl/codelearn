package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests, no Spring context, no tokens (design doc week6-indexing-status.md
 * §⑥.2). The security-regression tests below are the enforcement point for §④'s stated
 * risk: {@link IndexingFailureMessages} must never leak any part of the original
 * exception's message (which can contain server temp-directory paths, see
 * {@code GitCloneSource}) into its return value.
 */
class IndexingFailureMessagesTest {

    @Test
    void notFoundMessageMapsToTheNotFoundOrPrivateSentence() {
        Throwable failure = new IOException("git clone failed (exit 128): remote: Repository not found.");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void notFoundMatchIsCaseInsensitive() {
        Throwable failure = new IOException("Remote: REPOSITORY NOT FOUND.");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void authenticationFailedMapsToTheNotFoundOrPrivateSentence() {
        Throwable failure = new IOException("could not read Username for 'https://github.com': terminal prompts disabled");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    // --- Gap-closing tests added by qa-tester (Week 6 audit): each OR-branch of
    // matchCauseChain exercised standalone, not only in combination with another
    // already-matching phrase in the same message. Without these, a typo/removal of one
    // of these individual `contains(...)` clauses could silently regress and none of the
    // existing tests would catch it (the existing "terminal prompts disabled" test, e.g.,
    // never proves "authentication failed" alone still matches). ---

    @Test
    void authenticationFailedAloneMapsToTheNotFoundOrPrivateSentence() {
        Throwable failure = new IOException("fatal: Authentication failed for 'https://github.com/x/y.git/'");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void couldNotReadUsernameAloneMapsToTheNotFoundOrPrivateSentence() {
        Throwable failure = new IOException("could not read Username for 'https://github.com'");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void networkIsUnreachableAloneMapsToTheNetworkSentence() {
        Throwable failure = new IOException("connect failed: Network is unreachable");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("네트워크 오류로 레포에 연결할 수 없습니다");
    }

    @Test
    void timeoutMessageMapsToTheTimeoutSentence() {
        Throwable failure = new IOException("git clone timed out after 60s for https://github.com/foo/bar.git");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("Git 클론 시간 초과 — 저장소가 너무 크거나 네트워크가 느립니다");
    }

    @Test
    void networkMessageMapsToTheNetworkSentence() {
        Throwable failure = new IOException("Could not resolve host: github.com");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("네트워크 오류로 레포에 연결할 수 없습니다");
    }

    @Test
    void connectionRefusedMapsToTheNetworkSentence() {
        Throwable failure = new IOException("connect: Connection refused");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("네트워크 오류로 레포에 연결할 수 없습니다");
    }

    @Test
    void unmatchedMessageFallsBackToTheGenericSentence() {
        Throwable failure = new NullPointerException("some totally unexpected bug detail");

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    void nullMessageFallsBackToTheGenericSentence() {
        Throwable failure = new NullPointerException();

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).isEqualTo("인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    void nullThrowableFallsBackToTheGenericSentence() {
        String result = IndexingFailureMessages.forFailure(null);

        assertThat(result).isEqualTo("인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    void matchIsFoundThreeCauseLevelsDeep() {
        Throwable rootCause = new IOException("Repository not found.");
        Throwable middle = new RuntimeException("wrapped once", rootCause);
        Throwable outer = new IllegalStateException("wrapped twice", middle);

        String result = IndexingFailureMessages.forFailure(outer);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void aCauseBeyondTheDepthCapIsNotMatched() {
        // MAX_CAUSE_DEPTH is 5 -- build a chain where the only matching message sits at
        // depth 6 (0-indexed depths 0..5 are all non-matching wrappers) so it must be
        // missed by the depth cap, proving the cap is actually enforced (not just present
        // in a comment).
        Throwable deepCause = new IOException("Repository not found.");
        Throwable chain = deepCause;
        for (int i = 0; i < 5; i++) {
            chain = new RuntimeException("wrapper " + i, chain);
        }

        String result = IndexingFailureMessages.forFailure(chain);

        assertThat(result).isEqualTo("인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
    }

    @Test
    void aCauseWithinTheDepthCapIsStillMatched() {
        // Same shape as above but one wrapper short of the cap -- the matching cause now
        // sits within MAX_CAUSE_DEPTH, so it must be found (upper-bound sanity check for
        // the previous test, so a too-strict off-by-one is also caught).
        Throwable deepCause = new IOException("Repository not found.");
        Throwable chain = deepCause;
        for (int i = 0; i < 4; i++) {
            chain = new RuntimeException("wrapper " + i, chain);
        }

        String result = IndexingFailureMessages.forFailure(chain);

        assertThat(result).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void resultIsNeverLongerThan500Characters() {
        String result = IndexingFailureMessages.forFailure(new RuntimeException("anything"));

        assertThat(result.length()).isLessThanOrEqualTo(500);
    }

    // --- Security regression (design §④'s stated risk) ---

    @Test
    void resultNeverContainsAnySubstringOfTheOriginalExceptionMessage() {
        String sensitiveOriginal = "git clone failed (exit 128) for https://github.com/dpcivl/julgot.git: "
                + "remote: Repository not found.";
        Throwable failure = new IOException(sensitiveOriginal);

        String result = IndexingFailureMessages.forFailure(failure);

        // The fixed sentence must not embed any meaningful fragment of the raw message --
        // spot-check the URL/path-bearing fragment specifically, not just full equality
        // (which the earlier tests already assert).
        assertThat(result).doesNotContain("julgot").doesNotContain("github.com").doesNotContain("exit 128");
    }

    @Test
    void resultNeverContainsAServerTempDirectoryPath() {
        // Mirrors the design doc's cited real GitCloneSource failure mode: a timeout or
        // forced-kill path can embed the OS temp directory it was cloning into.
        String pathBearingMessage = "git clone timed out after 60s for https://example.com/x.git "
                + "(tempDir=/var/folders/ab/cdef1234-codelearn-clone-56789)";
        Throwable failure = new IOException(pathBearingMessage);

        String result = IndexingFailureMessages.forFailure(failure);

        assertThat(result).doesNotContain("/var/folders").doesNotContain("codelearn-clone");
    }
}
