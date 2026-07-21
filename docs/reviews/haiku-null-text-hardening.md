# 리뷰 — Haiku 3개 클라이언트 null-text 응답 파싱 하드닝

> 리뷰어: Agent B (agent-b-reviewer)
> 리뷰 대상: `HaikuSummaryClient.java`, `HaikuHierarchicalSummaryClient.java`, `HaikuFeatureExtractionClient.java` (변경),
> `HaikuSummaryClientTest.java`, `HaikuHierarchicalSummaryClientTest.java`, `HaikuFeatureExtractionClientTest.java` (변경, +2 테스트씩)
> 참고(비교 기준): `SonnetGenerationClient.java` — 실제 프로덕션 NPE 픽스 원본, 변경 없음
> 관련 문서: `docs/decisions.md`(신규 로그 섹션), `docs/backlog.md`(항목 완료 처리 + 신규 관찰 1건)
> 검증: `./gradlew test --max-workers=1 --rerun` — **BUILD SUCCESSFUL**. 대상 3개 테스트 클래스만 33/33 (Feature 17, Summary 7, Hierarchical 9), 0 failures/errors. `build.gradle` 변경 없음 → 신규 의존성 없음.

이번 리뷰 범위는 위 3개 클라이언트 + 대응 테스트 + 관련 문서 편집만이다. 워킹트리에 섞여 있는 `docs/design/batch-api-indexing.md`(untracked)와 `docs/decisions.md`/`docs/backlog.md`의 "배치 API 인덱싱 보류" 관련 hunk는 이번 슬라이스 이전부터 있던 별개 작업이라 리뷰 대상에서 제외했다.

---

## 1. 코드별 동작 예측 및 검토

### 1.1 공통 패턴 (3개 클라이언트 동일)

```java
List<ContentBlock> textBlocks = response.content().stream()
        .filter(block -> "text".equals(block.type()) && block.text() != null)
        .toList();
if (textBlocks.isEmpty()) {
    throw new IllegalStateException("... (content had " + response.content().size()
            + " block(s), none of type \"text\" with non-null text)");
}
String X = textBlocks.stream().map(ContentBlock::text).collect(Collectors.joining()).strip();
```

- `content[0]`이 `"thinking"`이거나 `text==null`인 블록이어도, 순서를 유지한 채 실제 텍스트 블록만 찾아 이어붙인다 — `SonnetGenerationClient`에서 실제로 터진 NPE(`content.get(0).text().strip()`)와 동일한 취약점 클래스를 3개 클라이언트에서 동일한 방식으로 제거함. `HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`HaikuFeatureExtractionClient` 세 곳의 diff를 나란히 대조한 결과 필터 조건·예외 메시지 포맷·판정 기준이 토씨 하나까지 일치한다 — **복붙 실수·불일치 없음. 확인됨.**
- 예외 메시지는 `response.content().size()`(정수 개수)만 담고, 블록의 실제 텍스트·JSON 원문은 절대 포함하지 않는다 — 세 곳 모두 동일. `SonnetGenerationClient`가 이미 승인받은 것과 같은 절제 수준. **보안: 응답 본문 유출 없음, 확인됨.**
- `IllegalStateException`은 기존에도 이 세 클라이언트가 "content 없음" 케이스에서 이미 쓰던 타입이라 새 예외 클래스 도입 없음 — 스타일 일관성 유지. 다만 `ApiExceptionHandler`에 안 걸려 제네릭 500으로 나가는 기존 갭은 `SonnetGenerationClient` 리뷰 때 이미 지적된 것과 동일 — 이번 슬라이스에서 반복 지적할 신규 이슈는 아님(백로그에 이미 있음).

### 1.2 "필터된 리스트 empty" vs "최종 문자열 blank" — 판정 기준 분리의 타당성

Sonnet 원본은 `content.isBlank()`(이어붙이고 strip한 최종 문자열)로 빈 결과를 판정한다. 이번 슬라이스는 대신 `textBlocks.isEmpty()`(필터링된 블록 리스트)로 판정한다.

- 이 분리가 필요한 이유를 실제로 검증했다: `HaikuSummaryClientTest#whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected`(diff에 나타나지 않음 = 기존 테스트, 그대로 보존)는 `content: [{"type":"text","text":"   "}]` 응답에 대해 예외 없이 `summaryText=""`를 반환하는 것을 검증한다. Sonnet 방식(`content.isBlank()`)을 그대로 옮겼다면 이 케이스에서 `"   ".strip()` → `""` → `isBlank()==true` → 새로 `IllegalStateException`을 던져 이 기존 테스트가 깨졌을 것 — 실제로 회귀 조건이 성립함을 확인했다. **판정 분리는 정당함, 과설계 아님.**
- 반대로 `textBlocks.isEmpty()` 기준으로는 이 케이스에서 텍스트 블록이 1개 존재(내용이 공백일 뿐)하므로 필터를 통과 → 기존 관대한 동작이 그대로 보존된다. 세 클라이언트 모두 이 기준을 동일하게 쓰고 있어 일관성도 확인됨.
- `HaikuFeatureExtractionClient`는 한 걸음 더 나아가 "텍스트 블록은 있으나 공백/비-JSON"인 경우를 `parseFeatures`의 기존 `extractJsonArray(...) == null → List.of()`(non-fatal) 경로로 그대로 흘려보낸다 — 이 클라이언트의 "빈 텍스트=파싱 실패는 정상적인 빈 결과" 기존 철학과도 충돌 없이 맞아떨어진다. **일관성 확인됨.**

### 1.3 3개 클라이언트 간 후처리 정확성

- `HaikuSummaryClient.summarizeFile` — 이어붙인 `summaryText`는 이후 아무 추가 처리 없이 `SummaryResult`에 바로 담긴다. 필터링이 텍스트 내용 자체를 변형하지 않으므로(순서 보존 + 단순 연결) 정상 응답(텍스트 블록 1개, 통상 케이스)에서 최종 문자열은 하드닝 이전과 **바이트 단위로 동일** — 회귀 없음.
- `HaikuHierarchicalSummaryClient.call` — `summarizeModule`/`summarizeRepository` 둘 다 공통 `call(...)`을 거치므로 한 곳만 고쳐도 두 경로 다 커버됨. 실제로 테스트는 `summarizeModule`만 직접 호출하지만 공유 메서드이므로 `summarizeRepository`도 동일하게 하드닝됨 — 테스트 코멘트("call(...)는 summarizeRepository와 공유되므로 두 경로 다 커버")가 실제 코드 구조와 일치. **확인됨.**
- `HaikuFeatureExtractionClient.extractFeatures` — 필터링된 `rawText`가 `parseFeatures(rawText, ...)`로 전달되고, `extractJsonArray`가 `indexOf('[')`/`lastIndexOf(']')`로 JSON 배열을 뽑아낸다. 텍스트 블록이 여러 개(예: `"thinking"` 뒤에 텍스트 블록이 2개로 쪼개져 온 경우)여도 `Collectors.joining()`으로 순서대로 이어붙이므로 JSON 배열이 블록 경계에서 잘리지만 않으면 파싱에 지장 없음 — 신규 테스트(`extractsOnlyTextBlocksWhenAnEarlierBlockHasNullTextThenParsesTheJsonArray`)로 실제 JSON 파싱까지 end-to-end 검증됨. **확인됨, 이상 없음.**

### 1.4 정상 응답 경로 회귀 여부

- 세 클라이언트 모두 "content 없음/empty" 가드(`response.content().isEmpty()`)는 그대로 유지, 그 아래 새 필터링 로직만 추가된 구조라 정상적인 단일 텍스트 블록 응답의 흐름(HTTP 성공 → content 파싱 → `SummaryResult`/`FeatureExtractionResult` 생성 → 호출자로 리턴)은 분기 이전과 동일 경로를 그대로 탄다.
- 기존 "행복 경로" 테스트(`sendsExpectedRequestAndParsesSummaryPlusTokenUsage` 등, diff에 안 나타난 기존 테스트들)가 여전히 통과(33/33 그린)하는 것으로 실측 확인됨.
- **비용 회계 회귀 없음**: `SummaryResult`/`FeatureExtractionResult`가 정상 생성되는 모든 기존 케이스에서 호출자(`FileIndexWriter`/`HierarchicalSummaryIndexWriter`)가 `llm_call_log`를 기록하는 지점·조건은 이번 diff에서 전혀 손대지 않았다(해당 writer 파일들은 `git status`에도 나타나지 않음). 새로 추가된 "텍스트 블록 전무" 예외 경로가 과금은 됐는데 미기록인 사각은 `SonnetGenerationClient`와 동일한 기존 클래스의 문제이고, 지시대로 이번 범위 밖 관찰 사항으로 `docs/backlog.md`에 정확히 기록되어 있다 — **신규 결함 아님, 회귀 없음.**

---

## 2. 과설계 여부

- 판정 기준 분리(§1.2)는 억지가 아니라 실측 회귀를 막기 위한 최소 변경 — 정당함.
- 3개 클라이언트에 동일 필터링 로직(4~5줄)이 복붙된 것에 대해: 공통 헬퍼 추출은 하지 않았고, 이는 이미 각 클래스 Javadoc에 있던 "rule of three"(HTTP 플러밍 중복은 세 번째 호출자가 나타나기 전까진 추출 보류) 결정과 일관된다. 지금 필터링 로직을 뽑아 공통화하려면 `ContentBlock` 레코드 자체가 3개 클래스에 각각 `private record`로 중복 정의돼 있는 구조부터 손대야 하는데, 이는 이번 "null-text 하드닝"의 범위를 넘어서는 더 큰 리팩터링이다. **지금 단계에서 헬퍼 추출을 안 한 것이 맞는 판단** — 오히려 지금 추출했다면 그게 과설계였을 것.
- `IllegalStateException` 메시지에 원인 개수(`content had N block(s)...`)를 넣은 것은 디버깅에 필요한 최소 정보이자 Sonnet 원본과 동일한 수준 — 과함도 부족함도 없음.

## 3. Hard Rule 준수 확인 (CLAUDE.md §2)

- `./gradlew test` 통과: 확인됨 (BUILD SUCCESSFUL, 대상 클래스 33/33, 0 failures/errors).
- 신규 LLM 호출: 없음 — 기존 3개 호출 지점의 응답 *파싱*만 수정.
- 원본 소스코드 DB 보존: 해당 없음(이 슬라이스는 응답 파싱 로직만 건드림, DB 저장 경로 미변경).
- 신규 의존성: 없음(`build.gradle` 변경 없음, `java.util.stream.Collectors`는 JDK 표준).
- 파일 삭제: 없음.
- API 키 하드코딩: 없음(`properties.getApiKey()` 기존 경로 그대로).

---

## 4. 등급 판정

| 항목 | 등급 | 비고 |
|---|---|---|
| 보안 (예외 메시지 정보 유출) | 이상 없음 | 원인 개수만 담김, 응답 본문 미포함 |
| 정확성/일관성 (3클라 동일 방식) | 이상 없음 | 필터 조건·판정 기준·메시지 포맷 완전 일치 |
| 정상 경로 회귀 | 이상 없음 | 기존 행복 경로 테스트 33/33 그린, writer 쪽 미변경 |
| 비용 회계 회귀 | 이상 없음 | 정상 응답 로깅 경로 미변경, 신규 예외 경로 사각은 범위 밖으로 정확히 문서화됨 |
| 과설계 | 이상 없음 | 판정 분리는 실측 근거 있음, 헬퍼 미추출은 기존 rule-of-three 결정과 일관 |
| Hard Rule 준수 | 이상 없음 | 테스트 통과, 신규 LLM 호출/의존성/파일삭제 없음, 키 하드코딩 없음 |

**총평: 심각/보통 등급 이슈 없음. 미약(minor) 관찰 1건**만 아래에 남긴다 — 차단 사유 아님, backlog 반영 여부만 판단하면 됨.

- **[미약]** 세 클래스 모두 `ContentBlock` 레코드와 필터링 4~5줄이 그대로 복붙되어 있다. 지금은 §2에서 설명한 대로 "세 번째 호출자가 이미 있으니 추출해도 되는 것 아닌가" 싶을 수도 있으나, 세 클라이언트의 요청/응답 셰이프가 100% 동일하지 않고(`FeatureExtractionClient`는 JSON 배열 파싱이라는 완전히 다른 후처리가 붙음) 저수준 HTTP 클라이언트 공통화는 이미 기존 설계 문서에서 의도적으로 보류된 결정이라, 이번 슬라이스에서 건드릴 사안은 아님. 향후 4번째 Haiku 계열 클라이언트가 생기면 그때 공통 `AnthropicTextResponseParser` 같은 유틸 추출을 재검토할 만하다는 정도로만 backlog에 짧게 남겨두는 것을 제안.

---

## 5. 다음 단계

리뷰 결과 차단 이슈 없음. agent-a-coder에게 이번 슬라이스의 구현 "왜" 로그 작성을 요청한다 (`docs/decisions.md`에는 이미 상세 로그가 있으므로, WORKFLOW 사이클상 필요하면 이를 최종 확인 형태로 정리해달라고 요청).
