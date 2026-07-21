import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ConfirmDialog } from './ConfirmDialog';

// Gap-closing tests (qa-tester, Week 6 audit). NOTE for agent-a-coder: this component's
// own doc comment already claims "the two smoke tests in `ConfirmDialog.test.tsx` pin
// exactly that contract" -- but no such file existed anywhere in the repo before this
// audit. `ConfirmDialog` was only ever exercised indirectly through
// `RepositoryListPage.test.tsx`'s registration-gate tests, which cover the "confirm
// only fires the real call after an explicit click" contract for ONE call site, but
// never the dialog's own cancel/overlay-click/XSS-escaping behavior in isolation --
// please correct or remove that stale comment.
describe('ConfirmDialog', () => {
  const baseProps = {
    title: '레포 등록 확인',
    warning: '경고: 이 작업은 실비용이 발생합니다.',
    confirmLabel: '등록 (실비용 발생)',
  };

  it('renders the title, warning text, and confirm label passed in as props', () => {
    render(<ConfirmDialog {...baseProps} onConfirm={vi.fn()} onCancel={vi.fn()} />);

    expect(screen.getByText('레포 등록 확인')).toBeInTheDocument();
    expect(screen.getByText('경고: 이 작업은 실비용이 발생합니다.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '등록 (실비용 발생)' })).toBeInTheDocument();
  });

  it('calls onConfirm exactly once when the confirm button is clicked, and never calls onCancel', () => {
    const onConfirm = vi.fn();
    const onCancel = vi.fn();
    render(<ConfirmDialog {...baseProps} onConfirm={onConfirm} onCancel={onCancel} />);

    fireEvent.click(screen.getByRole('button', { name: baseProps.confirmLabel }));

    expect(onConfirm).toHaveBeenCalledTimes(1);
    expect(onCancel).not.toHaveBeenCalled();
  });

  it('calls onCancel when the "취소" button is clicked, and never calls onConfirm', () => {
    const onConfirm = vi.fn();
    const onCancel = vi.fn();
    render(<ConfirmDialog {...baseProps} onConfirm={onConfirm} onCancel={onCancel} />);

    fireEvent.click(screen.getByRole('button', { name: '취소' }));

    expect(onCancel).toHaveBeenCalledTimes(1);
    expect(onConfirm).not.toHaveBeenCalled();
  });

  it('calls onCancel when the overlay outside the dialog box is clicked', () => {
    const onCancel = vi.fn();
    render(<ConfirmDialog {...baseProps} onConfirm={vi.fn()} onCancel={onCancel} />);

    fireEvent.click(screen.getByRole('presentation'));

    expect(onCancel).toHaveBeenCalledTimes(1);
  });

  it('does NOT call onCancel when clicking inside the dialog box itself (event must not bubble to the overlay)', () => {
    const onCancel = vi.fn();
    render(<ConfirmDialog {...baseProps} onConfirm={vi.fn()} onCancel={onCancel} />);

    fireEvent.click(screen.getByRole('alertdialog'));

    expect(onCancel).not.toHaveBeenCalled();
  });

  it('is exposed as an accessible alertdialog with aria-modal for screen readers', () => {
    render(<ConfirmDialog {...baseProps} onConfirm={vi.fn()} onCancel={vi.fn()} />);

    const dialog = screen.getByRole('alertdialog');
    expect(dialog).toHaveAttribute('aria-modal', 'true');
    expect(dialog).toHaveAttribute('aria-labelledby', 'confirm-dialog-title');
  });

  it('renders script-like warning text as inert text, not as an executable DOM node (XSS check)', () => {
    const payload = '<script>window.__xss_triggered = true</script>';
    render(<ConfirmDialog {...baseProps} warning={payload} onConfirm={vi.fn()} onCancel={vi.fn()} />);

    // React escapes text children by default -- the payload should show up verbatim as
    // text content, and no <script> element should ever land in the DOM as a result.
    expect(screen.getByText(payload)).toBeInTheDocument();
    expect(document.querySelectorAll('script')).toHaveLength(0);
    expect((window as unknown as { __xss_triggered?: boolean }).__xss_triggered).toBeUndefined();
  });
});
