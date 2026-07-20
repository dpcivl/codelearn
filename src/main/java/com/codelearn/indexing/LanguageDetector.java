package com.codelearn.indexing;

import java.nio.file.Path;
import java.util.Map;

/**
 * Extension-based language detection. No content sniffing (linguist-style) — a new
 * dependency would be needed for that and extension mapping is sufficient for v0.
 * Files with an unrecognized extension get language=null; the chunker falls back to
 * fixed-window chunking for those.
 */
public final class LanguageDetector {

    private static final Map<String, String> EXTENSION_TO_LANGUAGE = Map.ofEntries(
            Map.entry("java", "java"),
            Map.entry("py", "python"),
            Map.entry("js", "javascript"),
            Map.entry("jsx", "javascript"),
            Map.entry("mjs", "javascript"),
            Map.entry("cjs", "javascript"),
            Map.entry("ts", "typescript"),
            Map.entry("tsx", "typescript"),
            Map.entry("go", "go"),
            Map.entry("rb", "ruby"),
            Map.entry("md", "markdown"),
            Map.entry("yml", "yaml"),
            Map.entry("yaml", "yaml"),
            Map.entry("json", "json"),
            Map.entry("sql", "sql"),
            Map.entry("kt", "kotlin"),
            Map.entry("c", "c"),
            Map.entry("h", "c"),
            Map.entry("cpp", "cpp"),
            Map.entry("hpp", "cpp"),
            Map.entry("cc", "cpp"),
            Map.entry("rs", "rust"),
            Map.entry("php", "php"),
            Map.entry("html", "html"),
            Map.entry("css", "css"),
            Map.entry("sh", "shell"));

    private LanguageDetector() {
    }

    /** Returns the detected language, or null if the extension is unrecognized. */
    public static String detect(Path relativePath) {
        String fileName = relativePath.getFileName().toString();
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == fileName.length() - 1) {
            return null;
        }
        String extension = fileName.substring(dotIndex + 1).toLowerCase(java.util.Locale.ROOT);
        return EXTENSION_TO_LANGUAGE.get(extension);
    }
}
