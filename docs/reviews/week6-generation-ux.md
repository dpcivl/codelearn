# Week 6 — 생성 UX 개선 (리뷰)

리뷰 대상: 워킹트리 미커밋 변경 (base = `main` `03afdd4`). 설계: `docs/design/week6-generation-ux.md`.
`docs/design/week6-indexing-status.md`는 별개 대기 슬라이스라 리뷰 범위에서 제외.

검증 환경: `./gradlew test` 전체 실행 → **BUILD SUCCESSFUL**(`ModuleSummaryRepositoryTest` 3건,
`RepositoryControllerTest` 25건 포함, 회귀 없음). 프론트 `npm test`(vitest) → **67/67 통과**(7 파일).

## 1. 백엔드 — `GET /repositories/{id}/sections`

`src/main/java/com/codelearn/web/RepositoryController.java`

```java
List<String> sections = moduleSummaryRepository.findByRepositoryId(id).stream()
        .map(ModuleSummary::getModulePath)
        .filter(modulePath -> modulePath != null && !modulePath.isBlank())
        .sorted(Comparator.naturalOrder())
        .toList();
```

- **레포 격리**: `findByRepositoryId(Long)`이 JPQL/파생 쿼리로 `repository_id`를 조건화하므로 타 레포 모듈이 섞일 수 없음. `ModuleSummaryRepositoryTest.findByRepositoryIdReturnsOnlyThatRepositorysModules`가 실제 Testcontainers Postgres로 확인 — 정상.
- **루트 pseudo-module("") 제외**: 컨트롤러 필터로 처리, 리포지토리 테스트(`...IncludesTheRootPseudoModuleUnfiltered`)는 리포지토리 계층이 원본 그대로 반환함을 확인해 책임 경계가 설계 문서(§②A)와 일치. `RepositoryControllerTest.sectionsReturnsSortedModulePathsWithTheRootPseudoModuleExcluded`가 컨트롤러 필터링을 실제로 검증.
- **정렬**: `Comparator.naturalOrder()` — 알파벳(코드포인트) 순, 설계와 일치. 실사용 모듈 경로가 전부 ASCII 경로라 문제 없음.
- **404**: `repositoryRepository.existsById(id)` 실패 시 `RepositoryNotFoundException`(기존 클래스 재사용) → `ApiExceptionHandler`가 404로 매핑, 기존 패턴 그대로. `verifyNoInteractions(moduleSummaryRepository)`로 404 경로에서 불필요한 쿼리가 안 나감을 함께 검증(쿼리 수 보증까지 테스트됨).
- **빈 배열**: 모듈 없음 → 빈 리스트, 에러 아님. 테스트로 확인.
- **쿼리 수 고정(N+1 없음)**: `existsById` + `findByRepositoryId` = 요청당 2개, `modulePath`는 `ModuleSummary`의 직접 컬럼이고 `getRepository()`(LAZY)는 전혀 호출하지 않음 — 실제 코드에서 `.getRepository()` 호출이 없음을 확인. 설계 주장과 구현이 일치.
- **서비스 레이어 생략**: `MaterialController`가 이미 확립한 "simple reads skip the service layer" 관례(Javadoc 26행)와 일관.
- **생성 백엔드 무변경**: `git diff`로 `GenerationService.java`, `llm/SonnetGenerationClient.java`에 변경 없음을 직접 확인 — 설계의 "한 글자도 안 건드린다" 약속이 지켜짐.
- **materialType 전송값 호환성**: 프론트가 보내는 라벨 문자열은 `MaterialController.MAX_MATERIAL_TYPE_LENGTH`(64)를 `RequestValidation.requireNonBlank`가 검사. 4개 라벨의 실제 길이(코드유닛 기준, 한글은 BMP라 Java `String.length()`와 Python `len()` 결과가 동일)를 직접 측정 — 17~26자로 전부 여유 있게 통과. `normalizeMaterialType`(`MaterialController` 86행)이 별도 화이트리스트 없이 그대로 통과시키므로 신규 라벨이 프롬프트에 자유 텍스트로 삽입되는 기존 경로와 완전히 호환.

이슈 없음(심각/보통 없음). 백엔드 슬라이스는 설계 문서의 주장을 코드 레벨에서 전부 재현했다.

## 2. 프론트엔드 — section 칩 · materialType 드롭다운

`frontend/src/pages/RepositoryDetailPage.tsx`, `RepositoryDetailPage.module.css`, `api/repositories.ts`

- **칩 클릭 → 자유 입력 유지**: 칩 `onClick`은 `setSection(candidate)`만 하고 `<input>`은 그대로 controlled 상태 유지 — 클릭 후에도 `onChange`로 계속 수정 가능. 테스트(`fireEvent.change` 이후 값 확인)로 실제 동작 검증됨.
- **sections 로딩/에러/빈 시 graceful**: `sectionsState.data && sectionsState.data.length > 0` 조건으로만 칩 영역을 렌더 — `useFetch`가 에러 시 `data`를 `null`로 유지하므로 로딩 중·실패·빈 배열 세 경우 모두 칩 영역이 조용히 사라지고 자유 입력 `<input>`은 항상 정상 동작. `sectionsState.error`는 어디서도 UI에 노출하지 않음(설계 의도와 일치, 확인 완료). `'keeps the generation form fully usable when the sections request fails'` 테스트로 실제 검증.
- **materialType "직접 입력" 전환**: `<select>`가 `CUSTOM_MATERIAL_TYPE`("custom")일 때만 자유 텍스트 `<input>`을 렌더. `effectiveMaterialType`이 커스텀일 땐 `customMaterialType.trim()`, 아니면 옵션 값 그대로를 사용해 제출 — 두 경로 모두 테스트로 실제 `generateMaterial` 호출 인자를 검증(정상).
- **기존 회귀 보존**: materialType 미선택 시 `undefined` 전달 케이스(기존 테스트, line 200 부근)가 그대로 남아 있고 통과 — 회귀 없음.
- **XSS**: `dangerouslySetInnerHTML` 프로젝트 전체에서 검색 결과 0건. 칩 텍스트(모듈 경로)·옵션 라벨 모두 JSX 자식으로 렌더되어 React가 자동 이스케이프. 안전.
- **칩 스크롤 UX**: `sectionChips`에 `max-height: 6.5rem; overflow-y: auto;` + `flex-wrap` 조합, 신규 CSS 클래스 2개(`sectionChips`, `sectionChip`)뿐 — 42개 칩 케이스에 대한 최소 대응으로 트리/그룹 같은 과한 UI를 도입하지 않음. 오버엔지니어링 아님.
- **신규 의존성**: `frontend/package.json` 변경 없음(기존 `useFetch` 재사용). 신규 라이브러리 0건.

### 발견 — 미약(minor)

1. **"직접 입력" 텍스트 인풋에 연결된 `<label>` 없음** — `id="material-type-custom"` `<input>`에 `placeholder`만 있고 `htmlFor="material-type-custom"` `<label>`이 없다(위의 `material-type` select 라벨과는 별개 엘리먼트). 스크린리더 사용자에게는 이 인풋의 목적이 placeholder 텍스트로만 전달됨 — 접근성 관점에서 사소한 갭. 기능에는 영향 없음(테스트도 `getByPlaceholderText`로 조회하는 이유가 바로 이것). 후속 슬라이스에서 `aria-label` 또는 `<label>` 추가 권장.

## 3. 보안·노출 판단

- `GET /repositories/{id}/sections`는 무인증(v0 전제) 상태로 모듈(디렉토리) 경로 문자열을 노출한다. 설계 문서(§④)가 이를 "기존 학습자료 본문·비용 숫자와 완전히 동일 카테고리는 아니고 인접 카테고리"로 이미 명시적으로 인지·판단했고, 이 판단 자체에는 동의한다 — 코드 내용이 아니라 조직 구조 정보이므로 노출 등급이 다르다는 논리가 타당함.
- 다만 **설계가 약속한 후속 조치가 실제로 기록되지 않았다**: §④ 마지막 문장이 "Phase 1 인증 도입 시 backlog에 이미 있는 '리포트 엔드포인트 잠금' 항목에 이 엔드포인트도 함께 추가"라고 명시했는데, `docs/backlog.md`를 확인한 결과 `sections` 엔드포인트에 대한 언급이 어디에도 없다(기존 `GET /reports/cost`·`GET /repositories/{id}/cost` 잠금 항목은 있음, 81행). 이대로 커밋되면 Phase 1에서 인증을 붙일 때 이 엔드포인트를 잠그는 걸 잊을 실질적 위험이 있다.

## 4. 오버엔지니어링·신규 의존성

- 신규 의존성 0건(백엔드 기존 `ModuleSummaryRepository` 재사용, 프론트 기존 `useFetch` 재사용, 순수 CSS).
- `materialType` 타입별 프롬프트 분기(옵션 b)는 구현하지 않음 — 설계 결정 그대로 준수, `GenerationService`/`SonnetGenerationClient` 무변경 확인됨.
- 컨트롤러/DTO/서비스 레이어 추가 없이 최소 구현 — 슬라이스 범위를 벗어나는 코드 없음.

## 5. 발견 — 보통(moderate)

1. **`docs/backlog.md`에 `sections` 엔드포인트 인증 잠금 항목 누락** — 설계 문서(§④)가 명시적으로 약속한 백로그 기록이 실제로 존재하지 않는다. 이 엔드포인트가 노출하는 정보(모듈/디렉토리 구조)를 "인접 카테고리, 지금은 허용, Phase 1에 잠글 것"이라고 스스로 판단해놓고 그 판단을 추적할 문서가 없으면, 나중에 인증을 붙일 때 이 엔드포인트만 빠뜨릴 실질적 리스크가 있다. 커밋 전에 `docs/backlog.md`의 기존 "리포트 엔드포인트 잠금" 항목(81행)에 `GET /repositories/{id}/sections`를 추가하는 걸 권장한다(코드 변경 아니므로 Agent A 또는 이 리뷰 완료 후 바로 처리 가능한 작은 보완).

## 6. 발견 — 미약(minor), 목록

1. `material-type-custom` 인풋에 연결된 `<label>` 부재(위 §2-1).
2. 설계 문서(§②B)가 `docs/backlog.md`에 "타입별 프롬프트 분기(materialType), 필요성 실사용 확인 후 재검토"를 기록하겠다고 했으나 실제로 `docs/backlog.md`에 해당 항목이 없음 — 기능적 영향은 없지만(옵션 (b)를 지금 구현하지 않기로 한 결정 자체는 정확히 지켜짐), 설계 문서가 스스로 약속한 문서화가 누락된 것으로 위 §5-1과 같은 성격의 사소한 트래킹 갭. 위 보통 항목과 함께 한 번에 정리 가능.

## 7. 형상관리 관련 확인 사항 (커밋은 이번 태스크 범위 아님)

- 현재 워킹트리는 `main` 브랜치 위에 커밋 없이 변경돼 있음(`git branch --show-current` → `main`). WORKFLOW §1 "기능마다 기능 브랜치 생성"에 따라 커밋 전에는 기능 브랜치로 분리해야 함 — 이번 리뷰는 커밋을 하지 않으므로 지금 단계에서는 정보성 기록만 남긴다.
- `./gradlew test`, `npm test` 모두 그린 — 커밋 전 하드룰(CLAUDE.md §2) 충족 확인됨(단, 커밋은 사용자 지시가 없으므로 이번 태스크에서 실행하지 않음).

## 등급별 요약

- 심각(critical): 0건
- 보통(moderate): 1건 (`docs/backlog.md`에 `sections` 엔드포인트 인증 잠금 미기록)
- 미약(minor): 2건 (커스텀 materialType 인풋 라벨 부재, materialType 분기 백로그 미기록)
