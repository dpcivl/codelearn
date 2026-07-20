/**
 * Repository source acquisition, file collection, language detection, and chunking —
 * all landed in Week 2. Week 3's hierarchical (module/repo-level) summary orchestration
 * lives in {@code com.codelearn.service} ({@code IndexingService}), not here: it operates
 * on already-collected {@code source_file}/{@code file_summary} rows, not on the
 * filesystem, so it did not fit this package's "read from disk" scope.
 */
package com.codelearn.indexing;
