package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class LanguageDetectorTest {

    @Test
    void detectsCommonLanguagesByExtension() {
        assertThat(LanguageDetector.detect(Path.of("Main.java"))).isEqualTo("java");
        assertThat(LanguageDetector.detect(Path.of("script.py"))).isEqualTo("python");
        assertThat(LanguageDetector.detect(Path.of("app.js"))).isEqualTo("javascript");
        assertThat(LanguageDetector.detect(Path.of("component.tsx"))).isEqualTo("typescript");
        assertThat(LanguageDetector.detect(Path.of("main.go"))).isEqualTo("go");
        assertThat(LanguageDetector.detect(Path.of("model.rb"))).isEqualTo("ruby");
        assertThat(LanguageDetector.detect(Path.of("README.md"))).isEqualTo("markdown");
    }

    @Test
    void isCaseInsensitiveOnExtension() {
        assertThat(LanguageDetector.detect(Path.of("Main.JAVA"))).isEqualTo("java");
    }

    @Test
    void returnsNullForUnknownOrMissingExtension() {
        assertThat(LanguageDetector.detect(Path.of("config.txt"))).isNull();
        assertThat(LanguageDetector.detect(Path.of("Makefile"))).isNull();
        assertThat(LanguageDetector.detect(Path.of("noext."))).isNull();
    }
}
