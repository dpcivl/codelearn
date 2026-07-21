import { apiClient } from './client';
import type { RepositoryCreateRequest, RepositoryResponse } from './types';

/** `GET /repositories` -- landing-screen list (`web.RepositoryController#list`). */
export function listRepositories(): Promise<RepositoryResponse[]> {
  return apiClient.get<RepositoryResponse[]>('/repositories');
}

/** `GET /repositories/{id}` -- also used for status polling (design doc §②-4). */
export function getRepository(id: number): Promise<RepositoryResponse> {
  return apiClient.get<RepositoryResponse>(`/repositories/${id}`);
}

/**
 * `POST /repositories` -- triggers real indexing (Haiku calls per file). Callers MUST
 * gate this behind `ConfirmDialog` (design doc §②-4 cost-trigger defense) -- this
 * function itself has no such guard, by design (it is the "confirmed" action).
 */
export function createRepository(request: RepositoryCreateRequest): Promise<RepositoryResponse> {
  return apiClient.post<RepositoryResponse>('/repositories', request);
}
