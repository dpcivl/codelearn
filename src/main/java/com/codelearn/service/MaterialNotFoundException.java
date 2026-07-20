package com.codelearn.service;

/**
 * No {@code learning_material} row exists for the requested (repositoryId, materialId)
 * pair. Mapped to a 404 response by {@code web.ApiExceptionHandler}.
 */
public class MaterialNotFoundException extends RuntimeException {

    public MaterialNotFoundException(Long materialId) {
        super("No material found with id " + materialId);
    }
}
