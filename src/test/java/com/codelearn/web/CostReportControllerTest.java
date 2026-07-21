package com.codelearn.web;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codelearn.service.CostReportService;
import com.codelearn.service.RepositoryNotFoundException;
import com.codelearn.web.dto.CostBucket;
import com.codelearn.web.dto.CostReportResponse;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * REST-layer tests for GET /reports/cost and GET /repositories/{id}/cost (design doc
 * week6-cost-report.md §⑥.3). {@code CostReportService} is mocked -- no DB, no LLM, pure
 * web-layer test, same pattern as {@code MaterialControllerTest}.
 */
@WebMvcTest(CostReportController.class)
class CostReportControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private CostReportService costReportService;

    @Test
    void globalReportReturns200WithTheExpectedFields() throws Exception {
        CostReportResponse response = new CostReportResponse(
                null, 2L, 23L, new BigDecimal("3.040000"), 0L,
                List.of(), List.of(),
                new CostBucket(List.of("FILE_SUMMARY"), 15L, new BigDecimal("2.200000")),
                new CostBucket(List.of("GENERATION"), 8L, new BigDecimal("0.840000")),
                new CostBucket(List.of(), 0L, null),
                4L, new BigDecimal("0.210000"));
        when(costReportService.buildGlobalReport()).thenReturn(response);

        mockMvc.perform(get("/reports/cost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repositoryId").doesNotExist())
                .andExpect(jsonPath("$.repositoryCount").value(2))
                .andExpect(jsonPath("$.totalCalls").value(23))
                .andExpect(jsonPath("$.totalEstimatedCostUsd").value(3.04))
                .andExpect(jsonPath("$.unpricedCallCount").value(0))
                .andExpect(jsonPath("$.indexing.calls").value(15))
                .andExpect(jsonPath("$.generation.calls").value(8))
                .andExpect(jsonPath("$.failed.calls").value(0))
                .andExpect(jsonPath("$.avgGenerationCostPerMaterialUsd").value(0.21));
    }

    @Test
    void repositoryReportForAnExistingRepositoryReturns200() throws Exception {
        CostReportResponse response = new CostReportResponse(
                5L, null, 1L, new BigDecimal("0.100000"), 0L,
                List.of(), List.of(),
                new CostBucket(List.of(), 0L, null),
                new CostBucket(List.of("GENERATION"), 1L, new BigDecimal("0.100000")),
                new CostBucket(List.of(), 0L, null),
                1L, new BigDecimal("0.100000"));
        when(costReportService.buildRepositoryReport(5L)).thenReturn(response);

        mockMvc.perform(get("/repositories/5/cost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repositoryId").value(5))
                .andExpect(jsonPath("$.repositoryCount").doesNotExist())
                .andExpect(jsonPath("$.materialCount").value(1));
    }

    @Test
    void repositoryReportSurfacesTheFailedBucketWhenThereAreFailedCalls() throws Exception {
        // design doc cost-report-failed-bucket.md §②B -- the whole point of the new field
        // is that it is visible in the JSON response, not just computed internally.
        CostReportResponse response = new CostReportResponse(
                6L, null, 3L, new BigDecimal("0.150000"), 0L,
                List.of(), List.of(),
                new CostBucket(List.of(), 0L, null),
                new CostBucket(List.of("GENERATION"), 1L, new BigDecimal("0.100000")),
                new CostBucket(List.of("QUERY_EMBEDDING_FAILED"), 2L, new BigDecimal("0.050000")),
                1L, new BigDecimal("0.100000"));
        when(costReportService.buildRepositoryReport(6L)).thenReturn(response);

        mockMvc.perform(get("/repositories/6/cost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.failed.purposes[0]").value("QUERY_EMBEDDING_FAILED"))
                .andExpect(jsonPath("$.failed.calls").value(2))
                .andExpect(jsonPath("$.failed.costUsd").value(0.05));
    }

    @Test
    void globalReportWithNoDataYetRendersNullMonetaryFieldsAsJsonNullNotZero() throws Exception {
        CostReportResponse response = new CostReportResponse(
                null, 0L, 0L, null, 0L,
                List.of(), List.of(),
                new CostBucket(List.of(), 0L, null),
                new CostBucket(List.of(), 0L, null),
                new CostBucket(List.of(), 0L, null),
                0L, null);
        when(costReportService.buildGlobalReport()).thenReturn(response);

        mockMvc.perform(get("/reports/cost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCalls").value(0))
                .andExpect(jsonPath("$.totalEstimatedCostUsd").doesNotExist())
                .andExpect(jsonPath("$.unpricedCallCount").value(0))
                .andExpect(jsonPath("$.byPurpose").isArray())
                .andExpect(jsonPath("$.byPurpose").isEmpty())
                .andExpect(jsonPath("$.byModel").isEmpty())
                .andExpect(jsonPath("$.indexing.costUsd").doesNotExist())
                .andExpect(jsonPath("$.generation.costUsd").doesNotExist())
                .andExpect(jsonPath("$.materialCount").value(0))
                .andExpect(jsonPath("$.avgGenerationCostPerMaterialUsd").doesNotExist());
    }

    @Test
    void repositoryReportWithNoMaterialsYetRendersNullAverageInJson() throws Exception {
        CostReportResponse response = new CostReportResponse(
                5L, null, 2L, new BigDecimal("0.200000"), 0L,
                List.of(), List.of(),
                new CostBucket(List.of(), 0L, null),
                new CostBucket(List.of("GENERATION"), 2L, new BigDecimal("0.200000")),
                new CostBucket(List.of(), 0L, null),
                0L, null);
        when(costReportService.buildRepositoryReport(5L)).thenReturn(response);

        mockMvc.perform(get("/repositories/5/cost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.generation.calls").value(2))
                .andExpect(jsonPath("$.materialCount").value(0))
                .andExpect(jsonPath("$.avgGenerationCostPerMaterialUsd").doesNotExist());
    }

    @Test
    void repositoryReportForAnUnknownRepositoryReturns404() throws Exception {
        when(costReportService.buildRepositoryReport(999L)).thenThrow(new RepositoryNotFoundException(999L));

        mockMvc.perform(get("/repositories/999/cost"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("999")));
    }
}
