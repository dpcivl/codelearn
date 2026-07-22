// Mirrors the REST DTOs in `com.codelearn.web.dto` field-for-field (design doc
// week6-frontend-react.md §②-1 "REST DTO를 프론트에서 타입으로 따라가면 필드명 오타 같은
// 소비 버그를 빌드 타임에 잡는다"). Do not add fields the backend does not actually send --
// these types exist to catch drift, not to speculatively describe a bigger API.

export type RepositoryStatus = 'PENDING' | 'INDEXING' | 'READY' | 'FAILED';

/**
 * `web.dto.RepositoryResponse`. `errorMessage` (Week 6, design doc
 * week6-indexing-status.md §②A) is a fixed, pre-sanitized Korean sentence -- non-null
 * only while `status === 'FAILED'` (backend write-time invariant, not re-checked here).
 */
export interface RepositoryResponse {
  id: number;
  identifier: string;
  status: RepositoryStatus;
  lastIndexedAt: string | null;
  errorMessage: string | null;
}

/**
 * `web.dto.IndexingProgressResponse` -- `GET /repositories/{id}/progress` (design doc
 * week6-indexing-status.md §②B). Deliberately no percent/denominator field -- see the
 * backend DTO's own Javadoc for why.
 */
export interface IndexingProgressResponse {
  repositoryId: number;
  status: RepositoryStatus;
  phase: 'COLLECTING' | 'SUMMARIZING' | 'EMBEDDING' | 'FINALIZING' | null;
  filesCollected: number;
  filesSummarized: number;
  chunksTotal: number;
  chunksEmbedded: number;
  lastActivityAt: string | null;
  /** Indexing UX slice (design doc indexing-ux-elapsed.md §②B) -- when the current
   * indexing run was reserved, or `null` if this repository has never been (re)indexed
   * since the field was introduced. Powers the live elapsed-time counter (no ETA). */
  indexingStartedAt: string | null;
}

/** `web.dto.RepositoryCreateRequest`. */
export interface RepositoryCreateRequest {
  identifier?: string;
  sourceType: 'GIT' | 'LOCAL';
  location: string;
}

/** `web.dto.MaterialSummaryResponse` (list item -- no `content`, design §②-4). */
export interface MaterialSummaryResponse {
  id: number;
  section: string;
  materialType: string | null;
  createdAt: string;
}

/** `web.dto.MaterialResponse` (single-material detail, includes `content`). */
export interface MaterialResponse {
  id: number;
  section: string;
  materialType: string | null;
  content: string;
  model: string;
  createdAt: string;
}

/** `web.dto.MaterialGenerateRequest`. */
export interface MaterialGenerateRequest {
  section: string;
  materialType?: string;
}

/**
 * `web.dto.FeatureSectionResponse` -- `GET /repositories/{id}/sections` list item (design
 * doc week6-feature-sections.md §②F). Replaces the earlier week6-generation-ux.md draft's
 * plain `string[]` of module paths.
 */
export interface FeatureSectionResponse {
  label: string;
  description: string | null;
}

// BigDecimal fields (design doc §②-4 note): Jackson serializes java.math.BigDecimal as a
// plain JSON number by default, but the exact decimal-place count is not a frontend
// contract worth hardcoding -- typed as `number | string | null` and always run through
// `formatUsd` (api/cost.ts) rather than interpolated directly.
type UsdAmount = number | string | null;

/** `web.dto.PurposeCostItem`. */
export interface PurposeCostItem {
  purpose: string;
  calls: number;
  inputTokens: number;
  outputTokens: number;
  costUsd: UsdAmount;
}

/** `web.dto.ModelCostItem`. */
export interface ModelCostItem {
  model: string;
  calls: number;
  costUsd: UsdAmount;
}

/** `web.dto.CostBucket`. */
export interface CostBucket {
  purposes: string[];
  calls: number;
  costUsd: UsdAmount;
}

/**
 * `web.dto.CostReportResponse`. `BigDecimal` fields are serialized as JSON numbers by
 * Jackson but consumed here as `string | number` and formatted defensively (see
 * `formatUsd` in `api/cost.ts`) -- never assume a fixed decimal-place count.
 *
 * `failed` (design doc cost-report-failed-bucket.md §②B) -- cost spent with no usable
 * material produced (every `llm_call_log` row whose purpose ends in `_FAILED`). Already
 * folded into `totalEstimatedCostUsd`; broken out here so it can be shown on its own.
 */
export interface CostReportResponse {
  repositoryId: number | null;
  repositoryCount: number | null;
  totalCalls: number;
  totalEstimatedCostUsd: UsdAmount;
  unpricedCallCount: number;
  byPurpose: PurposeCostItem[];
  byModel: ModelCostItem[];
  indexing: CostBucket;
  generation: CostBucket;
  failed: CostBucket;
  materialCount: number;
  avgGenerationCostPerMaterialUsd: UsdAmount;
}

/**
 * `web.dto.GenerationEstimateResponse` -- `GET /repositories/{id}/generation-estimate`
 * (design doc generation-cost-estimate.md §②). A worst-case ceiling (never exceeded by
 * the real generation call), NOT an average and NOT `CostReportResponse`'s measured
 * spend -- kept as a fully separate type on purpose (design §③).
 */
export interface GenerationEstimateResponse {
  repositoryId: number;
  model: string;
  topK: number;
  maxInputTokens: number;
  maxOutputTokens: number;
  maxEstimatedCostUsd: UsdAmount;
}

/** Shape of `web.ApiExceptionHandler`'s `Map.of("error", ...)` bodies. */
export interface ApiErrorBody {
  error: string;
}
