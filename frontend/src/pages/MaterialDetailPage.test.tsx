import { act, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { MaterialDetailPage } from './MaterialDetailPage';
import * as materialsApi from '../api/materials';

// Gap-closing tests (qa-tester, Week 6 audit). This page had NO test file at all before
// this audit -- it renders LLM-generated `content` verbatim into a `<pre>` (design doc
// §②-4 "마크다운 렌더러 없음"), which is exactly the kind of untrusted-content sink an
// XSS regression could slip into unnoticed without a pinned test.

function renderMaterial(repositoryId = 7, materialId = 42) {
  return render(
    <MemoryRouter initialEntries={[`/repositories/${repositoryId}/materials/${materialId}`]}>
      <Routes>
        <Route path="/repositories/:repositoryId/materials/:materialId" element={<MaterialDetailPage />} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('MaterialDetailPage', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('shows a loading indicator before the request resolves', () => {
    vi.spyOn(materialsApi, 'getMaterial').mockReturnValue(new Promise(() => {}));

    renderMaterial();

    expect(screen.getByText('불러오는 중...')).toBeInTheDocument();
  });

  it('shows an error message when the request fails', async () => {
    vi.spyOn(materialsApi, 'getMaterial').mockRejectedValue(new Error('학습자료를 찾을 수 없습니다'));

    renderMaterial();

    expect(await screen.findByText(/오류: 학습자료를 찾을 수 없습니다/)).toBeInTheDocument();
  });

  it('renders the section title, metadata, and content once the request resolves', async () => {
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: '1장 개요',
      materialType: 'summary',
      content: '이 레포는 ...',
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    expect(await screen.findByText('1장 개요')).toBeInTheDocument();
    expect(screen.getByText('이 레포는 ...')).toBeInTheDocument();
    expect(screen.getByText(/claude-sonnet-5/)).toBeInTheDocument();
  });

  it('renders "(타입 없음)" when materialType is null', async () => {
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: '1장 개요',
      materialType: null,
      content: '내용',
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    expect(await screen.findByText(/\(타입 없음\)/)).toBeInTheDocument();
  });

  it('renders a malformed route (non-numeric ids) as an explicit error message, without firing a network request', async () => {
    // Regression test (fixed after qa-tester flagged it during Week 6 review): the
    // `Number.isNaN` guard must run *inside* the fetcher passed to `useFetch`, not only in
    // the render branch below it -- otherwise a malformed route (e.g.
    // `/repositories/abc/materials/xyz`) would still fire a wasted `getMaterial(NaN, NaN)`
    // request whose result is then discarded in favor of the "잘못된 요청입니다" message.
    const getMaterialSpy = vi.spyOn(materialsApi, 'getMaterial').mockRejectedValue(new Error('unused'));

    render(
      <MemoryRouter initialEntries={['/repositories/abc/materials/xyz']}>
        <Routes>
          <Route path="/repositories/:repositoryId/materials/:materialId" element={<MaterialDetailPage />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(screen.getByText('오류: 잘못된 요청입니다.')).toBeInTheDocument();
    expect(getMaterialSpy).not.toHaveBeenCalled();
    // Let the guard's rejected placeholder promise settle so it doesn't surface as an
    // unhandled rejection in a later test.
    await act(async () => {
      await Promise.resolve();
    });
  });

  it('renders script-like generated content as inert text inside <pre>, never as executable markup (XSS check)', async () => {
    const payload = '<script>window.__material_xss = true</script>\n<img src=x onerror=alert(1)>';
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: '보안 섹션',
      materialType: null,
      content: payload,
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    const pre = await screen.findByText((_, element) => element?.tagName === 'PRE' && element.textContent === payload);
    expect(pre).toBeInTheDocument();
    expect(document.querySelectorAll('script')).toHaveLength(0);
    expect(document.querySelectorAll('img')).toHaveLength(0);
    expect((window as unknown as { __material_xss?: boolean }).__material_xss).toBeUndefined();
  });
});
