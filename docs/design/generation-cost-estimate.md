# 생성 전 예상비용(최악 상한) 표시 — 설계

WORKFLOW §3 형식. Phase: Week 4/6 생성 흐름(`PROJECT_SPEC.md` §4 Week4)에 얹는 v0 UX 보강.
main 기준 `e21526e`. **이 문서는 설계만 — 구현·커밋 금지.**

## ① 기능

학습자료 생성(`POST /repositories/{id}/materials`, Sonnet 1회 호출) 버튼을 누르기 **전에**,
"이번 생성 비용은 최대 $Y를 넘지 않는다"는 상한을 보여준다. 사용자가 이미 확정한 추정
방법은 **최악 상한(upper bound, ceiling)** — 과거 평균이나 예측이 아니라 "절대 이 값을
넘지 않는다"는 보장이 핵심.

핵심 제약 3가지(사용자 지정, 그대로 준수):
1. 이 계산을 위해 LLM/임베딩 호출을 **하나도** 추가하지 않는다 — config + 이미 저장된
   DB 데이터만 사용.
2. `CostReportResponse`(`GET /reports/cost`, `GET /repositories/{id}/cost`)에는 넣지
   않는다 — `docs/decisions.md`가 이미 "비용 리포트 = 실측만" 원칙을 못박아뒀다(나이브
   ~$1 서술을 리포트 응답에서 뺀 전례). 이 상한은 forward projection(비실측)이라 별도
   엔드포인트/DTO로 분리.
3. 진짜 상한이어야 한다 — 실제보다 작으면 안 됨. 그래서 list 단가(현재 설정된
   `llm.pricing.models.claude-sonnet-5` = $3/$15, intro가가 아니라)를 그대로 쓴다.

## ② 방법

### 상한 공식

`GenerationService.generate`가 실제로 조립하는 프롬프트 구조를 그대로 따라간다:

```
system = SYSTEM_PROMPT (고정 문자열, GenerationService)
user.block1 (cacheableContext) = "Repository summary:\n" + repository.repoSummaryText
user.block2 (userMessage) = "Repository: <id>\nRequested topic/section: <section>\n
  Requested material type: <materialType>\n\n
  Relevant module summaries:\n<label>: <summaryText> per relevant module\n\n
  Relevant code snippets:\n--- <path> (<symbol>) ---\n<chunk.content>\n\n per chunk"
```

실제 생성 시 `section`/`materialType`은 사용자가 그때그때 입력하는 값이라 지금은 알 수
없고, `relevantModuleSummaries`/`chunks`는 RAG 검색 결과라 쿼리 임베딩 없이는 "정확히
어느 topK"인지 알 수 없다(제약 ①이 쿼리 임베딩 자체를 금지). 그래서 **각 미지수를 실제
가능한 값의 상한으로 치환**한다 — 모든 항이 "실제 검색 결과의 합 ≤ 이 항"이 수학적으로
성립하도록 고른다(그래야 총합도 상한이 됨):

| 프롬프트 구성 요소 | 상한 근거 | 정확성 |
|---|---|---|
| `SYSTEM_PROMPT` | 고정 문자열, `.length()` 그대로 | **정확** (변수 아님) |
| repo summary (`repository.repoSummaryText`) | 이미 DB에 실제 저장된 값, `.length()` 그대로 | **정확** |
| `section`/`materialType` | `MaterialController`가 이미 강제하는 검증 상한(`MAX_SECTION_LENGTH=256`, `MAX_MATERIAL_TYPE_LENGTH=64`) — 이보다 긴 요청은 애초에 API가 400으로 거부하므로 실제 생성 호출은 절대 이 길이를 못 넘음 | **정확한 상한** |
| 라벨/구분선 보일러플레이트 (`"Repository: "`, `"Relevant module summaries:\n"` 등 `buildUserMessage`의 고정 문구) | 넉넉한 flat 상수(300자)로 뭉뚱그림 — 개별 리터럴을 다 더하지 않고 여유를 둠 | 보수적 상한(과대) |
| module summaries | 이 레포의 **전체** `module_summary` 중 `summaryText.length()`가 가장 큰 `min(topK, moduleCount)`개의 합 + 항목당 flat 헤더 패딩(150자) | 수학적 상한 (실제 선택된 집합은 항상 이 부분집합의 부분집합이거나 더 작음 — 아래 근거 참고) |
| code chunks | 이 레포의 임베딩된 `code_chunk` 중 `LENGTH(content)`가 가장 큰 `min(topK, embeddedChunkCount)`개의 합 + 항목당 flat 헤더 패딩(250자, path+symbol 커버) | 수학적 상한 (동일 근거) |
| 출력 | `anthropic.sonnet-max-tokens`(현재 8000) 그대로 | **정확한 상한** — Anthropic API가 강제하는 `max_tokens` 파라미터 자체이므로 이보다 더 나올 수 없음 |

**module/chunk 항이 왜 진짜 상한인가**: "임의의 K개 원소의 합 ≤ 그 모집단에서 가장 큰
K개 원소의 합"은 항상 참이다. 실제 RAG 검색이 어떤 K개를 고르든(코사인 유사도 기준),
그 K개의 콘텐츠 길이 합은 "이 레포에서 가장 긴 K개"의 합을 절대 넘지 못한다. 항목당
패딩은 모든 후보에 동일하게 더해지므로(상수 × K) 어느 K개를 고르든 상수항이라 정렬
기준(콘텐츠 길이만으로 내림차순)이 그대로 최적이다.

topK는 실제 `GenerationProperties.topK`(현재 8)를 그대로 쓰되, 해당 레포의 실제 보유
개수보다 크면 `min(topK, 실제개수)`로 낮춘다 — 실제 `findNearestByRepository`도
`LIMIT topK`라 보유량보다 더 가져올 수 없기 때문에 이렇게 해야 상한이 타이트해진다
(과도하게 부풀리지 않는다는 사용자 지침).

### 토큰 환산

문자 수 → 토큰 수는 `chars / CHARS_PER_TOKEN`을 올림(`Math.ceil`)한다.
`CHARS_PER_TOKEN = 3.0`으로 잡는다 — 흔히 쓰는 영어 산문 휴리스틱(~4 chars/token)보다
낮은 값을 의도적으로 골랐다: 코드/식별자/기호가 섞인 텍스트는 토큰 밀도가 더 높은
경향이 있고, 값을 낮출수록(1토큰당 문자 수 ↓) 토큰 수 추정치는 더 커지므로 "과대추정
방향"이라는 안전 원칙에 부합한다. Anthropic `count_tokens` API는 호출 자체이므로
제약 ①에 따라 쓰지 않는다.

### 계산 위치

새 서비스 `service/GenerationEstimateService`. `GenerationService`가 실제로 쓰는
리포지토리/설정 빈을 재사용하고, `LlmCostCalculator.estimate(model, inputTokens,
outputTokens)`를 그대로 호출해 `LlmPricingProperties`의 list 단가로 금액을 낸다(중복
가격 로직 0개 — 이미 있는 순수 함수 재사용).

의존성: `RepositoryRepository`, `CodeChunkRepository`(신규 쿼리 1개 추가),
`ModuleSummaryRepository`(기존 `findByRepositoryId` 재사용), `GenerationProperties`,
`AnthropicProperties`, `LlmCostCalculator`. **`VoyageEmbeddingClient`/`GenerationClient`는
주입하지 않는다** — 구조적으로 이 서비스가 LLM 호출을 할 수 없게 만드는 것 자체가 제약
①의 방어선.

선행조건 검사는 `GenerationService.generate`와 **동일한 예외를 재사용**한다:
- 레포 없음 → `RepositoryNotFoundException` (기존, 404)
- `status != READY` → `RepositoryNotReadyException` (기존, 409) — 상한을 계산해도 실제
  생성 자체가 불가능하므로 상한도 의미가 없다. 실제 생성 호출과 완전히 같은 선행조건이라
  다른 처리를 만들 이유가 없음.
- 임베딩된 청크 0개 → `NoIndexedContentException` (기존, 409) — 마찬가지.

`GenerationService.SYSTEM_PROMPT`를 `private` → package-private으로 한 단계 완화한다
(같은 `service` 패키지 내 참조만 허용, 외부 공개 API 아님) — 리터럴을 중복 정의해 드리프트
위험을 만드는 대신 단일 출처를 그대로 참조한다.

`CodeChunkRepository`에 신규 메서드 1개 추가:

```java
/** 콘텐츠 자체가 아니라 길이만 조회 — 상한 계산은 글자 수만 필요하므로 대용량 텍스트를
 * 애플리케이션으로 옮기지 않는다. 기존 findNearestByRepository와 동일한 "LIMIT :param"
 * JPQL 패턴. */
@Query("""
        SELECT LENGTH(c.content) FROM CodeChunk c
        WHERE c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL
        ORDER BY LENGTH(c.content) DESC
        LIMIT :limit
        """)
List<Integer> findLargestEmbeddedContentLengths(@Param("repositoryId") Long repositoryId,
                                                  @Param("limit") int limit);
```

### 엔드포인트

`GET /repositories/{id}/generation-estimate` — 기존 `RepositoryController`에 메서드
1개 추가(이미 `/progress`, `/sections` 같은 읽기 전용 레포-스코프 GET이 여럿 있는
패턴을 그대로 따름, 새 컨트롤러 클래스 불필요).

응답 DTO (`web/dto/GenerationEstimateResponse.java`, `CostReportResponse`와 완전히
분리된 별개 타입 — 제약 ②):

```java
public record GenerationEstimateResponse(
        Long repositoryId,
        String model,
        int topK,
        int maxInputTokens,
        int maxOutputTokens,
        BigDecimal maxEstimatedCostUsd) {  // 가격표에 없는 모델이면 null (LlmCostCalculator 계약 그대로)
}
```

### 프론트 UX

- `frontend/src/api/generationEstimate.ts` 신규: `getGenerationEstimate(id)`.
- `RepositoryDetailPage`에서 `costState`와 같은 레벨로 `estimateState`를 추가.
  **fetch 시점**: 레포가 이미 로드되어 있고 `status === 'READY'`일 때 페이지 로드 시
  1회(모달을 열 때마다 다시 fetch하지 않음) — 이 값은 `section` 텍스트에 의존하지
  않으므로(쿼리 임베딩을 안 하니까) 타이핑마다 다시 부를 이유가 없고, 이미 이 페이지가
  진입 시 4개(repo/materials/cost/sections)를 fetch하는 기존 패턴에 read-only DB 쿼리
  성격의 5번째 fetch를 더하는 수준 — `progressState`가 쓰는 것과 같은 조건부 fetch 패턴
  재사용(`invalidId || status !== 'READY' ? Promise.resolve(null) : ...`).
- 표시 위치 두 곳:
  1. 생성 폼의 `warningNote` 문단 아래에 상시 캡션: "예상 비용 ≤ $Y (최대 추정치, 실제는
     보통 더 낮음)". `estimateState.data`가 없으면(로딩/실패/미대상) 캡션 자체를 숨긴다
     (버튼도 `status !== 'READY'`면 비활성화되는 기존 로직과 동일 게이팅).
  2. `ConfirmDialog`의 `warning` prop 문자열에 같은 상한을 이어붙인다(컴포넌트 자체는
     범용이라 손대지 않고, 호출부 문자열만 확장) — 실제 클릭 직전에도 한 번 더 보이게.
  - 두 곳 모두 이미 이 페이지가 갖고 있는 `costState.data.avgGenerationCostPerMaterialUsd`
    (실측 평균, 이미 fetch되어 있어 추가 호출 0)를 나란히 보여준다: "참고: 지금까지 평균
    실제 생성 비용 $X" — 상한이 겁주는 숫자로만 보이지 않게, 이미 로드된 데이터로 대비를
    만든다(신규 fetch 없음, 순수 표시 조합).
  - `maxEstimatedCostUsd`가 `null`이면(가격표 미등재) 기존 `formatUsd`가 이미 `—`로
    처리하므로 그대로 재사용, 별도 분기 불필요.
  - 금액 포맷은 기존 `api/cost.ts`의 `formatUsd` 재사용(중복 구현 금지).

## ③ 대안과 기각 이유

- **`count_tokens` API로 정확한 토큰 수 계산** — 기각: 그 자체가 Anthropic 호출이라
  제약 ①(신규 LLM/임베딩 호출 0) 정면 위반. 무료/저비용이더라도 "새 호출"이라는 사실은
  같아서 CLAUDE.md "새 LLM 호출 전 물어볼 것" 규칙과도 맞물림.
- **실제로 쿼리 임베딩을 돌려 RAG 검색까지 마친 뒤 정확한 chunk/module 집합으로 계산** —
  기각: 이 기능이 막으려는 바로 그 지출(Voyage 쿼리 임베딩)을 미리 한 번 더 태우는
  셈이라 자기모순. "생성 전 무료 미리보기"라는 요구 자체를 깨뜨림.
- **과거 평균(`avgGenerationCostPerMaterialUsd`)을 그대로 보여주기** — 기각: 사용자가
  이미 "최악 상한" 방식을 선택했다. 평균은 상한을 보장하지 않는다(다음 생성이 이례적으로
  큰 topK 청크를 끌어오면 평균을 넘을 수 있음). 다만 참고용 보조 숫자로는 위 UX
  설계에서 나란히 보여준다(대체가 아니라 보완).
- **`CostReportResponse`에 필드 추가** — 기각: `docs/decisions.md`가 이미 "리포트 =
  실측만, 허수 금지"를 명시한 전례(나이브 ~$1 서술을 리포트에서 제외)와 같은 이유로,
  forward-looking 추정치를 실측 집계 응답에 섞으면 신뢰도가 다른 두 숫자가 같은
  근거처럼 보인다. 별도 엔드포인트/DTO로 분리(제약 ②).
- **intro가/프로모션가로 계산해 더 싼 숫자를 보여주기** — 기각: 제약 ③("진짜 상한")을
  깨뜨린다. list가($3/$15)가 실제 계약상 상한이 될 수 있는 유일한 값 — intro가는
  약정·기간 조건이 있어 상한 보장이 안 됨. 이미 `llm.pricing.models.claude-sonnet-5`에
  설정된 값이 list가라 별도 조회 없이 그대로 재사용.
- **chunk/module 헤더(path/symbol 등)까지 DB에서 정확히 길이 합산** — 기각(부분):
  콘텐츠 길이만 뽑는 가벼운 쿼리 대신 `source_file.path`/`symbol_name` 길이까지 포함해
  완전히 정밀하게 만들 수도 있었지만, 쿼리가 무거워지고(JOIN 추가) 이득은 미미(경로
  문자열은 보통 수십~100자 내외)하다고 판단해 관대한 flat 패딩(250자/항목)으로
  대체했다 — §④ 위험에 잔여 리스크로 명시.

## ④ 위험과 완화

1. **상한이 실제보다 훨씬 커서 사용자가 겁먹고 이탈** — 출력 항이 지배적이다(8000
   토큰 × $15/MTok ≈ $0.12, `AnthropicProperties.sonnetMaxTokens`의 기존 코멘트가 이미
   같은 계산을 명시). 입력 측 과대추정(보수적 chars/token, flat 패딩들)이 있어도 보통
   전체 상한을 $0.15~0.2대에 머물게 하는 정도이지, 자릿수가 뒤집히는 수준은 아니다.
   완화: UI에 "최대 추정치, 실제는 보통 더 낮음" 캡션 + 이미 로드된 실측 평균
   (`avgGenerationCostPerMaterialUsd`)을 바로 옆에 나란히 노출해 대비를 보여준다(§②
   프론트 설계).
2. **프롬프트 캐싱(cache write) 프리미엄 미반영** — `SonnetGenerationClient`가 매 요청
   `cacheableContext`(레포 요약)에 `cache_control`을 건다. 캐시 미스(첫 요청/TTL
   만료 후 요청)에서는 Anthropic이 그 블록에 대해 일반 input 단가보다 비싼
   "cache-creation" 단가를 청구하는 것으로 알려져 있으나, **정확한 배율은 이 문서
   작성 시점 기준 실시간 확인 없이 단정하지 않는다**(CLAUDE.md의 "외부 가격 정보는
   기억에서 단정 금지" 규칙 — 이건 직접 지출 승인 상황은 아니지만 같은 원칙을
   보수적으로 적용). 완화: `cacheableContext`는 딱 레포 요약 하나뿐이고, 그 요약 자체가
   Haiku 계층 요약의 `max_tokens`(현재 300, `AnthropicProperties.maxTokens`)로 이미
   짧게 캡핑돼 있어 절대 크기가 작다 — 나머지(모듈 요약+topK 청크)는 캐싱 대상이 아니라
   이 프리미엄과 무관. 따라서 이 항목이 상한을 깨뜨릴 절대 달러 노출은 작다고 판단하되,
   **명시적으로 미반영 사실을 위험으로 남긴다**(수치화하지 않고 정성적으로만).
   재검토 조건: 실사용 중 이 상한을 실제 청구가 넘는 사례가 관측되면, 그때 Anthropic
   공식 문서에서 배율을 실시간 확인 후 반영.
3. **chunk 헤더(path/symbol) flat 패딩(250자)을 넘는 비정상적으로 긴 파일 경로** — 매우
   드묾(이 프로젝트의 타깃은 1인 개발자 본인 레포, `PROJECT_SPEC.md` §0). 이론상 250자를
   넘는 경로가 topK 안에 들면 상한이 그 초과분만큼 타이트하지 않게 될 수 있다(정확도
   훼손, 상한 자체가 무너지는 정도는 아님 — 실제로는 이 초과분도 여전히 3~4자리 토큰
   수준이라 금액 영향은 미미). §③에서 기각한 "DB에서 path까지 정밀 합산" 대안을 필요
   시점에 다시 꺼낼 수 있도록 여기 남겨둔다.
4. **`section`/`materialType` 검증 상한(256/64) 값이 `MaterialController`에서
   바뀌는데 이 서비스가 따로 든 상수(같은 값 duplicate)가 갱신되지 않음** —
   `service` 패키지가 `web` 패키지 상수를 직접 참조하면 계층 방향(웹→서비스)이
   역전되므로, 의도적으로 값을 복제하고 주석으로 상호 참조만 남긴다. 드리프트가
   나도 최대 노출은 320자 ≈ 107토큰 ≈ $0.0003 수준(무시 가능)이라 계층 원칙을 지키는
   쪽을 택했다 — 실제로 상한이 깨질 정도의 리스크는 아님을 계산으로 확인.
5. **N+1/커넥션풀 관점** — 요청당 쿼리 4개 고정(레포 조회, `existsEmbeddedByRepositoryId`,
   `findByRepositoryId` 모듈, 신규 `findLargestEmbeddedContentLengths` LIMIT 쿼리) —
   반복 없음, 이미 같은 패턴을 쓰는 `/progress`·`/sections`와 동일한 위험 수준(읽기
   전용, v0 단일 사용자 스케일에서 무시 가능, 새 커넥션 점유 패턴 없음).
6. **동시성** — 순수 읽기, DB 쓰기 없음. `existsEmbeddedByRepositoryId` 확인과 이어지는
   길이 쿼리 사이에 동시 재인덱싱이 청크를 지우는 극히 드문 레이스가 이론상 가능하나,
   이 엔드포인트는 참고용 추정치일 뿐 과금에 관여하지 않으므로 `GenerationService`가
   이미 동일한 종류의 레이스를 감내하기로 한 것(design doc
   `generation-failure-handling.md`)과 같은 수준으로 수용한다.
7. **신규 LLM 호출 위험** — 구조적으로 원천 차단: `GenerationEstimateService`는
   `VoyageEmbeddingClient`/`GenerationClient`를 아예 주입받지 않는다. 코드 리뷰에서
   "이 클래스의 생성자 인자에 그 두 타입이 없다"만 확인해도 이 제약 준수가 증명된다.

## ⑤ 신규 의존성

없음. 기존 스택(Spring Data JPA, 기존 도메인/리포지토리/설정 클래스)만 사용.

## ⑥ 테스트 (설계 — 구현 단계에서 작성)

- `GenerationEstimateServiceTest` (신규, `service` 패키지):
  - 정상 경로: 모듈 N개/청크 M개(N,M이 topK보다 크고 작은 두 케이스 모두)를 준비해
    상한 공식이 "가장 큰 K개의 합 + 패딩"과 정확히 일치하는지 계산 검증.
  - `topK > 실제 보유 개수`일 때 `min()`으로 낮아지는지.
  - 모듈/청크 0개(단, `existsEmbeddedByRepositoryId`가 true인 엣지 — 예: 청크는 있지만
    모듈 요약 백필 전) — 모듈 항이 0으로 안전하게 처리되는지.
  - `repoSummaryText == null` — 0자로 처리(기존 `GenerationService.buildCacheableContext`의
    null 관용과 동일 취급).
  - `status != READY` → `RepositoryNotReadyException`.
  - 임베딩된 청크 0개 → `NoIndexedContentException`.
  - 레포 없음 → `RepositoryNotFoundException`.
  - 가격표에 없는 sonnet 모델 id로 설정 시 `maxEstimatedCostUsd == null`
    (`LlmCostCalculator` 계약 그대로 전파되는지).
  - **실토큰 0 확인**: 이 테스트 클래스가 `VoyageEmbeddingClient`/`GenerationClient`를
    전혀 mock하지 않고도(빈 자체가 없음) 컴파일/통과한다는 사실 자체가 신규 LLM 호출
    부재의 증거.
- `CodeChunkRepositoryTest`(기존 파일에 케이스 추가): `findLargestEmbeddedContentLengths`가
  길이 내림차순으로 상위 K개만 반환하는지, embedding NULL인 청크는 제외되는지.
- `RepositoryControllerTest`(기존 파일에 케이스 추가): `GET .../generation-estimate` 200
  응답 스키마, 404/409가 기존 예외 매핑 그대로 전파되는지.
- 프론트: `api/generationEstimate.test.ts`(신규, fetch mock) — 정상/에러 매핑.
  `RepositoryDetailPage.test.tsx`에 케이스 추가: READY 상태에서 캡션 렌더링, READY가
  아니면 fetch 자체가 안 나가는지, `ConfirmDialog` 문자열에 상한이 포함되는지, 실측
  평균과 나란히 보이는지.
- 전체 `./gradlew test` 그린 유지, 프론트 `npm test` 그린 유지.

## ⑦ 구현 스케치 (승인 후 순서)

1. `GenerationService.SYSTEM_PROMPT` 가시성 완화(`private` 제거).
2. `CodeChunkRepository.findLargestEmbeddedContentLengths` 추가 + 리포지토리 테스트.
3. `GenerationEstimateService` 추가(순수 계산 + 선행조건 예외 재사용) + 단위 테스트.
4. `web/dto/GenerationEstimateResponse` 추가.
5. `RepositoryController`에 `GET /{id}/generation-estimate` 추가 + 컨트롤러 테스트.
6. 프론트: `api/generationEstimate.ts` + `RepositoryDetailPage` 캡션/`ConfirmDialog`
   문자열 확장 + 테스트.
7. `./gradlew test` + `npm test` 전부 그린 확인 후 리뷰 요청.

## 구현 로그

설계(§②~⑦) 그대로 구현: `GenerationService.SYSTEM_PROMPT` 가시성 완화 →
`CodeChunkRepository.findLargestEmbeddedContentLengths`(LIMIT 쿼리, 콘텐츠 본문 미이동) →
`GenerationEstimateService`(순수 계산, 선행조건은 `GenerationService.generate`와 동일 예외
재사용) → `GenerationEstimateResponse`(별도 DTO) → `RepositoryController`에
`GET /{id}/generation-estimate` 추가 → 프론트 `api/generationEstimate.ts` +
`RepositoryDetailPage` 캡션/`ConfirmDialog` 확장. 리뷰(`docs/reviews/generation-cost-estimate.md`)
통과, 미약 2건만 남아 이번에 정밀화.

**리뷰 미약 2건을 반영해 천장을 airtight화한 판단**: 두 건 모두 "가변 길이 문자열이 실제
프롬프트에 그대로 들어가는데 flat 패딩 상수 하나가 그 존재를 암묵적으로 흡수하고 있었다"는
같은 패턴이었다. 고친 방향은 둘 다 "패딩을 늘리지 않고, 이미 알고 있는 정확한 값(또는
수학적으로 타당한 최댓값)을 별개 항으로 더한다" — 기존 패딩 상수는 원래 의도(고정 리터럴
문구)로 역할을 좁히고, 새 항이 진짜 가변 부분을 커버하게 분리했다.
- **identifier**: `repository`는 이미 이 메서드 안에서 로드돼 있으므로
  `repository.getIdentifier().length()`를 그대로 더했다 — 패딩이 아니라 정확한 값. 별도
  쿼리·LLM 호출 0.
- **modulePath**: RAG가 실제로 어느 topK 모듈을 고를지는 모르므로(쿼리 임베딩 없이는 알
  수 없음, 제약①), 이미 `findByRepositoryId`로 메모리에 올라와 있는 **전체 모듈 집합**에서
  `modulePath`(빈 문자열이면 `buildUserMessage`가 렌더링하는 실제 라벨 `"(repository root)"`
  로 치환) 최댓값을 구해 `moduleCount`(=`min(topK, moduleCount)`)를 곱했다. "임의 K개 라벨의
  합 ≤ 최장 라벨 × K"가 항상 성립하므로(기존 콘텐츠 길이 항과 같은 "any K ≤ largest K" 논리를
  라벨 차원에 독립적으로 한 번 더 적용) 콘텐츠 길이로 뽑힌 모듈과 라벨이 가장 긴 모듈이 서로
  다른 모듈이어도(신규 테스트가 바로 이 비대칭 케이스를 검증) 천장이 깨지지 않는다. 추가
  쿼리 0 — 이미 로드된 리스트를 한 번 더 스트림 처리할 뿐.

두 수정 모두 토큰 환산(`Math.ceil(chars / 3.0)`)·정가 계산(`LlmCostCalculator.estimate`,
list 단가) 경로는 손대지 않았고, 공식에 항만 추가했다(항상 증가 방향이라 천장이 실제보다
작아질 가능성은 이전보다 줄어들지언정 늘어나지 않음).

**여전히 구조적 LLM 호출 0**: `GenerationEstimateService` 생성자는 이번에도
`VoyageEmbeddingClient`/`GenerationClient`를 주입받지 않는다 — 두 항 모두 이미 로드된 DB
행(`repository`, `moduleSummaries`)에서만 값을 뽑아내므로 이 방어선을 건드릴 이유 자체가
없었다. **리포트 미오염**: `GenerationEstimateResponse`는 여전히 `CostReportResponse`와
분리된 별개 DTO/엔드포인트, 이번 변경은 기존 응답 스키마도 건드리지 않았다(필드 추가 없음,
숫자만 더 타이트해짐). **정가 사용**: `anthropicProperties.getSonnetModel()` list 단가 그대로,
변경 없음.

**QA 보강**: 기존 "임의 K개 합 ≤ 최장 K개 합" 성질 테스트
(`aNonLargestKSubsetOfRealChunksNeverExceedsTheComputedCeiling`)는 무변경으로 그대로 통과.
신규로 두 건 추가했다 — (a) `estimateCeilingCoversAnIdentifierNearTheValidationMaxLength`:
480자+nanoTime 접미사로 검증 상한(512, `RequestValidation.MAX_IDENTIFIER_LENGTH`, 스키마
`VARCHAR(512)`) 근접 identifier를 만들어 정확한 공식 일치 + "identifier 항을 빼면 토큰 수가
더 작아짐"이라는 방향성까지 별도로 확인(포맷 회귀 방지, 프로덕션과 테스트가 같은 실수를
동시에 저질러도 걸리도록). (b) `estimateCeilingCoversTheLongestModulePathLabelAcrossTheWholeRepositoryEvenIfADifferentModuleWinsTheContentSort`:
콘텐츠 길이가 가장 큰 모듈과 경로가 가장 긴 모듈을 의도적으로 다르게 배치해(topK=1) 두 항이
독립적으로 계산·합산됨을 값으로 확인. 이 외 6건의 기존 테스트도 identifier/modulePath 라벨
길이를 실제 저장된 값(`repository.getIdentifier().length()`, 라벨 리터럴 길이)으로 재계산해
새 공식과 일치하도록 갱신했고, `tokenConversionRoundsUpAtACharsPerTokenBoundaryInsteadOfTruncating`
는 두 비교 대상 레포의 identifier 길이가 서로 달라지면 "+1자" 전제가 깨지므로 동일 길이
접미사(`"exact"`/`"plus1"`, 각 5자)로 재작성했다.

**최종 테스트 수**: 백엔드 `./gradlew test --max-workers=1` 436개 전체 green(testcontainers
포함, 신규 2건 + 기존 6건 갱신), 프론트 `npx vitest run` 114개 전체 green(무변경, 회귀 확인용).

**캐시 write 프리미엄**(§④ 위험#2)은 이번 슬라이스 범위 밖 — 여전히 정성적 위험으로만
남긴다(<$0.001 수준으로 판단한 근거 불변, 실시간 가격 확인 없이 단정하지 않는다는 CLAUDE.md
원칙 유지).

**신규 의존성·LLM 호출·스키마 변경 0** — 이번 정밀화는 기존 서비스 클래스 안에서 항 몇 개를
더한 것뿐, 새 빈/쿼리/테이블/설정 없음.
