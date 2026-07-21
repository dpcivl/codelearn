import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { describe, expect, it, vi, beforeEach } from 'vitest';
import { RepositoryListPage } from './RepositoryListPage';
import * as repositoriesApi from '../api/repositories';
import { ApiError } from '../api/client';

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
