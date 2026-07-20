package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ChunkerTest {

    private final Chunker chunker = new Chunker();

    @Test
    void structuralChunkingSplitsJavaFileOnMethodBoundaries() {
        String content = """
                package sample;

                public class Calculator {

                    public int add(int a, int b) {
                        return a + b;
                    }

                    public int subtract(int a, int b) {
                        return a - b;
                    }
                }
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "java");

        // Small file: everything stays merged into a single chunk (target size not reached),
        // but the class boundary is still recognized as the chunk's symbol.
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("Calculator");
        assertThat(chunks.get(0).content()).contains("add").contains("subtract");
    }

    @Test
    void structuralChunkingCutsAtNextBoundaryOnceTargetSizeReached() {
        // Build a Java class with several large methods so the merged chunk crosses the
        // ~150 line / ~2000 char target before the *next* method boundary is met.
        StringBuilder src = new StringBuilder("public class Big {\n");
        for (int m = 0; m < 4; m++) {
            src.append("    public void method").append(m).append("() {\n");
            for (int line = 0; line < 60; line++) {
                src.append("        int x").append(line).append(" = ").append(line).append(";\n");
            }
            src.append("    }\n");
        }
        src.append("}\n");

        List<ChunkResult> chunks = chunker.chunk(src.toString(), "java");

        assertThat(chunks.size()).isGreaterThan(1);
        // Every chunk boundary should land exactly on a method/class declaration line.
        for (ChunkResult chunk : chunks) {
            assertThat(chunk.content().stripLeading()).matches("(?s)^(public class Big \\{|public void method\\d\\(\\) \\{).*");
        }
        // No line is lost or duplicated: chunks are contiguous and cover the whole file.
        int expectedStart = 1;
        for (ChunkResult chunk : chunks) {
            assertThat(chunk.startLine()).isEqualTo(expectedStart);
            expectedStart = chunk.endLine() + 1;
        }
    }

    @Test
    void fallsBackToFixedWindowWhenLanguageIsUnrecognized() {
        String content = IntStream.rangeClosed(1, 250)
                .mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n"));

        List<ChunkResult> chunks = chunker.chunk(content, null);

        assertThat(chunks).isNotEmpty();
        for (ChunkResult chunk : chunks) {
            assertThat(chunk.symbolName()).isNull();
        }
        // Fixed window is 100 lines with 10-line overlap: verify contiguous coverage.
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(250);
    }

    @Test
    void fallsBackToFixedWindowWhenNoBoundariesFoundInRecognizedLanguage() {
        // Valid "java" language, but content has no class/method declarations at all.
        String content = "int x = 1;\nint y = 2;\nint z = x + y;\n";

        List<ChunkResult> chunks = chunker.chunk(content, "java");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isNull();
        assertThat(chunks.get(0).content()).isEqualTo(content.strip());
    }

    @Test
    void emptyContentProducesNoChunks() {
        assertThat(chunker.chunk("", "java")).isEmpty();
    }

    @Test
    void pythonDefAndClassBoundariesAreDetected() {
        String content = """
                def add(a, b):
                    return a + b


                class MathHelper:
                    def double(self, value):
                        return value * 2
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "python");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("add");
    }

    // --- Gap-closing tests added by qa-tester: the JS/Go/Ruby regex boundary patterns in
    // LanguageBoundaries were only ever exercised incidentally (via app.js in the
    // IndexingServiceTest sample repo, with no assertion on the resulting symbolName) —
    // never actually verified at the Chunker level. ---

    @Test
    void javascriptFunctionAndArrowBoundariesAreDetected() {
        String content = """
                function greet(name) {
                    return "hello " + name;
                }

                const farewell = (name) => {
                    return "bye " + name;
                };
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "javascript");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("greet");
        assertThat(chunks.get(0).content()).contains("greet").contains("farewell");
    }

    @Test
    void goFuncAndTypeBoundariesAreDetected() {
        String content = """
                package main

                type Server struct {
                    Addr string
                }

                func (s *Server) Start() error {
                    return nil
                }
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "go");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("Server");
        assertThat(chunks.get(0).content()).contains("Start");
    }

    @Test
    void rubyDefClassBoundariesAreDetected() {
        String content = """
                class Greeter
                  def hello(name)
                    "hi #{name}"
                  end
                end
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "ruby");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("Greeter");
    }

    @Test
    void unicodeAndMultibyteContentIsPreservedWithoutCorruption() {
        String content = """
                // 한글 emoji 🎉 multibyte comment
                public class Greeting {
                    public String hello() { return "안녕 🎉"; }
                }
                """;

        List<ChunkResult> chunks = chunker.chunk(content, "java");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("Greeting");
        assertThat(chunks.get(0).content()).contains("한글").contains("🎉");
    }

    @Test
    void singleOversizedFunctionBodyIsNeverSplitBeforeTheNextBoundary() {
        // A function body alone (400 lines) far exceeds the ~150-line/~2000-char target,
        // and there is no other boundary after it starts (the class declaration is
        // already consumed as the chunk's preamble symbol) — so per the "cut only at
        // reachedTarget AND nextLineIsBoundary" rule, the whole method must stay in ONE
        // chunk rather than being cut mid-body at an arbitrary line.
        StringBuilder src = new StringBuilder("public class Big {\n");
        src.append("    public void hugeMethod() {\n");
        for (int i = 0; i < 400; i++) {
            src.append("        int x").append(i).append(" = ").append(i).append(";\n");
        }
        src.append("    }\n");
        src.append("}\n");

        List<ChunkResult> chunks = chunker.chunk(src.toString(), "java");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbolName()).isEqualTo("Big");
        assertThat(chunks.get(0).content()).contains("x0").contains("x399");
    }

    @Test
    void fileSmallerThanFallbackWindowProducesOneChunkCoveringWholeFile() {
        String content = "a\nb\nc\n";

        List<ChunkResult> chunks = chunker.chunk(content, null);

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(3);
    }

    @Test
    void fixedWindowFallbackHasExactlyTenLineOverlapBetweenConsecutiveChunks() {
        String content = IntStream.rangeClosed(1, 250)
                .mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n"));

        List<ChunkResult> chunks = chunker.chunk(content, null);

        assertThat(chunks.size()).isGreaterThan(1);
        for (int i = 0; i + 1 < chunks.size(); i++) {
            assertThat(chunks.get(i + 1).startLine())
                    .as("chunk %d should start exactly 10 lines before chunk %d ends", i + 1, i)
                    .isEqualTo(chunks.get(i).endLine() - 9);
        }
    }
}
