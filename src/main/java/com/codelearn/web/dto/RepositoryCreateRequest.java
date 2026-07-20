package com.codelearn.web.dto;

/**
 * {@code POST /repositories} request body (design §2.d). {@code identifier} is optional —
 * when blank, the controller derives it from {@code sourceType}/{@code location} using the
 * same conventions {@code GitCloneSource.identifierFor}/{@code LocalPathSource.identifierFor}
 * already established (W2/W3). {@code sourceType} is a case-insensitive
 * {@link RepositorySourceType} name ("LOCAL" or "GIT"). {@code location} is a git URL for
 * GIT, or a local filesystem path for LOCAL.
 */
public record RepositoryCreateRequest(String identifier, String sourceType, String location) {
}
