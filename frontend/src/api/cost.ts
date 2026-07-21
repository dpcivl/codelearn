import { apiClient } from './client';
import type { CostReportResponse } from './types';

/** `GET /repositories/{id}/cost` -- repository-detail cost card (design doc §②-4). */
export function getRepositoryCost(repositoryId: number): Promise<CostReportResponse> {
  return apiClient.get<CostReportResponse>(`/repositories/${repositoryId}/cost`);
}

/**
 * Formats a `CostReportResponse` money field for display. `null` means "every call in
 * this bucket is unpriced" (`web.dto` Javadoc), never "zero" -- shown as an explicit
 * dash so it is not misread as "this cost nothing".
 */
export function formatUsd(amount: number | string | null): string {
  if (amount === null || amount === undefined) {
    return '—';
  }
  const numeric = typeof amount === 'string' ? Number.parseFloat(amount) : amount;
  if (Number.isNaN(numeric)) {
    return '—';
  }
  return `$${numeric.toFixed(4)}`;
}
