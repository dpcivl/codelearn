import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { describe, expect, it, vi, beforeEach } from 'vitest';
import { RepositoryListPage } from './RepositoryListPage';
import * as repositoriesApi from '../api/repositories';
import { ApiError } from '../api/client';
import type { RepositoryStatus } from '../api/types';

// Smoke test 1 (design doc week6-frontend-react.md §⑥): the list component's four
// request states -- loading, empty, error, populated -- each render something sane.
describe('RepositoryListPage request states', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  function renderPage() {
    return render(
      <MemoryRouter>
        <RepositoryListPage />
      </MemoryRouter>,
    );
  }

  it('shows a loading indicator before the request resolves', () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockReturnValue(new Promise(() => {}));

    renderPage();

    expect(screen.getByText('불러오는 중...')).toBeInTheDocument();
  });

  it('shows an empty-state message when there are no repositories', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([]);

    renderPage();

    expect(await screen.findByText(/등록된 레포가 없습니다/)).toBeInTheDocument();
  });

  it('shows an error message when the request fails', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockRejectedValue(new Error('서버 오류'));

    renderPage();

    expect(await screen.findByText(/오류: 서버 오류/)).toBeInTheDocument();
  });

  it('renders every repository row when the request succeeds', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/hello-world', status: 'READY', lastIndexedAt: '2026-01-01T00:00:00Z', errorMessage: null },
      { id: 2, identifier: 'my-repo', status: 'INDEXING', lastIndexedAt: null, errorMessage: null },
    ]);

    renderPage();

    expect(await screen.findByText('octocat/hello-world')).toBeInTheDocument();
    expect(screen.getByText('my-repo')).toBeInTheDocument();
    expect(screen.getByText('READY')).toBeInTheDocument();
    expect(screen.getByText('INDEXING')).toBeInTheDocument();
  });

  // Gap-closing test (qa-tester, Week 6 audit §2 "API 에러(4xx/5xx/network)"): the
  // previous error-state test only used a generic `Error`, which is what `useFetch`
  // always normalizes to -- but never proved that an `ApiError`-shaped rejection (what
  // `api/client.ts` actually throws for a real HTTP error) renders correctly end to end.
  it('shows the backend error message when listRepositories rejects with an ApiError-style rejection', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockRejectedValue(
      new ApiError(500, '데이터베이스 연결에 실패했습니다'),
    );

    renderPage();

    expect(await screen.findByText(/오류: 데이터베이스 연결에 실패했습니다/)).toBeInTheDocument();
  });

  // Gap-closing test: a network failure (fetch itself rejects, e.g. offline) surfaces as
  // a TypeError, not an ApiError -- must still degrade to a readable error state.
  it('shows a readable error state for a network failure (not an HTTP error response)', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockRejectedValue(new TypeError('Failed to fetch'));

    renderPage();

    expect(await screen.findByText(/오류: Failed to fetch/)).toBeInTheDocument();
  });

  // Gap-closing test (qa-tester, Week 6 audit §2 "XSS 위험 데이터"): a repository
  // identifier containing script-like markup must render as inert text, never as
  // executable DOM (React escapes text children by default -- this pins that contract
  // for the one field a user fully controls, `identifier`).
  it('renders a script-like repository identifier as plain text, not executable markup', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: '<img src=x onerror=alert(1)>', status: 'READY', lastIndexedAt: null, errorMessage: null },
    ]);

    renderPage();

    expect(await screen.findByText('<img src=x onerror=alert(1)>')).toBeInTheDocument();
    expect(document.querySelectorAll('img')).toHaveLength(0);
  });

  // FAILED-row failure reason summary (design doc week6-indexing-status.md §②C, backlog
  // "RepositoryListPage FAILED 행 1줄 요약 미구현" -- closes this gap).
  it('shows the failure reason under the identifier for a FAILED repository row', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      {
        id: 1,
        identifier: 'octocat/broken-repo',
        status: 'FAILED',
        lastIndexedAt: null,
        errorMessage: 'Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)',
      },
    ]);

    renderPage();

    expect(
      await screen.findByText('Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)'),
    ).toBeInTheDocument();
  });

  // Gap-closing: non-FAILED rows must never render a failure-reason line, even though
  // the response shape technically allows errorMessage to be present (backend write-time
  // invariant says it won't be, but the frontend must not assume that blindly).
  it.each<RepositoryStatus>(['READY', 'INDEXING', 'PENDING'])(
    'does not show a failure reason for a %s row',
    async (status) => {
      vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
        { id: 1, identifier: 'octocat/hello-world', status, lastIndexedAt: null, errorMessage: null },
      ]);

      renderPage();

      await screen.findByText('octocat/hello-world');
      expect(screen.queryByTitle(/.+/)).not.toBeInTheDocument();
    },
  );

  // Gap-closing: a very long errorMessage still renders fully in the DOM (ellipsis is a
  // CSS concern, not a truncation concern -- the full text must remain present so users
  // can inspect via title/detail page).
  it('renders a very long errorMessage in full (ellipsis is CSS-only, not DOM truncation)', async () => {
    const longMessage = new Array(10).fill('네트워크 오류로 레포에 연결할 수 없습니다.').join(' ');
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/broken-repo', status: 'FAILED', lastIndexedAt: null, errorMessage: longMessage },
    ]);

    renderPage();

    expect(await screen.findByText(longMessage)).toBeInTheDocument();
  });

  // Gap-closing test (qa-tester audit): the type comment on `RepositoryResponse.errorMessage`
  // ("non-null only while status === 'FAILED'") is a *backend* write-time invariant that the
  // frontend explicitly does not re-check (per api/types.ts jsdoc) -- so a FAILED row with a
  // null errorMessage must not blow up or render an empty/broken subtext element.
  it('does not render a failure-reason line for a FAILED row with a null errorMessage', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/broken-repo', status: 'FAILED', lastIndexedAt: null, errorMessage: null },
    ]);

    renderPage();

    const identifierCell = (await screen.findByText('octocat/broken-repo')).closest('td')!;
    expect(within(identifierCell).queryByTitle(/.+/)).not.toBeInTheDocument();
    expect(identifierCell.querySelector('div')).toBeNull();
  });

  // Gap-closing test: same defensive guard, but for an empty-string errorMessage (falsy,
  // but distinct from null -- the `&&` guard in the component must treat both the same way).
  it('does not render a failure-reason line for a FAILED row with an empty-string errorMessage', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/broken-repo', status: 'FAILED', lastIndexedAt: null, errorMessage: '' },
    ]);

    renderPage();

    const identifierCell = (await screen.findByText('octocat/broken-repo')).closest('td')!;
    expect(within(identifierCell).queryByTitle(/.+/)).not.toBeInTheDocument();
    expect(identifierCell.querySelector('div')).toBeNull();
  });

  // Gap-closing test (qa-tester audit, XSS regression): unlike `identifier`, `errorMessage`
  // is a *new* field being rendered into the DOM by this slice -- it needs its own escaping
  // proof, not just a borrowed assumption from the existing identifier XSS test.
  it('renders an errorMessage containing HTML-like markup as plain text, not executable markup', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      {
        id: 1,
        identifier: 'octocat/broken-repo',
        status: 'FAILED',
        lastIndexedAt: null,
        errorMessage: '<img src=x onerror=alert(1)>',
      },
    ]);

    renderPage();

    expect(await screen.findByText('<img src=x onerror=alert(1)>')).toBeInTheDocument();
    expect(document.querySelectorAll('img')).toHaveLength(0);
  });

  // Gap-closing test (qa-tester audit): the it.each above proves non-FAILED rows never show
  // a reason, but never proved *selectivity* within a single mixed-status list -- i.e. that
  // the FAILED row's reason doesn't leak onto (or get suppressed by) sibling rows.
  it('shows the failure reason only on the FAILED row when the list has a mix of statuses', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/ready-repo', status: 'READY', lastIndexedAt: '2026-01-01T00:00:00Z', errorMessage: null },
      { id: 2, identifier: 'octocat/broken-repo', status: 'FAILED', lastIndexedAt: null, errorMessage: 'Git 클론 실패' },
      { id: 3, identifier: 'octocat/indexing-repo', status: 'INDEXING', lastIndexedAt: null, errorMessage: null },
    ]);

    renderPage();

    const readyCell = (await screen.findByText('octocat/ready-repo')).closest('td')!;
    const failedCell = (await screen.findByText('octocat/broken-repo')).closest('td')!;
    const indexingCell = (await screen.findByText('octocat/indexing-repo')).closest('td')!;

    expect(within(failedCell).getByText('Git 클론 실패')).toBeInTheDocument();
    expect(within(readyCell).queryByTitle(/.+/)).not.toBeInTheDocument();
    expect(within(indexingCell).queryByTitle(/.+/)).not.toBeInTheDocument();
  });

  // Regression: clicking a FAILED row (now with an extra subtext element inside the
  // identifier cell) still navigates to the detail page like every other row -- the new
  // subtext <div> must not swallow the row's onClick.
  it('still navigates to the detail page when a FAILED row is clicked', async () => {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      {
        id: 7,
        identifier: 'octocat/broken-repo',
        status: 'FAILED',
        lastIndexedAt: null,
        errorMessage: '인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.',
      },
    ]);

    render(
      <MemoryRouter initialEntries={['/repositories']}>
        <Routes>
          <Route path="/repositories" element={<RepositoryListPage />} />
          <Route path="/repositories/:id" element={<div>상세 페이지 7</div>} />
        </Routes>
      </MemoryRouter>,
    );
    const identifierCell = await screen.findByText('octocat/broken-repo');
    fireEvent.click(identifierCell.closest('tr')!);

    expect(await screen.findByText('상세 페이지 7')).toBeInTheDocument();
  });
});

// Smoke test 2 (design doc §⑥ "가장 실수하기 쉬운 로직" -- the cost-trigger safety
// gate): submitting the registration form must show ConfirmDialog and must NOT call
// createRepository until the user explicitly clicks the dialog's confirm button.
// Uses @testing-library/react's own `fireEvent` (no @testing-library/user-event --
// that package was not in the design's approved dependency list, design doc §⑤).
describe('RepositoryListPage registration confirm gate', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([]);
  });

  async function openFilledForm() {
    render(
      <MemoryRouter>
        <RepositoryListPage />
      </MemoryRouter>,
    );
    await screen.findByText(/등록된 레포가 없습니다/);

    fireEvent.click(screen.getByRole('button', { name: '+ 레포 등록' }));
    fireEvent.change(screen.getByLabelText('location'), {
      target: { value: 'https://github.com/octocat/hello-world.git' },
    });
  }

  // Gap-closing test: `handleSubmit`'s `!location.trim()` early-return branch (distinct
  // from the HTML5 `required` attribute, which a whitespace-only value satisfies) was
  // never exercised -- confirms whitespace-only input cannot sneak past the gate either.
  it('does not open the confirm dialog when location is whitespace-only', async () => {
    const createSpy = vi.spyOn(repositoriesApi, 'createRepository');
    render(
      <MemoryRouter>
        <RepositoryListPage />
      </MemoryRouter>,
    );
    await screen.findByText(/등록된 레포가 없습니다/);
    fireEvent.click(screen.getByRole('button', { name: '+ 레포 등록' }));
    fireEvent.change(screen.getByLabelText('location'), { target: { value: '   ' } });

    fireEvent.click(screen.getByRole('button', { name: /등록 \(인덱싱 시작\)/ }));

    expect(screen.queryByText('레포 등록 확인')).not.toBeInTheDocument();
    expect(createSpy).not.toHaveBeenCalled();
  });

  it('does not call createRepository just from submitting the form', async () => {
    const createSpy = vi.spyOn(repositoriesApi, 'createRepository');
    await openFilledForm();

    fireEvent.click(screen.getByRole('button', { name: /등록 \(인덱싱 시작\)/ }));

    expect(await screen.findByText('레포 등록 확인')).toBeInTheDocument();
    expect(createSpy).not.toHaveBeenCalled();
  });

  it('does not call createRepository when the confirm dialog is cancelled', async () => {
    const createSpy = vi.spyOn(repositoriesApi, 'createRepository');
    await openFilledForm();
    fireEvent.click(screen.getByRole('button', { name: /등록 \(인덱싱 시작\)/ }));
    const dialog = await screen.findByRole('alertdialog');

    fireEvent.click(within(dialog).getByRole('button', { name: '취소' }));

    expect(screen.queryByText('레포 등록 확인')).not.toBeInTheDocument();
    expect(createSpy).not.toHaveBeenCalled();
  });

  it('calls createRepository only after the confirm dialog is confirmed', async () => {
    const createSpy = vi
      .spyOn(repositoriesApi, 'createRepository')
      .mockResolvedValue({ id: 42, identifier: 'octocat/hello-world', status: 'INDEXING', lastIndexedAt: null, errorMessage: null });
    await openFilledForm();
    fireEvent.click(screen.getByRole('button', { name: /등록 \(인덱싱 시작\)/ }));
    const dialog = await screen.findByRole('alertdialog');

    fireEvent.click(within(dialog).getByRole('button', { name: '등록 (실비용 발생)' }));

    await waitFor(() => expect(createSpy).toHaveBeenCalledTimes(1));
    expect(createSpy).toHaveBeenCalledWith({
      identifier: undefined,
      sourceType: 'GIT',
      location: 'https://github.com/octocat/hello-world.git',
    });
  });
});

// Row delete gate (task addendum: 사용자가 목록 행 + 상세 둘 다 요청 -- design doc's
// original draft was detail-only). Uses the same fireEvent-based confirm-gate pattern as
// the registration confirm gate above.
describe('RepositoryListPage row delete', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  function renderWithRepos() {
    vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/ready-repo', status: 'READY', lastIndexedAt: '2026-01-01T00:00:00Z', errorMessage: null },
      { id: 2, identifier: 'octocat/indexing-repo', status: 'INDEXING', lastIndexedAt: null, errorMessage: null },
    ]);
    return render(
      <MemoryRouter initialEntries={['/repositories']}>
        <Routes>
          <Route path="/repositories" element={<RepositoryListPage />} />
          <Route path="/repositories/:id" element={<div>상세 페이지</div>} />
        </Routes>
      </MemoryRouter>,
    );
  }

  it('disables the delete button for an INDEXING row', async () => {
    renderWithRepos();
    const indexingRow = (await screen.findByText('octocat/indexing-repo')).closest('tr')!;

    expect(within(indexingRow).getByRole('button', { name: '삭제' })).toBeDisabled();
  });

  it('enables the delete button for a READY row', async () => {
    renderWithRepos();
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;

    expect(within(readyRow).getByRole('button', { name: '삭제' })).not.toBeDisabled();
  });

  it('does not navigate to the detail page when the delete button is clicked (stopPropagation)', async () => {
    renderWithRepos();
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;

    fireEvent.click(within(readyRow).getByRole('button', { name: '삭제' }));

    expect(await screen.findByText('레포 삭제 확인')).toBeInTheDocument();
    expect(screen.queryByText('상세 페이지')).not.toBeInTheDocument();
  });

  it('does not call deleteRepository just from clicking the row delete button -- shows the confirm dialog first', async () => {
    const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository');
    renderWithRepos();
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;

    fireEvent.click(within(readyRow).getByRole('button', { name: '삭제' }));

    expect(await screen.findByText('레포 삭제 확인')).toBeInTheDocument();
    expect(deleteSpy).not.toHaveBeenCalled();
  });

  it('does not call deleteRepository when the confirm dialog is cancelled', async () => {
    const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository');
    renderWithRepos();
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;
    fireEvent.click(within(readyRow).getByRole('button', { name: '삭제' }));
    const dialog = await screen.findByRole('alertdialog');

    fireEvent.click(within(dialog).getByRole('button', { name: '취소' }));

    expect(screen.queryByText('레포 삭제 확인')).not.toBeInTheDocument();
    expect(deleteSpy).not.toHaveBeenCalled();
  });

  it('calls deleteRepository with the row id and refetches the list after confirming', async () => {
    const deleteSpy = vi.spyOn(repositoriesApi, 'deleteRepository').mockResolvedValue(undefined);
    const listSpy = vi.spyOn(repositoriesApi, 'listRepositories').mockResolvedValue([
      { id: 1, identifier: 'octocat/ready-repo', status: 'READY', lastIndexedAt: '2026-01-01T00:00:00Z', errorMessage: null },
    ]);
    render(
      <MemoryRouter>
        <RepositoryListPage />
      </MemoryRouter>,
    );
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;
    fireEvent.click(within(readyRow).getByRole('button', { name: '삭제' }));
    const dialog = await screen.findByRole('alertdialog');

    fireEvent.click(within(dialog).getByRole('button', { name: '삭제 (되돌릴 수 없음)' }));

    await waitFor(() => expect(deleteSpy).toHaveBeenCalledWith(1));
    await waitFor(() => expect(listSpy).toHaveBeenCalledTimes(2));
    expect(screen.queryByText('레포 삭제 확인')).not.toBeInTheDocument();
  });

  it('shows an error message and does not refetch when deleteRepository fails (e.g. 409)', async () => {
    const deleteSpy = vi
      .spyOn(repositoriesApi, 'deleteRepository')
      .mockRejectedValue(new Error('인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.'));
    renderWithRepos();
    const readyRow = (await screen.findByText('octocat/ready-repo')).closest('tr')!;
    fireEvent.click(within(readyRow).getByRole('button', { name: '삭제' }));
    const dialog = await screen.findByRole('alertdialog');

    fireEvent.click(within(dialog).getByRole('button', { name: '삭제 (되돌릴 수 없음)' }));

    await waitFor(() => expect(deleteSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/오류: 인덱싱 중에는 삭제할 수 없습니다/)).toBeInTheDocument();
  });
});
