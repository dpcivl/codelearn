# decisions.md — 큰 결정과 "왜"의 기록

CLAUDE.md §7이 예고한 문서, Week 6에서 처음 생성한다(design doc week6-cost-report.md §①). 코드 변경 이력이 아니라 **"왜 이 구조를 골랐고, 그 결과가 숫자로 어땠는지"**를 남긴다 — 주 대상은 면접 서사(PROJECT_SPEC §0)와, 나중에 이 프로젝트를 다시 열어봤을 때의 나 자신.

---

## Week 6 — 비용 절감 서사: "요청당 ~$1" → 실측 수치

### 나이브 관찰 (비측정, 서술 — PROJECT_SPEC §0/§2)

프로젝트 시작 시점의 관찰: 레포를 인덱싱 없이 매 요청마다 통째로 LLM 컨텍스트에 다시 넣는 나이브 구현이었다면 요청당 ~$1 수준이 나왔을 것이라는 **개발 초기 서술**이다. 이 값은 `llm_call_log`에 남은 실측이 아니다 — DB 집계값과 나란히 섞으면 신뢰도가 다른 두 숫자가 같은 근거처럼 보이므로, `GET /reports/cost`/`GET /repositories/{id}/cost` 응답에는 절대 넣지 않는다(design §②, "허수 금지"). 이 문서에서만, 실측과 명확히 구분해 언급한다.

### 실측값 (W5 첫 실사용 검증, `docs/costs.md`와 정합)

이번 슬라이스로 구현한 `GET /reports/cost`는 `llm_call_log`를 항상 최신으로 집계하는 라이브 쿼리다. 이 문서를 쓰는 시점엔 로컬 개발 DB가 영속 인스턴스가 아니라 매 검증마다 새로 뜨는 상태라, 이미 `docs/costs.md`에 사람이 직접 기록해 둔 **2026-07-21 W5 첫 실제 end-to-end 검증(로컬)** 값을 인용한다 — 그 마일스톤을 만든 호출들이 바로 이 리포트가 앞으로 집계할 대상과 정확히 같은 6개 purpose(`FILE_SUMMARY`/`MODULE_SUMMARY`/`REPO_SUMMARY`/`EMBEDDING`/`QUERY_EMBEDDING`/`GENERATION`)다:

| 구분 | 실측 비용 | purpose |
|---|---|---|
| 인덱싱 (레포당 1회) | ≈$0.02 | `FILE_SUMMARY` + `MODULE_SUMMARY` + `REPO_SUMMARY` + `EMBEDDING` (Haiku 요약 + Voyage 임베딩) |
| 생성 (자료 1편) | ≈$0.05 | `QUERY_EMBEDDING` + `GENERATION` (Voyage 쿼리 임베딩 + Sonnet 생성) |
| 합계 | ≈$0.072 | — |

`GET /reports/cost` 응답 필드로 대응시키면: `indexing.costUsd` ≈ $0.02, `generation.costUsd` ≈ $0.05, `avgGenerationCostPerMaterialUsd`(생성비 합 ÷ `learning_material` 수) ≈ $0.05(자료가 1편뿐이던 시점 기준). 앞으로 실사용이 쌓이면 이 엔드포인트를 다시 호출해 최신 실측으로 이 표를 갱신한다 — 그게 이 리포트를 "쿼리 한 방으로 항상 최신"으로 설계한 이유(design §①).

### 왜 이렇게 줄었는가 — 아키텍처 불변식과 리포트 필드의 대응

`GET /reports/cost`의 `byPurpose`/`byModel`/`indexing`/`generation` 분해가 CLAUDE.md §4 네 불변식이 각각 어디서 비용을 줄이는지 숫자로 보여준다:

1. **인덱싱 재사용** — `FILE_SUMMARY`/`MODULE_SUMMARY`/`REPO_SUMMARY`/`EMBEDDING`은 레포당 1회만 기록된다(재인덱싱해도 파일 해시가 같으면 증분 스킵이라 반복되지 않음). 리포트의 `indexing` 버킷이 이 4종의 합계 — 무거운 지출이지만 **반복되지 않는 지출**이라는 게 핵심.
2. **모델 이중화** — `byModel`을 보면 호출 수 대부분(파일/모듈/레포 요약)이 저단가 Haiku(입력 $1/output $5 per MTok)를 지나가고, 고단가 Sonnet(입력 $3/output $15)은 자료 생성 1편당 1회만 등장한다. 토큰 절대량이 아니라 **비싼 모델을 지나가는 비중을 최소화**하는 게 이 지표가 증명하는 것.
3. **RAG로 관련 청크만** — `generation` 버킷(`QUERY_EMBEDDING`+`GENERATION`)이 레포 전체가 아니라 top-k 청크만 투입한 결과다. `avgGenerationCostPerMaterialUsd`가 자료를 늘려도(레포를 다시 분석하지 않으므로) 낮게 유지되는 게 이 대비의 실측 증거 — `indexing.costUsd`(레포당 1회, 무거움)와 `avgGenerationCostPerMaterialUsd`(자료당, 가벼움)를 나란히 보여주는 게 design §②가 의도한 "무거운 건 한 번, 가벼운 게 반복"의 숫자 증명이다.
4. **프롬프트 캐싱** — 반복되는 공통 컨텍스트(시스템 프롬프트 등)에 적용돼 있으나, `SonnetGenerationClient`가 아직 `cache_creation_input_tokens`/`cache_read_input_tokens`를 파싱하지 않아(W4c 기존 backlog) 캐시로 절감된 실제 효과가 `estimated_cost`에 반영되지 않는다 — 즉 캐싱이 있는데도 리포트 숫자는 캐싱이 없는 것처럼(더 비싸게) 보일 수 있다. 아래 정확도 한계 참고.

### 정확도 한계 — `estimated_cost`는 실비용이 아니라 추정치

`GET /reports/cost` 응답과 이 서술 모두에서 명시할 것 (design doc §④):

- **과다 추정 가능**: 프롬프트 캐시 히트 시 실제 청구는 캐시 읽기 단가(더 저렴)인데 `LlmCostCalculator`는 캐시 여부를 모르고 일반 input 단가로 계산한다. 캐싱이 늘수록 리포트의 `totalEstimatedCostUsd`가 실제보다 과다해질 여지가 커진다.
- **과소 추정/누락 가능**: 가격표에 없는 모델·pre-W4c 레코드는 `estimated_cost IS NULL`이라 조용히 0으로 잡히지 않고 집계에서 빠지며, 그 개수는 `unpricedCallCount`로 별도 노출된다(과다청구가 아니라 "이 숫자가 전체를 못 커버할 수 있다"는 신호). `GenerationService`가 임베딩 성공 후 `chunks.isEmpty()`로 예외를 던지는 드문 경로에서는 그 Voyage 호출이 로그 자체가 없어(과소 추정 방향의 별개 갭, 기존 W4c backlog와 같은 종류) 이번 리포트가 "완전한 실측"이 아니라 "기록된 것 기준"의 최선 근사임을 함께 밝힌다.
- 응답 필드명 자체가 `estimated`를 명시(`totalEstimatedCostUsd`)하고, 실제 Anthropic/Voyage 청구서와 다를 수 있음을 이 문서와 API 양쪽에 남긴다.

### 참고 — 이번 슬라이스가 만든 엔드포인트

- `GET /reports/cost` — 전체(모든 레포 합산).
- `GET /repositories/{id}/cost` — 레포 하나로 스코프(존재하지 않으면 404).
- 공통 응답: `CostReportResponse`(`repositoryId`, `repositoryCount`, `totalCalls`, `totalEstimatedCostUsd`, `unpricedCallCount`, `byPurpose`, `byModel`, `indexing`, `generation`, `materialCount`, `avgGenerationCostPerMaterialUsd`) — 신규 LLM 호출 0, 순수 DB 집계(design doc `docs/design/week6-cost-report.md` 전문 참고).

## Week 6 — UI 방향을 정적 HTML → React SPA로 뒤집은 이유

### 처음 결정 (Week 1, CLAUDE.md §1 Non-goal)

프로젝트 초기부터 "화려한 UI → 최소 REST + 텍스트 확인만"을 명시적 non-goal로 못박았다. 근거:
이 프로젝트의 핵심 증명 대상은 "레포 인덱싱→요약→RAG 생성"이라는 백엔드 파이프라인이지 프론트엔드
숙련도가 아니고, v0 단계에서 프레임워크·빌드 도구·상태관리를 얹으면 오버엔지니어링(핵심 규칙:
"세로 슬라이스 하나만, Phase 순서를 건너뛰지 말 것")과 정면 충돌할 위험이 컸다. 그래서 Week 6은
`week6-minimal-ui.md`(정적 HTML + `fetch()` 바닐라 JS, 신규 의존성 0)로 먼저 설계됐다.

### 뒤집은 이유

사용자가 Week 6 진행 중 이 결정을 의식적으로 재검토·번복했다: 정적 HTML/바닐라 JS로도 기능은
충족되지만, 화면이 5개(목록/등록/상세/자료상세/비용)로 늘고 상태(로딩/에러/폴링)가 얽히기
시작하면 바닐라 JS의 DOM 조작 코드가 오히려 React 컴포넌트 트리보다 읽기 어려워지는 지점을
넘어섰다는 판단, 그리고 실제 배포된 서비스로서의 완성도(면접·포트폴리오 서사에도 유리)를 위해
"진짜 프레임워크 기반 UI"로 가치가 이동했다. 핵심은 **"화려한 UI 금지"라는 non-goal 자체를
지운 게 아니라, "화려함"의 기준선을 유지한 채(디자인 시스템·인증·i18n·SSR은 여전히 non-goal)
구현 수단만 업그레이드한 것** — `docs/design/week6-frontend-react.md` §①이 이 구분을 명시.

### 왜 이 타이밍에 번복이 저렴했는가

Week 1~5의 세로 슬라이스가 이미 REST API(`RepositoryController`/`MaterialController`/
`CostReportController`)로 완결돼 있었기 때문에, UI 레이어 교체가 **백엔드 코드를 한 줄도 건드리지
않는** 순수 프레젠테이션 계층 교체로 끝났다(신규 REST 엔드포인트 0개, `GET /repositories`는 이미
정적 UI 설계 때 추가되어 그대로 재사용). "인덱싱은 한 번만, 요청마다 레포를 다시 분석하지 않는다"는
아키텍처 불변식과 마찬가지로, REST API를 프론트엔드 구현 방식과 분리해 둔 설계가 이런 늦은 방향
전환의 비용을 낮췄다 — 계층을 분리해두면 상위 계층(UI)의 선택은 나중에 바꿔도 싸다는 걸 보여주는
사례.

### 무엇이 non-goal로 남았는가

`docs/design/week6-frontend-react.md` §①: 인증/로그인, 페이지네이션, 실시간 WebSocket/SSE, i18n,
다크모드 "전용" 토글(라이트/다크는 `prefers-color-scheme` CSS로만 대응, 별도 상태·토글 UI는
없음), 디자인 시스템/컴포넌트 라이브러리(MUI 등), 서버사이드 렌더링(Next.js) — "React를 썼다"가
"UI 스코프를 넓혀도 된다"는 뜻이 아니라는 걸 설계 문서에 재확인해 둔 것도 이번 결정의 일부.

## Week 6 — 크레딧 BM(수익화)은 Phase 2로 park

사용자가 크레딧 충전 기반 수익화(요청당 실변동비 pass-through)를 제안했으나, 지금 착수하지 않고
`docs/backlog.md`의 Phase 2 항목으로만 기록하기로 결정했다(2026-07-21). 이유: 계측 인프라
(`llm_call_log.estimated_cost`, `GET /reports/cost`)는 이미 갖춰져 있지만, 결제를 붙이려면
인증/멀티유저(Phase 1)가 먼저 있어야 "누구의 크레딧인지"가 성립하고, 그 외에도 PG 연동·크레딧
원장 reserve→settle·가격/마진·환불정책까지 완전히 별개의 설계 축이 필요하다. v0 로드맵
(UI→배포→포트폴리오 완성)을 먼저 끝내고, 수익화는 실제 수요가 확인된 뒤 재검토한다 — 지금은
설계·기록만 남겨 나중에 착수 비용을 낮춰두는 선에서 멈춘다.

## Week 6 — 배치 API 인덱싱: 정량 근거로 "보류" 결정 (2026-07-21)

사용자가 API 비용 절감책(싼 모델·프롬프트 캐싱·배치 API)을 요청 → 검토 결과 배치 API가
유일한 미개척 레버였다(Haiku는 이미 최저가 티어, Sonnet 생성 캐싱은 이미 구현, Haiku 파일요약
프롬프트는 4096토큰 캐싱 최소치 미만이라 캐싱 이득 없음). 설계를 완성하되(`docs/design/
batch-api-indexing.md`) **구현은 보류**하기로 결정.

**보류 근거(정량):**
- 절감액이 작다. 배치 = 입출력 50% 할인이지만 **인덱싱은 레포당 1회 재사용**이 설계 원칙이라
  절감이 반복되지 않는다. 추정 레포당 ≈$0.66→≈$0.33, 실측 1회 인덱싱(`docs/costs.md` ≈$0.02)
  규모와 비교해도 미미. 단일 사용자 v0.
- 복잡도가 그에 비해 크다. 파일 루프를 "제출→폴링→일괄 수확" 2단계로 재구조화, 블로킹 폴링이
  작은 `@Async` 스레드풀(운영 2)을 배치 대기시간만큼 점유, 제출 단계 all-or-nothing(파일 단위
  실패 격리 저하), 그리고 방금 만든 `/progress`·`lastActivityAt` 하트비트(week6-indexing-status)
  설계 정면 충돌 — 배치는 "끝에 한꺼번에" 써서 "잘 도는 배치가 멈춘 것처럼" 보이는 바로 그
  오해를 재도입한다.
- **면접 서사**: "배치로 비용 반감"보다 "정량 근거로 절감액을 측정하고 복잡도 대비 보류를 문서로
  결정"이 PROJECT_SPEC §0(실서비스 판단력)에 더 부합. 이 설계 문서 자체가 그 증거.

**다시 꺼낼 조건(문서에 명시):** (a) 멀티유저로 동시/반복 인덱싱 볼륨 증가, (b) 대상 레포가
dev-blog(156파일) 규모를 크게 초과, (c) `/progress`를 배치 친화적으로 재설계할 다른 이유 발생.
그 시점엔 설계 §②~§⑦을 그대로 구현 착수점으로 사용.

---

## Haiku 인덱싱 클라이언트 3개 응답 파싱 하드닝 (2026-07-21, 실사용 안정성 후속)

### 배경
`SonnetGenerationClient.generate`가 실제로 프로덕션에서 500(NPE)을 낸 픽스 — Anthropic
`content` 배열의 첫 블록이 텍스트라고 가정(`.get(0).text().strip()`)했다가, `type != "text"`
이거나 `text == null`인 블록이 섞인 응답에서 NPE. 그 픽스가 남긴 백로그("동일 하드닝 필요",
`docs/backlog.md`)를 이번 슬라이스에서 처리 — 이미 승인·검증된 패턴을 그대로 옮기는 기계적
수정이라 설계 문서 없이 이 로그로 대신한다(작업 지시 원문 기준).

### 확인 결과 — 3개 다 취약, "이미 안전"한 클라이언트는 없었음
`HaikuSummaryClient`(파일 요약)·`HaikuHierarchicalSummaryClient`(모듈/레포 요약)·
`HaikuFeatureExtractionClient`(기능 추출) 모두 동일하게 `response.content().get(0).text()
.strip()`을 쓰고 있었다 — 세 클래스가 같은 시점(Week 2~6)에 같은 요청/응답 셰이프를 손으로
복붙해 만들어졌다는 점(각 클래스 Javadoc의 "rule of three" 코멘트가 이미 이 중복을 자인)을
감안하면 자연스러운 결과.

### 적용한 패턴 (Sonnet과 동일, 단 한 가지 의도적 차이)
`content` 스트림에서 `type=="text" && text!=null`인 블록만 순서 유지로 필터링해 이어붙이고
`.strip()` — Anthropic 응답이 `content[0]`을 "thinking" 등 비텍스트 블록으로 채우고 실제 답을
뒤에 붙일 가능성을 방어한다.

**차이점**: Sonnet은 "이어붙인 뒤 strip한 최종 문자열이 blank인가"로 빈 결과를 판정했다. 이
방식을 그대로 옮기면 `HaikuSummaryClientTest#whitespaceOnlySummaryTextIsStrippedToEmptyString
NotRejected`(텍스트 블록은 있으나 공백뿐인 응답을 예외 없이 빈 문자열로 통과시키는, 이미
문서화된 기존 관대한 동작)가 깨지는 회귀가 됐을 것이다. 그래서 세 클래스 모두 **"필터링된
블록 리스트가 비었는가"**로 판정을 바꿨다 — 텍스트 블록이 하나도 없으면(진짜 "전무") 기존
클래스가 이미 쓰는 스타일대로 `IllegalStateException`(원인 개수 포함 메시지)을 던지고,
텍스트 블록은 있지만 공백뿐이면 기존처럼 빈/공백 문자열을 그대로 통과시킨다(각 클래스의
사후 처리 — `HaikuFeatureExtractionClient`의 JSON 파싱 등 — 는 그 문자열에 그대로 수행).

### 비용 로깅 사각 (관찰만, 이번 범위 아님)
세 클라이언트 모두 비용 로깅(`llm_call_log`)은 클라이언트가 아니라 호출자
(`FileIndexWriter`/`HierarchicalSummaryIndexWriter`)가 `SummaryResult`/
`FeatureExtractionResult`를 받은 뒤 수행한다. 즉 새로 추가한 "텍스트 블록 전무"
`IllegalStateException` 경로는 Sonnet과 완전히 같은 사각을 가진다 — Anthropic 호출은 성공해
과금됐지만(`response.usage()`까지 파싱 끝난 상태) 결과 객체가 만들어지지 않아 비용이 기록되지
않는다. 지시대로 비용 기록 경로 재설계는 이번에 하지 않고 `docs/backlog.md`에 관찰만 추가.
정상 응답 경로의 로깅(호출자가 `SummaryResult`/`FeatureExtractionResult`를 정상적으로 받는
모든 기존 케이스)은 손대지 않아 회귀 없음.

### 테스트
세 `*ClientTest`에 각 2개씩(비텍스트/null-text 블록이 앞서고 실제 텍스트가 뒤따르는 응답에서
올바르게 추출 / 텍스트 블록이 전무해 명확한 예외) 총 6개 추가. 실토큰 0(전부
MockRestServiceServer). 기존 테스트 전부 포함 `./gradlew test --max-workers=1` 343 tests, 0
failures/errors.

### 신규 의존성 / 신규 LLM 호출
없음 — 기존 3개 호출 지점의 응답 파싱만 하드닝.
