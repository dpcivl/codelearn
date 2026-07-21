import { act, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { MaterialDetailPage } from './MaterialDetailPage';
import * as materialsApi from '../api/materials';

// Gap-closing tests (qa-tester, Week 6 audit), extended for markdown rendering (design doc
// week6-material-display.md). This page renders LLM-generated `content` -- untrusted input
// -- via react-markdown now instead of a raw `<pre>`, which is exactly the kind of sink an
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

  it('renders markdown content (headings, code blocks) as actual HTML elements, not raw text', async () => {
    // Design doc week6-material-display.md §②B: the LLM-generated body is markdown, and
    // must render through react-markdown instead of being dumped as literal text in a
    // <pre> -- this pins that headings and fenced code blocks turn into real DOM elements.
    const content = [
      '# 개요',
      '',
      '이 함수는 다음과 같이 동작한다:',
      '',
      '```js',
      'function add(a, b) { return a + b; }',
      '```',
    ].join('\n');
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: '1장 개요',
      materialType: null,
      content,
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    const heading = await screen.findByRole('heading', { level: 1, name: '개요' });
    expect(heading).toBeInTheDocument();
    const code = document.querySelector('pre code');
    expect(code).not.toBeNull();
    expect(code?.textContent).toContain('function add(a, b) { return a + b; }');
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

  it('never executes or renders raw HTML embedded in generated markdown content (XSS check)', async () => {
    // react-markdown's default (no rehype-raw) drops/escapes raw HTML in the markdown
    // source instead of rendering it as real elements -- this is load-bearing safety for
    // untrusted LLM-generated content (design doc week6-material-display.md §②B). Assert
    // on outcome (no script/img elements, no side effect, no raw tag text leaking through
    // unescaped) rather than on react-markdown's internal representation.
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

    await screen.findByText('보안 섹션');
    expect(document.querySelectorAll('script')).toHaveLength(0);
    expect(document.querySelectorAll('img')).toHaveLength(0);
    expect((window as unknown as { __material_xss?: boolean }).__material_xss).toBeUndefined();
  });

  it('renders bold/italic emphasis placed directly against Korean text and punctuation (remark-cjk-friendly)', async () => {
    // Bug found in real usage: CommonMark's strict emphasis "flanking" rule refuses to
    // treat a closing `**`/`*` as emphasis when it sits between punctuation and CJK text
    // (e.g. "...실습)**라는"), so the raw "**"/"*" characters showed up literally on
    // screen instead of rendering as <strong>/<em>. remark-cjk-friendly (added after
    // remark-gfm, per its README-documented plugin order) fixes this. See design doc
    // week6-material-display.md.
    const content = [
      '플레이그라운드는 **블로그(개념) + 실습**라는 컨셉으로 구성됩니다.',
      '',
      '이 기능은 *중요함*입니다.',
    ].join('\n');
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: 'CJK 강조 섹션',
      materialType: null,
      content,
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    await screen.findByText('CJK 강조 섹션');
    const strong = document.querySelector('strong');
    expect(strong).not.toBeNull();
    expect(strong?.textContent).toBe('블로그(개념) + 실습');
    const em = document.querySelector('em');
    expect(em).not.toBeNull();
    expect(em?.textContent).toBe('중요함');
    // The raw "**"/"*" markers must not leak through as literal text.
    expect(document.body.textContent).not.toContain('**블로그');
  });

  it('renders a markdown table (remark-gfm) as a real <table>, escaping any embedded raw HTML cell content', async () => {
    const content = ['| a | b |', '| --- | --- |', '| 1 | <img src=x onerror=alert(1)> |'].join('\n');
    vi.spyOn(materialsApi, 'getMaterial').mockResolvedValue({
      id: 42,
      section: '표 섹션',
      materialType: null,
      content,
      model: 'claude-sonnet-5',
      createdAt: '2026-01-01T00:00:00Z',
    });

    renderMaterial();

    await screen.findByRole('table');
    expect(screen.getByRole('columnheader', { name: 'a' })).toBeInTheDocument();
    expect(document.querySelectorAll('img')).toHaveLength(0);
  });
});
