package com.codelearn.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the `codelearn.indexing.async.*` settings from application.yml — the bounded
 * thread pool that backs {@link AsyncIndexingRunner} (design doc
 * week4-generation-async.md §2.c). Deliberately small/conservative defaults (no load
 * testing has happened yet, same "be honest that this is a guess" stance as
 * {@link com.codelearn.llm.AnthropicProperties}'s timeout defaults): a low ceiling on
 * concurrent indexing runs limits concurrent Hikari connection usage and concurrent
 * Anthropic/Voyage spend as a side effect, on top of its primary purpose of bounding
 * background-thread usage.
 */
@Component
@ConfigurationProperties(prefix = "codelearn.indexing.async")
public class IndexingAsyncProperties {

    private int corePoolSize = 2;
    private int maxPoolSize = 3;
    private int queueCapacity = 10;

    public int getCorePoolSize() {
        return corePoolSize;
    }

    public void setCorePoolSize(int corePoolSize) {
        this.corePoolSize = corePoolSize;
    }

    public int getMaxPoolSize() {
        return maxPoolSize;
    }

    public void setMaxPoolSize(int maxPoolSize) {
        this.maxPoolSize = maxPoolSize;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }
}
