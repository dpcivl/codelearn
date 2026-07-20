# Week 4 설계 — 학습자료 생성(Sonnet) + 비동기 인덱싱 + REST API (Phase 0 / Week 4)

> 상태: **설계 초안 — 사용자 승인 대기** (아직 코드/의존성/LLM 호출 없음)
> 담당: Agent A (agent-a-coder)
> 브랜치: `feat/week4-generation-async`
> 관련 스펙: PROJECT_SPEC §1(두 흐름), §2(비용 설계), §3(`learning_material`/`llm_call_log`), §4(Week 4), CLAUDE.md Hard Rules·§4 아키텍처 불변식, WORKFLOW §3
> 선행 문서: `docs/design/week1-skeleton-db.md`, `week2-indexing.md`, `week3-embeddings-rag.md`(이하 W1/W2/W3), `docs/backlog.md`(W4 태그 항목 전부)

이 문서는 **설계만** 담는다. 이번 주는 (a) **프로젝트 세 번째 외부 LLM 호출(Sonnet 생성)**과 (b) **네 번째 호출 패턴(Voyage 쿼리 임베딩, 기존 벤더의 새 호출 지점)**을 도입하므로 CLAUDE.md Hard Rule("LLM 호출을 새로 추가하기 전에 물어볼 것")에 따라 §7 승인 없이는 구현하지 않는다. 또한 이번 주는 **프로젝트 최초의 사용자-대면 REST API**가 생긴다.

---

## 0. 선결 항목 — `RestClientCustomizer` 무차별 적용 버그 수정 (필수, Sonnet 추가보다 먼저)

W3 backlog(`docs/backlog.md` "[W4 전 필수]")에 이미 기록된 실제 버그다. 원인: `RestClientAutoConfiguration`이 컨텍스트에 등록된 **모든** `RestClientCustomizer` 빈을, 그것이 어느 소비자를 위한 것인지 구분하지 않고 자신이 찍어내는 prototype-scope `RestClient.Builder` 인스턴스 전부에 적용한다. 현재 `AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer` 두 빈이 각자 `requestFactory(...)`(connect/read timeout)를 무조건 덮어쓰므로, 마지막에 적용된 커스터마이저가 **앱의 모든 `RestClient`**(Haiku 파일 요약·Haiku 계층 요약·Voyage 임베딩 전부)의 타임아웃을 결정한다. 지금은 두 프로퍼티 기본값(5s/30s)이 우연히 같아 무해하지만, Sonnet(3번째 벤더, 다른 타임아웃이 필요 — 생성 호출은 파일 요약보다 훨씬 오래 걸림)이 추가되는 순간 이 우연이 깨진다.

**채택 — 벤더별로 스코프된(qualified) `RestClient.Builder` 빈으로 전환.** `RestClientCustomizer` 전역 메커니즘(앱 전체에 공통 적용할 게 있을 때 쓰는 훅)을 벤더별 타임아웃 설정에 쓰는 것 자체가 애초에 잘못된 도구 선택이었다 — 이 훅은 "모든 RestClient에 공통으로 적용"을 위한 것이지 "이 RestClient만"을 표현할 수 없다.

- `llm/LlmRestClientConfig`(`@Configuration`) 하나를 신설해, 벤더마다 `@Bean` 팩토리 메서드로 **독립된 `RestClient.Builder` 인스턴스**를 만든다:
  ```java
  @Bean
  @Qualifier("anthropicRestClientBuilder")
  RestClient.Builder anthropicRestClientBuilder(RestClient.Builder builder, AnthropicProperties p) {
      return builder.requestFactory(...connect/read from p...);
  }
  // voyageRestClientBuilder(...), sonnetRestClientBuilder(...) 동일 패턴
  ```
  각 `@Bean` 메서드가 주입받는 `RestClient.Builder builder` 파라미터는 여전히 Spring Boot 오토컨피그의 prototype 빈(메시지 컨버터 등 표준 설정을 물려받기 위해)이지만, **`RestClientCustomizer` 빈은 이제 하나도 없으므로** 이 시점의 `builder`는 "깨끗한" 상태다. 각 메서드가 자기 벤더의 타임아웃만 적용한 뒤 **별도의, 서로 참조하지 않는 빈 객체**로 리턴하므로 구조적으로 충돌이 불가능하다(런타임 순서에 의존하지 않음).
  - `HaikuSummaryClient`, `HaikuHierarchicalSummaryClient`, `VoyageEmbeddingRestClient` 생성자의 `RestClient.Builder` 파라미터에 각각 `@Qualifier("anthropicRestClientBuilder")`/`@Qualifier("voyageRestClientBuilder")`를 추가. 신규 `SonnetGenerationClient`는 `@Qualifier("sonnetRestClientBuilder")`.
  - `AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer`(`RestClientCustomizer implements` 두 클래스)는 **삭제**하고 위 `@Bean` 메서드로 대체.
- **테스트 안전성은 그대로 유지된다.** 기존 단위 테스트(`HaikuSummaryClientTest` 등)는 Spring 컨텍스트를 아예 띄우지 않고 `RestClient.builder()`를 손으로 만들어 `MockRestServiceServer`를 바인딩한 뒤 클라이언트 생성자에 직접 넘긴다 — `@Configuration`/`@Qualifier` 빈은 그 경로에 전혀 관여하지 않으므로 이번 리팩터로 인한 영향이 없다.
- **회귀 위험(반드시 짚음):** `AnthropicRestClientCustomizerTest`/`VoyageRestClientCustomizerTest`(현재 `RestClientCustomizer.customize(...)`를 직접 호출해 검증)는 대상 클래스가 사라지므로 **재작성 필요** — 새 `LlmRestClientConfigTest`가 각 `@Bean` 메서드를 직접 호출해 반환된 `RestClient.Builder`가 기대한 타임아웃으로 구성됐는지 검증하는 형태로 대체한다.

이 수정은 새 기능이 아니라 **이미 존재하는 결함의 수정**이며, Sonnet 클라이언트를 추가하기 전에 먼저 끝낸다(순서 의존성 — 아래 §1 서브시퀀싱 4a에 포함).

---

## 0.5 선결 항목 — `GitCloneSource` 하드닝 (REST 트리거 이전 필수)

W2 backlog에 "[W4 REST 트리거 이전 필수]"로 명시된 항목. 지금까지 `GitCloneSource`(및 `repositoryUrl`)는 테스트/수동 드라이버 코드에서만 호출됐지만, 이번 주 REST API가 생기면 `POST /repositories`의 요청 바디로 받은 문자열이 곧바로 `ProcessBuilder("git", "clone", ..., repositoryUrl, ...)`의 인자가 된다 — 신뢰 경계가 실질적으로 바뀐다(로컬 단일 사용자 전제이지만, 그래도 "네트워크로 들어온 문자열을 셸 프로세스 인자로 그대로 넘긴다"는 패턴 자체를 REST 앞단에 놓기 전에 정리한다).

- `-`로 시작하는 URL 거부(옵션 인자 주입 방지) + `git clone` 인자에 `--` 구분자 추가(`git clone --depth 1 -- <url> <dir>`).
- 스킴 화이트리스트(`https://`, `git@`(ssh) 등만 허용, `file://`는 프로덕션 경로에서 거부) — 단, 기존 `GitCloneSourceTest`는 hermetic 테스트를 위해 `file://` 로컬 오리진에 의존하므로, 검증 로직은 `GitCloneSource` 생성자/팩토리가 아니라 **REST 컨트롤러 입력 검증 지점**(§2.d)에 둔다. 테스트 코드가 직접 `new GitCloneSource(...)`를 호출하는 경로는 화이트리스트 검사를 우회하므로 그대로 `file://`를 계속 쓸 수 있다.
- 클론 프로세스 타임아웃(예: 60초, `Process.waitFor(Duration)` 오버로드) + `GIT_TERMINAL_PROMPT=0` 환경변수(자격증명 프롬프트로 무한 대기하는 것 방지).

신규 의존성 없음(기존 `ProcessBuilder` 셸아웃 유지). 이 항목도 §1의 4a 서브시퀀스에 포함.

---

## 1. Scope + Non-goals

### 1.1 이번 슬라이스가 다루는 것 (PROJECT_SPEC §4 Week 4)

- 섹션 선택 → RAG 검색(저장된 청크 임베딩 대상 유사도 검색) → 저장된 요약(레포/모듈/파일) + 검색 결과로 학습자료 생성(**Sonnet**) → `learning_material` 저장.
- 무거운 인덱싱을 `@Async` 백그라운드로, 상태를 DB로 폴링(REST).
- 프롬프트 캐싱 적용, `llm_call_log.estimated_cost` 계산 로직 도입(W2/W3가 NULL로 유보해둔 것).
- 프로젝트 최초의 사용자-대면 REST API(`web/` 컨트롤러 2개 + DTO).

### 1.2 Non-goals — 다른 Phase/Week으로 명시적 연기

| 항목 | 연기 대상 |
|---|---|
| 배포(Dockerfile/VPS/도메인/HTTPS) | Week 5 |
| 에러 재시도 프레임워크, 최소 UI(생성 결과 확인용) | Week 6 |
| GitHub OAuth·멀티유저·private 레포·남의 레포 | Phase 1(CLAUDE.md Non-goals) |
| 복습·문제 출제 | Phase 1 |
| Rate limiting/사용자 인증(현재도 없음, v0은 단일 사용자 도구) | Phase 1 — 남용 방어는 최소 입력 검증까지만 |
| `learning_material` 목록·검색 UI, 레포 목록 전체 조회 엔드포인트 | 이번 슬라이스엔 불필요(스코프 최소화) — 필요해지면 backlog |

### 1.3 W4가 한 슬라이스로 너무 큰가 — **그렇다, 내부 서브시퀀싱을 권장**

W1~W3와 비교하면 이번 주는 (0) 버그 수정 2건(선결) + (1) 신규 REST API 2벌 + (2) `@Async`/스레드풀/Hikari 재검토 + (3) 신규 LLM 벤더(Sonnet) + (4) 신규 호출 패턴(쿼리 임베딩) + (5) 프롬프트 캐싱 + (6) 비용 계산 인프라(4개 기존 쓰기 지점에 소급 연결)까지 겹쳐 있다 — W1~W3 중 어느 한 주보다 결정 개수가 많다. **문서는 하나로 유지**하되(요청대로), 구현은 같은 브랜치 위에서 3개의 작고 독립적으로 그린(`./gradlew test`)한 단계로 나눠 진행할 것을 제안한다:

- **4a — 배관(plumbing), LLM 호출 없음:** §0/§0.5 버그 수정, `web/RepositoryController`(생성+상태조회), `@Async` 인덱싱 트리거 + 스레드풀 + Hikari 재검토 + 중복 트리거 가드. 여기까지는 기존 `IndexingService`를 감싸기만 하고 신규 LLM 호출이 없다 — 리뷰 단위를 작게 유지.
- **4b — 생성 코어(신규 LLM 호출 지점):** Sonnet 클라이언트, Voyage 쿼리 임베딩 호출, RAG 조합, `web/MaterialController`(생성+조회), `learning_material` 쓰기. 여기서 §7의 "신규 LLM 호출" 승인이 실질적으로 소비된다.
- **4c — 비용/캐싱 마감:** 프롬프트 캐싱(`cache_control`), 가격표 설정 + `LlmCostCalculator`, 4개 기존/신규 `llm_call_log` 쓰기 지점(Haiku 파일/모듈/레포, Voyage 인덱싱/쿼리 임베딩, Sonnet 생성)에 비용 계산 연결.

각 단계 끝에 `./gradlew test` 그린을 확인하고 다음 단계로 넘어간다(리뷰는 기능 전체 완료 후 W1~W3와 동일하게 1회로 받되, 구현 진행 자체는 이 순서를 따름). 이 서브시퀀싱 자체도 §7의 열린 결정 중 하나로 사용자 확인을 받는다.

---

## 2. 핵심 결정 (선택 · 기각한 대안 · 이유)

### 2.a 생성 모델 = Claude **Sonnet** — ⚠️ 열린 결정 (신규 LLM 호출, Hard Rule 정면 대상)

- **모델 id**: `application.yml`의 `anthropic.sonnet-model` 프로퍼티로 분리(Haiku와 동일 패턴, §6.1 W2가 이미 확립한 관례). 기본값 후보 `claude-sonnet-5`(이번 요청 지시에 따른 "최신 Sonnet" 가정) — **W2가 Haiku에 했던 것과 동일한 각주**: 정확한 모델 id 문자열은 구현 시점에 Anthropic 문서로 재확인 후 확정하고, 실제(비-mock) 호출 전에 한 번 더 검증한다. 잘못된 id로 개발해도 비용은 0이다(모든 자동 테스트가 mock — §2.g).
- **클라이언트**: 기존 `RestClient` 패턴 재사용(§0에서 정리한 `sonnetRestClientBuilder` 큐얼리파이어 주입). **신규 Gradle 의존성 없음.** Anthropic 공식 SDK는 W2/W3와 동일 논리로 이번에도 기각(프롬프트 캐싱은 `cache_control` JSON 필드 하나 추가로 `RestClient` 요청 바디에서 표현 가능 — SDK가 필요한 이유가 아님).
- **비용 함의**: Sonnet은 세 벤더 중 가장 비싼 모델이다(PROJECT_SPEC §2 "이중화"의 핵심 — Haiku/Voyage는 인덱싱에서 반복 사용, Sonnet은 **생성 요청당 정확히 1회**만 호출). RAG top-k로 입력을 제한하고(§2.b), `max_tokens` 출력 상한을 두고(예: 2000 — 학습자료 하나 분량), 개발 중엔 전부 mock(§2.g)이라는 세 겹 방어를 그대로 적용.
- 설정: `anthropic.sonnet-model`, `anthropic.sonnet-max-tokens`, `anthropic.sonnet-temperature`, connect/read timeout은 §0의 `sonnetRestClientBuilder`에서 별도 값(생성은 파일 요약보다 오래 걸림 — 읽기 타임아웃을 Haiku의 30s보다 넉넉히, 예: 90s로 분리).

### 2.b 생성 흐름 (RAG 조합)

**입력:** 사용자가 레포 id + `section`(주제 문자열) + `materialType`(자유 문자열, enum 아님 — 아래 참고)을 지정.

1. **쿼리 임베딩** — `section` 텍스트를 Voyage로 임베딩. **`input_type=query`**(W3가 인덱싱에 쓴 `input_type=document`와 다름 — Voyage의 비대칭 검색 임베딩을 올바르게 쓰려면 필수). 현재 `VoyageEmbeddingClient.embed(List<String>)`는 `input_type`을 `"document"`로 하드코딩하므로 인터페이스를 확장(`embed(texts, inputType)` 또는 별도 `embedQuery(String text)` 메서드)해야 한다 — 인덱싱 경로(W3, `document`)는 동작 변경 없음.
   - ⚠️ 이 호출은 "기존에 승인된 벤더(Voyage)"이지만 **새로운 호출 패턴**(인덱싱이 아니라 생성 요청마다 반복)이다. 인덱싱 임베딩은 레포당 유한 횟수(증분)인 반면, 쿼리 임베딩은 **생성 요청 1건당 1회씩** 발생 — 반복 비용이 실질적으로 새로 생기므로 §7에 별도 승인 항목으로 올린다.
2. **청크 검색** — `CodeChunkRepository.findNearestByRepository(repositoryId, queryEmbedding, topK)`(W3에 이미 존재) 재사용. **top-k = 8**(기본값, config로 노출 — `codelearn.generation.top-k`). 근거: 학습자료 한 편 분량 컨텍스트로 충분하면서 Sonnet 입력 토큰을 억제(작은 값에서 시작, 생성 품질 실측 후 조정 — W3의 "실측 전엔 보수적 기본값" 관례 재사용).
3. **요약 조합** — 원본 코드 재투입 금지(아키텍처 불변식). 프롬프트에 넣는 것은:
   - `repository.repo_summary_text`(레포 전체 맥락, 항상 포함 — 프롬프트 캐싱 대상, §2.e).
   - 검색된 top-k 청크가 속한 **소스 파일들의 모듈**에 대한 `module_summary.summary_text`(중복 제거) — 그 모듈들만, 레포 전체 모듈이 아님.
   - top-k 청크 자체의 `content`(RAG 검색 결과 — 이것이 유일하게 실제 코드 텍스트를 담는 부분이며, "관련 청크만" 원칙 그대로).
   - (선택, 상한 존재 시 생략 가능) 해당 청크들이 속한 파일의 `file_summary.summary_text`.
4. **Sonnet 호출** — 시스템 프롬프트("아래 레포/모듈 맥락과 코드 스니펫을 참고해 `{section}`에 대한 학습자료를 작성하라") + 위 조합 컨텍스트 + `section`/`materialType`. 응답 텍스트를 그대로 `learning_material.content`로 저장.
5. **저장** — `learning_material(repository, section, materialType, content, sourceChunkIds=검색된 청크 id 배열, model=sonnet-model)`.

**레포 전체를 다시 넣지 않는다는 것의 구체적 의미**: 이 흐름의 유일한 "원본에 가까운" 입력은 top-k(≤8) 청크뿐이고, 이는 W2/W3가 이미 RAG용으로 의도적으로 보관한 최소 단위다(W1 §3.4 경계 재확인). 파일/모듈/레포 층은 전부 저장된 요약만 사용 — 원본 파일을 다시 읽는 코드 경로가 없다(W3가 계층 요약에서 지켰던 것과 동일 원칙).

### 2.c `@Async` 인덱싱 + 상태 폴링

- **기존 `IndexingService.indexRepository(identifier, source)`는 변경하지 않는다**(동기 시그니처 유지 — 기존 W2/W3 테스트 전부가 이 메서드를 동기 호출로 검증하므로, 시그니처를 바꾸면 그 테스트 전부가 깨진다. 회귀 위험 최소화).
- 신규 얇은 계층을 앞에 붙인다:
  - `service/IndexingReservationWriter`(신규, 짧은 `@Transactional`): identifier로 `Repository` get-or-create → 현재 상태가 `INDEXING`이면 **거부**(중복 트리거 가드, 아래 위험 참고) → 아니면 `status=INDEXING` 저장 → 예약된 `Repository`(id 포함) 반환. **네트워크 호출 없음, DB 쓰기만** — 매우 짧은 트랜잭션.
  - `service/AsyncIndexingRunner`(신규, `@Async` 메서드 하나, self-invocation 문제를 피하려고 별도 빈 — `FileIndexWriter` 분리와 동일한 이유): `runAsync(Repository reservedRepo, String identifier, RepositorySource source)`가 기존 `IndexingService.indexRepository(...)`를 그대로 호출. 예약이 이미 끝난 뒤 호출되므로 `IndexingService` 내부의 get-or-create/INDEXING-flip은 멱등하게 재실행돼도 무해(이미 INDEXING인 레포를 다시 INDEXING으로 저장할 뿐).
  - `service/IndexingTriggerService`(신규, **`@Transactional` 아님** — 일반 오케스트레이션): `startIndexing(identifier, source)`가 `IndexingReservationWriter.reserve(...)`를 호출(트랜잭션이 커밋된 뒤 리턴됨을 보장 — Spring 프록시가 트랜잭션 커밋을 기다린 뒤 호출자에게 제어를 돌려줌)한 **다음에** `AsyncIndexingRunner.runAsync(...)`를 별도 호출(fire-and-forget)한다. 이 순서(트랜잭션 커밋 → 그 다음 비동기 디스패치)가 "비동기 스레드가 아직 커밋 안 된 행을 읽는" 경쟁을 피하는 핵심.
- **스레드풀**: `ThreadPoolTaskExecutor`, 이름 프리픽스 `indexing-`, `corePoolSize=2`, `maxPoolSize=3`(config로 노출 — `codelearn.indexing.async.max-pool-size`), `queueCapacity`는 작게(예: 10, 초과 시 즉시 429/503 응답 — 무한 대기 방지). 단일 사용자 v0 도구에서 3개 초과 동시 인덱싱은 실질적으로 일어나지 않지만, 상한을 명시적으로 낮게 둬 (a) DB 커넥션 동시 사용을 억제하고 (b) 동시 Anthropic/Voyage 스펜드 폭주를 부수적으로 제한한다.
- **REST 상태 전이**: `PENDING → INDEXING → READY/FAILED`(W2가 이미 정의, 변경 없음). `GET /repositories/{id}`가 이 상태를 그대로 반환 — 폴링.
- **생성은 동기로 유지**(비동기 아님). PROJECT_SPEC §1이 생성 흐름을 "가볍다, 반복"으로 명시하고 있고, 생성 하나가 Sonnet 호출 1회뿐이라 폴링 인프라를 이중으로 만들 이유가 약하다(오버엔지니어링 방지). 대신 Sonnet RestClient의 읽기 타임아웃을 넉넉히(§2.a, 90s) 잡아 HTTP 요청이 타임아웃 전에 끝나게 한다. 응답이 오래 걸리는 문제가 실측되면 W6에서 비동기+폴링으로 전환 가능하도록 서비스 계층(`GenerationService`)과 컨트롤러를 분리해둔다(seam만 남김, 지금 만들지 않음).
- **Hikari 커넥션 풀 재검토(W1 R4가 W4로 미뤄둔 항목)**: 기본 max 10 → **`spring.datasource.hikari.maximum-pool-size: 20`으로 상향**을 제안. 근거: 비동기 인덱싱 스레드풀 상한 3 + 생성/폴링을 처리하는 Tomcat 요청 스레드(기본 200, 그러나 이들 대부분은 R9 원칙상 짧은 트랜잭션만 열고 네트워크 호출 중엔 커넥션을 안 잡음) — 실측 부하 없이 정하는 보수적 여유값(W1 R4와 동일한 정직함: "튜닝은 실측 후"). 20은 "이론적 필요"가 아니라 "이제 처음으로 진짜 동시성이 생기는 시점에 기본값 10을 그대로 두는 게 더 위험하다"는 판단의 여유분.

### 2.d REST API 설계

**컨트롤러 2개, `web/`, 비즈니스 로직 없음(서비스 계층에 위임만):**

| 메서드 | 경로 | 요청 | 응답 | 설명 |
|---|---|---|---|---|
| `POST` | `/repositories` | `RepositoryCreateRequest{identifier?, sourceType: LOCAL\|GIT, location}` | `202` `RepositoryResponse{id, identifier, status}` | 비동기 인덱싱 트리거(§2.c). `identifier`가 비었으면 GIT은 `GitCloneSource.identifierFor`, LOCAL은 `local:` 접두 규칙(W2 그대로) 적용. 이미 INDEXING이면 `409` |
| `GET` | `/repositories/{id}` | – | `RepositoryResponse{id, identifier, status, lastIndexedAt}` | 상태 폴링 |
| `POST` | `/repositories/{id}/materials` | `MaterialGenerateRequest{section, materialType?}` | `201` `MaterialResponse{id, section, materialType, content, model, createdAt}` | 동기 생성(§2.b) |
| `GET` | `/repositories/{id}/materials` | – | `List<MaterialSummaryResponse{id, section, materialType, createdAt}>` | 목록(본문 제외 — 페이로드 절약) |
| `GET` | `/repositories/{id}/materials/{materialId}` | – | `MaterialResponse`(본문 포함) | 단건 조회 |

- **DTO**: 엔티티 직접 노출 안 함(`web/dto/` 하위 record). `RepositoryResponse`/`MaterialResponse`는 엔티티의 부분집합만 노출(예: 내부 FK 객체 그래프 노출 안 함).
- **입력 검증 — 신규 의존성 없이 수동 검증 채택(제안).** 검증 항목이 "빈 문자열 아님", "`sourceType` enum 값", "`location` 스킴 화이트리스트"(§0.5) 정도로 작아서, `spring-boot-starter-validation`(Bean Validation) 추가는 이번 스코프엔 과하다고 판단 — 컨트롤러 또는 얇은 `web/RequestValidation` 유틸에서 명시적 `if` 체크 + `@ControllerAdvice`로 400 매핑. **단, 신규 의존성이므로 최종 채택 여부는 §7에서 사용자 확인.**
- `materialType`은 고정 enum이 아니라 **자유 문자열**(길이 상한만, 예: 64자) — 지금 이 값을 소비하는 로직이 없으므로(프롬프트에 그대로 삽입될 뿐) 타입 체계를 미리 만드는 건 오버엔지니어링.
- 레포 전체 목록 조회(`GET /repositories`)는 스코프에서 뺀다(§1.2) — 필요해지면 한 줄 추가로 충분해 지금 만들 이유가 약함.

### 2.e 프롬프트 캐싱

- Anthropic prompt caching(`cache_control: {"type": "ephemeral"}`)을 **레포 요약 블록(`repository.repo_summary_text`) 딱 하나**에만 적용. 이 블록은 같은 레포에 대한 여러 생성 요청(여러 섹션) 사이에서 내용이 그대로 재사용되는 유일한 부분 — 모듈 요약/청크/섹션은 요청마다 달라지므로 캐싱 대상이 아니다(캐시 브레이크포인트를 여러 개 두는 건 지금 얻는 게 없음, 오버엔지니어링).
- **캐시 정확성은 Anthropic이 콘텐츠 해시 기반으로 자동 관리**한다(우리가 캐시 키를 직접 관리하지 않음) — 레포가 재인덱싱돼 `repo_summary_text`가 바뀌면 해시가 달라져 자동으로 캐시 미스로 처리된다. 즉 "무효화 버그"는 구조적으로 없음.
- **기대 절감의 정직한 한계**: 캐시 TTL이 짧다(기본 5분 부근) — 같은 레포에 대해 여러 섹션을 연달아(TTL 내) 생성할 때만 실질 절감이 생긴다. 드문드문(TTL 밖) 한 번씩만 생성하는 사용 패턴이면 캐시 쓰기 프리미엄(최초 1회는 일반 호출보다 약간 비쌈)만 지불하고 절감은 없을 수 있음 — 이 사실을 그대로 문서화하고, 그래도 구현 비용이 요청 바디에 필드 하나 추가하는 수준이라 항상 켜두는 쪽을 택함(조건부로 켤지 말지 판단하는 로직을 추가하는 게 오히려 오버엔지니어링).

### 2.f `estimated_cost` 계산

- **가격표 = config**(하드코딩 매직넘버 금지). 신규 `llm.pricing.*` 프로퍼티(모델별 `input-per-million-tokens`/`output-per-million-tokens`) 또는 모델 id → 단가 맵. Haiku/Sonnet/Voyage 세 벤더 각각의 입력·출력(임베딩은 입력만) 단가를 담는다. **정확한 단가 숫자는 구현 시점에 Anthropic/Voyage 공개 가격표로 재확인**(W2가 Haiku 모델 id에 붙인 것과 동일한 각주 원칙 — 가격은 바뀌므로 리터럴을 신뢰하지 않고 config에 두고 검증).
- **계산 로직**: 신규 `llm/LlmCostCalculator`(순수 함수, `estimate(model, inputTokens, outputTokens) -> BigDecimal`) — 이미 로깅되는 토큰수(W2/W3 각 `*IndexWriter`가 `LlmCallLog`에 넣던 토큰수)로부터 계산. 4개 기존/신규 쓰기 지점(`FileIndexWriter`/`EmbeddingIndexWriter`/`HierarchicalSummaryIndexWriter`/신규 `MaterialWriter`)이 이 계산기를 호출해 `estimatedCost`를 채운다.
- **소급(backfill) 안 함, forward-only 채택.** W2/W3에서 이미 쌓인 `llm_call_log` 행의 `estimated_cost`는 NULL로 남긴다 — 과거 행을 일괄 UPDATE하는 별도 마이그레이션/배치를 만드는 건 "비용 서사를 위한 숫자 하나"를 위해 지금 필요하지 않은 작업(오버엔지니어링). 필요해지면(예: Week 6 "요청당 $1 → $?" 리포트 작성 시) 그 시점에 별도 스크립트로 계산해도 충분(토큰수 자체는 이미 저장돼 있어 언제든 계산 가능).

### 2.g 비용 방어 규율 (개발/테스트)

- 로직 검증은 전부 작은 샘플 레포 + Haiku/Voyage(이미 mock 처리되는 기존 패턴)로. **Sonnet 생성 클라이언트도 인터페이스(`GenerationClient`)로 추상화**하고 자동 테스트는 전부 mock/stub — CI에서 실제 Sonnet 호출 0회(비용 발생 0).
- 쿼리 임베딩(§2.b-1)도 동일하게 `VoyageEmbeddingClient`(확장된 인터페이스) mock.
- 실제 Sonnet 통합 테스트는 W3의 `VOYAGE_API_KEY` 조건부 테스트와 동일 패턴(`@EnabledIfEnvironmentVariable`)으로 opt-in만 — 기본 실행에 포함 안 됨.

---

## 3. 스키마/설정 변경

- **`learning_material` — 마이그레이션 불필요.** W1에서 이미 스키마가 있고(`repository_id`/`section`/`material_type`/`content`/`source_chunk_ids bigint[]`/`model`/`created_at`), 이번 주는 이 테이블에 **처음 쓰기 시작**하는 시점이다. W1 backlog 항목("[W4 첫 쓰기 전] `source_chunk_ids` 왕복 스모크 테스트")을 이번 구현의 테스트에 포함(§6 체크리스트).
- **`llm_call_log` — 마이그레이션 불필요.** 스키마는 W1부터 존재, `estimated_cost` 컬럼도 이미 있음 — 이번 주는 그 컬럼을 처음 채우기 시작하는 시점.
- **신규 설정 프로퍼티(마이그레이션 아님, `application.yml`)**:
  - `anthropic.sonnet-model` / `sonnet-max-tokens` / `sonnet-temperature`
  - `codelearn.generation.top-k`(기본 8)
  - `codelearn.indexing.async.core-pool-size` / `max-pool-size` / `queue-capacity`
  - `spring.datasource.hikari.maximum-pool-size`(20으로 명시)
  - `llm.pricing.*`(모델별 단가)
- **엔티티 변경 없음** — `LearningMaterial`/`LlmCallLog`는 W1 그대로 재사용(getter만 있는 현재 구조로 충분, setter 불필요 — 생성자로 완전한 값을 넣고 저장).

---

## 4. 처리 흐름

### 4.i 비동기 인덱싱 요청 → 상태 폴링

1. `POST /repositories` — `web/RepositoryController` → `service/IndexingTriggerService.startIndexing(identifier, source)`.
2. `IndexingReservationWriter.reserve(...)`(짧은 `@Transactional`, DB만) — get-or-create + 중복 가드 + `status=INDEXING` 저장 → 예약된 `Repository` 반환.
3. 컨트롤러가 `202 Accepted` + `{id, identifier, status=INDEXING}` 즉시 응답.
4. `AsyncIndexingRunner.runAsync(...)`(별도 스레드, `indexing-` 풀) → 기존 `IndexingService.indexRepository(...)`(W2/W3 그대로, 파일 루프 → 임베딩 백필 → 계층 요약 → `READY`/`FAILED`) — 네트워크 호출은 여전히 트랜잭션 밖(R9 유지).
5. `GET /repositories/{id}` — 언제든 폴링, 현재 `status`/`lastIndexedAt` 반환.

### 4.ii 생성 요청 → RAG → Sonnet → 저장 → 조회

1. `POST /repositories/{id}/materials` — `web/MaterialController` → `service/GenerationService.generate(repositoryId, section, materialType)`.
2. 레포 존재 + `status=READY` 확인(그렇지 않으면 `409`/`404` — 인덱싱 전/실패한 레포로 생성 요청 방지).
3. `VoyageEmbeddingClient.embedQuery(section)`(신규 메서드, `input_type=query`) — 네트워크, 트랜잭션 없음.
4. `CodeChunkRepository.findNearestByRepository(repositoryId, queryEmbedding, topK)` — DB 읽기 전용(짧음).
5. 관련 모듈 요약 조회(`ModuleSummaryRepository`, 청크들의 모듈 집합만) — DB 읽기.
6. 프롬프트 조합(§2.b) → `GenerationClient.generate(...)`(Sonnet, `cache_control` 포함 — §2.e) — 네트워크, 트랜잭션 밖(R9와 동일 원칙, 생성도 지킴).
7. `service/MaterialWriter.write(...)`(신규, 짧은 `@Transactional`) — `LearningMaterial` insert + `LlmCallLog`(`purpose=GENERATION`, `estimated_cost` 계산 — §2.f) insert.
8. `201 Created` + `MaterialResponse`.
9. `GET /repositories/{id}/materials`, `GET .../materials/{materialId}` — 단순 조회, 서비스 로직 없음(리포지토리 직접).

**W5/W6 seam 재확인**: `GenerationService`/`MaterialController`가 동기로 설계돼 있지만, 컨트롤러가 서비스 인터페이스에만 의존하므로 나중에 비동기+폴링으로 바꿔도 REST 계약(경로)은 유지 가능(`202`+폴링으로 바꾸는 정도). 재시도 정책·에러 UI는 W6.

---

## 5. 위험 + 완화

| # | 위험 | 완화 |
|---|---|---|
| R1 | **`RestClientCustomizer` 무차별 적용**(§0) — Sonnet 추가 전 반드시 고쳐야 하는 실제 회귀 위험 | §0의 벤더별 스코프드 빈 전환을 4a 최우선 작업으로 배치. 기존 `*CustomizerTest` 재작성 필요성을 명시적으로 인지. |
| R2 | **Sonnet 비용 폭증** — 생성 요청마다 가장 비싼 모델 호출 | top-k=8 상한(§2.b), `max_tokens` 출력 상한, 레포 전체 미투입(원칙 재확인), 모든 자동 테스트 mock(§2.g), 프롬프트 캐싱으로 반복 생성 시 입력 토큰 일부 절감(§2.e). |
| R3 | **비동기 스레드풀 + Hikari 커넥션풀 고갈** — 이번 주 최초로 진짜 동시성이 생김 | 스레드풀 상한 3(§2.c), Hikari max 20으로 상향(§2.c), R9 원칙(네트워크 호출 중 커넥션 미보유)이 인덱싱/생성 양쪽에서 유지되므로 동시 잡 수만큼 커넥션이 정비례로 필요하지 않음. 실측 없는 보수적 여유값임을 명시(추가 튜닝은 실측 후). |
| R4 | **중복 인덱싱 트리거 경쟁(TOCTOU)** — 두 `POST /repositories`가 거의 동시에 도착 | `IndexingReservationWriter.reserve(...)`를 짧은 `@Transactional`로 묶어 Postgres 행 잠금에 위임 — 단일 사용자 v0 규모에서 완전한 분산 락은 오버엔지니어링으로 판단, 잔여 경쟁 창을 accept(최악의 경우 중복 인덱싱 실행 정도이지 데이터 손상 아님). |
| R5 | **프롬프트 캐시가 기대만큼 절감 안 함**(TTL 밖 드문 호출 패턴) | §2.e에서 정직하게 문서화 — 절감이 아니라 "구현 비용 대비 밑지지 않는" 정도로 기대치 관리. 조건부 캐싱 로직은 만들지 않음(단순함 우선). |
| R6 | **쿼리 임베딩 호출이 새로운 반복 비용원**(§2.b-1) | §7에 별도 승인 항목으로 명시. Voyage 단가가 낮은 축(§W3 §2.a)이라 절대 금액은 작지만, "생성 요청당 1회"라는 반복성 자체를 사용자에게 투명하게 알림. |
| R7 | **RAG 검색 품질 — 쿼리/문서 임베딩 혼용 실수** | `input_type=query`(검색)와 `document`(인덱싱)를 코드 레벨에서 별개 메서드로 분리(§2.b-1) — 테스트에서 두 입력 타입이 실제로 다르게 전송되는지 단언. |
| R8 | **부분/실패 생성** — Sonnet 호출 실패 시 반쪽 데이터 | 생성 흐름 전체가 동기·단일 요청이므로 실패 시 `learning_material` insert 자체가 실행되지 않음(all-or-nothing, 별도 보정 로직 불필요). 502/503으로 사용자에게 명확히 알림. |
| R9 | **요청 검증/남용** — REST가 처음 열림 | §0.5 `GitCloneSource` 하드닝(스킴 화이트리스트, 인자 주입 방지, 타임아웃) + 수동 입력 검증(§2.d) + 자유 문자열 길이 상한. 인증/Rate limiting은 Phase 1(Non-goal, v0은 신뢰된 단일 사용자 전제). |
| R10 | **긴 인덱싱 vs HTTP 타임아웃** | `@Async` + 폴링으로 정확히 해결(§2.c) — 더 이상 위험 아님, 확인 항목으로만 남김. |
| R11 | **테스트 전략 — 실제 LLM 호출이 CI에 섞여듦** | `GenerationClient`/확장된 `VoyageEmbeddingClient` 전부 인터페이스, 자동 테스트는 mock(§2.g). Sonnet 통합 테스트는 env var 조건부 opt-in만(W3 관례). |
| R12 | **`learning_material.source_chunk_ids` 왕복 미검증**(W1 backlog) | 이번 구현의 첫 실쓰기 테스트에 명시적으로 포함(§6). |

---

## 6. 구현 체크리스트 + 의존성 추가 예정

### 6.1 체크리스트 (4a → 4b → 4c 순서, §1.3)

**4a**
- [ ] §0 `LlmRestClientConfig`(벤더별 큐얼리파이드 `RestClient.Builder` 빈) + 기존 `*RestClientCustomizer` 2개 삭제 + 소비자 3곳(Haiku 파일/계층, Voyage) 생성자 `@Qualifier` 반영 + `*CustomizerTest` → `LlmRestClientConfigTest` 재작성
- [ ] §0.5 `GitCloneSource` 하드닝(인자 주입 방지, 스킴 화이트리스트는 컨트롤러 입력 검증 지점, 클론 타임아웃, `GIT_TERMINAL_PROMPT=0`)
- [ ] `service/IndexingReservationWriter`, `service/AsyncIndexingRunner`, `service/IndexingTriggerService`(신규 3개)
- [ ] `@EnableAsync` + `ThreadPoolTaskExecutor` 빈(`codelearn.indexing.async.*` config)
- [ ] `spring.datasource.hikari.maximum-pool-size: 20`
- [ ] `web/RepositoryController` + `web/dto/RepositoryCreateRequest`/`RepositoryResponse` + 수동 검증 + `@ControllerAdvice`
- [ ] `./gradlew test` 그린 (신규 LLM 호출 없음 — mock 불필요한 구간)

**4b**
- [ ] `VoyageEmbeddingClient` 확장(`embedQuery` 또는 `inputType` 파라미터) + `VoyageEmbeddingRestClient` 반영, 기존 인덱싱 경로(`document`) 회귀 없음 확인
- [ ] `llm/GenerationClient`(인터페이스) + `llm/SonnetGenerationClient`(구현, `RestClient`, `cache_control` 포함) + `AnthropicProperties`에 `sonnet-*` 필드
- [ ] `service/GenerationService`(RAG 조합 오케스트레이션) + `service/MaterialWriter`(짧은 `@Transactional` 쓰기)
- [ ] `web/MaterialController` + `web/dto/MaterialGenerateRequest`/`MaterialResponse`/`MaterialSummaryResponse`
- [ ] `learning_material.source_chunk_ids` 왕복 스모크 테스트(W1 backlog 해소)
- [ ] 전부 mock 기반 단위 테스트(`GenerationClient`/`VoyageEmbeddingClient` mock, 실네트워크·실토큰 0)
- [ ] `./gradlew test` 그린

**4c**
- [ ] `llm.pricing.*` config + `llm/LlmCostCalculator`
- [ ] `FileIndexWriter`/`EmbeddingIndexWriter`/`HierarchicalSummaryIndexWriter`/`MaterialWriter` 4곳에 비용 계산 연결(forward-only, §2.f)
- [ ] Sonnet 요청에 `cache_control` 필드 추가(§2.e) + 요청 shape 테스트(mock)
- [ ] (선택, 승인 시) `ANTHROPIC_API_KEY` 조건부 실Sonnet 통합 테스트 1개
- [ ] `./gradlew test` 그린 확인 (최종)

### 6.2 의존성 — 추가 예정 목록 (Hard Rule: 추가 전 사용자 승인 필요)

- **신규 없음(기본안)**: Sonnet 클라이언트 = 기존 `RestClient` 재사용, `@Async`/`ThreadPoolTaskExecutor` = Spring 코어(`spring-context`, 이미 전이 의존성으로 존재) 기능, 입력 검증 = 수동(§2.d).
- **선택적(승인 필요)**: `spring-boot-starter-validation` — §2.d에서 "불필요"로 제안했지만 최종 결정은 §7에서 사용자 확인.

---

## 7. 결정 — Resolved (사용자 승인 완료, 잠금)

아래 항목은 사용자 승인으로 **확정**되었으며 서브시퀀싱(4a→4b→4c, 항목 11)에 따라 순차 구현된다. 재론의 없음.

1. **Sonnet LLM 호출을 프로젝트에 신규 도입**(§2.a) — 승인됨. Hard Rule 정면 대상. 모델 id `claude-sonnet-5`(가정, 4b 구현 시점에 Anthropic 문서로 재확인 후 확정) — **4a 스코프에는 포함되지 않음**(Sonnet 클라이언트/호출은 4b).
2. **Voyage 쿼리 임베딩(`input_type=query`) 신규 호출 지점**(§2.b-1/R6) — 승인됨. 기존 승인된 벤더이지만 생성 요청마다 반복되는 새 비용원임을 인지한 승인 — **4b에서 구현**.
3. **`spring-boot-starter-validation` 추가 안 함(수동 검증 채택)**(§2.d) 확정 — 신규 의존성 없음. 컨트롤러/`web/RequestValidation` 유틸의 명시적 `if` 체크 + `@RestControllerAdvice`로 400 매핑.
4. **REST API 모양**(§2.d) — 엔드포인트 5개(`POST/GET /repositories`, `POST/GET /repositories/{id}/materials`, `GET .../materials/{materialId}`) 확정, `GET /repositories`(목록) 미포함. **4a는 이 중 `POST/GET /repositories`(인덱싱 트리거+상태조회) 2개만 구현**, 나머지 3개(`materials` 관련)는 4b.
5. **`@Async` 스레드풀 크기(core 2/max 3) + Hikari `maximum-pool-size: 20`**(§2.c) 확정 — 실측 없는 보수적 여유값이라는 전제를 인지하고 승인. 4a에서 구현.
6. **프롬프트 캐싱 범위 = 레포 요약 블록 1곳만**(§2.e) 확정 — 다른 블록엔 캐시 미적용. 4c에서 구현.
7. **`estimated_cost` 가격표 소스/값**(§2.f) 확정 — 구현 시점(4c) Anthropic/Voyage 공개 가격표 재확인, 소급(backfill) 안 함(forward-only).
8. **생성 흐름 = 동기(비동기 아님)**(§2.c) 확정 — 인덱싱만 비동기화. 생성 자체는 4b에서 구현.
9. **`RestClientCustomizer` 수정 방식 = 벤더별 큐얼리파이드 `RestClient.Builder` 빈**(§0) 확정 — 기존 `AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer` 클래스 삭제 및 관련 테스트(`LlmRestClientConfigTest`로 재작성) 동반. **4a에서 구현**(Sonnet용 `sonnetRestClientBuilder` 빈은 Sonnet 클라이언트 자체와 함께 4b에서 추가).
10. **`GitCloneSource` 하드닝 방식**(§0.5) 확정 — 스킴 화이트리스트는 컨트롤러 입력 검증 지점(`web/RequestValidation`)에 두고, `GitCloneSource` 자체는 인자 주입 방지(`-` 접두 거부, `--` 구분자)·클론 타임아웃·`GIT_TERMINAL_PROMPT=0`만 추가 — 기존 `file://` 기반 hermetic 테스트(`GitCloneSourceTest`, `IndexingServiceTest`의 git 통합 테스트)는 `GitCloneSource`를 직접 생성해 컨트롤러 검증 경로를 우회하므로 변경 없이 계속 통과. **4a에서 구현**.
11. **W4 내부 서브시퀀싱(4a/4b/4c) 채택**(§1.3) 확정 — 문서는 하나, 구현·중간 그린 체크포인트(각 단계 `./gradlew test` 통과)는 3단계로 진행. **본 구현 라운드는 4a만 진행**: §0/§0.5 선결 수정, `@Async` 인덱싱 트리거(`IndexingReservationWriter`/`AsyncIndexingRunner`/`IndexingTriggerService`) + 스레드풀 + Hikari 재검토, `web/RepositoryController`(생성+상태조회) — 신규 LLM 호출 없음. 4b(Sonnet/Voyage 쿼리 임베딩/`MaterialController`)와 4c(프롬프트 캐싱/비용 계산)는 후속 라운드.

§8(구현 로그, as-built)은 4a/4b/4c 전체 완료 후 Agent B 리뷰 통과 시점에 추가한다(W1~W3와 동일한 순서 — 서브시퀀싱은 구현 진행 방식일 뿐, 문서·리뷰 단위는 W4 전체로 유지).

---

## 8. 구현 로그 (as-built)

> Agent B 리뷰(`docs/reviews/week4-generation-async.md`) **PASS**(심각 0건) 확인 후 작성. §7 Resolved 항목의 실제 구현 결과만 기록 — 결정 근거는 §0~§7을 참조하고 여기선 반복하지 않는다.

### 8.1 무엇이 만들어졌나 (as-built)

**4a — 배관, 신규 LLM 호출 없음**
- `llm/LlmRestClientConfig`: `anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder` 3개 큐얼리파이드 `@Bean`. 삭제된 `AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer`(및 대응 테스트)를 대체, 소비자(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`VoyageEmbeddingRestClient`/`SonnetGenerationClient`) 생성자에 `@Qualifier` 반영.
- `indexing/GitCloneSource` 하드닝: `-` 접두 URL 거부, `git clone --depth 1 -- <url> <dir>`, `Process.waitFor(Duration)` 타임아웃 + stdout/stderr 별도 데몬 스레드 드레인(파이프 버퍼 데드락 방지), `GIT_TERMINAL_PROMPT=0`.
- 비동기 인덱싱 배관: `service/IndexingReservationWriter`(짧은 `@Transactional`, get-or-create+중복가드+`INDEXING` 커밋), `service/AsyncIndexingRunner`(`@Async`, self-invocation 회피용 별도 빈), `service/IndexingTriggerService`(트랜잭션 아님, reserve→dispatch 순서 오케스트레이션), `service/IndexingAsyncConfig`(+`IndexingAsyncProperties`, core=2/max=3/queue=10, `AbortPolicy`). `spring.datasource.hikari.maximum-pool-size: 20`.
- REST: `web/RepositoryController`(`POST/GET /repositories`), `web/ApiExceptionHandler`, `web/RequestValidation`(GIT URL 스킴 화이트리스트), `web/dto/RepositoryCreateRequest`/`RepositoryResponse`/`RepositorySourceType`.

**4b — 생성 코어(신규 LLM 호출 2건 소비)**
- `llm/VoyageEmbeddingClient.embedQuery(String)`(`input_type=query`) — 기존 `embed(List<String>)`(`document`)와 공통 private 헬퍼 공유, 호출부가 상수 문자열을 직접 못 건드리는 구조로 혼용 실수 방지.
- `llm/GenerationClient`(인터페이스) + `llm/SonnetGenerationClient`(구현, `sonnetRestClientBuilder`, `claude-sonnet-5`) + `llm/GenerationResult`/`QueryEmbeddingResult`(레코드).
- `service/GenerationService`(RAG 조합: 쿼리 임베딩 → `CodeChunkRepository.findNearestByRepository` top-k → 관련 모듈만 필터 → 레포 요약/모듈 요약/청크 조합 → `GenerationClient.generate`) + `service/MaterialWriter`(짧은 `@Transactional` 쓰기) + `service/RepositoryNotFoundException`/`RepositoryNotReadyException`/`MaterialNotFoundException`/`GenerationProperties`(top-k config).
- `web/MaterialController`(`POST/GET /repositories/{id}/materials`, `GET .../materials/{materialId}`) + `web/dto/MaterialGenerateRequest`/`MaterialResponse`/`MaterialSummaryResponse`.
- `repository/CodeChunkRepository.findNearestByRepository`에 `JOIN FETCH c.sourceFile` 추가(단일값 연관 + `LIMIT` 조합, N+1 없이 `chunk.getSourceFile().getPath()` 사용 가능). `repository/LearningMaterialRepository`(`findByIdAndRepositoryId`, `findByRepositoryIdOrderByCreatedAtDesc`).
- W1 backlog 항목 해소: `LearningMaterialRepositoryTest`(Testcontainers)가 `source_chunk_ids bigint[]` 왕복(값 포함/빈 배열) + 레포 스코핑 검증.

**4c — 비용/캐싱**
- `llm/LlmPricingProperties`(`llm.pricing.models.*`, 모델별 input/output 단가) + `llm/LlmCostCalculator`(순수 함수, `estimate(model, input, output) -> BigDecimal`, 미지원 모델/`null` model은 `null` 반환).
- 6개 `llm_call_log` 쓰기 지점 전부 연결: `FileIndexWriter`(FILE_SUMMARY), `HierarchicalSummaryIndexWriter`(MODULE_SUMMARY, REPO_SUMMARY), `EmbeddingIndexWriter`(EMBEDDING), `MaterialWriter`(QUERY_EMBEDDING, GENERATION).
- `SonnetGenerationClient.generate(systemPrompt, cacheableContext, userMessage)`로 시그니처 분리, 콘텐츠 블록 순서 `[cacheableContext(cache_control:ephemeral), userMessage(캐시 없음)]` 고정 — 캐시 브레이크포인트는 레포 요약 블록 1곳뿐.

설계 §6 체크리스트는 4a/4b/4c 전 항목 완료. 스키마 마이그레이션 없음(`learning_material`/`llm_call_log`는 W1 V2에 이미 존재, 이번 주는 첫 쓰기 시작).

### 8.2 설계 대비 실제 (편차/보강 + 이유)

- **`RestClientCustomizer` → 벤더별 큐얼리파이드 빈, `RestClientBuilderConfigurer` 경유.** §0 설계는 "각 `@Bean`이 `RestClient.Builder builder` 파라미터를 주입받아 타임아웃만 적용"이라고 서술했는데, 구현 시점에 Spring Boot 자동설정이 만드는 원시 `RestClient.Builder`(prototype) 빈을 그대로 파라미터로 받으면 `@ConditionalOnMissingBean`류 빈 타입 충돌이 나는 지점을 만났다(같은 타입 `RestClient.Builder`를 3개 만들면서 그 중 하나가 오토컨피그의 "빠진 경우에만" 빈과 이름/타입이 겹침). `RestClientBuilderConfigurer`(Boot가 제공하는, 표준 메시지 컨버터 등을 적용해주는 컨피규러)를 통해 새 `RestClient.builder()`를 만들고 그 결과에만 타임아웃을 얹는 방식으로 우회 — 앱 공통 설정(메시지 컨버터)은 유지하면서 빈 타입 충돌은 피함. 리뷰 §1.1이 이 메커니즘을 코드로 확인.
- **생성 흐름은 설계 그대로 동기 유지.** §2.c 결정대로 인덱싱만 `@Async`, `GenerationService`/`MaterialController`는 동기 — PROJECT_SPEC §1이 생성을 "가볍고 반복적인 흐름"으로 명시하고, Sonnet 호출 1회뿐이라 폴링 인프라를 이중화할 이유가 약함(오버엔지니어링 방지). Sonnet 읽기 타임아웃만 90s로 분리해 HTTP 요청 안에서 끝나게 함.
- **reserve-commit-before-dispatch 순서.** `IndexingTriggerService.startIndexing`이 `IndexingReservationWriter.reserve(...)`(짧은 `@Transactional`, 커밋 완료까지 프록시가 블록)를 완료한 *다음에* `AsyncIndexingRunner.runAsync(...)`를 디스패치 — 커밋 전 비동기 스레드가 미완료 행을 읽는 경쟁을 구조적으로 차단.
- **동시-신규-identifier 경쟁(TOCTOU)의 번역 지점.** 설계 R4가 accept한 잔여 경쟁(락 미도입, 의도적 — 완전한 분산 락은 오버엔지니어링 판단)이 구현 중 실제로 500(`DataIntegrityViolationException`, `repository.identifier` UNIQUE 위반)으로 드러났다. QA가 이 갭을 지적했고, `reserve()` 자신의 `@Transactional` 메서드 안이 아니라 `IndexingTriggerService`(트랜잭션 아닌, reserve를 호출하는 바깥 빈)에서 `catch (DataIntegrityViolationException) → throw DuplicateIndexingException`으로 번역해 409로 통일했다. **왜 reserve() 내부가 아닌 바깥 호출부인가**: `@Transactional` 프록시가 던지는 예외를 그 메서드 자신의 `catch` 블록으로 잡으면 트랜잭션이 이미 rollback-only로 마킹된 상태에서 잡는 셈이라 커밋 실패 예외로 다시 새거나 불필요하게 트랜잭션 경계를 흐린다 — 예외가 프록시 경계를 완전히 빠져나온 뒤(트랜잭션 종료 후) 호출자 쪽에서 잡는 것이 트랜잭션 의미론상 깨끗하다(두 클래스 Javadoc에 명시). 경쟁 자체(TOCTOU)는 여전히 존재(락을 추가하지 않았으므로) — 바뀐 건 결과 상태 코드(500→409)뿐. `IndexingTriggerServiceIntegrationTest`의 2-스레드 `CyclicBarrier` 레이스 테스트로 확정 검증.
- **`cache_control`은 레포 요약 블록 1곳만.** 설계 §2.e 그대로 — 모듈 요약/청크/섹션은 요청마다 달라 캐시 대상이 아님. 캐시 사용량 필드(`cache_creation_input_tokens`/`cache_read_input_tokens`)는 파싱하되(`@JsonIgnoreProperties(ignoreUnknown = true)`) 비용 계산에 반영하지 않음 — 캐시 단가가 일반 입력 단가와 다른 계층 구조라 `LlmCostCalculator`의 단순 input/output 모델로는 정확히 반영 불가(§2.f 설계가 예상한 한계 그대로, backlog에 스키마 확장 옵션 기록).
- **`estimated_cost`는 forward-only, 미지원 모델은 `null`.** 소급 없음(§2.f 결정 7번 그대로), 가격 없는 모델(테스트용 `-test` 모델 등)에 임의 숫자를 만들어내지 않음 — `LlmCostCalculatorTest` 6케이스로 실측.
- **LOCAL vs GIT 입력 검증 비대칭 — 의도적 편차, W5로 이연.** §0.5/§2.d 설계는 스킴 화이트리스트를 "컨트롤러 입력 검증 지점"에 두기로 했고 실제로 GIT 경로(`RequestValidation.requireAllowedGitUrl`)에만 구현했다. LOCAL 경로(`Path.of(location)`)는 검증 없이 그대로 `LocalPathSource`로 넘어간다 — 설계 문서 어디에도 LOCAL 쪽 검증이 논의되지 않았던 갭이며, 리뷰 §1.13에서 신규로 지적됨(보통 #1). v0 "단일 신뢰 사용자, 인증 없음" 전제로는 무해하지만 W5가 인증 없이 배포할 계획이라 배포 전 재검토가 필요 — 지금 스코프에서 고치지 않고 backlog로 명시 이연(§8.5).

### 8.3 검증

`./gradlew test` — **156/156 green**(W4 진입 시점 85 → 4a 완료 107 → 4b 완료 134 → 4c 완료 143 → qa-tester 감사 +12 → 155 → 동시-신규-identifier 500→409 수정 +1 → 156). 모든 LLM/임베딩/생성 호출은 mock(`MockRestServiceServer` 또는 `@MockBean`) — 실제 Sonnet/Voyage/Haiku 호출 0회, 소비 토큰 0. Testcontainers pgvector로 DB 계층 검증. 실제 2-스레드 경쟁(`CyclicBarrier`)과 실제 스레드풀 포화 테스트 포함(흉내가 아닌 결정적 재현).

핵심 테스트가 단언하는 것:
- `GenerationServiceTest.generateAssemblesPromptFromRepoSummaryRelevantModuleSummariesAndTopKChunksOnlyNotTheWholeRepo` — top-k=2 고정 후 검색 안 된 모듈 요약/청크가 프롬프트에 전혀 없음(`doesNotContain`) — "레포 전체 미투입" 아키텍처 불변식이 실행 결과로 검증됨.
- `LearningMaterialRepositoryTest` — `source_chunk_ids`(`bigint[]`) 왕복(값/빈 배열) + `findByIdAndRepositoryId` 레포 스코핑(IDOR 방지).
- `LlmCostCalculatorTest` — 6케이스(정상 계산, output null, 미지원 모델→null, model null 등), 6개 목적(FILE_SUMMARY/MODULE_SUMMARY/REPO_SUMMARY/EMBEDDING/QUERY_EMBEDDING/GENERATION) 전부 각 IndexWriter/MaterialWriter에서 연결 확인.
- `SonnetGenerationClientTest.sendsExpectedRequestAndParsesContentPlusTokenUsage` — 콘텐츠 블록 순서 `[cacheableContext(cache_control 포함), userMessage(없음)]`을 `jsonPath`로 직접 단언.
- `LlmRestClientConfigTest` — 3개 벤더 빈이 각자의 타임아웃만 반영하고(`anthropicAndVoyageBuildersRemainIndependentWhenConfiguredDifferently`가 호출 순서 무관성까지 실증) 서로 오염되지 않음 — §0 회귀 버그가 구조적으로 재발 불가능함을 코드로 검증.
- `IndexingTriggerServiceIntegrationTest.secondTriggerWhileFirstIsStillIndexingIsRejectedWithDuplicateIndexingException`/신규 `CyclicBarrier` 레이스 테스트 — 중복 트리거(기존 INDEXING)와 동시-신규-identifier(UNIQUE 위반) 두 경쟁 모두 409로 수렴.
- `GitCloneSourceTest.cloneTimesOutAndKillsTheProcessWhenTheRemoteNeverResponds` — 실제 TCP 서버(연결만 받고 무응답)로 진짜 hang을 재현해 타임아웃 발동을 실측.

### 8.4 리뷰 결과

**PASS**(심각 0건). 보통 2건 + 미약 3건은 `docs/backlog.md`로 이관(즉시 조치 불필요, 커밋 차단 사유 아님) — 상세는 `docs/reviews/week4-generation-async.md` §3.

### 8.5 알려진 후속 (비차단, 지금 고치지 않음)

- **[W5 배포 전 필수] `sourceType=LOCAL` 경로 무검증** — GIT만 스킴 화이트리스트 적용, LOCAL은 임의 서버 로컬 경로를 그대로 인덱싱 대상으로 받아들임. 인증 없이 배포되는 W5 시점부터 위협이 실질화됨. W5 설계 단계에서 화이트리스트/공개모드 비활성화/인증 선행 중 결정 필요.
- **[정리] 스레드풀 포화(core+max+queue 전부 참) 시 `TaskRejectedException`으로 디스패치가 실패해도 이미 커밋된 `status=INDEXING`이 되돌려지지 않아 재시도 전까지 고착처럼 보임** — 단일 사용자 v0 규모(동시 13개 트리거 필요)에서 발생 가능성 낮음, 재시도 프레임워크 도입(W6) 시점에 되돌리기 로직 검토.
- **[실비용 신뢰 전] `llm.pricing.models.*` 가격표 최신화 확인** — 구현 시점 스냅샷 리터럴, 실비용 판단 전 Anthropic/Voyage 공개 가격표로 재확인 필요.
- **[정리] 캐시 토큰 계정 미반영** — `cache_creation_input_tokens`/`cache_read_input_tokens`를 비용 계산에 반영하지 않아 캐시 히트 요청의 `estimated_cost`가 근사치(과다 추정 가능). 필요해지면 `llm_call_log` 스키마 확장 후 재검토.
- **[미약]** `LearningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc`가 목록 조회 시 대용량 `content` 컬럼까지 전부 SELECT(HTTP 페이로드는 절약되나 DB 왕복은 비절약) — v0 규모 무해, 자료 개수 증가 시 프로젝션 전환 검토. `AnthropicProperties.sonnetModel` 기본값(`claude-sonnet-5`)은 실호출 전 모델 id 재확인 필요(각주로 이미 문서화).

### 8.6 환경/실행 각주

이번 주로 프로젝트 최초의 사용자-대면 REST API가 생겼다(`POST/GET /repositories`, `POST/GET /repositories/{id}/materials`, `GET .../materials/{materialId}`) — 실제 end-to-end 실행에는 `ANTHROPIC_API_KEY`/`VOYAGE_API_KEY` 환경변수가 필요하며(`application-local.yml.example` 참고), 배포(Docker/VPS/도메인/HTTPS)는 Week 5 스코프.
