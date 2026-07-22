import { apiClient } from './client';
import type { GenerationEstimateResponse } from './types';

/**
 * `GET /repositories/{id}/generation-estimate` -- worst-case cost ceiling for one
 * generation call on this repository (design doc generation-cost-estimate.md §②). Purely
 * a read against already-stored data (no LLM/embedding call on the backend side either) --
 * safe to call once per page load, no `ConfirmDialog` gating needed (unlike
 * `createRepository`/`generateMaterial`, this never triggers real spend by itself).
 */
export function getGenerationEstimate(repositoryId: number): Promise<GenerationEstimateResponse> {
  return apiClient.get<GenerationEstimateResponse>(`/repositories/${repositoryId}/generation-estimate`);
}
