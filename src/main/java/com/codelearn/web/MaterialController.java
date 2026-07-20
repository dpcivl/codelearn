package com.codelearn.web;

import com.codelearn.domain.LearningMaterial;
import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.service.GenerationService;
import com.codelearn.service.MaterialNotFoundException;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.web.dto.MaterialGenerateRequest;
import com.codelearn.web.dto.MaterialResponse;
import com.codelearn.web.dto.MaterialSummaryResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Generates and reads learning materials (design §2.d/§4.ii). No business logic here —
 * validation is delegated to {@link RequestValidation}, RAG/generation orchestration to
 * {@link GenerationService}; the two read endpoints go straight to the repository (same
 * "simple reads skip the service layer" pattern {@code RepositoryController}'s
 * {@code GET /repositories/{id}} already established).
 */
@RestController
@RequestMapping("/repositories/{repositoryId}/materials")
public class MaterialController {

    private static final int MAX_SECTION_LENGTH = 256;
    private static final int MAX_MATERIAL_TYPE_LENGTH = 64;

    private final GenerationService generationService;
    private final RepositoryRepository repositoryRepository;
    private final LearningMaterialRepository learningMaterialRepository;

    public MaterialController(GenerationService generationService,
                               RepositoryRepository repositoryRepository,
                               LearningMaterialRepository learningMaterialRepository) {
        this.generationService = generationService;
        this.repositoryRepository = repositoryRepository;
        this.learningMaterialRepository = learningMaterialRepository;
    }

    @PostMapping
    public ResponseEntity<MaterialResponse> generate(@PathVariable Long repositoryId,
                                                       @RequestBody MaterialGenerateRequest request) {
        String section = RequestValidation.requireNonBlank(request.section(), "section", MAX_SECTION_LENGTH);
        String materialType = normalizeMaterialType(request.materialType());

        LearningMaterial material = generationService.generate(repositoryId, section, materialType);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(material));
    }

    @GetMapping
    public ResponseEntity<List<MaterialSummaryResponse>> list(@PathVariable Long repositoryId) {
        requireRepositoryExists(repositoryId);
        List<MaterialSummaryResponse> materials = learningMaterialRepository
                .findByRepositoryIdOrderByCreatedAtDesc(repositoryId)
                .stream()
                .map(MaterialController::toSummaryResponse)
                .toList();
        return ResponseEntity.ok(materials);
    }

    @GetMapping("/{materialId}")
    public ResponseEntity<MaterialResponse> get(@PathVariable Long repositoryId, @PathVariable Long materialId) {
        LearningMaterial material = learningMaterialRepository.findByIdAndRepositoryId(materialId, repositoryId)
                .orElseThrow(() -> new MaterialNotFoundException(materialId));
        return ResponseEntity.ok(toResponse(material));
    }

    private void requireRepositoryExists(Long repositoryId) {
        if (!repositoryRepository.existsById(repositoryId)) {
            throw new RepositoryNotFoundException(repositoryId);
        }
    }

    private static String normalizeMaterialType(String materialType) {
        if (materialType == null || materialType.isBlank()) {
            return null;
        }
        return RequestValidation.requireNonBlank(materialType, "materialType", MAX_MATERIAL_TYPE_LENGTH);
    }

    private static MaterialResponse toResponse(LearningMaterial material) {
        return new MaterialResponse(material.getId(), material.getSection(), material.getMaterialType(),
                material.getContent(), material.getModel(), material.getCreatedAt());
    }

    private static MaterialSummaryResponse toSummaryResponse(LearningMaterial material) {
        return new MaterialSummaryResponse(
                material.getId(), material.getSection(), material.getMaterialType(), material.getCreatedAt());
    }
}
