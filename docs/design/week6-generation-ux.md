# Week 6 — 생성 UX 개선 (설계)

design-only 슬라이스. 구현·커밋 금지, 설계 문서만. 현재 main HEAD `03afdd4`(프론트엔드 React 슬라이스 병합 직후) 기준.

## ① 기능

PROJECT_SPEC Week 6 "안정화" 스코프 안에서, 학습자료 생성 폼(`RepositoryDetailPage.tsx`)의 UX 갭을 메운다: `section`/`materialType` 두 필드가 지금은 빈 텍스트 입력이라 사용자가 뭘 넣어야 하는지 알 방법이 없다.

1. **section** — 레포의 모듈(디렉토리) 경로가 이미 `module_summary` 테이블에 계층으로 저장돼 있다(Week 3, `IndexingService`의 계층 요약 패스가 채움). 이 목록을 후보로 제안한다.
2. **materialType** — 조사 결과(②B)에 따라 정직하게 동작하는 드롭다운으로 바꾼다.

둘 다 **읽기 전용 제안**이다 — 인덱싱/생성 파이프라인 로직은 건드리지 않는다. **신규 LLM 호출 0.**

## ② 고른 방법

### A. section 후보 — `GET /repositories/{id}/sections`

**어디에 둘까** — `RepositoryController`에 추가한다(`MaterialController` 아님). 후보는 "이 레포의 모듈 구조"이지 학습자료 데이터가 아니고, 생성 폼과 무관하게도 의미 있는 구조적 조회다 — `week6-indexing-status.md`가 이미 정립한 "구조적 읽기 전용 조회는 `RepositoryController`에, 필요한 곳에서만 호출"(`GET /repositories/{id}/progress` 선례)과 같은 배치.

**쿼리** — `ModuleSummaryRepository.findByRepositoryId(Long)`는 이미 존재한다(Week 3, `GenerationService.relevantModuleSummaries`가 이미 쓰고 있음). 신규 쿼리 메서드 불필요 — 컨트롤러에서 `.stream().map(ModuleSummary::getModulePath)`로 뽑는다. `modulePath`는 엔티티의 직접 컬럼이라 `repository`(LAZY 연관관계)를 건드리지 않으므로 N+1 없음. `existsById`(404 판별) + `findByRepositoryId` = **요청당 쿼리 2개 고정**, 레포 규모 무관 — cost report/progress 설계가 이미 확립한 "쿼리 수 고정" 패턴 재사용.

- 빈 문자열("" — 레포 루트 유사-모듈)은 **후보에서 제외**한다: section은 `RequestValidation.requireNonBlank`를 통과해야 하는데 빈 문자열 칩을 그대로 클릭하면 검증에 걸린다. 무의미한 클릭 결과를 만들지 않기 위해 컨트롤러 단에서 필터링.
- 정렬은 알파벳순(단순 `Comparator.naturalOrder()`) — 트리/그룹핑 없음(③-3 참고).
- 응답은 래퍼 DTO 없이 **`List<String>`을 그대로 반환**한다 — `RepositoryController.list()`가 이미 `List<RepositoryResponse>`를 직접 반환하는 것과 같은 스타일, 필드 하나짜리 레코드로 감쌀 이유 없음(오버엔지니어링 회피).
- 서비스 레이어 없이 컨트롤러에서 직접 처리 — `MaterialController`의 기존 Javadoc이 이미 명시한 "simple reads skip the service layer" 관례를 그대로 따른다.
- 404: 존재하지 않는 repositoryId는 기존 `RepositoryNotFoundException` 재사용.
- 레포가 아직 READY가 아니거나(`module_summary`가 계층 요약 패스 전이라 비어있음) 모듈이 하나도 없으면 **빈 배열**을 반환 — 별도 "아직 준비 안 됨" 에러가 아니라 정상적인 빈 상태. 폼 쪽에서 후보 없음이면 그냥 칩 영역을 안 보여주면 된다.

**프론트** — 생성 폼이 마운트될 때 한 번 호출(`useFetch`), section 후보를 **칩 목록**(버튼 역할, `<button type="button">`)으로 렌더링, 클릭 시 `section` state를 그 값으로 채운다(제출은 안 함 — 기존 확인 다이얼로그 흐름 그대로 유지). **자유 입력은 그대로 유지**: 칩은 입력을 "채워줄" 뿐, `<input>` 자체는 계속 편집 가능하다. 이건 새로 만드는 규칙이 아니라 `MaterialGenerateRequest`의 기존 Javadoc이 이미 명시한 철학("materialType is deliberately not a fixed enum ... section 역시 결국 RAG 쿼리 문자열")의 자연스러운 연장이다.

후보가 많을 때(dev-blog 실측 42개) UX — **평면 칩 목록 + CSS 스크롤 컨테이너**(`max-height` + `overflow-y: auto`, 새 CSS 클래스 1개)로 충분하다고 판단. 트리/그룹 UI는 이번 슬라이스에서 기각(③-3).

### B. materialType — 출력에 실제로 영향을 주는가? (조사 결과)

**결론: 이미 영향을 준다 — 완전히 죽은 라벨은 아니다.** `GenerationService.java`를 따라간 결과:

- `SYSTEM_PROMPT`(43-44행 근방)에 이미 이런 지시가 박혀 있다: *"Write the material for the requested topic and, **if given, in the style of the requested material type**; otherwise write a general explanatory study guide."*
- `buildUserMessage`(143-145행)가 매 요청마다 `"Requested material type: " + materialType`을 프롬프트에 그대로 삽입한다.

즉 지금도 **materialType은 Sonnet에게 전달되는 자유 텍스트 스타일 지시**로 실제 동작한다 — 사용자가 "explainer"를 넣든 "너무 쉽게 설명해줘"를 넣든, 그 문자열이 그대로 프롬프트에 들어가 모델이 반영을 시도한다. 다만 코드 안에 **타입별 프롬프트 분기/템플릿은 없다** — 하나의 시스템 프롬프트가 자유 텍스트를 그대로 스타일 지시로 위임하는 구조다. `MaterialGenerateRequest.java`의 기존 Javadoc도 이미 이 사실을 정확히 적어뒀다: "materialType is optional free text ... nothing consumes its value beyond inserting it into the generation prompt".

이건 과제에서 제시한 (a)/(b) 이분법의 중간 지점이다 — "라벨로만 저장되고 생성 로직을 전혀 안 바꾼다"는 (a)의 전제가 아니고, 그렇다고 (b)처럼 코드에 타입별 분기가 있는 것도 아니다. 이 사실 관계를 정확히 짚고 아래처럼 권고한다.

**권고 — (a)에 가까운 절충안, 코드 변경 없음:**

- `GenerationService`/`SonnetGenerationClient`/`SYSTEM_PROMPT`는 **한 글자도 안 건드린다.** 지금 이미 존재하는 "자유 텍스트를 스타일 지시로 위임"하는 메커니즘을 그대로 재사용한다.
- 바뀌는 건 **프론트엔드 뿐**: 지금의 빈 자유 텍스트 입력을 `<select>`로 바꾸고, **의미 있게 구분되는 소수의 구체적인 한국어 라벨**을 옵션으로 제공한다. 예:
  - "설명형 (개념과 동작 원리를 차근차근 설명)"
  - "요약형 (핵심만 간결하게 정리)"
  - "실습 워크스루 (코드를 따라가며 단계별로 설명)"
  - "Q&A 형식 (예상 질문과 답변 형태로 구성)"
  - "직접 입력" 선택 시 기존 자유 텍스트 `<input>`으로 전환(기존 동작 100% 보존)
  - 기본값(미선택)은 지금처럼 `materialType` 자체를 안 보냄(= "general explanatory study guide")
- **왜 짧은 단어(`explainer`)가 아니라 서술형 라벨인가** — 프롬프트에 그대로 꽂히는 문자열이므로, 서술형일수록 모델에게 더 명확한 스타일 신호를 준다. 코드 변경 없이 순수하게 "더 나은 자유 텍스트 값을 큐레이션해서 제공"하는 것만으로 실질적 차별화 효과를 기대할 수 있다.
- 라벨은 `MaterialController.MAX_MATERIAL_TYPE_LENGTH`(64자) 이내여야 한다 — 백엔드 `RequestValidation.requireNonBlank`가 초과 시 400을 던진다. 구현 시 최종 문구 확정 후 글자 수 확인 필요.
- **정직성 caveat를 UI/문서에 남긴다**: 이건 모델이 "따르려고 시도하는" 소프트 지시이지, 코드가 타입별로 강제하는 하드 템플릿이 아니다 — 매번 구조적으로 확연히 다른 결과가 보장되지는 않는다. 옵션끼리 결과가 비슷하게 나올 수 있다는 걸 스스로 인지한 채로 내놓는 최소 기능.

**명시적으로 (b)는 지금 하지 않는다** — 타입별로 `GenerationService`에 실제 프롬프트 분기/템플릿을 만드는 것. 이유:
1. 이건 생성 결과·비용 프로파일을 바꾸는 실질적 변경이라 CLAUDE.md §2 정신상(신규 LLM "호출"은 아니지만 동작 변경) 별도 승인 포인트로 남겨야 한다.
2. 지금 소프트 메커니즘(위 절충안)이 충분한지 실사용 없이 판단할 근거가 없다 — 측정 없이 먼저 만들지 않는다는 이 프로젝트의 기존 원칙(비용 방어 정신과 동일 축)과 일치.

`docs/backlog.md`에 "타입별 프롬프트 분기(materialType), 필요성 실사용 확인 후 재검토"로 기록해둔다(사용자 승인 시 구현 단계에서 추가).

## ③ 대안과 기각 이유

1. **`GET /repositories/{id}/sections`를 `MaterialController` 아래(`/repositories/{id}/materials/sections`)에 두는 안** — 기각: 모듈 구조는 학습자료 리소스가 아니라 레포 구조 정보다. `RepositoryController`가 자연스러운 위치(§②A).
2. **section 후보를 `GET /repositories/{id}`(`RepositoryResponse`) 응답에 필드로 얹는 안** — 기각: `week6-indexing-status.md`가 이미 정립한 논리 재사용 — `RepositoryResponse`는 "얇은 프로젝션" 계약이고, 생성 폼이 열릴 때만 필요한 데이터를 상세 페이지 로드마다(READY/FAILED든 아니든) 매번 지불하게 만들 이유가 없다. 별도 엔드포인트면 폼이 렌더될 때만 호출된다.
3. **모듈 경로를 상위 디렉토리 기준 트리/그룹 UI로 보여주는 안** — 기각(이번 슬라이스는): 42개 정도는 스크롤 가능한 평면 목록으로 충분하고, 트리 UI는 상태관리·CSS 복잡도만 늘리는 오버엔지니어링. 후보 수가 실사용에서 수백 개로 늘면 재검토(backlog 후보).
4. **materialType 타입별 프롬프트 분기(옵션 b)를 이번에 구현** — 기각(이번 슬라이스는), 이유는 §②B에 상술. Backlog로 이관.
5. **section 자유 입력 제거하고 후보 `<select>`만 강제** — 기각: section은 RAG 쿼리 문자열이다. 후보 목록에 없는 임의 주제(예: "인증 흐름과 에러 처리 비교" 같은 복합 질의)를 못 넣게 막으면 생성 기능 자체의 가치가 줄어든다.
6. **section 후보 조회용 신규 `@Query`/정렬을 DB 레벨에 추가** — 기각: `findByRepositoryId`가 이미 있고 레코드 수가 작아(레포당 수십 개 규모) 애플리케이션 레벨 map+filter+sort로 충분하다. 새 쿼리 표면을 늘릴 이유 없음.

## ④ 위험과 비용 영향

- **신규 LLM 호출: 0.**
- **materialType 드롭다운이 출력을 바꾼다는 사실 자체를 투명하게 명시**(§②B) — `GenerationService`/`SonnetGenerationClient` 코드는 무변경이므로 "새 프롬프트 로직"은 아니지만, 사용자가 고르는 문자열이 실제로 Sonnet 출력에 반영된다는 점은 설계 문서로 미리 공개하고, 라벨 문구 자체는 구현 승인 시 사용자가 검토할 수 있게 한다.
- **노출 범위** — 신규 `GET /repositories/{id}/sections`는 무인증(v0 전제)이고 레포의 디렉토리/모듈 구조(경로 문자열)를 노출한다. 코드 내용은 아니지만 코드베이스 조직 정보라는 점에서, 이미 무인증 공개 중인 학습자료 본문(`/materials/{id}`)·비용 숫자(`/cost`)와 완전히 동일 카테고리는 아니고 **인접 카테고리**로 본다 — 명시적으로 짚어둔다. Phase 1 인증 도입 시 backlog에 이미 있는 "리포트 엔드포인트 잠금" 항목에 이 엔드포인트도 함께 추가.
- **성능** — `sections` 엔드포인트: `existsById`(1) + `findByRepositoryId`(1) = 요청당 쿼리 2개 고정, N+1 없음(`modulePath`는 직접 컬럼, LAZY `repository` 연관관계 미접근). 레포 규모와 무관.
- **동시성** — 순수 읽기, 신규 쓰기 경로 없음. 커넥션 풀 고갈 위험 신규 추가 없음(기존 다른 GET 엔드포인트와 동일 프로파일).
- **프론트 렌더 비용** — 문자열 배열 42개 정도 렌더는 무시 가능한 비용, 신규 라이브러리 불필요.
- **materialType 라벨 길이** — `MAX_MATERIAL_TYPE_LENGTH=64`를 넘으면 400. 구현 단계에서 최종 라벨 확정 후 글자 수 확인 필요(설계에서 이미 인지, 커밋 전 실측 필수).

## ⑤ 신규 의존성

**없음.** 기존 `ModuleSummaryRepository` 메서드 재사용, 프론트 기존 `useFetch` 훅/`RequestState` 컴포넌트 재사용, 순수 CSS(스크롤 컨테이너)만 추가.

## ⑥ 테스트 계획 (실토큰 0)

### 백엔드

1. **`ModuleSummaryRepositoryTest`(신규, Testcontainers)** — `findByRepositoryId`: 레포 격리(다른 레포의 모듈이 섞이지 않는지), 빈 상태(모듈 없는 레포 → 빈 리스트), `""`(루트 유사-모듈)을 포함한 레포에서 그 값이 정상적으로 반환되는지(필터링은 컨트롤러 책임이므로 리포지토리 레벨에서는 있는 그대로 반환돼야 함을 확인).
2. **`RepositoryControllerTest`(기존 파일 확장)** — `GET /repositories/{id}/sections`:
   - 200 + 정렬된 modulePath 목록, `""`(루트)가 응답에서 제외되는지.
   - 존재하지 않는 id → 404(`RepositoryNotFoundException`).
   - 모듈 없음 → 빈 배열(에러 아님).
3. 회귀 — `./gradlew test` 전체 그린 (CLAUDE.md §2, 필수).

### 프론트 (Vitest)

1. `RepositoryDetailPage.test.tsx`(기존 확장):
   - `getRepositorySections` 목 응답으로 칩 렌더 확인.
   - 칩 클릭 → `section` `<input>` 값이 채워짐 + 클릭 후에도 계속 타이핑으로 값을 바꿀 수 있는지(자유 입력 유지 확인).
   - 빈 배열 응답 → 칩 영역 미표시(에러 아님).
   - `materialType` `<select>` 옵션 렌더 확인, "직접 입력" 선택 시 텍스트 `<input>`으로 전환.
   - 옵션 선택 후 제출 시 `generateMaterial` 호출 인자에 선택한 문자열이 그대로 전달되는지(mock 호출 인자 검증).
   - 기존 "materialType 미선택 → `undefined` 전달" 케이스 회귀 확인(현재 동작 100% 보존).

## ⑦ 구현 스케치 (코드 아님 — 파일 목록·시그니처 계획)

```
src/main/java/com/codelearn/
  web/
    RepositoryController.java     # + GET /{id}/sections (서비스 레이어 없이 컨트롤러에서 직접: existsById 404
                                   #   -> findByRepositoryId -> map(modulePath) -> filter(!blank) -> sort -> List<String>)

src/test/java/com/codelearn/
  repository/
    ModuleSummaryRepositoryTest.java   # 신규 (Testcontainers)
  web/
    RepositoryControllerTest.java      # 확장 (sections 엔드포인트 케이스)

frontend/src/
  api/
    repositories.ts   # + getRepositorySections(id): Promise<string[]>
  pages/
    RepositoryDetailPage.tsx        # section 칩 UI(클릭 -> input 채움, 자유입력 유지)
                                     # materialType: <select> 큐레이션 라벨 + "직접 입력" 토글(기존 <input> 재사용)
    RepositoryDetailPage.module.css # + 칩 스크롤 컨테이너, select 스타일
    RepositoryDetailPage.test.tsx   # 확장
```

구현 단계에서 새로 만드는 파일은 `ModuleSummaryRepositoryTest` 하나뿐이고, 나머지는 전부 기존 파일에 엔드포인트/메서드/UI 추가 — 이번 슬라이스 범위(section 제안 + materialType 드롭다운) 밖의 파일은 건드리지 않는다. `GenerationService`/`SonnetGenerationClient`/DB 마이그레이션은 전혀 변경하지 않는다.
