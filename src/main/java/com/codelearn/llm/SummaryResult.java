package com.codelearn.llm;

/** Result of a single file-summarization LLM call, including the token usage reported by the API. */
public record SummaryResult(String summaryText, String model, Integer inputTokens, Integer outputTokens) {
}
