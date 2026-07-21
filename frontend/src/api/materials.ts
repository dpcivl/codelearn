import { apiClient } from './client';
import type { MaterialGenerateRequest, MaterialResponse, MaterialSummaryResponse } from './types';

/** `GET /repositories/{id}/materials` -- list, no `content` field (payload-light). */
export function listMaterials(repositoryId: number): Promise<MaterialSummaryResponse[]> {
  return apiClient.get<MaterialSummaryResponse[]>(`/repositories/${repositoryId}/materials`);
}

/** `GET /repositories/{id}/materials/{materialId}` -- includes `content`. */
export function getMaterial(repositoryId: number, materialId: number): Promise<MaterialResponse> {
  return apiClient.get<MaterialResponse>(`/repositories/${repositoryId}/materials/${materialId}`);
}

/**
 * `POST /repositories/{id}/materials` -- triggers one real Sonnet generation call.
 * Callers MUST gate this behind `ConfirmDialog` (design doc §②-4 cost-trigger defense),
 * same contract as `createRepository`.
 */
export function generateMaterial(
  repositoryId: number,
  request: MaterialGenerateRequest,
): Promise<MaterialResponse> {
  return apiClient.post<MaterialResponse>(`/repositories/${repositoryId}/materials`, request);
}
