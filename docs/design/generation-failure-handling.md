# 생성(Generation) 실패 경로 처리 개선 (설계)

design-only 슬라이스. **구현·커밋 금지, 설계 문서만.** main HEAD `a53d78a` 기준.

## ① 기능

PROJECT_SPEC Week 6 "안정화"(에러 처리) 스코프. Week 4에서 뚫린 생성 흐름(`GenerationService.generate` → `VoyageEmbeddingClient.embedQuery` → `GenerationClient.generate` → `MaterialWriter.write`)에서 실패가 나면 두 가지가 깨져 있다:

1. **HTTP 상태 오분류** — 업스트림(Anthropic/Voyage) 문제든 우리 쪽 상태(청크 없음)든 전부 `IllegalStateException`/`RestClientException`으로 뭉뚱그려져 `ApiExceptionHandler`에 안 걸리고 스프링 기본 500("Internal Server Error", 원인 불명)으로 나간다. 클라이언트(프론트)는 "재시도하면 될 문제"(업스트림 일시 장애)와 "재시도해도 안 될 문제"(레포가 아직 생성 가능 상태가 아님)를 구분할 수 없다.
2. **비용 사각지대** — `MaterialWriter.write`가 `llm_call_log`를 쓰는 **유일한** 지점인데, 위 실패들은 전부 `write` 도달 전에 던져진다. 그런데 그 시점까지 **이미 과금된 유료 호출**이 존재할 수 있다(Voyage 쿼리 임베딩은 실패 지점과 무관하게 거의 항상 이미 성공·과금됨; Sonnet 생성도 파싱 실패 케이스는 응답 자체는 왔고 토큰도 청구됐음). 이게 `SonnetGenerationClient`에 이미 "KNOWN GAP" 주석으로, `docs/backlog.md`에 "비용 로깅 사각"으로 명시돼 있던 항목이다.

**스코프**: 생성 흐름(`GenerationService`, `SonnetGenerationClient`, `VoyageEmbeddingRestClient.embedQuery`)으로 한정. Haiku 인덱싱 3클라(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient`)의 동일 패턴 사각은 이미 `docs/backlog.md`에 별도 항목으로 존재하고, 인덱싱은 파이프라인 구조 자체가 다르므로(§②E에서 근거 설명) **이번 슬라이스에서 안 건드림** — 결론과 근거는 §②E.

**신규 LLM 호출 지점 0.** 순수 예외 분류·회계 재배선.

## ② 고른 방법

### A. 비용 누수의 정확한 범위 — 실패 지점별 표

| # | 실패 지점 | 현재 예외 | 이 시점까지 이미 과금된 호출 | 현재 `llm_call_log` 기록 여부 |
|---|---|---|---|---|
| 1 | `GenerationService:85` 청크 없음 | `IllegalStateException` | Voyage 쿼리 임베딩 (라인 80에서 이미 성공) | **미기록** |
| 2 | `SonnetGenerationClient:88` "no content" | `IllegalStateException` | Voyage 쿼리 임베딩. Sonnet 호출 자체도 응답이 왔으므로(`response != null`) `response.usage()`가 있을 수 있음(현재 파싱 전에 던져서 버려짐) | **미기록** (양쪽 다) |
| 3 | `SonnetGenerationClient:109` "no usable text content" | `IllegalStateException` | Voyage 쿼리 임베딩 + Sonnet 생성(`usage()` 확보돼 있음, 클래스 자체 Javadoc이 KNOWN GAP으로 명시) | **미기록** (양쪽 다) |
| 4 | `GenerationService:101` 빈 콘텐츠(방어적, 현재 사실상 도달 불가 — `SonnetGenerationClient`가 이미 막음) | `IllegalStateException` | Voyage 쿼리 임베딩 + Sonnet 생성(`GenerationResult`에 이미 usage 있음) | **미기록** (양쪽 다) |
| 5 | Anthropic 5xx/429(재시도 소진) 또는 네트워크 장애 → `RestClient` 자체가 던짐 (Sonnet 호출 도중) | `RestClientException` | Voyage 쿼리 임베딩만(Sonnet 호출은 응답 바디 파싱 전에 예외가 나서 usage 자체가 존재하지 않음 — 에러 상태 코드면 `.retrieve().body(...)`가 바디를 만들기 전에 던짐) | **미기록** (Voyage 몫만 새는 것 — Sonnet 몫은 애초에 청구 정보가 없어 기록할 게 없음) |
| 6 | Voyage 5xx/429(재시도 소진) 또는 네트워크 장애 (임베딩 호출 도중) | `RestClientException` | 없음(같은 이유로 usage 자체가 없음) | 해당 없음(진짜로 잃을 게 없음) |
| 7 | `VoyageEmbeddingRestClient.embedQuery` "no embedding for the query text"(200 응답인데 `data` 비어있음) | `IllegalStateException` | 응답은 왔으므로 `usage()`가 있을 수 있음(현재 파싱 전에 버려짐) | **미기록** |

핵심 관찰: **1~4, 7번은 "이미 과금된 정보가 우리 손에 있는데 버려지는" 진짜 사각**이다. 5, 6번은 애초에 응답 바디를 못 받았으므로 정보 자체가 없다(우리가 몰라서 못 적는 것이지 버리는 게 아님) — 단, 5번의 경우 그 요청 **이전에** 성공한 Voyage 임베딩 몫은 여전히 새고 있다는 점은 1~4와 동일한 원인(그냥 write() 도달 실패)이다.

### B. 예외 분류 → HTTP 상태

전수조사 결과, 생성 흐름에서 컨트롤러까지 실제로 도달하는(=`AsyncIndexingRunner`처럼 중간에 삼켜지지 않는) 예외는 §A 표의 7가지뿐이다(인덱싱 쪽 `IllegalStateException`들은 전부 `IndexingService`의 파이프라인 `catch`에서 `IndexingException`으로 바뀌어 비동기 스레드 안에서 로그만 남기고 끝나므로 HTTP 응답과 무관 — 이번 스코프 밖인 이유가 여기서도 확인됨).

| 원 예외 (지점) | 분류 | 근거 | 목표 상태 |
|---|---|---|---|
| `IllegalStateException`(§A #1, 청크 없음) | **업스트림 아님** — 레포 자체가 아직 생성 가능한 상태가 아님(임베딩된 청크가 하나도 없음) | Sonnet/Voyage가 "실패"한 게 아니라 우리 DB 상태가 생성 전제조건을 못 채움. 이미 `RepositoryNotReadyException`(READY 아님)이 점유한 409와 같은 "레포 상태 충돌" 계열 | **409 Conflict** (422/400 검토는 §③-3에서 기각 이유와 함께) |
| `IllegalStateException`(§A #2·#3·#4, Sonnet 응답 파싱 실패) | **업스트림** — Anthropic이 응답은 줬지만 쓸 수 없는 내용(콘텐츠 없음/텍스트 없음/공백) | 우리 요청은 정상이었고 벤더 쪽 응답이 기대를 못 채운 경우 — 재시도하면 다를 수 있는 일시적 벤더 이슈 계열 | **502 Bad Gateway** |
| `RestClientException`(§A #5·#6, Anthropic/Voyage 5xx·429 소진 또는 네트워크 장애) | **업스트림** — 벤더 서버 자체가 에러를 반환했거나 도달 불가 | 정의상 업스트림 장애 | **502 Bad Gateway** |
| `IllegalStateException`(§A #7, Voyage 쿼리 임베딩 응답이 비어있음) | **업스트림** — Voyage가 200을 줬지만 실질적으로 빈 응답 | 같은 "벤더가 쓸모없는 응답을 줌" 계열, 생성 실패(#2·#3)와 동일 취급이 맞음 — 이 호출이 임베딩이라고 다르게 볼 이유 없음 | **502 Bad Gateway** |

**"무조건 IllegalStateException→502"가 틀린 이유**를 정확히 짚으면: `IllegalStateException`은 지금 "청크 없음"(우리 상태)과 "Sonnet/Voyage 응답 이상"(벤더 상태)이라는 **서로 다른 두 계열**을 같은 타입으로 던지고 있다. 타입 하나를 상태 하나에 매핑하면 이 둘이 섞인다 — 그래서 "청크 없음"은 **별도의 새 예외 타입**으로 분리해야 한다(§②C).

### C. 비용 기록 책임 — 어디에 둘 것인가 (핵심 설계 질문)

**후보 비교**

- **(A) 클라이언트가 직접 `llm_call_log`를 씀** — `SonnetGenerationClient`/`VoyageEmbeddingRestClient`는 순수 HTTP 클라이언트로, DB 리포지토리·`LlmCostCalculator`를 주입받지 않는다(설계 의도적 분리 — Javadoc에 이미 명시). 여기에 DB 의존성을 추가하면 "클라이언트=순수 HTTP, 쓰기=writer 전담"이라는 기존 아키텍처 경계가 깨지고, 클라이언트 테스트(`MockRestServiceServer` 기반, DB 없음)가 전부 DB 목업이 필요해진다. **기각.**
- **(C) 결과 객체(`GenerationResult` 등)에 성공/실패를 함께 표현** (예: `Optional<GenerationResult>` + 실패 사유 필드, 혹은 sealed result 타입) — 예외를 안 던지고 값으로 실패를 전달하는 방식. 흐름 자체는 명확해지지만: (1) `GenerationClient`/`VoyageEmbeddingClient` 인터페이스와 모든 테스트 mock의 반환 타입이 전부 바뀌는 광범위한 변경, (2) `ApiExceptionHandler`가 예외 기반으로 동작하는 지금 컨벤션(`RepositoryNotReadyException` 등 6개 기존 타입)과 어긋나 이 슬라이스만 다른 패턴을 도입하게 됨, (3) 정작 "RestClientException처럼 우리가 던지지 않은 예외"(§A #5·#6)는 여전히 예외로 온다 — 결과 타입으로 감싸려면 클라이언트가 `try/catch`로 다시 예외를 값으로 변환해야 해서 이득이 줄어듦. **기각** — 이번 슬라이스 규모 대비 과함.
- **(B, 채택) usage를 담은 전용 예외 + `GenerationService`가 캐치해서 실패 전용 로깅 경로로 기록 후 rethrow** — 아래 상세.

**채택안 상세 (B)**

1. 신규 예외 `llm.LlmUpstreamException extends RuntimeException` — `purpose`(문자열, 기존 `llm_call_log.purpose` 컨벤션과 동일한 값을 재사용, 아래 참고), `model`, `inputTokens`, `outputTokens`(전부 nullable — §A #5·#6처럼 진짜 정보가 없으면 전부 null, `LlmCostCalculator`의 "모른다=null" 철학과 동일 톤)를 들고 다닌다. `hasUsage()`는 `model != null`로 판단(`LlmCostCalculator.estimate`가 이미 이 규칙).
   - `SonnetGenerationClient`가 §A #2·#3에서 이 예외를 던진다. usage 추출(`response.usage()`)을 **파싱 실패 체크보다 먼저**로 옮겨서(현재는 콘텐츠 체크를 통과해야만 라인 113에서 추출됨) 두 실패 지점 모두에서 알고 있는 만큼(response가 아예 null이면 진짜 아무것도 없음 — 그 경우도 null로 정직하게 표현) 예외에 실어 던진다.
   - `VoyageEmbeddingRestClient.embedQuery`가 §A #7에서 같은 예외를 던진다(`purpose="QUERY_EMBEDDING_FAILED"`, 아래 참고).
   - `RestClientException`(§A #5·#6)은 **감싸지 않는다** — 애초에 usage 정보가 없으므로 감싸봤자 얻을 게 없고(§B의 "정보가 없으면 기각" 원칙과 동일), `ApiExceptionHandler`가 이 타입을 직접 502로 매핑하면 충분(아래 §D).
2. `GenerationService.generate`는 `queryEmbedding`/`generationResult` 두 지역 변수를 `try` 블록 **밖에서 null로 선언**하고 안에서 대입, 전체를 하나의 `try { ... } catch (RuntimeException failure) { materialWriter.writeFailedCallLogs(repository, queryEmbedding, generationResult, failure); throw failure; }`로 감싼다. 이 catch는:
   - **순수 로깅 부수효과일 뿐, 예외 타입/메시지를 절대 바꾸지 않고 그대로 rethrow** — 어떤 예외가 어떤 HTTP 상태로 가는지는 오직 `ApiExceptionHandler`가 결정한다(§B의 분류표). 이 catch가 있어도 없어도 응답 상태 결정 로직은 동일 — 우연히 새로운 버그(예: `buildUserMessage`의 NPE)가 나도 이 catch가 상태 매핑을 왜곡하지 않는다(중요한 안전 성질, §④에서 재언급).
   - `queryEmbedding != null`이면(Voyage 호출이 성공한 뒤 그 어떤 이유로든 실패) `QUERY_EMBEDDING` 행을 성공 경로와 **완전히 동일한 계산**(`LlmCostCalculator.estimate`)으로 기록.
   - `generationResult != null`이면(Sonnet 호출 자체는 성공해서 `GenerationResult`를 만들었지만 그 뒤 어딘가에서 실패 — 예: §A #4의 방어적 체크, 혹은 미래의 DB 쓰기 실패) `GENERATION` 행을 기록.
   - 그게 아니고(=`GenerationResult` 객체 자체가 생성되지 못함, §A #2·#3·#5) `failure`가 `LlmUpstreamException`이고 `hasUsage()`면 그 예외가 실어온 usage로 `GENERATION` 행을 기록.
   - 셋 다 해당 없으면(§A #1 청크 없음, §A #6 Voyage 자체 실패로 usage 없음) 아무것도 추가로 안 씀 — 정직하게 "모른다"를 유지.
3. `MaterialWriter`에 `@Transactional void writeFailedCallLogs(...)` 신설. 기존 `write()`와 동일한 `LlmCostCalculator.estimate` 호출 로직을 두 개의 private 헬퍼(`logQueryEmbedding`, `logGeneration`)로 뽑아 **둘 다 재사용**(DRY, 계산식 중복 없음).
4. **성공 경로 이중 로깅 없음**을 구조로 보장: 성공 경로(`return materialWriter.write(...)`)는 `try` 블록 안에서 곧장 반환되므로 `catch`가 아예 실행되지 않는다 — "성공했는데 실패 로그도 같이 쌓인다" 시나리오가 코드 구조상 불가능(조건 분기가 아니라 제어 흐름 자체로 배타적).
5. **`purpose` 문자열은 `_FAILED` 접미사로 성공 로그와 분리**: `QUERY_EMBEDDING_FAILED`/`GENERATION_FAILED`(성공 로그는 기존 그대로 `QUERY_EMBEDDING`/`GENERATION`). 스키마 변경 0 — `llm_call_log.purpose`는 이미 자유 문자열이고, `docs/design/batch-api-indexing.md`가 이미 같은 방식(`FILE_SUMMARY_BATCH` vs `FILE_SUMMARY`)으로 확인한 "purpose 문자열 분리만으로 새 버킷이 생긴다"는 전례를 그대로 따른다. **부가 이득**: 기존 비용 리포트(`CostReportService`, purpose별 GROUP BY)가 코드 변경 없이 "실패로 날린 비용"을 별도 버킷으로 자동으로 보여주게 됨 — 이게 오히려 이 슬라이스가 원래 노리는 "비용 사각 제거"의 완성형(그냥 기록만 되는 게 아니라 얼마가 날아갔는지 구분 가능).

### D. 응답 바디 — 원문 미유출

`week6-indexing-status.md`가 이미 확립한 "정제된 사유는 DB/API, 원본 스택은 서버 로그"(`IndexingFailureMessages` 패턴)를 그대로 따른다.

- `LlmUpstreamException`/`RestClientException` → 502: 응답 바디는 **고정 문구**(`"학습자료 생성에 필요한 외부 AI 서비스 호출이 실패했습니다. 잠시 후 다시 시도해 주세요."` 류, `e.getMessage()`를 절대 바디에 안 넣음 — `RestClientException`의 메시지엔 벤더 응답 본문 일부나 요청 URL이 섞일 수 있고, `LlmUpstreamException`의 메시지도 Anthropic content 블록 개수 등 내부 정보를 담고 있어 그대로 노출하면 안 됨). `ApiExceptionHandler`에 로거를 추가해 원본은 `log.warn(..., e)`로 서버에만 남긴다.
- `NoIndexedContentException`(신설, §②B) → 409: 이건 기존 `RepositoryNotReadyException`/`RepositoryNotFoundException`과 같은 톤으로 **`e.getMessage()`를 그대로 노출해도 안전**하다(레포 id + 고정 문장뿐, 벤더 응답이나 서버 경로 없음) — 기존 컨벤션과 일관되게 유지.

### E. 범위 경계 — 생성만, Haiku 인덱싱은 제외 (권고)

**생성 경로로 한정을 권고한다.** 근거:

1. **구조가 다르다.** 인덱싱은 `IndexingService.processFile`(파일 단위)이 자체 `try` 없이 예외를 던지면 **호출자인 파이프라인 레벨 `catch`**(`IndexingService.java:164` 부근)가 잡아 `repository.status=FAILED` + `error_message`만 남기고 `IndexingException`으로 감싸 `AsyncIndexingRunner`(비동기 스레드)로 넘긴다 — **HTTP 응답 자체가 없다**(요청 스레드가 이미 202를 반환하고 끝난 뒤). 즉 "몇 번 상태 코드로 매핑할까"라는 질문 자체가 인덱싱엔 성립하지 않는다 — 이번 요청의 절반(§B)이 원천적으로 해당 없음.
2. **비용 로깅 사각은 있지만 다른 슬라이스 성격.** `docs/backlog.md`가 이미 명시(105·107행)한 대로 Haiku 3클라도 같은 "파싱 실패 시 usage 버려짐" 패턴이 있지만, 기록 책임 주체가 `FileIndexWriter`/`HierarchicalSummaryIndexWriter`(파일/모듈 단위로 여러 번 호출되는 writer들)로 이 슬라이스의 `MaterialWriter`(요청당 1번)와 호출 패턴이 다르다 — 파일 100개 중 하나만 실패해도 "그 파일만" 실패 로그를 남기고 나머지 99개는 정상 처리해야 하는데, 이건 지금 설계한 "요청 전체를 감싸는 하나의 try/catch"로는 안 맞고 **파일 루프 안에 개별 try/catch를 넣는 재구조화**가 필요하다(이미 `runEmbeddingBackfill`이 파일별 `try/catch`로 격리하는 것과 같은 패턴이 필요 — 다른 설계 작업).
3. **이번 슬라이스가 커지면 리뷰 부담도 커진다.** 사용자가 명시적으로 "생성(generation)"을 지목했고, Haiku 쪽은 이미 backlog에 "후속 슬라이스"로 못 박혀 있다 — 그 결정을 뒤집을 근거가 새로 나온 게 없다.

**권고**: 이번 설계·구현은 생성 경로(`GenerationService`/`SonnetGenerationClient`/`VoyageEmbeddingRestClient.embedQuery`)로 한정. Haiku 3클라 + 인덱싱 writer들의 동일 패턴은 `docs/backlog.md`의 기존 항목을 그대로 유지(별도 슬라이스로, 파일 단위 격리 재구조화가 선결).

**단, `VoyageEmbeddingRestClient.callEmbeddingsApi`(공용 private 헬퍼, `embed()`/`embedQuery()` 양쪽이 공유) 자체의 "no response body" 방어 체크(§A 표에 없는, 사실상 거의 발생 불가능한 극단 케이스)는 건드리지 않는 것을 권고**한다 — 이 헬퍼를 고치면 인덱싱 쪽 `embed()`(배치 임베딩)의 예외 타입도 같이 바뀌는데, `IndexingService.runEmbeddingBackfill`이 이미 `catch (Exception embeddingFailure)`로 타입 무관하게 파일 단위 격리를 하고 있어 **동작 변화는 없지만**(안전한 collateral), 이 정도 극단 케이스까지 손대는 건 "요청받은 기능 관련 코드만" 원칙에 비춰 불필요한 확장 — 그대로 `IllegalStateException`/500 유지.

## ③ 대안과 기각 이유

1. **비용 기록: 클라이언트가 직접 DB 접근** — §②C에서 기각(아키텍처 경계 붕괴).
2. **비용 기록: 결과 객체에 성공/실패 인코딩(sealed result)** — §②C에서 기각(변경 범위 과다, 기존 예외 기반 컨벤션과 불일치).
3. **"청크 없음"을 422 Unprocessable Entity로** — 검토했으나 기각. 422는 보통 "요청 자체(바디)는 문법적으로 맞지만 의미상 처리 불가"에 쓰이는데, 여기 문제는 요청이 아니라 **서버 쪽 리소스(레포)의 현재 상태**다. 이미 이 프로젝트는 "레포가 지금 이 작업을 받을 상태가 아님"을 전부 409로 통일해왔다(`RepositoryNotReadyException`=READY 아님, `DuplicateIndexingException`=이미 진행 중) — "청크가 아직 없음"도 정확히 같은 계열("현재 상태로는 이 작업 불가")이라 409가 기존 컨벤션과 더 정합적. 새 상태 코드 계열을 하나 더 들이는 것보다 기존 409 패밀리에 합류시키는 쪽이 API 소비자(프론트) 입장에서도 학습 비용이 적다.
4. **`LlmUpstreamException`을 생성 전용으로 좁게 이름 짓기(예: `GenerationUpstreamException`)** — 기각. 이번엔 생성 흐름 2곳(Sonnet 생성, Voyage 쿼리 임베딩)에서만 던지지만, 개념 자체("업스트림 LLM/벤더 호출이 실패함")는 인덱싱에도 그대로 적용 가능하다(§②E에서 미룬 Haiku 후속 슬라이스가 재사용할 수 있게). 지금 당장 그 재사용을 구현하진 않지만(오버엔지니어링 회피 — 실제로 두 번째 쓰임이 생길 때 검증), 이름만 범용으로 지어두는 건 비용이 0이라 그렇게 함.
5. **`ApiExceptionHandler`가 `RestClientException`을 매핑하지 않고 각 클라이언트가 직접 감싸서 던지게 하기** — 기각. §②C에서 설명한 대로 이 경로는 애초에 usage 정보가 없어 감싸는 이득이 없고, `ApiExceptionHandler`에 직접 매핑을 추가하는 쪽이 클라이언트 코드에 새 `try/catch`를 안 늘려도 되는 더 작은 변경.

## ④ 위험 · 복잡도

| 위험 | 영향 | 완화 |
|---|---|---|
| 기존 테스트 깨짐 | `GenerationServiceTest`의 `generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet`(현재 `IllegalStateException` 기대)과 `generateRejectsABlankGenerationResultWithoutWritingAMaterial`(동일)이 신규 타입(`NoIndexedContentException`/`LlmUpstreamException`)으로 바뀌면 컴파일은 되지만 어서션이 실패한다 | 구현 단계에서 두 테스트의 `isInstanceOf(...)` 대상을 함께 갱신 — §⑥에 반영 |
| `catch (RuntimeException failure)`가 너무 넓다 | 의도치 않은 버그(예: `buildUserMessage` NPE)까지 잡아서 "실패 비용 로깅"을 실행 | 실제로는 안전 — 이 catch는 상태/메시지를 바꾸지 않고 그대로 rethrow하므로 HTTP 응답 분류엔 영향 없음(§②C-2 강조). 오히려 "청크 없음 이후 어떤 이유로든 실패해도 이미 낸 임베딩 비용은 기록된다"는 게 더 정직한 동작 — 원치 않는 부작용이 아니라 의도된 일반화 |
| `MaterialWriter.write()` 자체가 DB 오류로 실패하는 극단 케이스 | `generationResult`는 이미 채워져 있으므로 `GENERATION_FAILED` 행은 기록되지만, `write()`가 트랜잭션 롤백으로 아무것도 못 남긴 채 실패했다는 사실 자체는 별도로 감지 불가(그냥 `RuntimeException` 그대로 500行) | 이번 슬라이스가 노리는 "LLM 호출 비용 사각"은 여전히 메워짐(핵심 목표 달성) — DB 자체 장애 복구는 스코프 밖으로 명시, 별도 항목 아님(발생 극히 드묾) |
| `SonnetGenerationClient`의 usage 추출 위치를 파싱 체크보다 앞으로 옮기는 리팩터 | 기존 정상 경로(§A에 안 걸리는 성공 케이스)의 동작이 실수로 바뀔 위험 | 기존 `SonnetGenerationClientTest`의 성공 케이스들이 그대로 통과해야 함을 회귀 기준으로 유지(§⑥) |
| `RestClientException` 전역 502 매핑이 향후 다른 용도의 `RestClient` 사용처까지 잡을 가능성 | 지금은 `RestClient` 사용처가 전부 LLM/임베딩 벤더 호출뿐이라 안전하지만, 미래에 무관한 REST 연동이 추가되면 이 매핑이 부적절해질 수 있음 | 지금은 안전 — 향후 새 `RestClient` 용도가 생기면 그 시점에 재검토(주석으로 남길 것) |
| 신규 LLM 호출 지점? | 없음. 예외 분류·회계 재배선뿐 | 해당 없음 |

## ⑤ 신규 의존성

**0.** 새 예외 클래스 2개(`LlmUpstreamException`, `NoIndexedContentException`) + 기존 클래스 수정뿐. 라이브러리·스키마 변경 없음(`llm_call_log.purpose`는 이미 자유 문자열).

## ⑥ 테스트 계획 (구현 시, 전부 mock/인메모리, 실토큰 0)

**`SonnetGenerationClientTest` 확장**
- "no content"/"no usable text content" 각각에서 `LlmUpstreamException`이 던져지고, `purpose="GENERATION_FAILED"` + (가능하면) `model`/`inputTokens`/`outputTokens`가 응답에 있던 값과 일치하는지.
- 응답 자체가 없는 극단 케이스(`response == null`)에서는 usage 필드가 전부 null인 채로 예외가 던져지는지(정보 없음 = null, 조작 안 함).
- 기존 성공 케이스(정상 텍스트 파싱)가 리팩터 후에도 그대로 통과하는지(회귀 기준).

**`VoyageEmbeddingRestClientTest`(또는 동일 파일) 확장**
- `embedQuery`가 빈 `data`를 받았을 때 `LlmUpstreamException`(`purpose="QUERY_EMBEDDING_FAILED"`)을 던지는지, usage가 있으면 실리는지.

**`GenerationServiceTest` 갱신 + 확장**
- 기존 `generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet` → `NoIndexedContentException`으로 어서션 변경, 그리고 **이때도 `QUERY_EMBEDDING_FAILED` 행이 usage와 함께 기록되는지** 신규 검증.
- 기존 `generateRejectsABlankGenerationResultWithoutWritingAMaterial` → `LlmUpstreamException`으로 어서션 변경.
- 신규: `generationClient.generate(...)`가 `LlmUpstreamException`(usage 포함)을 던지도록 mock → (a) 동일 예외가 그대로 전파되는지 (b) `llm_call_log`에 `QUERY_EMBEDDING`(성공, 접미사 없음) + `GENERATION_FAILED` 두 행이 usage/추정비용과 함께 남는지.
- 신규: `voyageEmbeddingClient.embedQuery(...)`가 직접 `LlmUpstreamException`을 던지도록 mock → `QUERY_EMBEDDING_FAILED` 한 행만 기록되고 `generationClient`는 아예 호출 안 되는지(`verifyNoInteractions`).
- 신규: 성공 경로에서 **이중 로깅 없음** 회귀 확인 — 기존 `generateRecordsBothLlmCallLogRowsWithNullEstimatedCostForUnpricedTestModels`가 이미 "정확히 2행"을 어서트하므로, 이 테스트가 리팩터 후에도 그대로 통과하는 것 자체가 이중 로깅 없음의 증거(추가 테스트 불필요, 기존 테스트 재활용).

**`MaterialWriterTest`(신설, 현재 파일 없음)**
- `writeFailedCallLogs`: `queryEmbedding`만 있을 때/`generationResult`만 있을 때/`LlmUpstreamException`의 usage만 있을 때/셋 다 없을 때(아무것도 안 씀) 4가지 조합이 각각 올바른 행 개수·값을 남기는지.
- 기존 `write()`와 계산 결과가 동일 입력에 대해 일치하는지(공유 헬퍼 재사용 검증).

**`ApiExceptionHandlerTest`(신설) 또는 `MaterialControllerTest` 확장** (`MaterialControllerTest`가 이미 `RepositoryNotReadyException`→409를 이 패턴으로 검증하고 있으므로 그 옆에 추가하는 쪽을 권고)
- `generationService.generate(...)`가 `LlmUpstreamException`을 던지도록 mock → 응답이 502이고, 바디에 원본 메시지가 **포함되지 않는지**(고정 문구인지) 검증.
- `RestClientException`을 던지도록 mock → 502, 고정 문구.
- `NoIndexedContentException`을 던지도록 mock → 409, 바디에 레포 id가 포함돼도 됨(기존 `RepositoryNotReadyException` 테스트와 동일 톤).

## ⑦ 구현 스케치 · 단계 (승인 후)

1. `llm/LlmUpstreamException.java` 신설(purpose/model/inputTokens/outputTokens + `hasUsage()`).
2. `service/NoIndexedContentException.java` 신설.
3. `SonnetGenerationClient`: usage 추출을 파싱 체크보다 앞으로 이동, 두 `IllegalStateException` throw를 `LlmUpstreamException`으로 교체.
4. `VoyageEmbeddingRestClient.embedQuery`의 "no embedding for query text" throw를 `LlmUpstreamException`으로 교체(`callEmbeddingsApi` 공용 헬퍼의 "no response body" throw는 §②E 권고대로 미변경).
5. `MaterialWriter`: 기존 `write()`의 두 로깅을 private 헬퍼로 추출(`logQueryEmbedding`/`logGeneration`), `writeFailedCallLogs(...)` 신설(`_FAILED` 접미사 purpose로 재사용).
6. `GenerationService.generate`: `queryEmbedding`/`generationResult`를 try 밖 선언으로 변경, 청크-없음 지점 `NoIndexedContentException`으로 교체, 전체를 `catch (RuntimeException failure) { materialWriter.writeFailedCallLogs(...); throw failure; }`로 감싸기.
7. `ApiExceptionHandler`: 로거 추가, `NoIndexedContentException`→409, `LlmUpstreamException`/`RestClientException`→502(고정 문구, 원본은 `log.warn`으로만).
8. §⑥ 테스트 전부 작성/갱신, `./gradlew test` 그린 확인.
9. 구현 로그는 리뷰(agent-b-reviewer) 통과 후 이 문서에 append.

---

## 핵심 결정 요약 (구현 전 검토용)

- **비용 기록 위치**: `SonnetGenerationClient`/`VoyageEmbeddingRestClient.embedQuery`가 실패 시점에 알 수 있는 usage를 `LlmUpstreamException`에 실어 던지고, `GenerationService`가 (성공한) `queryEmbedding`/`generationResult` 지역 변수 + 예외의 usage를 모아 `MaterialWriter.writeFailedCallLogs`(신규 `@Transactional`)로 한 번에 기록한 뒤 원 예외를 그대로 rethrow — 클라이언트에 DB 의존성 추가 없이, 성공 경로와 완전히 분리된(제어흐름상 배타적) 실패 전용 로깅 경로.
- **예외→HTTP 매핑**: "청크 없음"(우리 상태) → 409, Sonnet/Voyage 응답 파싱 실패·`RestClientException`(벤더 문제) → 502. "무조건 IllegalStateException=502"는 틀렸고, 같은 타입 안에 섞여있던 두 계열을 분리해야 함.
- **범위**: 생성 흐름(GenerationService/SonnetGenerationClient/VoyageEmbeddingRestClient.embedQuery)으로 한정 권고. Haiku 인덱싱 3클라의 동일 사각은 구조(파일 단위 격리 필요)가 달라 `docs/backlog.md`의 기존 후속 항목으로 유지.

## 구현 로그 (2026-07-21)

설계대로 구현 완료(`fix/generation-failure-handling` 브랜치, `4c93e8c`, main `a53d78a` 기준). 설계에서 실제로 벗어나거나 판단이 필요했던 지점만 기록.

- **`_FAILED` 접미사 규칙의 자기모순 해소(핵심 판단)**: §⑥ 테스트 계획 문구는 "실패 요청에 속한 성공한 쿼리 임베딩은 접미사 없이 `QUERY_EMBEDDING`"이라 적혀 있었지만, §②C-5는 "실패 경로 로그는 전부 `_FAILED`"로 명시하고 있어 두 문구가 서로 달랐다. 구현은 §②C-5를 택함 — "완성 자료당 비용" 같은 리포트 지표가 실패 요청의 호출을 성공 버킷에 섞지 않고 순수하게 유지되려면, 개별 호출의 성공 여부와 무관하게 "이 요청이 실패로 끝났다"는 사실 자체로 버킷을 나누는 쪽이 맞고, purpose 스펙 쪽이 더 명시적이라 우선함. 리뷰(agent-b)도 이 판단에 동의.
- **usage 추출 위치 이동**: `SonnetGenerationClient`에서 `response.usage()` 추출을 콘텐츠 파싱 체크보다 앞으로 옮김 — 파싱 실패로 던지는 두 지점(§A #2·#3) 모두에서 이미 온 응답의 usage를 예외에 실을 수 있어야 하기 때문. 기존 성공 경로 테스트가 그대로 통과해 회귀 없음을 확인.
- **`catch (RuntimeException failure)`의 안전성**: 이 catch는 rethrow-only(원 예외를 그대로 다시 던짐)라서, 넓게 잡아도 HTTP 상태/메시지 분류는 오직 `ApiExceptionHandler`가 결정 — 의도치 않은 버그가 잡혀도 응답 분류를 왜곡하지 않음(설계 §④ 위험표 그대로 확인됨).
- **이중 로깅 불가능은 설계대로 제어흐름 구조로 보장**: 성공 경로가 `try` 안에서 곧장 `return`하므로 `catch`가 실행될 여지가 없음 — 별도 방어 코드 없이 구조 자체로 배타적.
- **QA 보강**: usage 없는 `RestClientException` 경로(§A #5·#6, 정보 자체가 없어 로깅할 게 없는 케이스)와, 로깅과 무관한 `NullPointerException` 같은 예외도 상태를 바꾸지 않고 그대로 rethrow되는지를 포함해 테스트 5개 보강. 최종 **371개 테스트 green**.
- **리뷰 발견 1건(보통) → backlog 이관**: `CostReportService`의 purpose 명명 버킷이 `_FAILED` 접미사를 별도 항목으로 인식하지 않아(전체 합계엔 포함되지만) 리포트 UI에서 실패 비용이 명시적으로 구분 표시되지 않는 문제 — 이번 슬라이스 스코프 밖으로 `docs/backlog.md`에 후속 항목으로 이관.
- **신규 LLM 호출 지점 0, 신규 의존성 0, 스키마 변경 0** — 설계대로 재확인.
