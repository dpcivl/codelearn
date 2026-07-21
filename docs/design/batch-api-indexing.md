# 인덱싱 Haiku 호출 → Message Batches API 전환 (설계)

design-only 슬라이스. **구현·커밋 금지, 설계 문서만.** main HEAD `0e7cd10` 기준.

## ① 기능

PROJECT_SPEC §2 "비용 설계"의 연장선. 지금 `IndexingService.processFile`은 변경/신규 파일마다 `HaikuSummaryClient.summarizeFile`을 **동기 1건씩** 호출한다(dev-blog 실측 156개 파일 → 156회 순차 호출, `docs/design/week6-indexing-status.md:101`). Anthropic Message Batches API는 여러 요청을 한 번에 제출해 비동기 처리하고, **입출력 토큰 모두 50% 할인**해준다.

**스코프에 넣는 것:** 파일별 요약(File Summary, Haiku) — 호출 건수가 압도적 1위이자 이 슬라이스의 유일한 대상.

**스코프에서 뺀 것과 이유:**
- **모듈/레포 계층 요약(Haiku)** — 레포당 모듈 수(보통 한 자리~두 자리) + 레포 요약 1건뿐이라 호출 건수 자체가 작고, 더 결정적으로 **순차 의존성**이 있다(모듈 요약은 그 모듈 파일 요약들이 다 끝나야 입력이 갖춰지고, 레포 요약은 모든 모듈 요약이 끝나야 함) — `IndexingService.runHierarchicalSummaryPass`가 이미 "필요한 모듈만" 증분 재생성하므로 재인덱싱 시 호출 수는 거의 항상 0~한 자리. 배치로 옮겨도 절대 절감액이 파일 요약보다 훨씬 작고, 파이프라인엔 이미 있는 "파일 요약 뒤에 계층 요약" 순서 의존을 배치 폴링과 또 얽어야 해서 복잡도만 는다. **범위 밖.**
- **기능 추출(Haiku)** — 레포당 정확히 1회 호출. 배치화할 대상 자체가 없음. **범위 밖.**
- **학습자료 생성(Sonnet)** — 사용자가 REST 요청 후 응답을 기다리는 동기 흐름(`MaterialWriter`/`SonnetGenerationClient`). Batches API는 설계상 "느려도 되는" 워크로드용이라 사용자 대기 흐름과 근본적으로 안 맞는다. **범위 밖**(사용자 프롬프트에서도 명시적으로 제외).
- **임베딩(Voyage)** — Anthropic Batches API와 무관한 별도 벤더. 언급만 하고 범위 밖.

**신규 LLM "호출 지점" 아님** — 기존 파일 요약 호출을 배치로 바꾸는 것뿐, 새 프롬프트/새 LLM 기능 없음.

## ② 고른 방법

### A. 무엇을 배치로 — 변경된 파일들의 요약 요청 묶음 1건

지금 `indexRepository`의 파일 루프는 파일 하나당 "해시 스킵 판정 → 청킹 → truncate → **Haiku 호출(동기)** → DB 쓰기(`FileIndexWriter.writeFileResult`)"를 순서대로 한다. 배치로 바꾸면 **이 루프를 두 단계로 쪼개야 한다**:

**1단계 (파일마다, 네트워크 없음)** — 해시 스킵 판정 + 청킹 + truncate까지는 지금과 동일하게 파일 단위로 하되, Haiku 호출 대신 요청 페이로드를 메모리에 모은다:
```java
record PendingFileSummary(String customId, String path, String language,
                           List<ChunkResult> chunks, String truncatedContent) {}
```
`customId`는 **경로 문자열이 아니라 리스트 인덱스 기반 합성 id**(`"f0"`, `"f1"`, ...) — Batches API의 `custom_id`는 `^[a-zA-Z0-9_-]{1,64}$` 제약(문서 검증됨)이라 슬래시·점을 포함하는 실제 파일 경로를 그대로 쓸 수 없고, 64자 제약도 걸릴 수 있다. 합성 id → `PendingFileSummary`는 `Map`으로 들고 있다가 결과 처리 때 역참조.

**2단계 (전체 파일 다 돈 뒤, 딱 1번)** — `pending`이 비어있지 않으면 배치 제출:
1. `POST /v1/messages/batches` — `requests: [{custom_id, params: {model, max_tokens, temperature, system, messages}}, ...]`. 각 `params`는 지금 `HaikuSummaryClient.summarizeFile`이 만드는 request body와 **완전히 동일한 모양**(모델·시스템 프롬프트·유저 메시지 조립 로직 재사용 — `buildUserMessage`는 그대로 갖다 씀).
2. `GET /v1/messages/batches/{id}` 폴링 — `processing_status`가 `ended`가 될 때까지 고정 간격으로 반복. **완료까지 무한정 기다리지 않는다** — `codelearn.indexing.batch.max-wait-minutes`(설계값, 아래 §③/§⑦) 초과 시 폴링을 중단하고 이 배치 전체를 "실패"로 취급(§D).
3. `ended` 확인되면 결과 스트림 조회, `custom_id`로 `pending` 맵과 매칭.

**3단계 (결과 처리, 파일마다)** — 결과 타입별로:
- `succeeded`: 기존 `writeFileResult`와 동일한 DB 쓰기, 단 `purpose="FILE_SUMMARY_BATCH"` + 비용 계산에 배치 할인 반영(§C) → `processed++`.
- `errored` / `canceled` / `expired`(개별 요청 단위로 이 상태가 올 수 있음) / 결과 자체가 안 온 custom_id: 지금 파일 하나 실패했을 때와 같은 처리 — `log.warn` + `failed++`, 그 파일만 스킵하고 나머지는 계속.

이 재구조화의 핵심은 **"파일마다 즉시 쓰기"에서 "다 모아서 한 번에 제출 → 다 모아서 한 번에 쓰기"로 바뀐다**는 것 — Week 6 진행률 설계와의 상호작용(§D)이 여기서 나온다.

### B. 어디서 폴링하는가 — 기존 `@Async` 스레드 안에서 블로킹 sleep-poll

`IndexingService.indexRepository`는 이미 `AsyncIndexingRunner.runAsync`(`@Async` 백그라운드 스레드)에서 동기적으로 실행된다(HTTP 요청 스레드가 아님). 배치 폴링도 **같은 스레드에서 블로킹 sleep 루프**로 하면 된다 — 새 스케줄러/새 스레드/새 상태 컬럼 불필요, HTTP 응답 지연도 없음(이미 비동기 트리거 이후이므로).

단, 이 방식은 `codelearn.indexing.async.max-pool-size`(운영 2, 로컬 3)짜리 **작은 전용 스레드 풀의 스레드 하나를 배치 대기 시간만큼 통째로 점유**한다. 배치는 "보통 1시간 이내, 최대 24시간"이므로 무제한 대기는 이 작은 풀을 순식간에 고갈시킬 수 있다(동시에 레포 2~3개만 인덱싱해도 풀이 막힘). 그래서 **자체 상한(`max-wait-minutes`)을 반드시 둔다** — 배치 turnaround 실측치가 없는 상태에서 상한을 얼마로 잡든 추측이지만(같은 톤으로 이미 `AnthropicProperties`의 타임아웃들도 "실측 전 추측"이라고 명시돼 있음), 최소한 스레드가 시간 단위로 묶이는 사고는 막는다.

### C. 비용 회계 — 새 컬럼 없이, `purpose` 분리 + 배치 할인 플래그

**스키마 변경 없음.** 기존 `llm_call_log.purpose`가 이미 자유 문자열이고, `CostReportService`/`LlmCallLogRepository.aggregateByPurpose`가 이미 `purpose`별로 GROUP BY 하고 있으므로:
- 배치로 쓴 파일 요약 로그는 `purpose = "FILE_SUMMARY_BATCH"`(동기 파일 요약의 `"FILE_SUMMARY"`와 구분). 비용 리포트(`GET /repositories/{id}/cost` 등, week6-cost-report.md)를 다시 열면 이 두 버킷이 자동으로 나뉘어 보인다 — 코드/스키마 추가 없이 "배치로 얼마 썼나"가 이미 드러남.
- **`LlmCostCalculator.estimate`에 오버로드 추가**: 기존 `estimate(model, inputTokens, outputTokens)`는 그대로 두고(호출부 6곳 무변경), `estimate(model, inputTokens, outputTokens, boolean isBatch)`를 새로 추가 — `isBatch=true`면 계산된 금액에 `× 0.5`. 기존 3-인자 메서드는 내부적으로 `estimate(..., false)`에 위임. `model` 컬럼 값 자체는 그대로 실제 API가 반환한 모델 id(`response.model()`)를 쓴다 — "50% 할인"은 요금표 별도 키가 아니라 **계산 시점의 곱셈**으로 표현하므로 `llm.pricing.models`에 `*-batch` 키를 추가로 정의할 필요가 없다(모델 id ≠ 가격 키가 어긋나는 일도 없음).
- "배치로 얼마 아꼈나"는 리포트에서 `(FILE_SUMMARY_BATCH 버킷의 input/output 토큰 합계) × 동일 모델의 정가`와 `실제 청구액(0.5배 반영된 estimated_cost 합)`의 차이로 계산 가능 — 이건 프론트/리포트 쪽의 표현 문제이고 이 슬라이스가 신규로 만들 API는 아님(기존 cost report가 모델/purpose별 합계를 이미 반환하므로 그 위에서 계산 가능). **신규 엔드포인트 없음.**

### D. 실패/엣지 케이스

| 케이스 | 처리 |
|---|---|
| 배치 제출(`POST .../batches`) 자체가 실패(재시도 소진 후에도 4xx/5xx) | 이번 인덱싱 실행에서 수집한 `pending` 전체를 실패 처리(`failed += pending.size()`) — **개별 파일 격리가 배치 "제출" 단계에서는 무너진다**(all-or-nothing). 지금까지의 "파일 하나 실패가 다른 파일에 안 번진다" 불변식은 **제출 성공 이후**(개별 `custom_id` 단위)에서만 유지됨 — 이 하나만이 진짜 동작 방식 변화이므로 §④에 위험으로 명시. |
| 우리 쪽 `max-wait-minutes` 초과(아직 `in_progress`) | 폴링 중단, `pending` 전체를 실패 취급. **배치 자체는 서버에서 계속 돌고 결과가 나중에 나올 수 있지만, 이 실행은 그 결과를 소비하지 않는다** — 이미 배치에 든 토큰 비용은 매몰비용이 되고, 재인덱싱을 다시 트리거하면 같은 파일들을 (해시가 안 바뀌었으므로 여전히 "변경됨"으로 잡혀) **또 배치로 재제출**하게 된다(첫 시도의 `source_file`/`file_summary` row가 하나도 안 써졌으므로 증분 스킵이 못 걸림). 취소 API는 쓰지 않는다(사용자가 검증 요구한 "배치 엔드포인트 3개"에 취소가 없고, 취소해도 이미 처리된 부분의 과금은 그대로이므로 실익이 작음) — 결과 유실 가능성을 그대로 인정하는 게 4번째 엔드포인트를 새로 추가하는 것보다 낫다는 판단. |
| 개별 요청 결과가 `errored`/`canceled`/`expired` (배치 전체는 `ended`) | 그 `custom_id`만 `failed++`, 나머지는 정상 처리 — 지금 파일 단위 `catch`와 동일한 격리 수준. |
| `results` 스트림에 없는 `custom_id`(이론상 없어야 하지만 방어적으로) | `errored`와 동일하게 취급, `failed++`. |
| 재시도(429/5xx) | `LlmRestClientConfig`의 공유 `LlmRetryInterceptor`가 세 엔드포인트(생성/조회/결과) 모두에 이미 붙어있는 `anthropicRestClientBuilder`를 그대로 쓰므로 **추가 작업 없이 그대로 적용됨** — 배치 "제출" HTTP 콜 자체의 일시 장애는 지금처럼 자동 재시도되고, 그래도 실패하면 위 표의 "제출 실패" 케이스로 떨어짐. |
| `pending`이 비어있음(완전 재인덱싱, 변경 파일 0) | 배치 제출 자체를 안 함 — Haiku 호출 0회 그대로 유지(기존 증분 스킵 불변식 유지). |

## ③ 대안과 기각 이유

1. **동기 유지(현행 유지)** — 가장 단순, 위험 0, 하지만 요청 사용자가 원하는 "배치로 비용 절감" 자체가 안 됨. 이 문서의 §⑧에서 실질적으로 이 대안에 가깝게 결론남(구현은 안 하되 설계는 완성).
2. **파일 수 임계값 이하는 동기, 이상은 배치(하이브리드)** — 예: 변경 파일이 `min-files-to-batch`(예: 20) 미만이면 지금처럼 파일마다 동기 호출, 그 이상이면 배치. **채택은 안 하되(§⑧에서 구현 자체를 보류하므로) 나중에 구현한다면 이 하이브리드를 기본으로 권한다** — 이유: 배치의 turnaround(수 분~1시간)는 "레포 최초 전체 인덱싱"(파일 수가 많아 절감액도 크고, 사용자도 원래 오래 걸릴 걸 아는 작업)에는 맞지만, "커밋 1~2개 후 재인덱싱"(변경 파일 1~3개, 지금은 수 초 안에 끝남)에 그대로 적용하면 **몇 초짜리 작업을 몇 분~1시간짜리로 늘리는 명백한 UX 퇴행**이다. 항상-배치(무조건 전환)는 이 퇴행을 안고 가야 해서 기각, 항상-동기(현행)는 절감이 없어서 기각 — 하이브리드가 유일하게 두 문제를 다 피하지만, **분기 자체가 새 복잡도**(두 코드 경로 유지·두 경로 각각 테스트)이므로 "지금 만들 가치" 판단(§⑧)에는 오히려 불리한 근거로 작용한다.
3. **배치 결과를 별도 `@Scheduled` 폴러로 비동기 수확(현재 스레드는 제출만 하고 즉시 반환, 인덱싱 실행 자체는 `BATCH_PENDING`류 중간 상태로 남기고 별도 잡이 나중에 결과를 마저 씀)** — 스레드 점유 문제(§B)는 깨끗이 해결되지만, `RepositoryStatus`에 새 상태 추가, 배치-실행 매핑 테이블 신설, 폴러 잡의 동시성(여러 배치 동시 진행) 처리 등 **훨씬 큰 구조 변경**이 필요해 이 슬라이스(파일 요약 하나 배치화) 대비 압도적으로 과함 — 기각. §⑦에서 "나중에 실제로 구현한다면"의 확장 지점으로만 남겨둠.
4. **부분 배치(모듈 요약도 같이 배치화)** — §①에서 이미 기각(순차 의존 + 건수 자체가 작음).
5. **`custom_id`를 파일 경로 자체로** — 위 제약(`^[a-zA-Z0-9_-]{1,64}$`) 때문에 기각, 인덱스 기반 합성 id 채택.

## ④ 위험 · 비용 · 복잡도

| 위험 | 영향 | 완화/현황 |
|---|---|---|
| **절감액이 절대적으로 작다** | 인덱싱은 레포당 1회(재사용이 원칙, PROJECT_SPEC §2)라 사용자가 준 추정 기준 레포 1개당 **≈$0.66 → ≈$0.33**(절감 ≈$0.33), 실측 `docs/costs.md`의 1회 인덱싱 실비용(≈$0.02, Haiku+Voyage 합산)과 비교해도 자릿수가 작다. 단일 사용자 v0에서 반복 재인덱싱(파일 소수 변경)은 배치 절감 자체가 거의 0에 수렴(하이브리드 채택 시 애초에 동기 경로로 빠짐). | 정직하게 §⑧에서 "지금은 아님"으로 결론. |
| **스레드 풀 고갈** | 배치 폴링이 `indexing-*` 풀 스레드를 최대 `max-wait-minutes` 동안 점유 → 운영 설정(`max-pool-size: 2`)에서 동시 인덱싱 2건이면 풀이 즉시 막힘, 그 이상은 큐(`queue-capacity: 10`)에 쌓이다 결국 `TaskRejectedException`(503) | `max-wait-minutes` 상한(§B) + 하이브리드 임계값(§③-2)으로 큰 배치만 이 경로를 타게 제한. 완전한 해결은 아니고 "완화"에 그침 — §③-3의 별도 폴러 구조가 근본 해법이지만 이 슬라이스 규모를 넘음. |
| **제출 단계 all-or-nothing** | 배치 "제출" 자체가 실패하면 그 실행에서 모아둔 변경 파일 **전부**가 한 번에 실패(§②D) — 기존엔 파일 A 실패가 파일 B에 전혀 안 번졌음 | 재인덱싱을 다시 트리거하면 됨(해시 불변이므로 다음 시도에서 다시 같은 파일들이 대상이 됨, 데이터 유실은 없음 — "실패해도 다시 돌리면 됨"은 기존 파이프라인의 전체-실패 시맨틱과 동일한 톤). |
| **`/progress` 체감 진행률 왜곡** | 현재 `filesSummarized`(file_summary row 수)는 파일 처리마다 1씩 늘어 "천천히 크는" 그래프를 보여준다. 배치로 바꾸면 **폴링 대기 구간 전체 동안 0(또는 이전 값) 고정 → 배치 종료 시점에 한꺼번에 N까지 점프**. `phase` 휴리스틱(`IndexingProgressService.phaseFor`)도 이 구간 내내 `SUMMARIZING`에 멈춰 보임(원래 이 라벨이 뜻하던 "파일 단위로 서서히 진행 중"이 더 이상 사실이 아님). | 이 슬라이스에서 프로그레스 API는 **건드리지 않는다**(요청 스코프 밖) — 다만 이 왜곡이 발생한다는 사실 자체가 §⑧ 판단에 포함되는 근거. 나중에 실제 구현한다면 `phase`에 `"BATCH_SUBMITTED"`류를 추가하는 후속 슬라이스가 필요. |
| **`lastActivityAt` 하트비트 무력화** | week6-indexing-status.md가 정확히 "멈춘 건지 살아있는지" 구분하려고 만든 필드인데, 배치 대기 중엔 `llm_call_log`에 쓰는 게 하나도 없어(결과 처리 시점에 한꺼번에 씀) **정상적으로 잘 돌고 있는 배치가 "멈춘 것처럼" 보인다** — 그 설계가 막으려던 정확히 그 오해를 배치가 재도입함. | 위와 동일하게 이번 슬라이스는 미변경, 위험으로만 기록. 후속 구현 시 배치 상태 자체(`processing_status`)를 별도로 폴링해 하트비트로 노출하는 확장이 필요(§⑦). |
| **테스트/유지보수 표면 증가** | 새 클라이언트 클래스, 2단계 파이프라인 재구조화, 폴링 루프, 3개 신규 HTTP 계약(생성/조회/결과) 각각의 성공/부분실패/타임아웃 목 테스트 | §⑥에서 구체화. 실토큰 0(전부 mock)이라 비용 위험은 없지만 코드량/리뷰 부담은 실재. |
| **신규 LLM 호출 지점?** | 아님 — 기존 파일 요약 호출을 배치로 감싸는 것뿐. CLAUDE.md "새 LLM 호출 전 물어볼 것"엔 해당 안 함(그래도 사용자 요청 자체가 이 슬라이스의 승인). | 해당 없음(안전). |

## ⑤ 신규 의존성

**0.** Anthropic Java SDK 아님 — 기존 `RestClient`(이미 `spring-boot-starter-web`으로 존재) 재사용, `LlmRestClientConfig`의 기존 `anthropicRestClientBuilder`(타임아웃 + 재시도 인터셉터 이미 부착됨)를 그대로 씀. 새 엔드포인트 3개(`POST /v1/messages/batches`, `GET /v1/messages/batches/{id}`, 결과 조회)만 이 빌더로 호출.

## ⑥ 테스트 계획 (실토큰 0, 전부 mock)

기존 4개 Haiku/Voyage 클라이언트 테스트가 `MockRestServiceServer`로 실네트워크 없이 요청 모양 검증 + 응답 파싱을 검증하는 패턴(`HaikuSummaryClientTest`)을 그대로 따른다.

**신규 클라이언트 단위 테스트 (`HaikuBatchSummaryClientTest`, 가칭):**
- 배치 생성 요청 바디 모양 검증: `requests[]` 배열, 각 원소의 `custom_id` + `params.model/max_tokens/system/messages`가 단건 호출(`HaikuSummaryClient`)과 동일한 페이로드를 만드는지.
- 폴링: `processing_status: "in_progress"` 응답 1~2회 → `"ended"` 응답으로 전환되는 시나리오(테스트에서 sleep 없이 즉시 진행하도록 `LlmRetryInterceptor`처럼 sleeper를 주입 가능한 테스트 시임 필요).
- 결과 매핑: `succeeded`/`errored`/`canceled`/`expired`가 섞인 results 스트림을 given으로, `custom_id`별로 올바른 `PendingFileSummary`에 매핑되는지, 순서가 요청 순서와 달라도(문서상 "순서 보장 안 됨") 깨지지 않는지.
- 우리 쪽 `max-wait-minutes` 초과 시 예외로 빠지는지(가짜 시계/카운터 주입).
- 배치 생성 자체가 5xx(재시도 소진)로 실패할 때 예외가 위로 전파되는지.

**`IndexingService` 통합 테스트 확장:**
- 변경 파일 여러 개 → 배치 결과가 부분 실패(`errored` 섞임)일 때 `processed`/`skipped`/`failed` 카운트가 올바른지, 실패한 파일만 `source_file`/`file_summary`에 안 남는지.
- 변경 파일 0개 → 배치 생성 호출 자체가 없는지(현재 "완전 재인덱싱 시 Haiku 호출 0"과 동일한 어서션 패턴 재사용).
- 배치 제출 실패 시 전체 pending이 `failed`로 처리되고 파이프라인은 계속 진행되는지(레포 상태는 그대로 READY로 끝나는지 — 지금 파일 단위 실패와 동일하게 "부분 실패는 리포지토리 전체 실패가 아님" 유지).

**`LlmCostCalculatorTest` 확장:**
- `estimate(model, in, out, true)`가 `estimate(model, in, out, false)`의 정확히 절반(반올림 규칙 포함)인지.
- 기존 3-인자 오버로드가 여전히 동일하게 동작하는지(회귀 없음).

**`LlmCallLogRepositoryTest`/`CostReportService` 관련:** `purpose="FILE_SUMMARY_BATCH"` 행이 기존 `aggregateByPurpose` GROUP BY에서 `"FILE_SUMMARY"`와 별도 버킷으로 잡히는지(신규 쿼리 불필요 — 기존 쿼리가 이미 처리하므로, 기존 리포지토리 테스트에 케이스만 추가).

## ⑦ 구현 스케치 · 단계 (지금 만들지 않지만, 나중에 착수할 때의 순서)

1. `llm/BatchSummarizationClient` 인터페이스 신설(기존 `SummarizationClient`는 무변경 — 동기 경로는 그대로 유지) + `HaikuBatchSummaryClient` 구현체(3개 HTTP 콜 캡슐화).
2. `LlmCostCalculator`에 `isBatch` 오버로드 추가(기존 3-인자는 위임, 호출부 6곳 무변경).
3. `FileIndexWriter.writeFileResult`에 `boolean batch` 파라미터 추가(또는 오버로드) → `purpose` 분기 + `llmCostCalculator.estimate(..., batch)`.
4. `IndexingService.indexRepository`의 파일 루프를 2단계로 재구조화(§②A) — `processFile`을 "해시판정+청킹까지"와 "쓰기"로 쪼개고, 그 사이에 배치 제출/폴링/결과매핑을 끼움. **`codelearn.indexing.batch.enabled`(기본 `false`) 플래그로 감싸 즉시 롤백 가능하게** — 신규 파이프라인 경로를 검증 없이 기본값으로 켜지 않음.
5. 설정: `codelearn.indexing.batch.{enabled, poll-interval-seconds, max-wait-minutes, min-files-to-batch}` — 하이브리드(§③-2) 임계값 포함.
6. §⑥ 테스트 전부.
7. **검증 순서는 CLAUDE.md/PROJECT_SPEC 원칙 그대로**: 작은 샘플 레포 + Haiku로 배치 라이프사이클(생성→폴링→결과) 로직을 먼저 다 맞추고, 실제 dev-blog 레포로는 마지막에 1회만 실행해 실측 turnaround/절감액을 `docs/costs.md`에 기록.
8. (이 슬라이스 범위 밖, 참고용) `/progress`·`lastActivityAt` 왜곡을 고치려면 배치 `processing_status` 자체를 하트비트 소스로 추가 노출하는 후속 슬라이스 필요 — §④에 위험으로만 남겨둠.

## ⑧ v0 구현 여부 권고

**지금은 구현하지 않는다. 설계·문서화만 하고 인덱싱 볼륨이 커질 때(v1: 멀티유저·다수 레포) 다시 꺼낸다.**

근거:
- **절감액이 작다.** 사용자가 준 추정으로 레포 1개당 ≈$0.33 절감, 실측 1회 인덱싱 비용(`docs/costs.md` ≈$0.02) 규모와 비교해도 미미하다. 인덱싱은 "레포당 1회, 재사용"이 설계 원칙이라 이 절감이 반복되지 않는다 — v0은 사용자 1명, 레포 소수.
- **복잡도가 그에 비해 크다.** 파이프라인 2단계 재구조화, 블로킹 폴링과 작은 스레드풀의 상호작용(§④), 제출 단계 all-or-nothing으로 인한 실패 격리 수준 저하, `/progress`·하트비트 설계(week6-indexing-status.md)와의 정면 충돌(둘 다 "서서히 늘어나는 카운트"를 전제로 설계됐는데 배치는 "끝에 한꺼번에"로 그 전제를 깬다), 그리고 하이브리드(작은 diff는 동기 유지)까지 하면 두 코드 경로 유지 비용까지 추가.
- **면접 서사 가치는 이미 확보 가능.** "Batches API로 인덱싱 비용을 반감시켰다"는 한 줄보다, **"동일 API를 검토해 절감액을 실측 기준으로 정량화하고, 복잡도 대비 이득이 안 맞아 보류를 문서로 결정했다"**가 이 프로젝트가 이미 강조하는 서사(PROJECT_SPEC §0 "실서비스 판단력")에 더 부합한다 — 이 설계 문서 자체가 그 증거로 남는다.
- **다시 꺼낼 조건(명시)**: (a) 멀티유저가 열려 동시/반복 인덱싱 볼륨이 늘어나거나, (b) 첫 인덱싱 대상 레포들이 지금 dev-blog(156파일) 규모를 훨씬 넘어서 절대 절감액이 유의미해지거나, (c) `/progress` 자체를 배치 친화적으로 다시 설계할 다른 이유가 생겼을 때. 그 시점엔 이 문서 §②~§⑦을 그대로 구현 착수점으로 쓸 수 있다.
