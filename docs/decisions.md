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
