# 리뷰: 생성 전 예상비용(최악 상한) 표시

WORKFLOW §4/§6 형식. 대상: 미커밋 diff (main `e21526e` 위), 설계 `docs/design/generation-cost-estimate.md`.
리뷰어: agent-b-reviewer. 커밋/푸시는 하지 않음(리뷰 리포트만).

## 총평

차단 사유 없음. 상한 계산의 핵심 로직("최장 K개 합")과 구조적 LLM 호출 0 방어선은 설계대로
정확히 구현됐고, 리포트 오염 없음(별도 엔드포인트/DTO)도 확인. `./gradlew test --max-workers=1`
(전체 재실행, testcontainers 포함) green, `npx vitest run` 113/113 green, `tsc --noEmit` 0 에러.
신규 의존성/스키마 변경/키 하드코딩 없음. 발견된 이슈는 전부 미약(minor) 등급 2건 — 병합을
막을 사유 아님, 다만 기록해둘 가치는 있음.

## 코드별 점검

### `CodeChunkRepository.findLargestEmbeddedContentLengths`
- `LENGTH(c.content)`만 SELECT, `embedding IS NOT NULL` 필터, `ORDER BY ... DESC LIMIT :limit`.
  콘텐츠 본문을 애플리케이션으로 옮기지 않음 — 대용량 텍스트 미이동 요구사항 충족.
- 기존 `findNearestByRepository`와 동일한 `LIMIT :param` JPQL 패턴 재사용, 테스트 3건(내림차순
  top-K, embedding NULL 제외, 빈 레포)이 각 분기를 실제로 검증. **판정: 정확.**

### `GenerationEstimateService` — 구조적 LLM 호출 0
- 생성자 인자에 `VoyageEmbeddingClient`/`GenerationClient`가 존재하지 않음을 직접 확인
  (import 목록에도 없음). `GenerationEstimateServiceTest`가 이 두 타입을 아예 참조하지 않고도
  컴파일·통과한다는 사실 자체가 증거라는 설계 주장 그대로 성립. **제약① 충족, 심각/보통 이슈 없음.**

### 상한 공식 정확성
- "임의 K개 합 ≤ 최장 K개 합" 수학적 성립 확인(모듈/청크 모두 `sorted(reverseOrder).limit(K)`
  후 합산 — 실제 RAG가 어떤 K개를 고르든 상한 방향 보존).
- `min(topK, count)`는 모듈 쪽에서 `Math.min(topK, moduleSummaries.size())`로 명시적으로 계산되고,
  청크 쪽은 `findLargestEmbeddedContentLengths(repositoryId, topK)`가 `LIMIT topK`라 자연히
  보유량 이하로 잘림 — `findNearestByRepository`의 `LIMIT topK`와 정확히 같은 semantics.
  **판정: 일치.**
- `CHARS_PER_TOKEN = 3.0`은 3.5~4자/토큰이 흔한 영어 산문 경험칙보다 낮게 잡아 토큰 수를
  과대추정하는 방향 — 안전 쪽. `Math.ceil` 사용도 안전 쪽.
- 가격은 `anthropicProperties.getSonnetModel()`(기본 `claude-sonnet-5`, list가 $3/$15)을
  그대로 사용, intro가로 낮추지 않음 — 설계 제약③ 그대로.
- **미약(minor) #1 — repository `identifier` 길이가 상한 공식에서 완전히 누락됨.**
  실제 프롬프트는 `"Repository: " + repository.getIdentifier() + '\n'`을 조립하는데
  (`GenerationService.buildUserMessage`), `identifier`는 `RequestValidation.MAX_IDENTIFIER_LENGTH
  = 512`까지 허용된다. `GenerationEstimateService`의 `BOILERPLATE_PADDING_CHARS = 300`은
  고정 라벨 리터럴들(`"Repository: "`, `"Requested topic/section: "` 등, 합 ≈123자)만 커버할
  의도였고 `identifier`는 설계 문서 표(§②)에도, 위험 목록(§④)에도 아예 언급이 없다. 계산해보면
  300 - 123 ≈ 177자의 여유가 있는데, `identifier`가 177자를 넘으면(512자까지 가능) 초과분만큼
  실제 프롬프트가 계산된 상한을 넘을 수 있다 — "진짜 상한이어야 한다"는 제약③을 극단값에서 깬다.
  다만 금액 영향은 최악(512자 초과분 335자 ≈ 112토큰)이라도 Sonnet 입력 단가 $3/MTok 기준
  ≈$0.0003 수준으로, 설계 문서가 이미 수용한 위험#4(section/materialType 드리프트, 320자
  ≈$0.0003)와 같은 자릿수다. 이 프로젝트 타깃(1인 개발자 자기 레포, `PROJECT_SPEC.md` §0)에서
  512자에 가까운 identifier는 비현실적이라 실질 위험은 낮음.
  **권고**: 병합을 막을 사유는 아니고, `docs/design/generation-cost-estimate.md` §④에 위험#8로
  짧게 기록해두거나(문서만 갱신), 여유가 있을 때 `BOILERPLATE_PADDING_CHARS`에 `identifier` 길이
  실측값을 더하는 한 줄 수정으로 완전히 닫을 수 있음.
- **미약(minor) #2 — 모듈 summary 라벨(`modulePath`) 길이도 같은 방식으로 누락.**
  `buildUserMessage`가 쓰는 라벨은 `moduleSummary.getModulePath()`(빈 값이면 `"(repository
  root)"`)이지 `summaryText`가 아닌데, `GenerationEstimateService`는 `summaryText.length()`만
  합산하고 `MODULE_SUMMARY_PADDING_CHARS_PER_ITEM = 150`으로 라벨+구분자를 뭉뚱그린다. 모듈
  경로 길이에는 검증 상한이 없어(파일 경로 기반, 서버가 인덱싱 중 만들어냄) 이론상 150자를
  넘는 깊은 디렉터리 구조에서 근소하게 타이트하지 않을 수 있다. 위 #1과 같은 성격·같은 자릿수
  금액 영향(무시 가능)이라 별도 항목으로 분리했지만 사실상 하나의 패턴 — "가변 길이 식별자를
  flat 패딩에 암묵적으로 욱여넣은 자리가 두 곳" 정도로 같이 다뤄도 됨.

### 리포트 미오염 (제약②)
- `GenerationEstimateResponse`는 `CostReportResponse`와 완전히 분리된 별개 record, 별도
  엔드포인트(`GET /{id}/generation-estimate`) — 기존 `GET /{id}/cost`와 무관. `docs/decisions.md`의
  "리포트=실측만" 원칙 그대로 준수. **문제 없음.**

### 예외 재사용
- 404(`RepositoryNotFoundException`)/409(`RepositoryNotReadyException`,
  `NoIndexedContentException`) 모두 `GenerationService.generate`와 동일 타입 재사용,
  `RepositoryControllerTest`가 각각의 HTTP status를 직접 검증. **일치.**

### 프론트
- `estimateState`는 `invalidId || !isReady`일 때 `Promise.resolve(null)`이라 READY가 아니면
  fetch가 나가지 않음 — 테스트로 검증됨(`does not call getGenerationEstimate while ... not READY`).
- `estimateState.data`가 없으면 캡션 자체를 숨김(로딩/실패/미대상 공통 처리) — 겁주는 숫자만
  튀어나오는 상황 없음.
- `maxEstimatedCostUsd == null`일 때 기존 `formatUsd`가 `—`로 처리, 별도 분기 없이 재사용 —
  설계·구현 일치.
- `ConfirmDialog` 컴포넌트 자체는 무변경, 호출부 `warning` 문자열만 확장 — 오버엔지니어링 없음.
- 실측 평균(`costState.data.avgGenerationCostPerMaterialUsd`)을 신규 fetch 없이 이미 로드된
  값으로 나란히 표시 — 설계 그대로.

### 드리프트 방어 (§④ 위험 4)
- `MAX_SECTION_LENGTH=256`/`MAX_MATERIAL_TYPE_LENGTH=64`가 `MaterialController`의 값과
  정확히 일치함을 직접 대조 확인. `service`→`web` 역참조를 피하려 복제한 선택과 주석 근거
  타당. (identifier/modulePath는 애초에 상수화된 "검증 상한"이 없어 이 패턴을 그대로 적용할
  수 없었던 것으로 보이며, 그래서 #1/#2가 남은 것으로 판단됨.)

### 오버엔지니어링 / 범위 이탈
- 없음. `GenerationEstimateService`는 계산 전용, 새 컨트롤러 클래스 신설 없이 기존
  `RepositoryController`에 메서드 1개 추가하는 기존 패턴(`/progress`, `/sections`) 재사용.
  프론트도 기존 컴포넌트·훅·포맷터 재사용, 신규 UI 컴포넌트 0.

### N+1 / 커넥션풀
- 요청당 쿼리 4개 고정(레포 조회 1 + `existsEmbeddedByRepositoryId` 1 + 모듈 `findByRepositoryId`
  1 + 신규 길이 쿼리 1), 반복문 안에서 쿼리를 추가로 던지지 않음. 읽기 전용, v0 스케일에서
  문제 없음.

## Hard Rule 체크 (CLAUDE.md §2)
- `./gradlew test` 통과 — 확인(전체 재실행, testcontainers 포함).
- 신규 LLM 호출 — 없음, 구조적으로 차단됨(위 참조).
- 원본 소스코드 DB 저장 — 이 슬라이스는 DB에 아무것도 쓰지 않는 순수 읽기 엔드포인트, 해당
  사항 없음.
- 신규 의존성 — 없음(`build.gradle`/`package.json` diff 없음 확인).
- 파일 삭제 — 없음.
- API 키 하드코딩 — 없음(신규 파일 grep 확인).

## 등급 요약
- 심각(critical): 0건
- 보통(moderate): 0건
- 미약(minor): 2건 (identifier 길이 누락, modulePath 라벨 길이 누락 — 둘 다 sub-cent 수준
  금액 영향, 병합 차단 사유 아님, 후속 문서화/한 줄 수정 권고)

## 다음 단계
agent-a-coder에게 구현 "왜" 로그 작성을 요청합니다(WORKFLOW §2). 로그에 위 미약 이슈 2건을
"알려진 한계"로 짧게 남기는 것을 권장하되, 필수는 아닙니다.
