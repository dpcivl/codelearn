import styles from './RequestState.module.css';

/** Plain-text loading indicator -- no spinner asset/animation library (design doc §②-2
 * "화려함 없이"). */
export function LoadingState({ label = '불러오는 중...' }: { label?: string }) {
  return <p className={styles.loading}>{label}</p>;
}

export function ErrorState({ message }: { message: string }) {
  return <p className={styles.error}>오류: {message}</p>;
}

export function EmptyState({ label }: { label: string }) {
  return <p className={styles.empty}>{label}</p>;
}
