package com.codelearn.indexing;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Regex-heuristic function/class boundary detection per language (design §2.b).
 * Deliberately simple (java.util.regex only, no AST/tree-sitter): each pattern has
 * exactly one capturing group holding the symbol name. A line matches at most one
 * pattern (first match wins) so it is not double-counted as a boundary.
 */
final class LanguageBoundaries {

    private static final Pattern JAVA_TYPE = Pattern.compile(
            "^\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*(?:public\\s+|private\\s+|protected\\s+|static\\s+|final\\s+|abstract\\s+)*"
                    + "(?:class|interface|enum|record)\\s+(\\w+)");

    private static final Pattern JAVA_METHOD = Pattern.compile(
            "^\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)*(?:public|private|protected)\\s+(?:static\\s+)?(?:final\\s+)?"
                    + "(?:synchronized\\s+)?(?:abstract\\s+)?(?:<[^>]+>\\s+)?[\\w<>\\[\\],.]+\\s+(\\w+)\\s*\\([^)]*\\)"
                    + "\\s*(?:throws\\s+[\\w,\\s.]+)?\\s*\\{?\\s*$");

    private static final Pattern PY_DEF = Pattern.compile("^\\s*(?:async\\s+)?def\\s+(\\w+)\\s*\\(");
    private static final Pattern PY_CLASS = Pattern.compile("^\\s*class\\s+(\\w+)");

    private static final Pattern JS_FUNCTION = Pattern.compile(
            "^\\s*(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?function\\s*\\*?\\s*(\\w+)\\s*\\(");
    private static final Pattern JS_CLASS = Pattern.compile("^\\s*(?:export\\s+)?(?:default\\s+)?class\\s+(\\w+)");
    private static final Pattern JS_ARROW_CONST = Pattern.compile(
            "^\\s*(?:export\\s+)?const\\s+(\\w+)\\s*=\\s*(?:async\\s*)?\\([^)]*\\)\\s*=>");

    private static final Pattern GO_FUNC = Pattern.compile("^func\\s+(?:\\([^)]*\\)\\s*)?(\\w+)\\s*\\(");
    private static final Pattern GO_TYPE = Pattern.compile("^type\\s+(\\w+)\\s+(?:struct|interface)\\b");

    private static final Pattern RUBY_DEF = Pattern.compile("^\\s*(?:def|class|module)\\s+([\\w:.!?]+)");

    private static final Map<String, List<Pattern>> PATTERNS_BY_LANGUAGE = Map.of(
            "java", List.of(JAVA_TYPE, JAVA_METHOD),
            "python", List.of(PY_DEF, PY_CLASS),
            "javascript", List.of(JS_FUNCTION, JS_CLASS, JS_ARROW_CONST),
            "typescript", List.of(JS_FUNCTION, JS_CLASS, JS_ARROW_CONST),
            "go", List.of(GO_FUNC, GO_TYPE),
            "ruby", List.of(RUBY_DEF));

    private LanguageBoundaries() {
    }

    static List<BoundaryMatch> findBoundaries(List<String> lines, String language) {
        List<Pattern> patterns = language == null ? null : PATTERNS_BY_LANGUAGE.get(language);
        if (patterns == null || patterns.isEmpty()) {
            return List.of();
        }
        List<BoundaryMatch> matches = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            for (Pattern pattern : patterns) {
                Matcher matcher = pattern.matcher(line);
                if (matcher.find()) {
                    matches.add(new BoundaryMatch(i, matcher.group(1)));
                    break;
                }
            }
        }
        return matches;
    }
}
