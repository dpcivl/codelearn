# Week 6 설계 — 외부 LLM/임베딩 API 429·5xx 재시도 + 백오프 (Phase 0 / Week 6, 첫 세로 슬라이스)

> 상태: **설계 승인됨 — 구현 완료** (2026-07-21)
> 담당: Agent A (agent-a-coder)
> 2026-07-21 갱신: 구현 착수 전 Anthropic/Voyage 공식 문서를 재확인함 — §0.3/R5의 "미검증" 가정을
> **검증 완료**로 갱신(아래 각주 참조). 설계 자체(헤더 없거나 파싱 실패 시 지수 백오프로 조용히
> 폴백)는 변경 없음 — 검증 결과가 그 설계를 뒤집지 않고 오히려 확인해 주었다.
> 관련 스펙: PROJECT_SPEC §4 Week 6("에러 처리, 실패 재시도"), CLAUDE.md §2(LLM 호출 신규 금지·신규 의존성 승인), CLAUDE.md §4(아키텍처 불변식)
> 선행 문서: `docs/debugging/2026-07-21-first-real-validation.md`(이슈 4, Voyage 429 실측), `docs/backlog.md`의 "Week 5 첫 실제 검증에서 나온 후속" §`[W6]` 항목

이 문서는 **설계만** 담는다. 이번 슬라이스 범위는 딱 하나: 외부 LLM/임베딩 API 호출에서 **429(rate limit)와 5xx(일시적 서버 오류)** 를 만났을 때 재시도 + 백오프를 붙인다. 그 외(타임아웃/네트워크 예외 재시도, 클라이언트 측 사전 rate limiting, 서킷브레이커 등)는 명시적으로 범위 밖이다.

---

## 0. 조사 결과 — 대상 클라이언트와 현재 상태

### 0.1 대상 클라이언트 4곳 (전부 `llm/` 아래, 전부 `RestClient.post().retrieve().body(...)` 패턴)

| 클래스 | 벤더 | 엔드포인트 | 호출 위치 | 실행 스레드 |
|---|---|---|---|---|
| `HaikuSummaryClient` | Anthropic | `/v1/messages` (Haiku) | `IndexingService`(파일별) | 인덱싱 async 풀(2~3개) |
| `HaikuHierarchicalSummaryClient` | Anthropic | `/v1/messages` (Haiku) | `IndexingService`(모듈/레포) | 인덱싱 async 풀 |
| `SonnetGenerationClient` | Anthropic | `/v1/messages` (Sonnet) | `GenerationService` | **Tomcat 요청 스레드(동기)** — `@Async` 아님 |
| `VoyageEmbeddingRestClient` | Voyage | `/v1/embeddings` | `IndexingService`(청크 배치) | 인덱싱 async 풀 |

네 클래스 모두 재시도 로직이 전혀 없다 — `.retrieve()`가 던지는 예외(4xx→`HttpClientErrorException`, 5xx→`HttpServerErrorException`, 둘 다 `RestClientResponseException`)가 그대로 호출자에게 올라간다. `IndexingService`는 파일/모듈/청크 단위로 `catch (Exception ...)`해서 그 항목만 건너뛰고 계속 진행하고(design R5, "호출 실패 → 그 파일 스킵"), `GenerationService`는 별도 처리 없이 그대로 던져 결국 500으로 응답한다.

### 0.2 세 개의 벤더-스코프 `RestClient.Builder` (`LlmRestClientConfig`)

Week 4b가 이미 `AnthropicRestClientCustomizer`/`VoyageRestClientCustomizer`(전역 적용, "마지막에 적용된 것이 이김" 버그)를 지우고 벤더별로 독립된 빌더 빈 3개(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`)로 교체해 뒀다. 이 3개 빌더가 위 4개 클라이언트 전부의 **유일한** 소비 경로다(다른 소비자 없음, `docs/backlog.md` Week 3 후속 항목에서 "2번째 비-Anthropic 소비자 생기면 스코프 축소" 우려가 이미 이 구조로 해소돼 있음을 재확인). 이 사실이 §1의 설계 선택을 결정한다.

### 0.3 벤더가 실제로 내려주는 것 — **검증 완료(2026-07-21, 공식문서)**

설계 초안 작성 시점에는 이 세션에 외부 문서를 실시간으로 조회할 도구가 없어 Anthropic/Voyage의 429·5xx·`Retry-After` 헤더 관례를 공식 문서로 직접 재확인하지 못했다. 구현 착수 전 공식 문서를 실시간으로 재확인해 다음을 확정했다(CLAUDE.md의 "외부 가격/한도 정보는 기억으로 단정하지 말 것"과 같은 정신 — 확인 전엔 가정으로만 다루고, 확인 후엔 그 결과를 명시):

- **Anthropic**: `429 = rate_limit_error`이고 응답에 **`retry-after` 헤더(대기 초)** 가 포함된다. `500 = api_error`(공식 문서가 "지수 백오프로 재시도"를 명시적으로 권장), `504 = timeout_error`, `529 = overloaded_error`(일시 과부하) — 5xx는 전부 재시도 대상. `400/401/402(billing)/403/404/409/413`은 비재시도 대상으로 확인됨. 공식 SDK 기본 동작도 "연결오류·rate limit·5xx를 지수 백오프로 재시도, 기본 2회, `retry-after` 헤더 존중"과 일치한다.
- **Voyage**: rate limit 도달 시 `429`를 반환하지만, **`retry-after` 헤더는 문서화되어 있지 않다** — 즉 Voyage 429는 항상 아래 지수 백오프+지터 경로를 탄다(폴백이 아니라 Voyage에게는 사실상 유일한 경로).
- 결론: 재시도 대상 = `429` ∪ `5xx`(529 포함, `HttpStatusCode.is5xxServerError()`가 값 범위 500~599로 이미 커버하므로 529를 특별 취급할 필요 없음 — 초안의 이 판단은 유지). `Retry-After` 헤더가 있으면(주로 Anthropic) 그 값을 캡 내에서 존중, 없으면(Voyage는 항상, Anthropic도 헤더 누락/파싱 실패 시) 지수 백오프+full jitter로 폴백.
- **설계 원칙(변경 없음)**: `Retry-After` 헤더는 "있으면 존중, 없거나 파싱 실패하면 조용히 지수 백오프로 폴백"으로 만든다 — 검증 결과 이 원칙이 두 벤더 모두에 정확히 들어맞음이 확인됐다(Anthropic엔 존중 경로가, Voyage엔 폴백 경로가 실제로 쓰인다). 헤더 포맷은 초 단위 정수만 지원(RFC 7231의 HTTP-date 형식은 지원하지 않음 — 아래 §3 R6).

---

## 1. 고른 방법 — 벤더-스코프 `RestClient.Builder`에 재시도 `ClientHttpRequestInterceptor`를 붙인다

### 1.1 핵심 아이디어

새 컴포넌트 `LlmRetryInterceptor implements ClientHttpRequestInterceptor`를 만들어 `LlmRestClientConfig`의 3개 벤더 빌더 빈(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`) 각각에 `.requestInterceptor(...)`로 붙인다. **4개 클라이언트 클래스(`HaikuSummaryClient` 등)는 단 한 줄도 바꾸지 않는다** — 이게 이 설계의 핵심 이점이다(§2에서 대안과 비교).

인터셉터 내부 로직(개념 수준):

```
intercept(request, body, execution):
  attempt = 1
  loop:
    response = execution.execute(request, body)   # 매 시도마다 완전히 새 HTTP 왕복
    if attempt >= maxAttempts or not retryable(response.statusCode):
      return response   # 최종 응답 — 성공이든 실패든 RestClient의 기본 에러 처리에 그대로 맡김
    delay = computeDelay(attempt, response.headers["Retry-After"])
    log.warn("retrying {} after status {} (attempt {}/{}, {}ms)", ...)
    response.close()
    sleep(delay)
    attempt += 1

retryable(status) := status == 429 or status.is5xxServerError()
```

- `execution.execute(request, body)`를 반복 호출하는 것은 Spring `RestClient`/`RestTemplate` 인터셉터 체인의 표준 패턴이다 — 인터셉터가 받는 `body`는 이미 완전히 직렬화된 `byte[]`(요청 JSON)라서 재사용에 소모성 문제가 없다(스트림이 아님). `request` 객체 자체도 재실행 안전.
- 재시도를 포기하고 마지막 응답을 그대로 반환하면, 그 이후 `.retrieve().body(...)`가 수행하는 기본 에러 처리(4xx→`HttpClientErrorException`, 5xx→`HttpServerErrorException`)는 **오늘과 완전히 동일한 예외 타입**을 던진다 — `IndexingService`의 `catch (Exception ...)` 스킵 로직, `GenerationService`가 결국 500으로 흘려보내는 현재 동작 모두 코드 변경 없이 그대로 유지된다. 재시도는 그 예외가 발생하는 시점을 늦출 뿐, 예외의 모양을 바꾸지 않는다.
- 이 인터셉터는 3개 벤더 빌더에 공유(같은 싱글턴 빈, 정책은 하나의 전역 `LlmRetryProperties`)된다 — Haiku/Sonnet/Voyage가 지금은 같은 재시도 정책을 쓴다는 뜻. 벤더별로 다른 정책이 필요해지면 빌더 빈마다 다른 `LlmRetryProperties` 인스턴스를 넘기면 되는 구조라(생성자 파라미터로만 열려 있음) 지금 미리 분기시켜 두는 건 오버엔지니어링으로 보고 하지 않는다.

### 1.2 새 컴포넌트

- `LlmRetryProperties` (`@ConfigurationProperties(prefix = "llm.retry")`, `AnthropicProperties`/`VoyageProperties`와 동일한 얕은 POJO 패턴): `maxAttempts`(기본 4), `baseDelayMillis`(기본 500), `multiplier`(기본 2.0), `maxDelayMillis`(기본 20000, 캡).
- `LlmRetryInterceptor` (`@Component implements ClientHttpRequestInterceptor`): 위 로직. sleep 함수는 테스트에서 실제 벽시계 대기 없이 검증할 수 있도록 `LongConsumer`로 주입 가능하게 만들되(패키지-전용 테스트 생성자), 프로덕션 생성자(Spring이 쓰는 것)는 항상 실제 `Thread.sleep`으로 고정 — `InterruptedException`은 인터럽트 플래그를 복원하고 즉시 예외로 전파(스레드풀 종료 시 억지로 계속 자게 두지 않음).

### 1.3 백오프 계산 규칙

1. `Retry-After` 헤더가 있고 정수 초로 파싱되면: `delay = min(retryAfterSeconds * 1000, maxDelayMillis)`, **지터 없이** 그대로 존중(서버가 명시적으로 알려준 시점을 임의로 더 당기지 않음).
2. 없거나 파싱 실패(예: HTTP-date 포맷, 혹은 값 자체가 없음)면: 지수 백오프 + full jitter — `cap = min(maxDelayMillis, baseDelayMillis * multiplier^(attempt-1))`, `delay = random(0, cap)`(AWS가 권장하는 "full jitter" 패턴 — 동시에 재시도하는 여러 호출이 같은 순간에 다시 몰리는 thundering herd를 완화).
3. 두 경우 모두 최종적으로 `maxDelayMillis`를 절대 넘지 않는다 — 벤더가 비정상적으로 큰 `Retry-After` 값을 보내는 경우까지 방어(§3 R2).

### 1.4 기본값 제안 및 근거

| 파라미터 | 기본값 | 근거 |
|---|---|---|
| `maxAttempts` | 4 (최초 1회 + 재시도 3회) | 너무 적으면 순간 버스트를 못 넘기고, 너무 많으면 동기 경로(Sonnet)의 사용자 대기시간이 과도해짐. 3회 재시도면 "짧은 버스트성 429"는 대개 흡수, "지속적인 rate limit 위반"은 적당히 빨리 포기. |
| `baseDelayMillis` | 500 | 즉각 재시도(재발 가능성 높음)를 피하면서도 체감 지연을 최소화하는 흔한 시작값. |
| `multiplier` | 2.0 | 표준 지수 백오프. |
| `maxDelayMillis` | 20000(20초) | 인덱싱 async 풀(코어 2~3개) 스레드 하나가 한 호출 때문에 묶이는 시간의 상한. `Retry-After`가 비정상적으로 크더라도 이 값을 넘지 않는다. |

**최악의 경우 총 지연**(지터 상한 기준, `Retry-After` 없이 순수 계산식만 작동할 때): 500ms + 1000ms + 2000ms ≈ 3.5초. `Retry-After`를 존중하는 경우는 벤더가 요구하는 값(최대 20초로 캡) × 최대 3회 = 절대 상한 60초 — 배경 인덱싱 작업에서는 무해하지만, Sonnet 생성 요청(동기, 사용자가 기다림)에서는 체감될 수 있음(§3 R1에서 다룸). 이 세 값 모두 실측 없는 첫 추정치이며, 이 프로젝트가 지금까지 타임아웃/스레드풀 크기에 대해 취해온 태도("실측 전 보수적 추정, 실사용 후 조정" — `AnthropicProperties`/`IndexingAsyncProperties` Javadoc과 동일한 톤)를 그대로 따른다.

### 1.5 `application.yml` 변경 스케치

```yaml
llm:
  retry:
    max-attempts: 4
    base-delay-millis: 500
    multiplier: 2.0
    max-delay-millis: 20000
```

`llm.pricing.*`와 같은 최상위 `llm.*` 네임스페이스 아래 추가 — 기존 컨벤션과 일치.

---

## 2. 검토한 대안과 기각 이유

### 2.a 대안 A — 각 클라이언트가 직접 재시도 루프를 감싸는 공유 헬퍼(`LlmRetrySupport.execute(Supplier<T>, String label)`)

각 클라이언트의 `restClient.post()...retrieve().body(...)` 호출부를 헬퍼로 감싸는 방식. 로그 메시지에 "Main.java 파일 요약" 같은 더 구체적인 컨텍스트를 넣을 수 있다는 장점은 있다.

**기각 이유**: 4개 클라이언트 클래스의 생성자를 전부 바꿔야 하고(`LlmRetrySupport` 주입 추가), 그 결과 **기존 단위 테스트가 깨진다** — `HaikuSummaryClientTest.throwsWhenApiRespondsWithServerError()` 등 기존 "5xx면 즉시 예외"류 테스트는 `MockRestServiceServer`에 요청 1개만 등록해 두는데, 재시도가 생기면 그 자리에서 두 번째 요청이 "예상 못 한 요청"으로 실패한다. 4개 클라이언트 × 해당 테스트를 전부 고쳐야 하는 반면, 인터셉터 방식(1.1)은 그 4개 클라이언트가 `LlmRestClientConfig`를 아예 거치지 않고 손수 만든 `RestClient.Builder`로 테스트되므로(각 클라이언트 Javadoc이 이미 "테스트가 영향받지 않도록 이 생성자는 `.requestFactory(...)`를 직접 호출하지 않는다"고 명시해 둔 것과 같은 이유) **기존 테스트 4개 파일 전부 무변경**으로 끝난다. 코드 변경 표면적도, 회귀 위험도 인터셉터 쪽이 훨씬 작다.

### 2.b 대안 B — Spring Retry(`spring-retry` + `@Retryable`) 또는 Resilience4j 도입

**신규 의존성이 필요하다 — CLAUDE.md §2 "새 의존성 추가 전 물어볼 것"에 걸림.** 이 프로젝트는 지금까지 신규 의존성을 한 번도 추가하지 않았다(전부 `spring-boot-starter-web`에 이미 포함된 `RestClient`만 사용). `@Retryable`은 AOP 기반이라 self-invocation 문제(이 코드베이스가 `FileIndexWriter`를 별도 빈으로 뺀 이유와 정확히 같은 함정)를 신경 써야 하고, Resilience4j는 재시도 외에 서킷브레이커·레이트리미터 같은 이번 슬라이스에 필요 없는 기능까지 딸려온다. 순수 JDK/Spring 기본(`Thread.sleep`, `ThreadLocalRandom`, `ClientHttpRequestInterceptor`)만으로 요구사항(지수 백오프+지터+`Retry-After`+상태코드별 판단)을 전부 구현할 수 있으므로 **신규 의존성을 요청하지 않는다.** (승인이 필요했다면 이 절에서 명시적으로 요청했을 것 — 지금은 필요 없다는 결론.)

### 2.c 대안 C — 재시도 없이 클라이언트 측 rate limiter(예: 세마포어/토큰 버킷)로 애초에 429를 안 만들게 한다

근본적으로 더 나은 방향일 수 있으나(Voyage 무료 티어의 "3 RPM" 같은 하드 리밋은 재시도로 흡수하기엔 한계가 있음, §3 R1 참고), 이번 슬라이스 범위(요청 문서 "딱 이것만") 밖이다. 또한 벤더별로 실제 RPM/TPM 한도를 정확히 알아야 튜닝 가능한데 §0.3에서 밝혔듯 지금은 그 숫자를 문서로 재확인할 수 없다. `docs/backlog.md`에 별도 항목으로 남기고(§4) 이번엔 만들지 않는다.

### 2.d 대안 D — 네트워크 레벨 예외(타임아웃, connection reset 등 `ResourceAccessException`)도 재시도 대상에 포함

요청 문서가 "429 및 5xx"로 명시적으로 스코프를 좁혔고, 커넥션 타임아웃이 이미 존재하는데(각 벤더 5~90초) 그 위에 재시도까지 얹으면 한 호출이 최악의 경우 "타임아웃 × 재시도 횟수"만큼 스레드를 묶어둘 위험이 커진다(429/5xx는 응답이 빨리 오지만 타임아웃은 정의상 느리게 실패한다 — 완전히 다른 리스크 프로파일). 이번 슬라이스에서는 **명시적으로 제외**하고 `docs/backlog.md`에 후속 후보로 남긴다.

---

## 3. 위험요소 · 비용 영향

**R1. 스레드 블로킹 — sleep이 호출 스레드를 그대로 잡아먹는다.**
인덱싱 경로(Haiku 파일/계층 요약, Voyage 임베딩)는 `IndexingAsyncConfig`의 bounded 풀(코어 2, 최대 3, 큐 10)에서 실행되고, Sonnet 생성 경로는 Tomcat 요청 스레드에서 **동기적으로** 실행된다(`GenerationService`는 `@Async`가 아님 — §0.1 표). 재시도 대기가 그 스레드를 그대로 블로킹한다.
- *인덱싱 풀*: 최악의 경우(§1.4) 호출당 최대 ~60초까지 스레드 하나를 묶을 수 있다. 풀이 2~3개뿐이라 동시에 여러 파일이 재시도 상황에 몰리면 그 배치의 나머지 파일 처리가 지연된다 — 다만 인덱싱은 원래 "느려도 되는" 백그라운드 작업(design R2/R9)이라 지연 자체는 무해하고, 무한정 묶이는 게 아니라 `maxAttempts`로 반드시 끝난다는 게 중요(스레드 누수 없음).
- *Sonnet 생성 경로*: 사용자가 HTTP 응답을 기다리는 동기 요청이라 재시도 대기가 그대로 체감 지연이 된다. 다만 "즉시 실패"보다는 "몇 초~수십 초 더 걸리더라도 성공"이 v0 단일 사용자 시나리오에는 명백히 낫다고 판단 — Tomcat 기본 스레드풀(200)은 이 정도 동시성으로는 고갈 위험이 없다.
- **완화**: `maxDelayMillis` 캡(20초)과 `maxAttempts`(4)로 절대 상한을 건다. 스레드풀 자체를 늘리거나 비동기 재시도(예: `CompletableFuture` 체이닝)로 바꾸는 건 이번 슬라이스에서는 오버엔지니어링으로 보고 하지 않는다 — v0 트래픽(단일 사용자)에서는 관찰 후 재검토.

**R2. `Retry-After` 값이 비정상적으로 크거나 조작 가능한 경우 스레드가 과도하게 묶일 수 있다.**
→ §1.3에서 항상 `maxDelayMillis`로 캡. 벤더가 신뢰할 수 없는 값을 보내더라도 최악의 경우가 유한하게 보장된다.

**R3. 429/5xx 응답에 대해 벤더가 과금하는지 확실히 검증하지 못했다(§0.3).**
업계 관례상(그리고 상식적으로) 콘텐츠를 생성/처리하지 못하고 에러로 끝난 요청은 과금 대상이 아니라고 가정한다. 이 가정이 틀리더라도 **구조적으로 이중 로깅은 불가능하다** — `llm_call_log` insert는 항상 클라이언트 호출이 **성공적으로 리턴한 뒤**(재시도 루프가 인터셉터 내부에서 전부 끝난 뒤) 호출자(`FileIndexWriter`/`EmbeddingIndexWriter`/`HierarchicalSummaryIndexWriter`/`MaterialWriter`)에서만 일어난다(§0.1 확인 완료 — 이번 조사에서 4곳 전부 "네트워크 호출 → 이후에만 DB write" 순서를 재확인함). 즉 재시도로 인해 `estimated_cost`가 실제보다 부풀려질 일은 없다 — 최악의 경우도 "성공하지 못했다면 원래도 0원, 재시도해서 성공했으면 딱 1건만 기록"이다.

**R4. 429 이외의 4xx(401/403/404 등)는 절대 재시도하지 않는다.**
API 키 오류(401) 같은 건 재시도해도 계속 실패할 뿐 아니라, "재시도가 실패를 감춘다"는 나쁜 습관이 될 수 있다 — `retryable()` 판정을 `status == 429 || status.is5xxServerError()`로 좁게 유지해 이 위험을 원천 차단한다.

**R5. 벤더 공식 문서 미검증 — 검증 완료(2026-07-21, 공식문서), 위험 해소.**
구현 착수 전 Anthropic/Voyage 공식 문서를 실시간으로 재확인했다(§0.3). 설계가 애초에 이 불확실성에 견고하도록 만들어져 있었기 때문에(헤더 파싱 실패 시 조용히 폴백, 상태코드 판정은 표준 HTTP 의미만 사용) 검증 결과가 코드 동작을 바꾸지는 않았다 — 다만 두 벤더의 실제 거동이 설계 가정과 정확히 일치함(Anthropic은 `retry-after` 헤더를 429에 실어 보내고 5xx 재시도를 공식 권장, Voyage는 헤더 없이 폴백 경로만 탐)을 확인했다는 점에서 이 항목은 더 이상 리스크가 아니라 확인된 사실이다.

**R6. `Retry-After`의 HTTP-date 포맷은 지원하지 않는다.**
초 단위 정수만 파싱한다. 벤더가 HTTP-date로 보내는 경우 그 값은 무시되고 지수 백오프로 폴백된다 — 치명적이지 않음(그냥 서버가 원한 정확한 시점을 못 맞출 뿐, 여전히 유한한 시간 뒤 재시도됨).

**R7. 인터셉터가 3개 벤더 빌더에 공유되어 지금은 벤더별로 다른 재시도 정책을 줄 수 없다.**
필요해지면(예: Voyage만 더 긴 백오프가 필요해지는 게 실측으로 확인되면) 빌더 빈마다 다른 `LlmRetryProperties` 인스턴스를 넘기도록 확장 — 지금 미리 분기하지 않는다("필요해지면 그때" 원칙, week5 설계 문서와 같은 톤).

**R8 (장점으로 기록). 기존 4개 클라이언트 테스트 파일과 클라이언트 클래스 자체는 이번 변경으로 전혀 건드리지 않는다** — 회귀 위험이 `LlmRestClientConfig`와 신규 파일 2개로 좁게 국한된다.

**비용 영향 요약**: 순수 증가분은 "이미 실패했을 요청을 최대 3번 더 시도"뿐이다. 그 시도들이 실제로 과금되지 않는다는 가정(R3) 하에 추가 비용은 사실상 0이고, 성공률이 올라가는 만큼(수동 재인덱싱 트리거 없이 자동 회복) **오히려 사람이 수동으로 재시도하며 발생시키던 낭비(예: 이슈 4에서 "증분 재인덱싱을 다시 트리거"했던 절차)를 줄인다.**

---

## 4. 신규 의존성

**필요 없음.** `RestClient`(이미 `spring-boot-starter-web`에 포함), `ClientHttpRequestInterceptor`(Spring 6 표준 인터페이스), `java.util.concurrent.ThreadLocalRandom`/`Thread.sleep`만 사용한다. §2.b에서 Spring Retry/Resilience4j를 검토했고 기각했다 — 승인 요청 대상 없음.

---

## 5. 테스트 계획 (실토큰 0, 전부 mock)

### 5.1 `LlmRetryInterceptorTest` (신규 — 이번 기능의 핵심 검증)

`MockRestServiceServer.bindTo(builder)`에 인터셉터를 수동으로 붙인, 기존 `HaikuSummaryClientTest` 등과 동일한 가벼운 스타일. 백오프 계산 검증을 위해 테스트 전용 sleeper(`LongConsumer`, 실제로 잠들지 않고 호출된 지연값만 기록)를 주입.

- 429 → 200: 요청 2번(순서대로 등록), 최종 결과가 성공으로 리턴됨, sleeper가 정확히 1번 호출됨.
- 500 → 200: 위와 동일(5xx 경로도 429와 같은 재시도 로직을 타는지).
- 429가 `maxAttempts`번 연속(예: 4번 모두 429): 4번 요청 모두 소비, 최종적으로 `.retrieve().body(...)`가 `HttpClientErrorException`(429)을 던짐, sleeper는 정확히 `maxAttempts - 1`번만 호출됨(마지막 시도 후엔 재시도 안 함을 증명).
- 400(429 아닌 4xx) → 즉시 예외, 요청 1번만, sleeper 0번 호출.
- 401 → 즉시 예외, 요청 1번만(R4의 "재시도가 인증 오류를 감추지 않는다" 회귀 방지).
- `Retry-After: 2` 헤더 포함 429 → sleeper가 2000ms로 호출됨(지터 없이 그대로 존중, §1.3 규칙 1).
- `Retry-After: 999999`(캡 초과) → sleeper가 `maxDelayMillis`(20000)로 캡됨(R2 회귀 방지).
- `Retry-After: not-a-number`(파싱 실패) → 예외 없이 지수 백오프 계산식으로 조용히 폴백(R5/R6 회귀 방지).
- 재시도 시 두 번째 요청의 바디가 첫 번째와 **완전히 동일**한지 `jsonPath` 매칭으로 확인(요청 재사용이 안전하게 이뤄지는지 증명).
- (선택) sleep 인터럽트 시 `InterruptedException`을 삼키지 않고 인터럽트 플래그를 복원 후 예외로 전파하는지 — 우선순위 낮음, 시간 남으면 추가.

### 5.2 `LlmRestClientConfigTest` 보강 (기존 파일에 케이스 추가)

- 3개 `@Bean` 메서드(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`) 각각이 만든 `RestClient.Builder`에 `LlmRetryInterceptor` 인스턴스가 **정확히 1개** 붙어 있는지 리플렉션으로 확인(이 파일이 이미 쓰고 있는 `ReflectionTestUtils.getField` 스타일 재사용) — "실수로 두 번 등록"이나 "깜빡하고 안 붙임" 회귀를 잡는다.

### 5.3 기존 4개 클라이언트 테스트 파일

**변경 없음.** `HaikuSummaryClientTest`/`HaikuHierarchicalSummaryClientTest`/`SonnetGenerationClientTest`/`VoyageEmbeddingRestClientTest`는 각자 손으로 만든 `RestClient.Builder`를 쓰고 `LlmRestClientConfig`를 거치지 않으므로 그대로 통과해야 한다(§1.1 핵심 이점 재확인) — 구현 후 `./gradlew test` 전체 통과로 이 사실 자체를 검증한다.

### 5.4 동시성/멱등성

별도 동시성 테스트는 추가하지 않는다 — 인터셉터는 상태를 갖지 않고(요청마다 로컬 변수만 사용), 재시도가 안전한 이유(요청 바디가 결정적 JSON, 실패 응답은 부작용 없음)는 §3 R3에서 논증으로 다뤘다. 여러 스레드가 동시에 같은 인터셉터 인스턴스를 통해 재시도해도 서로 상태를 공유하지 않으므로 경쟁 조건이 원천적으로 없다.

---

## 6. 구현 스케치 (설계 수준 — 코드 없음)

**신규 파일 2개**
- `src/main/java/com/codelearn/llm/LlmRetryProperties.java` — `@ConfigurationProperties(prefix = "llm.retry")`, `maxAttempts`/`baseDelayMillis`/`multiplier`/`maxDelayMillis` getter/setter만 있는 얕은 POJO(`AnthropicProperties` 패턴 그대로).
- `src/main/java/com/codelearn/llm/LlmRetryInterceptor.java` — `@Component implements ClientHttpRequestInterceptor`. §1.1의 루프 + §1.3의 백오프 계산. 프로덕션 생성자는 `LlmRetryProperties`만 받고 sleeper는 실제 `Thread.sleep`으로 고정, 패키지-전용 테스트 생성자가 sleeper를 오버라이드 가능하게 함.

**변경 파일 2개**
- `src/main/java/com/codelearn/llm/LlmRestClientConfig.java` — 3개 `@Bean` 메서드가 `LlmRetryInterceptor`를 파라미터로 받아 `withTimeouts(...)` 뒤에 `.requestInterceptor(interceptor)` 한 줄 추가. Javadoc에 "왜 3곳 모두 같은 인터셉터를 공유하는지"(§1.1) 짧게 남긴다.
- `src/main/resources/application.yml` — `llm.retry.*` 섹션 추가(§1.5), 기존 `llm.pricing.*`처럼 "실측 없는 첫 추정치, 실사용 후 재검토" 각주 포함.

**신규 테스트 1개 + 기존 테스트 보강 1개**(§5.1/§5.2). 기존 4개 클라이언트 테스트는 무변경(§5.3).

이번 슬라이스가 끝나면 다음 구현 단계에서 `docs/backlog.md`에 남길 후속 후보(§2.c/§2.d에서 이미 언급, 지금은 안 만듦): 클라이언트 측 rate limiting(Voyage 낮은 RPM 대응), 타임아웃/네트워크 예외 재시도, 벤더별 재시도 정책 분리.

---

## 구현 로그 (사후, 2026-07-21)

리뷰(`docs/reviews/week6-retry-backoff.md`)·QA 통과 후 남기는 "설계 → 실제 구현 사이에 무슨 일이 있었나" 기록. 배경·근거는 위 설계 본문과 중복하지 않는다.

**1. 최종 채택 형태.** 설계 그대로 구현됨 — `LlmRetryInterceptor`(`ClientHttpRequestInterceptor`)가 `LlmRetryProperties`(`llm.retry.*`: `max-attempts=4`, `base-delay-millis=500`, `multiplier=2.0`, `max-delay-millis=20000`)를 받아 `LlmRestClientConfig`의 3개 벤더 빌더(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`) 전부에 같은 싱글턴 인스턴스로 부착. `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`SonnetGenerationClient`/`VoyageEmbeddingRestClient` 4개 클라이언트 클래스와 그 테스트는 설계 §2.a가 예견한 대로 한 줄도 건드리지 않았다. 신규 의존성 0(`build.gradle` 무변경).

**2. 공식 문서 검증 결과가 그대로 각인됨.** 구현 착수 전 재확인한 Anthropic/Voyage 거동(§0.3)이 코드에 그대로 반영됐다: Anthropic 429는 `rate_limit_error`+`retry-after` 헤더를 실어 보내므로 그 값을 지터 없이 존중하는 경로가, Voyage 429는 헤더가 없어 지수 백오프+full jitter 경로가 각각 실제로 쓰인다. 500/504/529는 `HttpStatusCode.is5xxServerError()`(값 범위 500~599)로 특별 취급 없이 전부 재시도 대상에 포함되고, 그 외 4xx(400/401/403/404 등)는 `retryable()`이 좁게(`status==429 || is5xxServerError()`) 정의돼 있어 절대 재시도하지 않는다. 설계 가정이 실제 벤더 문서와 일치함이 확인된 것이지, 검증 결과가 설계를 바꾼 것은 아니다.

**3. 구현 중 실제로 겪은 문제.** `LlmRetryInterceptor`가 프로덕션 생성자(`LlmRetryProperties`만 받음)와 sleep 동작을 오버라이드하는 테스트 전용 package-private 생성자(`LlmRetryProperties, LongConsumer`)를 동시에 갖게 되자, `@Component`인 이 클래스에서 생성자가 2개 이상이 되어 Spring이 어느 생성자를 빈 생성에 쓸지 판단하지 못해 애플리케이션 컨텍스트 로딩이 깨졌다. 프로덕션 생성자에 `@Autowired`를 명시하는 것으로 해소 — Spring Boot 표준 관례("생성자가 여러 개면 `@Autowired`로 명시") 그대로라 신규 의존성이나 우회 트릭이 필요 없었다. 원인·해결 모두 한 문장으로 끝나는 규모라 `docs/debugging/`에 별도 문서를 만들 정도는 아니라고 판단했다(WORKFLOW §6의 "큰 삽질" 기준 미달 — 재현에 조사가 필요했거나 원인 규명에 여러 시도가 든 사안이 아니었음).

**4. 리뷰/QA에서 확정된 사실.** 리뷰가 보안(요청/응답 바디·`x-api-key` 등 인증 헤더를 로그에 남기지 않음, 3개 파일 grep으로 재확인)과 비용(재시도는 인터셉터 내부에서 클라이언트가 응답을 리턴받기 전에 전부 끝나고, `llm_call_log` insert는 항상 호출 성공 후 writer 쪽에서만 일어나므로 이중 계상이 구조적으로 불가능)을 코드로 직접 재확인했다. QA가 테스트를 10개(리뷰 시점)에서 21개로 보강했다(429+5xx 혼합 경로, 벤더 특이 529, `Retry-After` 경계값(0/음수/오버플로/HTTP-date 포맷), full-jitter가 계산된 상한을 벗어나지 않는지 다수 샘플 검증, 동시 호출 간 상태 비공유 확인). 인터럽트 테스트(`interruptedSleepIsNotSwallowed...`)는 최초 버전이 타이밍에 의존해 가끔 깨질 수 있었던 것을 `Thread.State`(`TIMED_WAITING`) 폴링으로 바꿔 결정론적으로 만들었다. 최종 `./gradlew test` 207개 전체 green.

**5. 남은 트레이드오프·후속.** 재시도 대기(`Thread.sleep`)가 호출 스레드를 그대로 점유한다 — 인덱싱 async 풀(prod core=1/max=2)에서는 호출 1건이 최악의 경우 최대 ~60초까지 스레드를 묶을 수 있지만 `maxAttempts`로 유한 종료가 보장되고 인덱싱은 원래 지연에 관대한 백그라운드 작업이라 무해하다고 판단(design R1, 실사용 관찰 대상). Sonnet 생성 경로(Tomcat 동기 스레드)는 같은 대기가 사용자 체감 지연으로 직결되나 "즉시 실패보다 낫다"는 판단을 유지. 타임아웃/네트워크 예외 재시도와 클라이언트 측 rate limiter는 이번 슬라이스 범위 밖(design §2.c/§2.d, 이미 backlog 후보). 리뷰가 제안한 비차단 후속 항목은 `docs/backlog.md`의 "Week 6에서 나온 후속" 절에 정식으로 추가했다.
