import styles from './ConfirmDialog.module.css';

export interface ConfirmDialogProps {
  title: string;
  /** Real-cost warning text, e.g. "인덱싱은 파일당 Haiku 호출 비용이 실제로 발생합니다." */
  warning: string;
  confirmLabel: string;
  onConfirm: () => void;
  onCancel: () => void;
}

/**
 * Reusable "are you sure -- this costs real money" gate (design doc
 * week6-frontend-react.md §②-4/⑥). Every action that triggers a real LLM call
 * (repository registration -> indexing, material generation) MUST route through this
 * component rather than firing its `POST` directly -- `ConfirmDialog.test.tsx` pins this
 * component's own confirm/cancel/overlay/XSS behavior in isolation, and each call site's
 * page test (e.g. `RepositoryDetailPage.test.tsx`'s "material-generation confirm gate")
 * pins that the real API call only fires after an explicit confirm click.
 */
export function ConfirmDialog({ title, warning, confirmLabel, onConfirm, onCancel }: ConfirmDialogProps) {
  return (
    <div className={styles.overlay} role="presentation" onClick={onCancel}>
      <div
        className={styles.dialog}
        role="alertdialog"
        aria-modal="true"
        aria-labelledby="confirm-dialog-title"
        onClick={(event) => event.stopPropagation()}
      >
        <h3 id="confirm-dialog-title" className={styles.title}>
          {title}
        </h3>
        <p className={styles.warning}>{warning}</p>
        <div className={styles.actions}>
          <button type="button" className={styles.cancelButton} onClick={onCancel}>
            취소
          </button>
          <button type="button" className={styles.confirmButton} onClick={onConfirm}>
            {confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}
