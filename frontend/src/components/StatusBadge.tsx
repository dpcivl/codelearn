import type { RepositoryStatus } from '../api/types';
import styles from './StatusBadge.module.css';

// READY=green, INDEXING/PENDING=yellow, FAILED=red (task spec). PENDING shares
// INDEXING's styling -- both mean "not usable yet, no user action needed" from a status
// color's point of view; a fourth color for a very short-lived state would be noise.
const STYLE_BY_STATUS: Record<RepositoryStatus, string> = {
  READY: styles.ready,
  INDEXING: styles.indexing,
  PENDING: styles.indexing,
  FAILED: styles.failed,
};

export function StatusBadge({ status }: { status: RepositoryStatus }) {
  return <span className={`${styles.badge} ${STYLE_BY_STATUS[status]}`}>{status}</span>;
}
