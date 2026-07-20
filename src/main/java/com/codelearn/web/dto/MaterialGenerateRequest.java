package com.codelearn.web.dto;

/**
 * {@code POST /repositories/{id}/materials} request body (design §2.d). {@code section}
 * is required (the topic to generate a material for). {@code materialType} is optional
 * free text (design §2.d — deliberately not a fixed enum; nothing consumes its value
 * beyond inserting it into the generation prompt, so a type hierarchy would be
 * premature).
 */
public record MaterialGenerateRequest(String section, String materialType) {
}
