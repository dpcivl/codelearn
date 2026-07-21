# Week 6 — 기능(feature) 기반 section 제안 (설계)

design-only 슬라이스. **구현·커밋 금지, 설계 문서만.** main HEAD `03afdd4` 기준. 이 문서는 아직 커밋되지 않은
`week6-generation-ux.md`(section 칩 = `module_summary.module_path`)를 대체/진화시킨다 — 사용자 피드백: 디렉토리
경로는 "무엇을 배울지"의 단위가 아니다.

> **구현 승인 addendum (사용자 승인, 구현 슬라이스 지시문 기준):** 본문 §③-1은 "매 요청마다"의 lazy를
> **유일한** 트리거로 쓰는 안을 기각한 것이었다 — 그 판단은 그대로 유지한다(§②C의 인덱싱-시점 트리거가
> 여전히 1차 경로). 사용자가 추가로 승인한 것은 **이미 READY 상태로 존재하는 과거 레포(§④ "하위 호환" 문단이
> "재인덱싱 전까지 빈 배열"로 명시적으로 받아들였던 그 트레이드오프)를 위한 보조·1회성 백필**이다: `GET
> .../sections` 최초 호출 시 해당 레포가 READY이고 `repo_feature`가 비어 있으면 그 1회에 한해 계산·저장한다
> (매 요청 재계산이 아님 — §③-3의 금지 대상과는 다른 경로). 즉 인덱싱-시점 트리거(1차, 반복 재인덱싱마다 자동)
> + 최초-조회 백필(2차, 과거 데이터에 대해 레포당 최대 1회) 두 경로가 공존한다. 구현 상세는 `RepoFeatureService`
> Javadoc 참고.

> **critical-fix addendum (리뷰 반영, 커밋 전):** `docs/reviews/week6-feature-sections.md` §3
> 발견 #1(심각) — 위 addendum이 승인한 lazy 백필의 가드가 원래 "`repo_feature` 행이 있는가"만
> 봤는데, 추출이 **실패**하거나(예외) **성공했지만 빈 배열**을 반환하면 행이 하나도 안 생겨
> 가드가 계속 `false`로 남는다. 그 결과 같은 레포에 대한 **다음 `GET .../sections` 요청마다
> 실제 유료 Haiku 호출이 반복**된다 — 새로고침·모니터링 봇에 무방비. 수정:
> - `repository`에 nullable `features_extracted_at`(V6 마이그레이션) 추가. 의미는 "행이
>   있는가"가 아니라 **"현재 레포 요약에 대해 추출을 한 번이라도 시도했는가"**.
> - 가드를 `existing.isEmpty()` 단독 → `existing.isEmpty() && repository.getStatus() ==
>   READY && repoSummaryText != null && features_extracted_at == null`로 변경
>   (`RepoFeatureService.isBackfillEligible`).
> - 마커는 `HierarchicalSummaryIndexWriter.logFeatureExtractionCall`에서 세팅한다 — 이
>   메서드는 두 호출부(`IndexingService.extractAndWriteFeatures`, `RepoFeatureService
>   .backfill`) 모두에서 **`extractFeatures(...)`가 예외 없이 반환한 직후에만** 호출되므로,
>   "호출이 실제로 나가서 응답을 받았다"는 사실과 마커 세팅이 정확히 일치한다. 파싱 결과가
>   비어 있어도(=응답은 받았지만 쓸모없었어도) 마커는 세팅 — 즉 "빈 결과"는 신뢰하고 재시도
>   안 함.
> - **하드 실패(네트워크 오류·타임아웃·5xx 등 `extractFeatures` 자체가 던지는 예외)는
>   마커를 세팅하지 않는다** — `logFeatureExtractionCall`이 그 경우 호출되지 않기 때문에
>   자동으로 재시도가 허용된다. 판단 근거: "호출이 나가서 응답을 받은 경우"와 "호출이 아예
>   실패한 경우"를 구분해, 후자만 재시도를 허용하는 게 "봇 남용으로 인한 과금 폭주 방어"라는
>   목적과 "일시적 장애로 그 레포가 영구히 기능 없이 남는" 부작용 사이의 합리적 절충이다.
>   완전한 남용 방지(예: 레포당 backoff/rate-limit)까지는 이번 수정 범위가 아니다 — 하드
>   실패 반복도 결국 `synchronized` 락으로 동시 요청은 묶이므로, 순차 새로고침이 남용 수준
>   (초당 다수 요청)으로 오는 경우까지는 별도 rate-limit이 필요하면 그때 추가(백로그).
> - 레포 요약이 사라지는 경로(`clearRepositorySummary`+`clearRepoFeatures`)에서는 마커도
>   같이 `null`로 리셋 — 그 요약에 대한 "시도했음" 기록은 더 이상 의미가 없고, 나중에 요약이
>   다시 생기면 추출도 다시 허용돼야 한다.
> - 인덱싱 경로(1차)는 원래도 `regenerateRepoSummary` 조건으로만 도는 1회성 스텝이라
>   마커의 존재가 그 흐름을 바꾸지 않는다 — `logFeatureExtractionCall`이 매번 마커를
>   "지금 시각"으로 새로 세팅하므로, 재인덱싱으로 요약이 실제로 바뀔 때마다 마커도 자연히
>   최신 시각으로 갱신된다(별도 리셋 로직 불필요).

## ① 기능

레포 인덱싱이 끝나면(계층 요약 완료 시점), 이미 저장된 **레포 요약 + 모듈 요약**을 Haiku에 한 번 더 태워
"이 코드베이스에서 배울 수 있는 기능/주제 목록"(예: "사용자 인증", "결제 웹훅 처리", "레포 인덱싱 파이프라인")을
뽑아 저장한다. `GET /repositories/{id}/sections`가 이 기능 목록을 반환하도록 바꾸고, 프론트 칩은 그대로
"클릭하면 section 입력창을 채우는" 역할을 유지한다. **생성 로직(`GenerationService`)은 완전히 무변경** — section
문자열은 지금도 RAG 쿼리로 임베딩되어 관련 청크를 여러 파일에서 끌어오므로(`GenerationService.generate` 80-83행,
`voyageEmbeddingClient.embedQuery(section)` → `codeChunkRepository.findNearestByRepository`), 기능 라벨을
그 입력으로 쓰는 것만으로 요구사항이 충족된다.

**신규 LLM 호출 승인 확인**: 사용자가 이미 승인함(레포당 Haiku 1회, 재인덱싱 시에도 요약이 안 바뀌면 스킵 — §②-3).

## ② 방법

### A. 추출 입력 — 레포 요약 + 모듈 요약만 (원본 코드/파일 요약 금지)

`HaikuHierarchicalSummaryClient`가 이미 확립한 계층 철학을 그대로 따른다: 상위 층은 하위 요약만 입력받는다
(CLAUDE.md §4). 기능 추출은 계층에서 한 단계 더 위 — **레포 요약 1개 + 모듈 요약 전체 목록**을 입력으로 받는다
(파일 요약은 보지 않음). 구체적으로 `IndexingService.runHierarchicalSummaryPass`가 이미
`hierarchicalSummaryClient.summarizeRepository(identifier, moduleSummaryTexts)` 호출 직전/직후에 갖고 있는
바로 그 `moduleSummaries`(정렬된 `List<ModuleSummary>`)와, 그 호출이 막 만들어낸 `repoSummaryText`를 그대로
재사용한다 — **신규 조회 쿼리 없음**.

입력 크기 상한: 기존 `HaikuHierarchicalSummaryClient.HIERARCHICAL_INPUT_CHAR_LIMIT = 6000`과 동일한 관례를
새 클라이언트 안에 독립 상수로 둔다(기존 클래스도 `IndexingService.SUMMARY_INPUT_CHAR_LIMIT`을 공유하지 않고
각자 상수를 갖는 패턴 — Javadoc이 이미 "rule of three" 근거로 설명해둠). 모듈 요약이 아주 많은 레포라도 이 캡이
비용 폭주를 막는다.

### B. 추출 출력 — 구조화 JSON, 라벨+설명 1줄, 개수 상한 12개

Haiku에게 다음 형태의 순수 JSON 배열만 반환하도록 시스템 프롬프트로 강하게 지시한다(코드 펜스·설명 문장 금지 지시
포함, `HaikuHierarchicalSummaryClient`가 "Do not include markdown formatting"으로 이미 쓰는 것과 같은 스타일):

```json
[{"label": "사용자 인증", "description": "로그인·세션·토큰 검증 흐름"}, ...]
```

- **개수 상한 12개** — 프롬프트에 "최대 12개, 레포 규모에 비해 자연스러운 개수만"으로 명시하고, 파싱 후 코드에서도
  방어적으로 `list.subList(0, min(size, 12))`로 자른다(LLM이 지시를 무시할 가능성 대비 — 환각/과다 생성 위험의
  직접적 완화책).
- **라벨 길이 상한** — 프론트 칩 렌더/DB 컬럼 모두를 위해 라벨 200자, 설명 500자로 트렁케이션(코드 레벨 방어,
  프롬프트 지시와 별개로 이중 방어).
- **파싱** — Jackson으로 직접 역직렬화(`AnthropicMessageResponse`의 `content[0].text`를 이 JSON 배열로 파싱).
  응답이 코드펜스로 감싸져 오는 경우에 대비해, 첫 `[`부터 마지막 `]`까지만 잘라내는 관용적 전처리 1줄을 둔다
  (Haiku가 종종 ```json ... ``` 로 감싸는 것에 대한 흔한 실전 대응 — 신규 의존성 없음, 문자열 처리만).
- **빈/실패 시** — 파싱 실패, 빈 배열, 또는 항목이 0개면 **기능 목록을 쓰지 않는다**(기존 값이 있으면 그대로 둠,
  없으면 계속 빈 상태). 디렉토리 경로로의 폴백은 하지 않는다 — 이번 작업의 출발점이 "디렉토리는 학습 단위가
  아니다"였으므로, 실패 시 폴백이 다시 디렉토리로 돌아가면 문제를 재도입하는 셈이다. 대신 프론트는 이미
  "칩 후보가 없으면 칩 영역을 안 보여주고 자유 입력만 남긴다"는 동작을 갖고 있다(`week6-generation-ux.md` §②A) —
  이 동작을 그대로 유지하면 자연스러운 폴백이 된다.

### C. 호출 위치·타이밍 — 인덱싱 파이프라인 끝, 레포 요약이 실제로 재생성될 때만

`IndexingService.runHierarchicalSummaryPass`의 기존 흐름:

```
regenerateRepoSummary = !changedModules.isEmpty() || repository.getRepoSummaryText() == null
if (!regenerateRepoSummary) return;
...
SummaryResult result = hierarchicalSummaryClient.summarizeRepository(...);
hierarchicalSummaryIndexWriter.writeRepositorySummary(repository, result);
```

이 블록 **바로 다음**에 기능 추출 호출을 추가한다 — 즉 `regenerateRepoSummary`가 이미 계산해준 "레포 요약을
다시 만들 필요가 있는가"라는 동일한 조건을 그대로 재사용한다(별도 해시/조건을 새로 만들지 않음). 이유:

- 기능 목록의 입력(레포 요약+모듈 요약)이 레포 요약과 완전히 같은 재생성 트리거를 공유한다 — 레포 요약이 안
  바뀌면 기능 추출 입력도 안 바뀐 것이므로 재추출해도 결과가 같을 확률이 높고, 굳이 다시 태울 이유가 없다
  (증분 처리, CLAUDE.md §4).
- **완전 무변경 재인덱싱은 여전히 Haiku 호출 0회**(레포 요약도 안 만들고, 기능 추출도 안 함) — 기존 아키텍처
  불변식이 그대로 보존된다.
- "레포 요약은 만들어졌지만 모듈이 하나도 안 남은" 케이스(`moduleSummaries.isEmpty()` → `clearRepositorySummary`
  호출 분기)에서는 기능 목록도 함께 비운다(`clearRepositoryFeatures`) — 레포 요약이 사라졌는데 이전 기능 목록이
  남아있으면 존재하지 않는 모듈을 가리키는 stale 칩이 된다.
- `summarizeRepository` 호출 자체가 실패해서 `catch (Exception repoSummaryFailure)`로 스킵되는 경우, 기능
  추출도 같이 스킵된다(레포 요약이 없는데 기능만 새로 만들 근거가 없음) — 기능 추출 호출은 레포 요약 쓰기가
  **성공**한 뒤, 그 결과(새 `repoSummaryText`, 이번 패스에서 쓴 `moduleSummaries` 리스트)를 그대로 물려받아
  호출한다.

**Lazy(최초 sections 요청 시 계산) 대안은 기각** — §③-1 참고.

### D. 저장 — 신규 테이블 `repo_feature`

`module_summary`와 완전히 같은 패턴(별도 테이블, JSON 컬럼 아님) — 이 프로젝트가 이미 "1:1은 컬럼에 얹고, 1:N은
별도 테이블"이라는 관례를 `module_summary`/`repo_summary_*` 쌍에서 확립해뒀다. 기능 목록은 레포 1개당 최대 12개의
1:N 관계이므로 테이블이 자연스럽다.

```sql
CREATE TABLE repo_feature (
    id             BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    repository_id  BIGINT       NOT NULL REFERENCES repository (id) ON DELETE CASCADE,
    label          VARCHAR(256) NOT NULL,
    description    VARCHAR(512),
    display_order  INT          NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_repo_feature_repository ON repo_feature (repository_id);
```

- `module_summary`처럼 `(repository_id, ???)` 유니크 제약을 걸 자연키가 없다(라벨은 매 재생성마다 LLM이 새로
  짓는 자유 텍스트라 module_path 같은 안정적 키가 아님). 대신 **재생성 시 해당 레포의 기존 `repo_feature` 행을
  전부 지우고 새로 통째로 insert**하는 "교체" 전략을 쓴다(§②-C의 트리거가 이미 "레포 요약이 바뀌었을 때만"으로
  드물게만 발생하도록 걸러주므로, delete-all + insert-all 자체의 비용/락 영향은 무시 가능 — 최대 12행).
- `display_order`는 LLM이 반환한 순서를 그대로 보존(정렬 기준을 알파벳으로 바꾸지 않음 — 라벨은 디렉토리 경로처럼
  자연 정렬 의미가 없고, LLM이 준 순서가 보통 "중요도/등장 순"에 가까움).
- 엔티티 `RepoFeature`, 리포지토리 `RepoFeatureRepository`(`findByRepositoryIdOrderByDisplayOrder`,
  `deleteByRepositoryId`) — `ModuleSummaryRepository`와 동일한 얇은 Spring Data 인터페이스 스타일.

### E. 비용 로깅 — 신규 purpose `FEATURE_EXTRACTION`

`HierarchicalSummaryIndexWriter.writeRepositorySummary`가 이미 하는 것과 정확히 같은 패턴을 새 메서드
`writeRepoFeatures(repository, features, summaryResult)`에 넣는다: `llmCostCalculator.estimate(model,
inputTokens, outputTokens)` → `llmCallLogRepository.save(new LlmCallLog(repository, model, inputTokens,
outputTokens, estimatedCost, "FEATURE_EXTRACTION"))`. 파싱 실패로 기능을 저장하지 않는 경우에도 **호출 자체는
일어났으므로 로그는 남긴다**(비용 서사 완전성 — CLAUDE.md §3 "얼마를 어떻게 줄였나"가 누락되면 안 됨). 즉 로그
기록과 `repo_feature` 쓰기는 분리된 두 단계: (1) Haiku 호출 → 항상 로그, (2) 파싱 성공 시에만 `repo_feature` 교체.

`CostReportService.INDEXING_PURPOSES`에 `"FEATURE_EXTRACTION"`을 추가해서 인덱싱 비용 버킷에 합산되게 한다
(생성 흐름이 아니라 인덱싱 흐름에서 발생하는 호출이므로 `GENERATION_PURPOSES`가 아니라 여기).

### F. 엔드포인트 — 기존 `GET /repositories/{id}/sections` 진화

경로는 그대로 유지, 응답 형태만 `List<String>` → `List<FeatureSectionResponse>`로 바꾼다(`record
FeatureSectionResponse(String label, String description)` — `PurposeCostItem`과 같은 얇은 응답 레코드 스타일).
`RepositoryController.sections()`가 `moduleSummaryRepository` 대신 `repoFeatureRepository.
findByRepositoryIdOrderByDisplayOrder(id)`를 조회하도록 바꾼다 — 쿼리 수는 여전히 `existsById`(1) +
`findByRepositoryId...`(1) = 2개 고정, N+1 없음(직접 컬럼만 read, LAZY `repository` 연관관계 미접근).
`ModuleSummaryRepository` 의존은 컨트롤러에서 제거된다(더 이상 sections에 쓰지 않음 — 다른 곳에서 쓰이는지
확인 필요, 현재는 `GenerationService`만 사용 중이라 컨트롤러의 그 필드/생성자 인자만 제거하면 됨).

### G. 프론트 — 칩 컴포넌트 재사용, 라벨/설명만 교체

`getRepositorySections`의 리턴 타입을 `string[]` → `{ label: string; description: string | null }[]`로 바꾸고,
칩 렌더링을 `candidate` → `candidate.label`(클릭 시 `setSection(candidate.label)`), `title={candidate.
description ?? undefined}`(브라우저 네이티브 툴팁으로 보조 설명 노출 — 신규 UI 컴포넌트 없이 기존 `<button>`에
속성 하나만 추가)로 바꾼다. **자유 입력(`<input>`)은 완전히 그대로 유지** — 이 설계는 칩의 "무엇을 채워주는가"만
바꾸고, "채운 뒤에도 계속 편집 가능하다"는 기존 UX는 건드리지 않는다.

### H. 모델 규율

Haiku(`anthropic.haiku-model`, 이미 `HaikuHierarchicalSummaryClient`가 쓰는 것과 동일 설정 재사용 — 신규 모델
설정 없음). **프롬프트 캐싱은 적용하지 않는다** — 캐싱은 "여러 호출에 걸쳐 반복되는 큰 공통 컨텍스트"에 의미가
있는데(예: `GenerationService`의 레포 요약처럼 요청마다 반복 사용됨), 기능 추출은 레포당 드물게(요약이 바뀔 때만)
**한 번만** 호출되므로 캐시를 만들어도 재사용될 기회가 없다 — 캐싱 도입은 오버엔지니어링.

## ③ 대안과 기각 이유

1. **Lazy 계산(최초 `GET .../sections` 요청 시 계산+저장)** — 기각: 사용자 요청이 "레포당 1회, 인덱싱
   파이프라인 끝"을 사실상 암시(§ 배경 지시)했고, 무엇보다 **첫 요청자가 그 지연 비용(Haiku RTT)을 떠안는 게
   생성 흐름의 "가볍다, 반복" 원칙(PROJECT_SPEC §1)에 안 맞는다**. 인덱싱 흐름은 원래 "무겁다, 한 번만" 흐름이라
   여기 얹는 게 자연스럽다. lazy는 또한 "READY인데 sections를 아무도 안 불러본 레포"와 "READY고 이미 계산된
   레포"를 구분하는 추가 상태(예: `features_computed_at`)가 필요해져 모델이 더 복잡해진다.
2. **`repo_feature`를 별도 테이블이 아니라 `repository`에 JSON 컬럼으로 저장** — 기각: 이 프로젝트가 이미
   `module_summary`에서 1:N을 별도 테이블로 다뤘고, JSON 컬럼은 (a) 정렬/개수 제약을 애플리케이션 코드가 전담해야
   하고 (b) `RepoFeatureRepository`처럼 Spring Data 표준 조회 인터페이스를 못 쓴다. 최대 12행짜리 1:N 관계에
   JSON을 쓸 이유가 없다.
3. **매 `GET .../sections` 요청마다 LLM 호출** — 명시적으로 금지(CLAUDE.md §2, 사용자 지시 "반드시 1회 저장").
4. **기능 추출 실패/빈 배열 시 module_path 폴백** — 기각: §②-B에서 상술 — 문제의 출발점을 재도입.
5. **`repo_feature`에 `(repository_id, label)` 유니크 제약 + upsert(module_summary 패턴 그대로 모방)** — 기각:
   라벨이 매번 LLM이 새로 짓는 자유 텍스트라 재생성마다 문구가 미세하게 달라질 수 있다("사용자 인증" vs "인증
   흐름"). upsert 키로 쓸 안정적 자연키가 없으므로, 차라리 delete-all+insert-all이 더 단순하고 정확하다(오래된
   라벨이 새 라벨과 다르면 upsert도 결국 다른 행이 되어 orphan이 남는 문제를 그대로 갖는다 — module_summary는
   `module_path`라는 진짜 안정적 키가 있어서 이 패턴이 성립했던 것).
6. **엔드포인트를 `/repositories/{id}/sections`에서 `/repositories/{id}/features`로 개명** — 기각(이번엔): 지시에
   "기존 `/sections`가 기능 목록을 반환하도록" 명시돼 있고, 프론트가 이미 그 경로/훅 이름(`getRepositorySections`)에
   맞춰 커밋 전 상태다. 이름이 "sections"인 채로 내용물이 진화하는 것 자체는 이미 `week6-generation-ux.md`가
   "section 후보"를 모듈 경로로 잠깐 썼다가 이번에 기능으로 바뀌는 것도 같은 결의 변화 — API 소비자(프론트) 관점에서
   "생성 폼의 section 필드를 채울 후보"라는 의미는 안 바뀌었다.

## ④ 위험과 비용 영향

- **신규 LLM 호출: 명시** — Haiku, 레포당 **최대 1회**(재인덱싱 시 레포 요약이 실제로 재생성될 때만, §②-C).
  입력은 레포 요약(수백 자) + 모듈 요약 목록(최대 6000자 캡, `summarizeRepository`가 이미 쓰는 것과 동일 크기
  자료) — `REPO_SUMMARY` 호출과 같은 자릿수의 입력 토큰(대략 1,000~1,800 토큰). 출력은 JSON 배열 최대 12개
  항목(항목당 라벨+설명 합쳐 대략 20~40 토큰) → 대략 300~500 출력 토큰. **완전 무변경 재인덱싱은 이번에도
  Haiku 호출 0회**(기존 불변식 보존). 결론: 인덱싱 흐름에 `REPO_SUMMARY`와 거의 같은 크기의 호출이 하나 더
  생기는 정도 — 인덱싱 전체 비용(파일당 Haiku 요약 + 임베딩이 지배적)에 비하면 미미하다.
- **환각/모호한 라벨** — Haiku가 코드와 무관하거나 지나치게 추상적인("기타 유틸리티") 라벨을 낼 위험. 완화:
  (a) 시스템 프롬프트에 "레포 요약과 모듈 요약에 실제로 언급된 내용만" 명시, (b) 실패해도 서비스 저해 없음(칩
  없이 자유 입력으로 폴백), (c) 이건 완벽을 목표로 하지 않는 "제안"이라는 게 UX 계약(§①) — 최종적으로 section은
  여전히 자유 텍스트로 사용자가 직접 조정 가능.
- **JSON 파싱 실패** — Haiku가 지시를 안 지키고 산문/코드펜스를 섞어 반환할 가능성. 완화: 코드펜스 스트리핑
  전처리 + Jackson 파싱 실패를 다른 파이프라인 스텝과 동일하게 `catch`로 감싸 로그만 남기고 인덱싱 전체를
  실패시키지 않음(`IndexingService`의 기존 관례, `catch (Exception moduleFailure)` 등과 동일 톤).
- **동시성** — 신규 쓰기 경로 없음, 기존 `IndexingService.indexRepository`가 이미 레포 단위로 순차 실행되는
  파이프라인의 끝단에 스텝 하나 추가하는 것뿐. `writeRepoFeatures`도 `HierarchicalSummaryIndexWriter`의 다른
  메서드처럼 짧은 `@Transactional`(delete + batch insert, 최대 12행)이라 트랜잭션 보유 시간이 네트워크 호출과
  분리되어 있음(R9 원칙 그대로 적용) — 커넥션 풀 고갈 위험 없음.
- **N+1** — 없음. §②-D/F에서 상술한 대로 쿼리 수 고정.
- **하위 호환** — 이 기능 배포 시점에 이미 READY 상태인(과거에 인덱싱된) 레포는 재인덱싱 전까지 `repo_feature`가
  비어 있다 — 즉 그 레포들은 새로 재인덱싱하기 전까지 `GET .../sections`가 빈 배열을 반환(칩 없음, 자유 입력만).
  이건 명시적으로 받아들이는 트레이드오프다: 과거 데이터를 소급 채우는 백필 배치는 만들지 않는다(범위 밖, 필요하면
  사용자가 재인덱싱 트리거로 직접 해결 가능 — 기존 재인덱싱 엔드포인트가 이미 존재).

## ⑤ 신규 의존성

**없음.** Jackson(JSON 파싱)은 이미 프로젝트 전역에서 쓰는 중(`AnthropicMessageResponse` 등). 새 라이브러리 없음.

## ⑥ 테스트 계획 (실토큰 0)

### 백엔드

1. **`FeatureExtractionClient`용 페이크/목** — `HierarchicalSummaryClientTest`가 이미 하는 것과 같은 방식으로
   `RestClient`를 목/`MockRestServiceServer`(또는 프로젝트가 이미 쓰는 방식 그대로 재사용)로 HTTP 왕복을 검증.
   케이스: 정상 JSON 배열 파싱 → `FeatureExtractionResult` 반환, 코드펜스로 감싸진 응답 파싱, 12개 초과 응답의
   트렁케이션, 빈 배열 응답, 파싱 불가능한 응답(빈 결과로 처리되는지), input 트렁케이션(6000자 캡 동작).
2. **마이그레이션 테스트** — 기존 Testcontainers 기반 테스트가 Flyway를 자동 적용하므로 별도 마이그레이션
   전용 테스트는 안 만들고(기존 관례 확인 필요 — `V4` 도입 때도 전용 마이그레이션 테스트가 없었다면 동일 관례
   유지), `RepoFeatureRepositoryTest`(신규, Testcontainers)로 스키마가 맞는지 간접 검증: save/조회, 레포 격리,
   `deleteByRepositoryId` 후 빈 목록, `display_order` 순서 보존.
3. **`IndexingServiceTest`(기존 파일 확장)** — 목 `FeatureExtractionClient` 주입:
   - 첫 인덱싱(레포 요약 최초 생성) → 기능 추출 호출 1회, `repo_feature` 저장 확인.
   - 완전 무변경 재인덱싱 → 기능 추출 호출 0회(기존 "레포 요약 호출 0회" 테스트와 병렬 케이스).
   - 파일 변경으로 레포 요약이 재생성되는 재인덱싱 → 기능 추출도 재호출, 기존 `repo_feature` 행이 새 결과로
     전부 교체되는지(오래된 라벨이 안 남아있는지).
   - 레포 요약 호출 자체가 실패(예외)하는 경우 → 기능 추출은 아예 호출되지 않는지(§②-C 계약 확인).
   - 모든 파일 삭제로 `clearRepositorySummary`가 타는 경로 → `repo_feature`도 함께 비워지는지(기존
     "deletingAllFilesLeavesTheRepositorySummaryStale..." 테스트와 병렬 케이스).
   - 기능 추출 응답이 빈/파싱 실패 → 인덱싱 자체는 여전히 성공(READY), `repo_feature`는 갱신되지 않고 이전
     상태 유지(또는 최초 인덱싱이면 계속 빈 상태).
4. **`HierarchicalSummaryIndexWriterTest`(있다면 확장, 없으면 신규 최소 케이스)** — `writeRepoFeatures`가
   `llm_call_log`에 `FEATURE_EXTRACTION` 행을 남기는지, `estimated_cost` 계산에 `LlmCostCalculator`를 실제로
   호출하는지(기존 `writeRepositorySummary` 테스트와 동일 형태).
5. **`CostReportServiceTest`(기존 파일 확장)** — `FEATURE_EXTRACTION` purpose가 `indexing` 버킷에 합산되는지
   회귀 케이스 1개 추가.
6. **`RepositoryControllerTest`(기존 파일 확장, `week6-generation-ux.md`가 이미 계획해둔 sections 테스트를
   기능 버전으로 교체)**:
   - 200 + `display_order` 순서의 `[{label, description}, ...]` 목록.
   - 존재하지 않는 id → 404.
   - 기능 없음(재인덱싱 전 레포, 또는 추출 실패한 레포) → 빈 배열(에러 아님).
7. 회귀 — `./gradlew test` 전체 그린 (CLAUDE.md §2, 필수).

### 프론트 (Vitest)

1. `RepositoryDetailPage.test.tsx`(기존 확장, `week6-generation-ux.md`가 계획한 칩 테스트를 새 응답 형태로 교체):
   - `getRepositorySections` 목 응답(`[{label, description}]`)으로 칩 렌더 확인, 칩 텍스트가 `label`인지.
   - 칩에 `title` 속성으로 `description`이 들어가는지.
   - 칩 클릭 → `section` 값이 `label`로 채워짐 + 클릭 후에도 자유 편집 가능(기존 케이스 유지).
   - 빈 배열 응답 → 칩 영역 미표시(기존 케이스 유지).
   - `description`이 `null`인 항목 → `title` 속성 없이 렌더(에러 아님).

## ⑦ 구현 스케치 (코드 아님 — 파일 목록·시그니처 계획)

```
src/main/resources/db/migration/
  V5__add_repo_feature.sql          # 신규 테이블 repo_feature (§②D)

src/main/java/com/codelearn/
  domain/
    RepoFeature.java                 # 신규 엔티티 (module_summary 패턴 그대로)
  repository/
    RepoFeatureRepository.java       # 신규: findByRepositoryIdOrderByDisplayOrder, deleteByRepositoryId
  llm/
    FeatureExtractionClient.java     # 신규 인터페이스: extractFeatures(repoIdentifier, repoSummaryText,
                                      #   moduleSummaryTexts) -> FeatureExtractionResult
    HaikuFeatureExtractionClient.java  # 신규 구현 (HaikuHierarchicalSummaryClient와 형제 클래스)
    FeatureExtractionResult.java     # 신규 record: List<ExtractedFeature> features, model, inputTokens, outputTokens
    ExtractedFeature.java            # 신규 record: label, description
  service/
    IndexingService.java             # runHierarchicalSummaryPass 확장: 레포 요약 재생성 성공 시
                                      #   featureExtractionClient 호출 -> hierarchicalSummaryIndexWriter.writeRepoFeatures
                                      #   (레포 요약 clear 분기에서는 clearRepoFeatures도 호출)
    HierarchicalSummaryIndexWriter.java  # + writeRepoFeatures(repository, features, result) [delete-all+insert-all
                                      #   + llm_call_log FEATURE_EXTRACTION 기록], + clearRepoFeatures(repository)
    CostReportService.java           # INDEXING_PURPOSES에 "FEATURE_EXTRACTION" 추가
  web/
    RepositoryController.java        # sections(): moduleSummaryRepository -> repoFeatureRepository, 반환 타입 변경
    dto/
      FeatureSectionResponse.java    # 신규 record: label, description

src/test/java/com/codelearn/
  llm/
    HaikuFeatureExtractionClientTest.java   # 신규
  repository/
    RepoFeatureRepositoryTest.java          # 신규 (Testcontainers)
  service/
    IndexingServiceTest.java                # 확장 (§⑥ 케이스들)
    HierarchicalSummaryIndexWriterTest.java # 확장 또는 신규
    CostReportServiceTest.java              # 확장 (1 케이스)
  web/
    RepositoryControllerTest.java           # sections 케이스 교체

frontend/src/
  api/
    repositories.ts    # getRepositorySections 리턴 타입 변경
    types.ts (있다면)  # FeatureSection 타입 추가
  pages/
    RepositoryDetailPage.tsx        # 칩 렌더: candidate.label / title=candidate.description
    RepositoryDetailPage.test.tsx   # 확장
```

이번 슬라이스에서 `GenerationService`/`SonnetGenerationClient`/`VoyageEmbeddingClient`/기존 `module_summary`
관련 코드는 전혀 변경하지 않는다 — section이 여전히 RAG 쿼리 문자열이라는 계약(`GenerationService.generate`)은
100% 그대로 재사용된다.

## 구현 로그 (사후, 2026-07-21)

설계·addendum이 이미 다룬 배경은 반복하지 않는다. 여기는 설계 승인 이후 구현 중 실제로 일어난 일만 기록.

**1. 최종 채택.** 설계 그대로: 레포 요약 + 모듈 요약(원본 코드 미접근)을 `HaikuFeatureExtractionClient`에
1회 태워 기능 목록(label/description)을 뽑고 `repo_feature`(V5)에 delete-all+insert-all로 저장. 트리거는
두 경로 — (1차) `IndexingService.runHierarchicalSummaryPass`가 레포 요약을 실제로 재생성할 때만(완전
무변경 재인덱싱은 여전히 호출 0회), (2차) addendum이 승인한 대로 이미 READY인 과거 레포를 위한 최초
`GET .../sections` 시점 lazy 백필(`RepoFeatureService`, 레포별 락으로 동시 요청 직렬화).
`GenerationService`는 무변경 — section 문자열이 RAG 쿼리라는 계약이 그대로 재사용됨. 프론트는 칩 컴포넌트를
그대로 재사용하되 렌더 대상만 디렉토리 경로 → `{label, description}`으로 바꿨고, 자유 입력·materialType
드롭다운은 손대지 않았다.

**2. 실사용에서 잡은 것.** 브라우저로 dev-blog 샘플 레포 상세 페이지를 열어 실검증: 재인덱싱 이력이 없는
과거 레포라 최초 진입 시 lazy 백필이 실제로 발동해 기능 칩 10개가 생성됐고, 페이지를 새로고침해 같은
`GET`을 다시 보내도 추가 Haiku 호출이 없음(무료 재조회)을 확인했다. `GET /reports/cost`로 실제 청구 흐름도
대조 — 이 백필 1회로 인덱싱 버킷 총액이 $0.556 → $0.557로 +$0.0036 증가한 것을 실측했고, 이는 설계 §④가
예측한 "REPO_SUMMARY 호출과 같은 자릿수" 범위와 일치했다.

이 실검증이 진행되는 동안 리뷰(agent-b-reviewer)가 별도로 워킹트리를 감사해 **심각(critical) 비용 누수**를
발견했다: 최초 구현의 백필 가드는 "`repo_feature` 행이 존재하는가"만 봤는데, 추출이 예외로 실패하거나
성공했지만 빈 배열을 반환하면 행이 하나도 안 생겨 가드가 계속 `false`로 남았다. 그 결과 그 레포에 대한
**다음 `GET .../sections` 요청마다 실제 유료 Haiku 호출이 반복**되는 경로가 있었다 — 새로고침·모니터링
봇에 무방비. 브라우저 실검증 자체는 (운 좋게) 첫 백필이 정상 성공한 케이스만 지나갔기 때문에 이 경로를
직접 재현하지는 못했고, 코드 감사로만 발견됐다.

수정: `repository.features_extracted_at`(V6, nullable 타임스탬프)을 추가해 가드의 의미를 "행이 있는가"에서
"이 레포 요약에 대해 추출을 한 번이라도 **시도**했는가"로 바꿨다. 마커는
`HierarchicalSummaryIndexWriter.logFeatureExtractionCall`에서, `extractFeatures(...)`가 예외 없이
반환한 직후에만 세팅한다 — 즉 "호출이 나가서 응답을 받았다"와 마커 세팅이 정확히 일치하고, 빈 결과도
신뢰해 재시도하지 않는다. 반대로 하드 실패(네트워크 오류·타임아웃·5xx)는 그 지점에 도달하지 못하므로
마커가 세팅되지 않고 자동으로 재시도가 허용된다 — "봇 남용 방어"와 "일시적 장애로 영구 스타브되지 않음"
사이의 절충. 재검토(`docs/reviews/week6-feature-sections.md` §3-A)에서 새 회귀 테스트
(`emptyExtractionResultIsNotRetriedOnASubsequentGetSectionsCall`,
`extractionFailureIsRetriedOnASubsequentGetSectionsCall`)로 이 비대칭이 정확히 고정됐음을 확인했고, 심각
등급은 해소로 판정됐다. 재검토가 새로 지적한 미약 1건(락 재확인이 마커만 보고 `status`/`repoSummaryText`는
재확인 안 함, 극히 드문 레이스·안전하게 격리됨)은 이번 수정 범위 밖으로 남겨뒀다.

**3. 관련 버그(별개, 같은 세션) — 생성 500(NPE) 픽스.** 브라우저 실검증 중 학습자료 생성 요청이 500을
반환하는 것을 발견했다. 원인은 `SonnetGenerationClient`가 Anthropic 응답의 `content` 배열 **첫 블록을
무조건 텍스트 블록으로 가정**(`content.get(0).text().strip()`)했던 것 — 실제 `claude-sonnet-5` 응답에
`type != "text"`이거나 `text == null`인 블록이 섞여 오면 그 자리에서 NPE가 났다. 이건 W5 배포 런북이 이미
"실제 레포·Sonnet 최종 검증에서만 드러날 수 있는 취약점"으로 예상해뒀던 종류의 문제가 실제로 재현된
사례다. 수정은 `content`에서 `type == "text" && text != null`인 블록만 순서를 보존해 이어붙이고, 유효한
텍스트 블록이 하나도 없으면 NPE 대신 원인 메시지가 있는 `IllegalStateException`을 명시적으로 던지도록
하드닝했다. 이 픽스는 기능-section 슬라이스와 무관한 생성 견고성 문제라 **커밋을 분리**하는 것을 권고한다
(리뷰 §9도 동일하게 "그 자체로 커밋 가능한 상태"로 별도 판정).

**4. 리뷰/QA 확정.** 최초 리뷰는 심각 1건(위 §2 백필 비용 누수)·보통 1건(`backfillLocks` 무제한 증가 —
이미 백로그에 기록돼 있었음을 확인)·미약 2건이었고, critical-fix 재검토에서 심각 0건(해소)·보통 0건 신규·
미약 1건 신규로 마무리됐다. QA는 프론트 XSS(칩 라벨/설명 모두 React 자동 이스케이프 경로, `dangerouslySetInnerHTML`
0건), 백필 레이스(2-스레드 `CyclicBarrier` 락 테스트), JSON 파싱 하드닝(코드펜스 스트리핑·빈 배열·null
label 방어)을 커버했다. `./gradlew test`(Node 없이 백엔드만) 전체 그린, `npm test`(프론트 Vitest)도 그린.
신규 의존성 0(빌드 파일 diff 없음), 삭제 파일 0.

**5. 유보(backlog) — 이번에 확인·보강한 것만.** 아래 항목들은 이미 `docs/backlog.md`에 기록돼 있음을
확인했다(누락 없음): 백필 남용 레포당 rate-limit(design §④가 이미 "이번 수정 범위 아님"으로 명시),
`backfillLocks` 무제한 증가(리뷰 §3 발견 #2로 문구까지 정정 반영), `IllegalStateException` → 502 매핑,
Haiku 3개 클라이언트 동일 파싱 하드닝 필요성, `materialType` 타입별 프롬프트 하드 분기, 파싱 실패 시
Sonnet 호출의 비용 미기록. 파싱 실패로 인한 `repo_feature` 저장 미기록 자체는 설계상 의도된 동작(§②-B
"실패 시 폴백 없음")이라 별도 백로그 대상이 아니고, 비용 로깅은 §②-E대로 호출 자체는 always-log이므로
갭이 없음. 이번 세션에서 새로 승인된 **예상 비용 표시**(생성 요청 전 사용자에게 대략적 비용을 미리
보여주는 UX)는 이전 어떤 문서에도 없던 신규 항목이라 `docs/backlog.md`에 새로 추가했다.
