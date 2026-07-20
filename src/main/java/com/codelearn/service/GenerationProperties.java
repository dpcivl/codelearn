package com.codelearn.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the {@code codelearn.generation.*} settings from application.yml (design doc
 * week4-generation-async.md §2.b/§3). {@code topK} bounds how many RAG chunks are
 * retrieved (and therefore how many source-text tokens enter the Sonnet prompt) per
 * generation request — a small, unmeasured starting value (design R2 cost defense),
 * intended to be tuned after real-repo generation quality is observed.
 */
@Component
@ConfigurationProperties(prefix = "codelearn.generation")
public class GenerationProperties {

    private int topK = 8;

    public int getTopK() {
        return topK;
    }

    public void setTopK(int topK) {
        this.topK = topK;
    }
}
