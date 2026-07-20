package com.codelearn.domain;

/** Indexing lifecycle of a repository. Stored as varchar (see repository CHECK constraint). */
public enum RepositoryStatus {
    PENDING,
    INDEXING,
    READY,
    FAILED
}
