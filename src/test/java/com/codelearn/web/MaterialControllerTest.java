package com.codelearn.web;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.GenerationService;
import com.codelearn.service.MaterialNotFoundException;
import com.codelearn.service.NoIndexedContentException;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.service.RepositoryNotReadyException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClientException;

/**
 * REST-layer tests for POST/GET /repositories/{id}/materials... (design §2.d, Week 4b).
 * {@code GenerationService}/{@code RepositoryRepository}/{@code LearningMaterialRepository}
 * are all mocked so this is a pure web-layer test: no DB, no LLM, no RAG assembly logic
 * (that is GenerationServiceTest's job).
 */
@WebMvcTest(MaterialController.class)
class MaterialControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private GenerationService generationService;

    @MockBean
    private RepositoryRepository repositoryRepository;

    @MockBean
    private LearningMaterialRepository learningMaterialRepository;

    @Test
    void generateReturns201WithTheGeneratedMaterial() throws Exception {
        LearningMaterial material = materialWithId(1L, "How does auth work", "explainer", "Generated content.");
        when(generationService.generate(5L, "How does auth work", "explainer")).thenReturn(material);

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "How does auth work", "materialType": "explainer"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.section").value("How does auth work"))
                .andExpect(jsonPath("$.materialType").value("explainer"))
                .andExpect(jsonPath("$.content").value("Generated content."));
    }

    @Test
    void generateWithoutMaterialTypePassesNullThrough() throws Exception {
        LearningMaterial material = materialWithId(2L, "topic", null, "content");
        when(generationService.generate(eq(5L), eq("topic"), isNull())).thenReturn(material);

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.materialType").doesNotExist());
    }

    @Test
    void generateWithBlankSectionReturns400() throws Exception {
        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": ""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("section")));
    }

    // --- Gap-closing tests added by qa-tester (Week 4 audit) ---

    @Test
    void generateWithSectionOverTheMaxLengthReturns400() throws Exception {
        // RequestValidation's "exceeds max length" branch (section cap = 256) was never
        // exercised by any prior test -- only the blank branch was.
        String oversizedSection = "a".repeat(257);

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section\": \"" + oversizedSection + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("exceeds max length")));
    }

    @Test
    void generateWithMaterialTypeOverTheMaxLengthReturns400() throws Exception {
        String oversizedMaterialType = "a".repeat(65);

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"section\": \"topic\", \"materialType\": \"" + oversizedMaterialType + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("materialType")));
    }

    @Test
    void generateWithBlankStringMaterialTypeIsNormalizedToNullNotRejected() throws Exception {
        // normalizeMaterialType's own blank-check branch (distinct from an absent field,
        // which generateWithoutMaterialTypePassesNullThrough already covers) -- an
        // explicit "" must not surface as a 400, it must fall back to null.
        LearningMaterial material = materialWithId(3L, "topic", null, "content");
        when(generationService.generate(eq(5L), eq("topic"), isNull())).thenReturn(material);

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic", "materialType": ""}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.materialType").doesNotExist());
    }

    @Test
    void generateWhenRepositoryNotFoundReturns404() throws Exception {
        when(generationService.generate(999L, "topic", null))
                .thenThrow(new RepositoryNotFoundException(999L));

        mockMvc.perform(post("/repositories/999/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isNotFound());
    }

    @Test
    void generateWhenRepositoryNotReadyReturns409() throws Exception {
        when(generationService.generate(5L, "topic", null))
                .thenThrow(new RepositoryNotReadyException(5L, RepositoryStatus.INDEXING));

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("INDEXING")));
    }

    // --- generation-failure-handling.md §⑥: ApiExceptionHandler mappings for the new
    // failure-path exception types ---

    @Test
    void generateWhenNoIndexedContentReturns409WithTheRepositoryIdInTheMessage() throws Exception {
        when(generationService.generate(5L, "topic", null))
                .thenThrow(new NoIndexedContentException(5L));

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("5")));
    }

    @Test
    void generateWhenLlmUpstreamExceptionReturns502WithAFixedMessageNotTheOriginal() throws Exception {
        when(generationService.generate(5L, "topic", null))
                .thenThrow(new LlmUpstreamException(
                        "Anthropic API returned no usable text content (content had 2 block(s))",
                        "GENERATION_FAILED", "claude-sonnet-5-test", 100, 0));

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("content had 2 block"))))
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void generateWhenRestClientExceptionReturns502WithAFixedMessageNotTheOriginal() throws Exception {
        when(generationService.generate(5L, "topic", null))
                .thenThrow(new RestClientException("500 Server Error from https://api.anthropic.com/v1/messages"));

        mockMvc.perform(post("/repositories/5/materials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"section": "topic"}
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("api.anthropic.com"))))
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void listReturnsSummariesWithoutContent() throws Exception {
        when(repositoryRepository.existsById(5L)).thenReturn(true);
        LearningMaterial material = materialWithId(1L, "topic", "type", "full content here");
        when(learningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc(5L)).thenReturn(List.of(material));

        mockMvc.perform(get("/repositories/5/materials"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(1))
                .andExpect(jsonPath("$[0].section").value("topic"))
                .andExpect(jsonPath("$[0].content").doesNotExist());
    }

    @Test
    void listOnAnUnknownRepositoryReturns404() throws Exception {
        when(repositoryRepository.existsById(999L)).thenReturn(false);

        mockMvc.perform(get("/repositories/999/materials"))
                .andExpect(status().isNotFound());
    }

    @Test
    void getReturnsTheFullMaterialIncludingContent() throws Exception {
        LearningMaterial material = materialWithId(7L, "topic", "type", "full content here");
        when(learningMaterialRepository.findByIdAndRepositoryId(7L, 5L)).thenReturn(Optional.of(material));

        mockMvc.perform(get("/repositories/5/materials/7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.content").value("full content here"));
    }

    @Test
    void getReturns404WhenTheMaterialDoesNotBelongToThatRepository() throws Exception {
        when(learningMaterialRepository.findByIdAndRepositoryId(7L, 5L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/repositories/5/materials/7"))
                .andExpect(status().isNotFound());
    }

    // Exercises MaterialNotFoundException's own handler branch directly, since
    // MaterialController itself never throws it (only relevant if a future caller does).
    @Test
    void materialNotFoundExceptionMapsTo404() throws Exception {
        when(learningMaterialRepository.findByIdAndRepositoryId(7L, 5L))
                .thenThrow(new MaterialNotFoundException(7L));

        mockMvc.perform(get("/repositories/5/materials/7"))
                .andExpect(status().isNotFound());
    }

    private static LearningMaterial materialWithId(Long id, String section, String materialType, String content) {
        Repository repository = new Repository("local:material-controller-test", RepositoryStatus.READY);
        LearningMaterial material = new LearningMaterial(
                repository, section, materialType, content, new long[] {1L, 2L}, "claude-sonnet-5-test");
        ReflectionTestUtils.setField(material, "id", id);
        ReflectionTestUtils.setField(material, "createdAt", java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        return material;
    }
}
