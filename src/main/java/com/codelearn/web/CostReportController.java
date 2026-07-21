package com.codelearn.web;

import com.codelearn.service.CostReportService;
import com.codelearn.web.dto.CostReportResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only DB-aggregate cost report (design doc week6-cost-report.md §2). No business
 * logic here — both endpoints just forward to {@link CostReportService}, same "thin
 * controller" pattern {@code RepositoryController}/{@code MaterialController} already
 * established. Zero new LLM calls; this only reads {@code llm_call_log}/{@code
 * learning_material} rows already written by the indexing/generation flows.
 */
@RestController
public class CostReportController {

    private final CostReportService costReportService;

    public CostReportController(CostReportService costReportService) {
        this.costReportService = costReportService;
    }

    /** Aggregated across every repository. */
    @GetMapping("/reports/cost")
    public ResponseEntity<CostReportResponse> globalReport() {
        return ResponseEntity.ok(costReportService.buildGlobalReport());
    }

    /** Scoped to one repository; 404 via {@code RepositoryNotFoundException} if it does not exist. */
    @GetMapping("/repositories/{id}/cost")
    public ResponseEntity<CostReportResponse> repositoryReport(@PathVariable Long id) {
        return ResponseEntity.ok(costReportService.buildRepositoryReport(id));
    }
}
