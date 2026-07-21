package com.codelearn.service;

/**
 * Maps a pipeline-level indexing failure to a fixed, pre-approved Korean sentence for
 * {@code repository.error_message} / the API response (design doc
 * week6-indexing-status.md §②A). <b>Security-critical constraint:</b> this class must
 * never concatenate any part of the original exception's message into its return value
 * — {@link GitCloneSource}'s failure paths can embed server temp-directory paths
 * (design doc's cited {@code /var/folders/.../codelearn-clone-*} example), and returning
 * those verbatim through this unauthenticated API would leak server filesystem
 * structure. Only keyword matching (never string interpolation) is allowed here; the
 * caller ({@code IndexingService}) still logs the original {@link Throwable} in full via
 * {@code log.warn}, so no debugging capability is lost — just kept server-side.
 */
final class IndexingFailureMessages {

    /** Defensive cap matching {@code repository.error_message VARCHAR(500)} (V7 migration). */
    private static final int MAX_LENGTH = 500;

    /** Cause chain traversal depth cap — a failure realistically has few wrapped layers. */
    private static final int MAX_CAUSE_DEPTH = 5;

    private static final String NOT_FOUND_OR_PRIVATE =
            "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)";
    private static final String TIMEOUT =
            "Git 클론 시간 초과 — 저장소가 너무 크거나 네트워크가 느립니다";
    private static final String NETWORK_UNREACHABLE =
            "네트워크 오류로 레포에 연결할 수 없습니다";
    private static final String FALLBACK =
            "인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.";

    private IndexingFailureMessages() {
    }

    /**
     * @return one of a small set of fixed Korean strings, never derived from
     *         {@code failure}'s own message text. Never {@code null} (falls back to
     *         {@link #FALLBACK} when nothing matches, including when {@code failure} is
     *         {@code null} or every message in its cause chain is {@code null}).
     */
    static String forFailure(Throwable failure) {
        String match = matchCauseChain(failure);
        String result = match != null ? match : FALLBACK;
        // Belt-and-braces (design §④): only fixed constants reach this point today, all
        // well under MAX_LENGTH, but this guard means a future accidental change (e.g.
        // someone appending e.getMessage()) cannot turn a bad message into a second,
        // DB-insert-level failure that masks the original pipeline exception.
        return result.length() > MAX_LENGTH ? result.substring(0, MAX_LENGTH) : result;
    }

    private static String matchCauseChain(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase();
            if (lower.contains("not found")
                    || lower.contains("terminal prompts disabled")
                    || lower.contains("authentication failed")
                    || lower.contains("could not read username")) {
                return NOT_FOUND_OR_PRIVATE;
            }
            if (lower.contains("timed out")) {
                return TIMEOUT;
            }
            if (lower.contains("could not resolve host")
                    || lower.contains("connection refused")
                    || lower.contains("network is unreachable")) {
                return NETWORK_UNREACHABLE;
            }
        }
        return null;
    }
}
