# Week 6 리뷰 — 429/5xx 재시도 + 백오프 (`LlmRetryInterceptor`)

> 리뷰어: Agent B (agent-b-reviewer)
> 리뷰 대상: `LlmRetryInterceptor.java`(신규), `LlmRetryProperties.java`(신규), `LlmRetryInterceptorTest.java`(신규),
> `LlmRestClientConfig.java`(변경), `application.yml`(변경), `LlmRestClientConfigTest.java`(변경)
> 설계 문서: `docs/design/week6-retry-backoff.md`
> 검증: `./gradlew clean test` — **BUILD SUCCESSFUL**, 신규 `LlmRetryInterceptorTest` 10/10, `LlmRestClientConfigTest` 5/5, 전체 스위트 통과.

---

## 1. 코드별 동작 예측 및 검토

### 1.1 `LlmRetryInterceptor.intercept(...)`

```java
int attempt = 1;
while (true) {
    response = execution.execute(request, body);
    status = response.getStatusCode();
    if (attempt >= maxAttempts || !isRetryable(status)) return response;
    delay = computeDelayMillis(attempt, response.getHeaders());
    log.warn(...);            // 상태코드/시도횟수/지연값만
    response.close();
    sleeper.accept(delay);
    attempt++;
}
```

- 성공(2xx/3xx) 또는 429·5xx가 아닌 4xx(400/401/403/404 등)는 첫 시도에서 즉시 리턴 — `retryable()`이 `status==429 || status.is5xxServerError()`로 좁게 정의되어 있어 R4 요구사항(인증 오류 등은 절대 재시도 안 함)을 그대로 만족. 테스트 `doesNotRetryPlain400`/`doesNotRetry401...`로 회귀 방지됨. **확인됨, 이상 없음.**
- `execution.execute(request, body)`를 매 시도 동일한 `request`/`body`(byte[])로 재호출 — 이미 직렬화된 배열이라 스트림 소모 문제 없음. `retriedRequestCarriesTheExactSameBodyAsTheFirstAttempt` 테스트로 실제 바디 동일성까지 `jsonPath`로 검증. **확인됨.**
- `response.close()`를 sleep 이전에 호출 — 재시도 대기 동안 커넥션을 붙잡지 않음. **양호.**
- 로그 라인(`log.warn("LLM call returned status {}; retrying (attempt {}/{}) after {}ms", ...)`)은 상태코드·시도번호·지연값만 남기고 요청/응답 바디·헤더(특히 `x-api-key`)를 전혀 로깅하지 않음. 코드 전체를 grep해도 `api-key`/`secret`/`token`/`authorization` 문자열이 이 3개 파일 어디에도 없음. **보안: 유출 경로 없음, 이상 없음.**

### 1.2 `computeDelayMillis` / `parseRetryAfterMillis`

- `Retry-After` 헤더 있고 정수 초로 파싱 성공 → `min(seconds*1000, maxDelayMillis)`, 지터 없이 그대로 사용. 초과값(999999)도 캡 적용됨 — 테스트 `capsAnOversizedRetryAfterHeaderAtMaxDelayMillis`로 검증.
- 헤더 없음/파싱 실패(`not-a-number`, 즉 HTTP-date 포맷도 이 경로로 폴백)/음수 → `null` 리턴 후 지수 백오프+full jitter로 전환. `fallsBackToExponentialBackoffWhenRetryAfterIsNotAPlainInteger` 테스트로 확인.
- 초 → 밀리초 변환 시 `Math.multiplyExact` 사용, 오버플로 시 `ArithmeticException`을 잡아 `Long.MAX_VALUE`로 대체 후 바깥에서 `Math.min(..., maxDelayMillis)`로 다시 캡 — `retryAfterSeconds`가 `Long.MAX_VALUE/1000`을 넘는 비현실적 값이어도 크래시 없이 안전하게 캡으로 수렴. **경계 처리 꼼꼼함, 이상 없음.**
- 지수 백오프 쪽: `rawCap`을 `double`로 계산(`baseDelayMillis * multiplier^(attempt-1)`) 후 `Math.min(maxDelayMillis, Math.max(0, rawCap))`로 캡, `cap==0`이면 랜덤 호출 없이 바로 0 리턴(`ThreadLocalRandom.nextLong(0)`이 `IllegalArgumentException`을 던지는 것을 사전 방어) — **경계 처리 확인됨, 이상 없음.**
- 실제 계산 경로는 `maxAttempts=4` 기본값 기준 `attempt-1` 최대 3이라 `double` 오버플로(→`Infinity`) 가능성은 사실상 없음. 다만 `multiplier`/`baseDelayMillis`를 `application.yml`에서 극단적으로 크게 잘못 설정하는 실수 시나리오까지 이미 `Math.min`으로 방어되어 있음 — **미약**: 그런 설정 실수 자체를 막는 검증(예: `@ConfigurationProperties` 바인딩 시 범위 체크)은 없으나, 최종 결과가 항상 `maxDelayMillis`로 캡되므로 실질적 위험은 없음.

### 1.3 인터럽트 처리 (`sleepOrPropagateInterrupt`)

```java
try { Thread.sleep(millis); }
catch (InterruptedException e) {
    Thread.currentThread().interrupt();
    throw new IllegalStateException("Interrupted while waiting to retry an LLM call", e);
}
```
- 인터럽트 플래그를 복원하고 즉시 예외로 전파 — 삼키지 않음. `interruptedSleepIsNotSwallowed...` 테스트가 실제 프로덕션 생성자(진짜 `Thread.sleep`)로 워커 스레드를 인터럽트시켜 `IllegalStateException` + `cause=InterruptedException` + 인터럽트 플래그 복원까지 실측 검증. **동시성 요구사항 충족, 이상 없음.**
- `@Async` 인덱싱 풀(core 2~3, prod 1~2) 스레드가 백오프 대기(`maxDelayMillis`=20s 캡 × 최대 3회 = 이론상 최대 60s)를 점유하는 리스크는 설계 문서 R1에서 이미 인지·수용(인덱싱은 원래 느려도 되는 백그라운드 작업, `maxAttempts`로 유한 종료 보장). **보통**: 실측 없이 첫 추정치(문서에도 명시)이므로, 실사용 중 인덱싱 풀이 재시도로 인해 체감 지연이 커지면 재조정 필요 — 지금은 수용 가능한 리스크.
- Sonnet 생성 경로(Tomcat 동기 스레드)는 위와 동일한 대기가 사용자 응답 지연으로 직결됨. 설계 문서가 이미 이 트레이드오프를 명시적으로 검토했고(§3 R1) v0 단일 사용자 시나리오에서는 "즉시 실패보다 낫다"는 판단 — **동의.** 다만 최악의 경우(`Retry-After` 큰 값 반복) 사용자가 최대 수십 초를 기다릴 수 있다는 점은 UX 관점에서 **미약**하게 남겨둠(백로그 후보로 아래 제안).

### 1.4 비용/이중 로깅 (`llm_call_log`)

- `FileIndexWriter`/`EmbeddingIndexWriter`/`MaterialWriter` 3개 writer 클래스를 직접 읽어 확인: 전부 `llmCallLogRepository.save(new LlmCallLog(...))`가 클라이언트 호출(네트워크 I/O)이 **성공적으로 리턴한 뒤**, 별도 `@Transactional` writer 메서드 안에서만 일어남. 재시도는 인터셉터 내부에서 클라이언트가 `.retrieve().body(...)`를 리턴받기 전에 전부 끝나므로, 재시도 성공 시에도 `llm_call_log`는 정확히 1건만 기록됨. 재시도를 모두 소진해 실패하면 writer가 아예 호출되지 않아 0건 기록. **구조적으로 이중 기록/비용 부풀림 불가능 — 확인됨, 이상 없음.**
- 429/5xx 응답 자체가 벤더 과금 대상인지는 미검증(설계 문서 R3에서도 가정으로 명시) — Anthropic/Voyage 모두 에러 응답에 과금하지 않는 게 업계 관례이나 100% 확인된 사실은 아님. **미약**: 실제 청구서로 재확인 필요(비차단, 아래 백로그 후보).

### 1.5 `LlmRestClientConfig` 변경

- 3개 `@Bean` 메서드(`anthropicRestClientBuilder`/`voyageRestClientBuilder`/`sonnetRestClientBuilder`) 모두 `LlmRetryInterceptor`를 파라미터로 받아 `.requestInterceptor(interceptor)` 한 줄만 추가 — 타임아웃 설정 로직은 무변경. 3곳 모두 **같은 싱글턴 인스턴스**를 공유(생성자 주입이라 Spring이 같은 빈을 넘김) — 중복 등록/누락 여부를 `allThreeBuildersAttachExactlyOneRetryInterceptorInstance` 테스트가 리플렉션으로 직접 확인. **확인됨, 이상 없음.**
- 기존 4개 클라이언트(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`SonnetGenerationClient`/`VoyageEmbeddingRestClient`)는 `git status`/`git diff` 기준 **실제로 무변경** 확인됨 — 이 클래스들은 `LlmRestClientConfig`를 거치지 않고 직접 `RestClient.builder()`로 테스트되므로 재시도 로직이 자동으로 적용되면서도 기존 테스트 4개 파일이 전혀 깨지지 않음(설계 §2.a에서 예견한 대로). **확인됨.**

### 1.6 `LlmRetryProperties`

- `AnthropicProperties`와 동일한 얕은 POJO 패턴, `@ConfigurationProperties(prefix="llm.retry")`. 필드 4개(`maxAttempts=4`, `baseDelayMillis=500`, `multiplier=2.0`, `maxDelayMillis=20000`) 전부 getter/setter만 — 로직 없음, 검증 로직도 없음(값 음수/0 방어는 인터셉터 쪽에서 이미 처리하므로 여기 없어도 안전). **이상 없음.**

### 1.7 `application.yml`

- `llm.retry.*` 섹션이 기존 `llm.pricing.*`와 같은 네임스페이스에 추가됨, 주석에 "실측 없는 첫 추정치, 실사용 후 재검토" 각주 포함 — 기존 컨벤션(`AnthropicProperties`/`codelearn.indexing.async.*`)과 일치. 하드코딩된 키/토큰 없음(재확인: grep 결과 없음). **이상 없음.**

### 1.8 생성자 2개 → `@Autowired` 명시 (질문 대상 수정사항)

- `LlmRetryInterceptor`가 프로덕션 생성자(`LlmRetryProperties`만 받음)와 테스트용 package-private 생성자(`LlmRetryProperties, LongConsumer`)를 둘 다 갖게 되면서, Spring이 어느 생성자를 쓸지 모호해지는 문제를 `@Autowired`로 명시 해결. **적절한 수정으로 판단** — Spring Boot의 표준 관례(생성자가 2개 이상이면 `@Autowired` 필수, 없으면 `NoSuchBeanDefinitionException`/기본 생성자 요구 오류 발생)와 정확히 일치하고, 테스트 시드(`LongConsumer`)를 프로덕션 빈 그래프에 노출하지 않으면서도 테스트 가능성을 유지하는 가장 단순한 방법. 대안으로 "테스트 전용 서브클래스"나 "리플렉션으로 필드 주입" 방식도 있으나 둘 다 더 복잡하고 프로덕션 코드에 이점이 없음 — **현재 방식이 최선, 변경 불필요.**

---

## 2. 하드룰 준수 확인

| 규칙 | 확인 결과 |
|---|---|
| `./gradlew test` 통과 | `./gradlew clean test` **BUILD SUCCESSFUL** (신규 테스트 10+5개 포함 전체 통과) |
| 신규 LLM 호출 추가 전 승인 | 신규 LLM 호출 없음 — 기존 호출의 재시도만 추가 |
| 원본 소스코드 DB 미보존 | 이번 슬라이스는 DB 스키마/저장 로직 무변경 — 해당 없음 |
| 신규 의존성/파일 삭제 전 승인 | `build.gradle` 무변경 확인(신규 의존성 없음), 파일 삭제 없음(신규 파일만 추가) |
| API 키/토큰 하드코딩 금지 | 신규/변경 파일 전체 grep 결과 없음 |

## 3. 오버엔지니어링 검토

- 요청 범위(429∪5xx 재시도+백오프)를 벗어나는 코드 없음. 타임아웃/네트워크 예외 재시도, 클라이언트 측 rate limiter, 서킷브레이커, 벤더별 재시도 정책 분리는 설계 문서에서 의도적으로 제외하고 백로그로 미룸 — 실제 구현도 그 경계를 지킴. **오버엔지니어링 없음.**
- 유일하게 "확장 여지"를 남긴 부분(3개 빌더가 하나의 `LlmRetryProperties` 인스턴스 공유, 벤더별 분리는 나중에)도 설계 문서가 "지금 미리 분기하지 않는다"고 명시한 대로 실제 구현이 그 판단을 따름 — 적절.

## 4. 발견 이슈 요약 (등급별)

**심각(critical): 0건**

**보통(moderate): 1건**
1. **재시도 대기가 인덱싱 async 풀(prod 기준 core=1/max=2)을 점유하는 리스크가 실측 없이 수용됨.** 최악의 경우 호출 1건이 최대 ~60초까지 스레드를 묶을 수 있고, prod 풀이 워낙 작아(1~2개) 재시도가 몰리면 그 시간 동안 다른 파일 인덱싱이 사실상 멈출 수 있음. 설계 문서가 이미 이 트레이드오프를 인지하고 "무한 누수는 아니다(`maxAttempts`로 유한 종료)"로 완화했으므로 이번 슬라이스에서 막을 필요는 없다고 판단하지만, Week 5 실사용(본인 레포 인덱싱) 중 관찰이 필요.

**미약(minor): 3건**
1. Sonnet 생성 경로(동기, 사용자 대기)에서 재시도 누적 대기가 최악의 경우 수십 초까지 갈 수 있어 체감 UX에 영향 — v0 단일 사용자 시나리오에서는 수용 가능하나 후속 관찰 대상.
2. 429/5xx 응답이 벤더 과금 대상인지 100% 확인되지 않음(가정에 근거) — 실제 청구서 대조 필요.
3. `LlmRetryProperties`에 값 검증(음수/0 방어)이 없음 — 다만 인터셉터 쪽에서 이미 안전하게 캡·방어하고 있어 실질 위험은 없음.

**프로세스(리뷰 범위 밖이지만 커밋 전 확인 필요):**
- 이번 세션의 작업트리에는 이번 기능과 무관한 미커밋 변경(`CLAUDE.md`의 Hetzner 가격 각주, `docs/backlog.md`의 GitHub App/가격 검증 항목, 신규 `docs/costs.md`)이 섞여 있음. 커밋 시 이 파일들을 week6-retry-backoff 커밋에 함께 넣지 않도록 스테이징을 분리해야 함(사용자 확인 필요 — 별도 커밋 대상인지).
- `git branch`가 `main` 하나뿐이고 이번 기능용 기능 브랜치가 아직 없음 — `WORKFLOW.md §1/§2`의 "기능마다 기능 브랜치" 원칙상 커밋 전에 `feat/week6-retry-backoff` 같은 브랜치를 먼저 만들어야 함.

## 5. `docs/backlog.md` 후보 제안 (비차단, 직접 추가하지 않음)

- **[W6 후속] 인덱싱 async 풀 재시도 점유 실측** — prod 풀(core=1/max=2)에서 재시도 누적 대기가 실제로 인덱싱 처리량을 얼마나 늦추는지 실사용 후 관찰, 필요시 풀 크기 또는 `maxDelayMillis`/`maxAttempts` 조정.
- **[W6 후속] Sonnet 생성 경로 재시도 UX 관찰** — 동기 요청에서 재시도 누적 대기가 실제로 체감되는지, 필요시 "재시도 중" 상태를 사용자에게 노출하거나 폴링 방식으로 전환 검토.
- **[W6 후속] 429/5xx 에러 응답 과금 여부 실제 청구서로 확인** — 현재 "에러는 과금 안 됨" 가정(design R3)을 실제 Anthropic/Voyage 청구 내역과 대조.
- 설계 문서가 이미 남긴 후속 후보 재확인(§2.c/§2.d/R7): 클라이언트 측 rate limiting(Voyage 낮은 RPM 대응), 타임아웃/네트워크 예외 재시도, 벤더별 재시도 정책 분리 — 전부 backlog 후보로 유효.

---

## 6. 결론

코드 리뷰 관점에서 **차단 이슈(심각) 없음.** 보안(유출 경로), 비용(이중 로깅), 재시도 정확성(429∪5xx만, 4xx 제외), 동시성(인터럽트 처리) 모두 설계 문서의 주장이 실제 코드·테스트로 뒷받침됨을 확인했다. `./gradlew test`도 전체 그린. 발견된 보통/미약 이슈는 전부 "지금 막을 필요는 없으나 실사용 후 관찰" 성격이라 이번 슬라이스를 막을 이유가 아니다.

**다음 단계**: 리뷰 통과 — Agent A에게 구현 "왜" 로그 작성을 요청한다. 커밋 전에는 (1) 무관한 미커밋 변경(`CLAUDE.md`/`docs/backlog.md`/`docs/costs.md`) 처리 방침을 사용자에게 확인하고, (2) 기능 브랜치를 먼저 만드는 절차가 필요하다.
