import { apiClient } from './client';
import type {
  FeatureSectionResponse,
  IndexingProgressResponse,
  RepositoryCreateRequest,
  RepositoryResponse,
} from './types';

/** `GET /repositories` -- landing-screen list (`web.RepositoryController#list`). */
export function listRepositories(): Promise<RepositoryResponse[]> {
  return apiClient.get<RepositoryResponse[]>('/repositories');
}

/** `GET /repositories/{id}` -- also used for status polling (design doc §②-4). */
export function getRepository(id: number): Promise<RepositoryResponse> {
  return apiClient.get<RepositoryResponse>(`/repositories/${id}`);
}

/**
 * `GET /repositories/{id}/progress` -- INDEXING-progress heartbeat (design doc
 * week6-indexing-status.md §②B). Callers should only poll this while `status` is
 * PENDING/INDEXING (same gate the page already applies to `getRepository` polling).
 */
export function getRepositoryProgress(id: number): Promise<IndexingProgressResponse> {
  return apiClient.get<IndexingProgressResponse>(`/repositories/${id}/progress`);
}

/**
 * `GET /repositories/{id}/sections` -- candidate section (feature label + description)
 * list for the generation form (design doc week6-feature-sections.md §②F, evolving
 * week6-generation-ux.md §②A's original module-path version). An empty array is a normal
 * response (repo not READY yet / no repo summary yet), not an error. Note: unlike most
 * other GETs in this API, the *first* call for a given repository may trigger a one-time
 * server-side LLM backfill (design doc's "구현 승인 addendum") -- still idempotent and safe
 * to call repeatedly from the frontend's perspective (no extra cost after the first call).
 */
export function getRepositorySections(id: number): Promise<FeatureSectionResponse[]> {
  return apiClient.get<FeatureSectionResponse[]>(`/repositories/${id}/sections`);
}

/**
 * `POST /repositories` -- triggers real indexing (Haiku calls per file). Callers MUST
 * gate this behind `ConfirmDialog` (design doc §②-4 cost-trigger defense) -- this
 * function itself has no such guard, by design (it is the "confirmed" action).
 */
export function createRepository(request: RepositoryCreateRequest): Promise<RepositoryResponse> {
  return apiClient.post<RepositoryResponse>('/repositories', request);
}

/**
 * `DELETE /repositories/{id}` -- hard-deletes the repository and (via DB cascade) every
 * derived row: indexed files/chunks/summaries, learning materials, feature sections, and
 * LLM call log rows (design doc repository-deletion.md §②A/C). No LLM cost -- this is
 * plain data deletion, not gated by `ConfirmDialog`'s "실비용 발생" wording, but callers
 * MUST still confirm first given it is irreversible (design §②E). Rejected with a 409
 * `ApiError` while the repository is PENDING/INDEXING (design §②B).
 */
export function deleteRepository(id: number): Promise<void> {
  return apiClient.delete<void>(`/repositories/${id}`);
}
