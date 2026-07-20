package com.codelearn.indexing;

/** A single detected function/class boundary line. lineIndex is 0-based. */
record BoundaryMatch(int lineIndex, String symbolName) {
}
