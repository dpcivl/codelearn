# Week 6 — 인덱싱 상태 투명성 (설계)

design-only 슬라이스. 구현·커밋 금지, 설계 문서만. 현재 main HEAD `03afdd4`(프론트엔드 React 슬라이스 병합 직후) 기준.

## ① 기능

PROJECT_SPEC Week 6 "안정화" 스코프 안에서, 실사용 중 발견된 두 UX 갭을 메운다(둘 다 CLAUDE.md 하드 룰과 충돌 없는 **읽기 전용 투명성** 기능):

1. **FAILED 이유가 안 보임** — 지금은 `repository.status=FAILED`만 API/화면에 나오고, 실패 원인은 서버 로그(`IndexingService`/`AsyncIndexingRunner`의 `log.warn`)에만 남는다. 사용자가 화면만 보고는 "왜" 실패했는지 알 방법이 없다.
2. **INDEXING이 오래 걸릴 때 살아있는지 알 수 없음** — `RepositoryDetailPage`는 이미 4초 폴링으로 `status`를 갱신하지만(`RepositoryDetailPage.tsx:16,43`), 화면엔 "인덱싱 진행 중..." 고정 문구뿐이라 30초째나 30분째나 똑같아 보인다. 실제로 진행 중인지 멈춘 건지 구분 불가.

둘 다 **파이프라인 자체는 건드리지 않는다** — ①은 기존 실패 경로에 사유 한 줄을 얹고, ②는 이미 존재하는 4개 테이블(`source_file`/`file_summary`/`code_chunk`/`llm_call_log`)을 집계해서 노출할 뿐, 인덱싱 로직·LLM 호출 파이프라인은 무변경이다.

**신규 LLM 호출 0.** 둘 다 순수 DB 쓰기/읽기.

## ② 고른 방법

### A. 실패 사유 (`error_message`)

**어디서 실패가 잡히는가** — `IndexingService.indexRepository`의 파이프라인 레벨 `catch (Exception pipelineFailure)` 블록(`IndexingService.java:153-157`)이 유일한 지점이다. 여기서 이미 `status=FAILED`로 세팅+저장 후 `IndexingException`을 던지고, 그걸 `AsyncIndexingRunner.runAsync`의 catch가 로그만 남기고 삼킨다(비동기 스레드라 HTTP 응답 자체가 없으므로). **사유 기록도 같은 지점, 같은 `save()` 안에 얹는다** — 새 트랜잭션·새 훅 불필요.

**⚠️ 절대 원문 예외 메시지를 그대로 저장하지 않는다.** 실제 관측 사례(`julgot` 클론 실패)의 원문:
```
IOException: git clone failed (exit 128) for https://github.com/dpcivl/julgot.git: remote: Repository not found.
```
이 정도는 양호한 편이고, `GitCloneSource`의 다른 실패 경로(타임아웃, 프로세스 강제종료 등)는 서버 임시 디렉토리 경로(`/var/folders/.../codelearn-clone-*`)를 포함할 수 있다(`GitCloneSource.java:75,116,123,130`) — 이게 그대로 DB에 저장되고 **무인증 REST API로 누구나 조회 가능**해지면 서버 파일시스템 구조가 노출된다. 따라서:

- 신규 유틸 클래스 `service/IndexingFailureMessages.java` — **정적 메서드 하나**, `Throwable`을 받아 **고정된 한국어 문자열 중 하나**를 리턴한다. 원본 예외 메시지의 일부를 문자열 결합(`+ e.getMessage()`)으로 리턴값에 절대 섞지 않는다 — 키워드 매칭(`contains`, lowercase)만 하고, 매칭 결과에 따라 미리 정해둔 상수 문자열을 고른다.
  - 원인 체인(최대 5단계, `getCause()` 반복)을 훑으며 메시지에서 패턴 매칭:
    - `"not found"` 또는 `"terminal prompts disabled"`/`"authentication failed"`/`"could not read username"` → `"Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)"` (GitHub 자체도 존재하지 않음/권한없음을 구분 안 해서 돌려주므로, 우리도 하나로 합쳐도 정보 손실 없음)
    - `"timed out"` → `"Git 클론 시간 초과 — 저장소가 너무 크거나 네트워크가 느립니다"`
    - `"could not resolve host"`/`"connection refused"`/`"network is unreachable"` → `"네트워크 오류로 레포에 연결할 수 없습니다"`
    - 매칭 없음(예상 못한 버그, `NullPointerException` 등 포함) → `"인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."`
  - 리턴 직전 방어적으로 500자로 truncate(§④에서 이유 설명 — 지금은 고정 문자열뿐이라 불필요하지만, 미래에 실수로 원문을 이어붙이는 패치가 들어와도 DB insert 자체가 깨지지 않도록 하는 belt-and-braces).
- `IndexingService`의 파이프라인 catch에서: `repository.setErrorMessage(IndexingFailureMessages.forFailure(pipelineFailure));` 후 `setStatus(FAILED)`와 함께 저장. **로그(`log.warn`)는 지금처럼 원본 예외를 그대로 남긴다** — "정제된 사유는 DB/API, 원본 스택은 서버 로그" 이원화가 핵심 설계다.
- **재인덱싱 시 이전 실패 메시지를 지운다** — `IndexingReservationWriter.reserve()`(`INDEXING`으로 플립하는 그 지점, `IndexingReservationWriter.java:49`)에서 `repository.setErrorMessage(null)`도 같이 세팅. `IndexingService.indexRepository`의 자체 redundant 상태 플립(줄 107)에도 동일하게 `setErrorMessage(null)` 추가 — `AsyncIndexingRunner`의 기존 Javadoc이 이미 "IndexingService의 자체 플립은 redundant하지만 무해하다"고 말한 것과 같은 톤의 이중 방어(테스트나 향후 비-REST 호출자가 `IndexingReservationWriter`를 거치지 않고 `IndexingService`를 직접 불러도 정합성 유지).

**스키마** — 신규 Flyway 마이그레이션 `V5__add_repository_error_message.sql`:
```sql
ALTER TABLE repository ADD COLUMN error_message VARCHAR(500);
```
nullable, 기본값 없음(기존 FAILED 행은 자연히 `NULL` — 백필 불필요, 다음 재인덱싱 실패 때부터 채워짐). `Repository` 엔티티에 `errorMessage` 필드 + getter/setter 추가.

**DTO** — `RepositoryResponse`에 `errorMessage` 필드 추가(현재 `id, identifier, status, lastIndexedAt` 4개 → 5개). `RepositoryController.toResponse`가 `repository.getErrorMessage()`를 그대로 통과시킨다 — 별도 "FAILED일 때만 채운다" 분기 불필요, 애초에 `errorMessage`는 그 상태에서만 non-null이 되도록 쓰기 시점에서 보장되기 때문(위 클리어/세팅 규칙).

### B. 진행률 (`GET /repositories/{id}/progress`, 별도 엔드포인트)

**별도 엔드포인트로 결정**(기존 `GET /repositories/{id}` 확장 기각). 이유:
- `RepositoryResponse`는 자신의 Javadoc이 이미 "내부 FK 객체 그래프를 절대 넣지 않는 얇은 프로젝션"이라고 명시한 설계 불변식이다(`RepositoryResponse.java:6-9`). 진행률 집계는 `source_file`/`file_summary`/`code_chunk`/`llm_call_log` 4개 테이블을 건드리는, 확실히 무거운 비용 등급이 다른 조회다.
- `GET /repositories/{id}`는 READY/FAILED 상태를 포함해 상세 페이지가 열릴 때마다, 그리고 자료 생성 폼 등에서도 호출된다. 여기에 4개 집계 쿼리를 얹으면 **진행률이 의미 없는 상태(READY/FAILED)에서도 매번 그 비용을 지불**하게 된다. 별도 엔드포인트면 INDEXING 폴링 중에만 호출되므로 비용이 정확히 필요한 곳에만 붙는다.
- 프론트도 이미 `isPolling`(PENDING/INDEXING) 조건으로 상태 폴링을 게이팅해 두고 있어(`RepositoryDetailPage.tsx:42-43`), 같은 조건에 진행률 폴링만 하나 더 얹으면 되는 자연스러운 확장점이다.

**동작**: 존재하지 않는 id는 기존 `RepositoryNotFoundException`(404) 재사용. 상태와 무관하게 항상 계산은 되지만(코드 단순화 — 상태별 분기 없음), **phase 필드는 status가 INDEXING이 아니면 `null`**을 반환한다(아래 이유 참고). 프론트는 INDEXING/PENDING일 때만 이 엔드포인트를 폴링한다.

**집계 — 신규 리포지토리 메서드 5개, 전부 기존 인덱스로 커버, N+1 없음**(cost report의 "쿼리 수 고정" 전례를 그대로 따름, `CostReportService.java:24-30`의 "요청 하나당 쿼리 수: 항상 4개" 패턴과 동일 사상):

| 필드 | 쿼리 | 근거 인덱스 |
|---|---|---|
| `filesCollected` | `SourceFileRepository.countByRepositoryId` (파생 메서드) | `idx_source_file_repository` |
| `filesSummarized` | `FileSummaryRepository.countByRepositoryId`(신규 `@Query`, `sourceFile.repository.id` 조인) | `idx_file_summary_source_file` + `idx_source_file_repository` |
| `chunksTotal` | `CodeChunkRepository.countByRepositoryId`(신규 `@Query`) | `idx_code_chunk_source_file` + `idx_source_file_repository` |
| `chunksEmbedded` | `CodeChunkRepository.countEmbeddedByRepositoryId`(신규 `@Query`, `embedding IS NOT NULL` 추가) | 상동 |
| `lastActivityAt` | `LlmCallLogRepository.findMaxCreatedAtByRepositoryId`(신규 `@Query`, `MAX(created_at)`) | `idx_llm_call_log_repo_created` — 이 인덱스 자체가 `(repository_id, created_at)`이라 이 쿼리에 정확히 맞음 |

이 join 경유 COUNT 패턴(`code_chunk`→`source_file`→`repository`)은 이미 `CodeChunkRepository.findBySourceFileRepositoryIdAndEmbeddingIsNull`(임베딩 백필 쿼리)이 쓰고 있는 것과 동일한 조인 경로라 신규 위험이 아니다. `existsById` 1개(레포 없음 404 판별) + 위 5개 = **요청당 쿼리 6개 고정**, 레포 크기와 무관.

**phase 추론 — 애플리케이션 코드에서, 추가 쿼리 없이**, 위 5개 카운트만으로 휴리스틱 유추(정확한 상태기계가 아니라 "대략 어디쯤"임을 명시):
- `filesCollected == 0` → `COLLECTING`(파일 목록조차 아직 하나도 안 써짐)
- `chunksEmbedded == 0`(아직 파일당 처리 루프 진행 중 — `IndexingService.processFile`이 파일마다 `source_file`+`file_summary`+`code_chunk`를 같이 쓰고, 임베딩 백필은 그 루프가 **전부 끝난 뒤** 시작되므로) → `SUMMARIZING`
- `0 < chunksEmbedded < chunksTotal` → `EMBEDDING`
- `chunksTotal > 0 && chunksEmbedded >= chunksTotal` → `FINALIZING`(모듈/레포 계층 요약 패스 — 이 단계는 파일/청크 카운터가 안 늘어나서 세분화된 진행률을 못 보여줌, "마무리 중"이 한계)
- `status != INDEXING`이면 위 계산 자체를 안 하고 `phase = null` — READY/FAILED 상태에서 이 휴리스틱을 적용하면 "이미 다 끝났는데 FINALIZING"처럼 오해를 유발하므로 아예 의미 없는 필드로 만든다.

**"미확정 total" 문제를 필드 설계로 해소** — `filesCollected`가 "전체 후보 파일 수 대비 N개"가 아니라 **그 자체가 지금까지 처리된 절대 개수**다(전체 후보 목록은 `FileCollector.collect()`가 메모리에서만 들고 있고 DB엔 안 남음 — Week 2 설계 그대로, 이번 슬라이스에서 새로 남기지 않는다). 그래서 API는 **분모가 있는 퍼센트/프로그레스바 필드를 아예 안 만든다**(`progressPercent` 같은 필드 없음) — "N개 처리됨" 카운트 + phase 라벨 + `lastActivityAt`만 반환한다. UI 쪽 오해 방지 설계는 프론트 표현 방식(§C)에서 이어받는다.

**DTO** — `web/dto/IndexingProgressResponse.java`:
```
record IndexingProgressResponse(
    Long repositoryId, String status, String phase,
    long filesCollected, long filesSummarized,
    long chunksTotal, long chunksEmbedded,
    OffsetDateTime lastActivityAt)
```

### C. 프론트 (신규 라이브러리 없음)

- `api/types.ts`: `RepositoryResponse`에 `errorMessage: string | null` 추가. 신규 `IndexingProgressResponse` 인터페이스(백엔드 DTO 필드명 그대로 — 기존 컨벤션, `types.ts:1-5` 주석 그대로 따름).
- `api/repositories.ts`: `getRepositoryProgress(id): Promise<IndexingProgressResponse>` 추가 (`GET /repositories/{id}/progress`).
- **FAILED 표시** — `RepositoryDetailPage.tsx`가 `status === 'FAILED'`일 때, 이미 있는 `ErrorState` 컴포넌트(`components/RequestState.tsx:9-11`, "오류: {message}" 빨간 텍스트, `--color-danger*` 토큰 사용)를 **그대로 재사용**해서 `<ErrorState message={repoState.data.errorMessage ?? '알 수 없는 오류로 인덱싱이 실패했습니다.'} />` 렌더링. 새 CSS/컴포넌트 불필요 — 이미 존재하는 빨간 톤 컴포넌트를 재사용하는 게 "새 라이브러리 금지 + 오버엔지니어링 금지" 둘 다에 부합.
- `RepositoryListPage.tsx` 목록 테이블에서도(같은 `RepositoryResponse`를 쓰므로 `errorMessage`는 이미 응답에 포함) `status === 'FAILED'`인 행의 status 셀 아래에 한 줄 요약(1줄, CSS `text-overflow: ellipsis`로 잘림, 클릭하면 상세 페이지에서 전문 확인) — **선택 사항으로 권고**, 목록 화면은 현재 3컬럼 표 형태라 카드가 아니므로 "카드에 표시" 요구는 상세 페이지(§FAILED 표시)가 1차 구현 대상이고 목록 요약 줄은 곁다리 개선.
- **INDEXING 진행률/하트비트** — `RepositoryDetailPage.tsx`에서 `isPolling`이 참인 동안 `getRepository` 폴링과 나란히 `getRepositoryProgress`도 같은 4초 간격으로 폴링(같은 `usePolling` 훅 재사용, 두 번째 `useFetch`+`usePolling` 쌍 추가 — 새 훅 불필요). 렌더링:
  - "파일 요약 N개 완료 · 임베딩 Y/Z" (Z=0이면 "임베딩 대기 중" 문구로 분기 — 0/0을 "0% 완료"처럼 오독하지 않도록)
  - `lastActivityAt`으로 "마지막 활동: X초 전"을 **폴링 틱마다** 재계산(`Date.now() - new Date(lastActivityAt).getTime()`) — 별도의 1초 틱 타이머는 추가하지 않는다(4초 해상도로 "살아있음"을 보여주는 목적엔 충분, 매초 리렌더는 이 기능 목적 대비 과함 — 오버엔지니어링 회피). `lastActivityAt`이 `null`이면 "아직 첫 LLM 호출 전"으로 표시.
  - **순수 CSS 스피너**(새 이미지/애니메이션 라이브러리 없이 `@keyframes` 회전 애니메이션, `RepositoryDetailPage.module.css`에 클래스 하나 추가) — "죽은 화면처럼 안 보이게" 하라는 요구를 만족시키는 가장 싼 수단.

## ③ 대안과 기각 이유

1. **원본 예외 메시지를 그대로 저장(정제 없이)** — 기각: §④에서 다루는 경로 유출 위험이 확정적이라 안 됨(CLAUDE.md엔 명시 안 돼 있지만 "원본 정보 최소 노출" 정신에 정면 위배, PROJECT_SPEC §6의 "전송·노출 최소화" 원칙과도 같은 축).
2. **`error_message`를 `llm_call_log`나 별도 `indexing_failure` 테이블에 분리 저장** — 기각: 레포 하나당 "최근 실패 사유 1개"만 있으면 충분(재인덱싱하면 지난 실패는 의미 없음 — 이력을 쌓아 보여줄 요구가 없다). `repository` 테이블에 컬럼 하나가 별도 테이블+조인보다 훨씬 싸고 단순 — cost report 설계 §③.3(별도 요약 테이블 기각 이유)과 같은 논리.
3. **진행률을 `GET /repositories/{id}` 응답에 필드로 얹기** — 기각 이유는 §②B에 이미 설명(항상 지불되는 비용 vs 필요할 때만 지불되는 비용). 추가로: 기존 `RepositoryResponse`를 "얇은 프로젝션" 계약으로 명시해 둔 걸 깨는 것도 별도 이유.
4. **진행률 퍼센트/`total` 필드 억지로 계산해서 프로그레스바 제공** — 기각: 사용자가 명시한 "미확정 total 처리" 요구사항과 정면 배치. 전체 후보 파일 수를 안다는 착각을 주는 숫자(분모)를 API가 내놓으면, 실제로는 그 분모가 인덱싱 완료 시점에나 확정되는 값이라 "70%에서 멈췄다"는 오해를 만든다(사용자가 예시로 든 dev-blog 관찰 자체가 "156파일 요약완료·376청크 중 0임베딩"처럼 **아직 늘어나는 중인 카운트**였다는 걸 근거로 든 상태). 카운트+phase+하트비트 조합이 오해가 훨씬 적다.
5. **WebSocket/SSE로 실시간 푸시** — 기각: 기존 폴링(4초) 인프라가 이미 있고 v0 규모(단일 사용자)에서 실시간성 이득 대비 새 인프라(WebSocket 핸들러, 연결 관리, 재연결 로직) 비용이 압도적으로 크다. `docs/decisions.md`에 이미 "실시간 WebSocket/SSE는 여전히 non-goal"이라 명시돼 있음(week6-frontend-react 결정, `decisions.md`).
6. **phase를 DB에 컬럼으로 저장하고 파이프라인 각 단계에서 갱신** — 기각: `IndexingService`의 각 패스(파일 루프/임베딩 백필/계층요약)마다 상태 업데이트 코드를 심어야 해서 파이프라인 로직에 손을 대게 된다. 이번 슬라이스는 "파이프라인은 안 건드리고 기존 테이블 집계로 진행률을 싸게 노출"이 전제(사용자 지시 원문) — 휴리스틱 유추가 정확도는 떨어져도 무침습이라는 이 전제를 지킨다.
7. **하트비트를 1초 간격 클라이언트 타이머로 실시간 카운트업** — 기각(사소): 이 기능의 목적은 "정확한 초시계"가 아니라 "멈추지 않았다"는 신호. 4초 폴링 해상도로 충분하고, 1초 타이머는 리렌더 비용만 늘리는 과설계.

## ④ 위험과 비용 영향

- **신규 LLM 호출: 0.** CLAUDE.md §2 해당 없음, 명시.
- **가장 큰 위험 — 사유 메시지를 통한 정보 유출(§②A에서 이미 완화 설계)**: `IndexingFailureMessages`가 원본 메시지의 부분 문자열을 리턴값에 절대 포함하지 않는 "키워드 매칭 → 고정 문자열" 구조가 유일한 방어선이다. **리뷰에서 반드시 확인할 것**: 이 클래스에 `+ e.getMessage()` 같은 보간이 절대 없는지(코드 리뷰 체크리스트에 명시적으로 남길 예정). 로그 쪽은 지금처럼 원본을 유지하므로 디버깅 능력 손실 없음(운영자는 서버 로그로 원인 추적 가능).
- **DB 컬럼 길이 초과로 인한 저장 실패 위험** — `error_message VARCHAR(500)`에 500자를 넘는 값을 insert하면 Postgres가 예외를 던진다. 지금 설계는 고정 문자열만 저장하므로 발생 안 하지만, Java 쪽에서도 저장 직전 방어적 truncate(§②A)를 둬서 **미래의 실수(원문 보간 추가)가 "실패 사유 저장 자체가 또 실패하는" 2차 장애로 번지지 않게** 한다 — FAILED 처리 경로 자체가 예외를 던지면 그 예외가 다시 파이프라인 catch 밖으로 새는 최악의 경우(원래 예외를 완전히 가려버림)를 막는 방어.
- **진행률 쿼리 성능** — 5개 COUNT/MAX 모두 기존 인덱스(`idx_source_file_repository`/`idx_file_summary_source_file`/`idx_code_chunk_source_file`/`idx_llm_call_log_repo_created`)로 커버, 레포 규모(현재 실사용 수백 파일/청크 단위)에서 밀리초 단위. cost report 설계가 이미 확립한 "요청당 쿼리 수 고정, N+1 없음" 패턴을 그대로 재사용 — 신규 인덱스 불필요.
- **폴링 부하 2배** — INDEXING 중에만 `GET .../{id}`와 `GET .../{id}/progress` 두 요청이 4초마다 나간다. v0 단일 사용자 규모에서 무시 가능(cost report 설계 §④가 이미 이런 수준의 트래픽을 "무시 가능"으로 판단한 전례와 동일 스케일).
- **동시성** — 둘 다 순수 읽기(진행률) 또는 이미 존재하던 단일 `save()` 확장(에러 메시지)이라 커넥션 풀 고갈·경합 위험 신규 추가 없음. `IndexingReservationWriter.reserve()`의 기존 TOCTOU 잔여 경쟁(backlog에 이미 기록됨, W4a 절)은 이번 변경으로 늘거나 줄지 않는다 — `errorMessage` 클리어를 같은 트랜잭션에 얹을 뿐 새 잠금/재시도 로직 없음.
- **비인증 노출** — cost report와 같은 논리(week6-cost-report.md §④, "이미 `GET /repositories/{id}/materials/{id}`가 학습자료 본문을 무인증 공개 중이라 새 카테고리의 노출이 아니다")가 여기도 적용된다. 진행률 숫자(파일/청크 개수, 타임스탬프)는 코드 내용이 아니고, 에러 메시지는 애초에 정제돼 있어 추가로 민감하지 않다. `docs/backlog.md`의 기존 "[Phase 1] 인증 붙을 때 리포트 엔드포인트도 함께 잠글 것" 항목에 이번 신규 엔드포인트(`/progress`)도 같이 묶어 추가할 예정(구현 단계에서).

## ⑤ 신규 의존성

**없음.** Spring Data JPA(`@Query`), Flyway 마이그레이션 1개, React 기존 컴포넌트(`ErrorState`) 재사용, 순수 CSS 애니메이션만 — 전부 이미 프로젝트에 있는 것.

## ⑥ 테스트 계획 (실토큰 0)

### 백엔드

1. **`IndexingServiceTest`(기존 파일, Testcontainers) 확장** — 이미 있는 "resolveLocalDirectory가 IOException을 던지면 FAILED로 플립"하는 테스트(`IndexingServiceTest.java:270-282` 부근)에 `assertThat(repository.getErrorMessage()).isEqualTo(...)` 추가. 케이스별(not found 패턴/timeout 패턴/네트워크 패턴/미매칭 폴백) 각각 페이크 예외를 던져서 올바른 고정 문자열이 나오는지 확인. **재인덱싱 후 클리어** 검증: 한 번 FAILED로 만든 뒤 성공하는 소스로 재시도하면 `errorMessage`가 `null`로 돌아오는지.
2. **`IndexingFailureMessagesTest`(신규, 순수 단위 테스트, Mockito 불필요)** — 각 패턴 문자열/대소문자 혼합/원인 체인 깊이(직접 원인 vs 3단계 아래 원인)에서 올바른 매핑, 미매칭 폴백, 500자 truncate 동작. **보안 회귀 테스트**: 반환값이 입력 예외 메시지의 부분 문자열을 포함하지 않는지(`assertThat(result).doesNotContain(originalMessage 일부, tempDirPath 등)`) — 이 항목이 §④ 위험의 회귀 방지선.
3. **`SourceFileRepositoryTest`/`FileSummaryRepositoryTest`/`CodeChunkRepositoryTest`/`LlmCallLogRepositoryTest`(기존 Testcontainers 스위트에 메서드 추가)** — 신규 count/max 쿼리 각각: 레포 격리(다른 레포 데이터 안 섞이는지), 빈 상태(0 반환, `MAX`는 `null` 반환하는지 — `Optional<OffsetDateTime>`), 부분 진행 상태(일부만 임베딩된 경우 `chunksEmbedded < chunksTotal`).
4. **`IndexingProgressServiceTest`(신규, 단위 테스트, Mockito)** — phase 휴리스틱 5분기 전부(COLLECTING/SUMMARIZING/EMBEDDING/FINALIZING/status≠INDEXING→null) 표 기반 테스트.
5. **`RepositoryControllerTest`(기존 파일 확장)** — `GET /repositories/{id}/progress` 200 + 필드 존재, 존재하지 않는 id → 404. `GET /repositories/{id}` 응답에 `errorMessage` 필드가 (FAILED 아닌 정상 케이스에서) `null`로 나오는지.
6. **회귀**: `./gradlew test` 전체 그린 — 필수(CLAUDE.md §2).

### 프론트 (Vitest)

1. `RepositoryDetailPage.test.tsx`(기존 확장) — `status: 'FAILED', errorMessage: '...'` 픽스처로 `ErrorState` 렌더 확인(텍스트 매칭). `errorMessage: null`일 때 폴백 문구 확인.
2. INDEXING 픽스처 + `getRepositoryProgress` 목 응답으로 "요약 N개 완료 · 임베딩 Y/Z" 텍스트, `lastActivityAt` 유무에 따른 "X초 전"/"아직 첫 호출 전" 분기, 스피너 요소 존재 확인.
3. `usePolling`이 이미 커버된 훅이므로 재검증 불필요 — 두 번째 폴링 대상(progress)이 같은 `enabled`(=isPolling) 조건을 공유하는지만 컴포넌트 레벨에서 확인.

## ⑦ 구현 스케치 (코드 아님 — 파일 목록·시그니처 계획)

```
src/main/resources/db/migration/
  V5__add_repository_error_message.sql   # ALTER TABLE repository ADD COLUMN error_message VARCHAR(500)

src/main/java/com/codelearn/
  domain/
    Repository.java                       # + errorMessage 필드/getter/setter
  service/
    IndexingFailureMessages.java          # 신규, static forFailure(Throwable) -> String (고정 문자열만 리턴)
    IndexingService.java                  # 파이프라인 catch에서 setErrorMessage(...) 추가,
                                           #   시작 시 setErrorMessage(null) 추가 (기존 redundant 플립 지점)
    IndexingReservationWriter.java        # reserve()에서 setErrorMessage(null) 추가
    IndexingProgressService.java          # 신규 — buildProgress(Long repositoryId) -> IndexingProgressResponse
                                           #   (phase 휴리스틱 계산 포함, 컨트롤러엔 로직 없음 — CostReportService와 같은 배치)
  repository/
    SourceFileRepository.java             # + countByRepositoryId(Long) (파생 메서드)
    FileSummaryRepository.java            # + countByRepositoryId(Long) (@Query, sourceFile.repository.id 조인)
    CodeChunkRepository.java              # + countByRepositoryId(Long), countEmbeddedByRepositoryId(Long) (@Query)
    LlmCallLogRepository.java             # + findMaxCreatedAtByRepositoryId(Long) -> Optional<OffsetDateTime>
  web/
    RepositoryController.java             # + GET /repositories/{id}/progress ; toResponse에 errorMessage 추가
    dto/
      RepositoryResponse.java             # + errorMessage 필드
      IndexingProgressResponse.java       # 신규 record

frontend/src/
  api/
    types.ts                              # RepositoryResponse + errorMessage; 신규 IndexingProgressResponse
    repositories.ts                       # + getRepositoryProgress(id)
  pages/
    RepositoryDetailPage.tsx              # FAILED -> ErrorState 재사용, INDEXING -> 진행률+하트비트+스피너 폴링 추가
    RepositoryDetailPage.module.css       # + 스피너 keyframes 클래스 1개
    RepositoryListPage.tsx                # (선택) FAILED 행에 1줄 요약
```

구현 단계에서 새로 만드는 파일은 `IndexingFailureMessages`/`IndexingProgressService`/`IndexingProgressResponse` 3개뿐이고, 나머지는 전부 기존 파일에 메서드/필드 추가 — 오버엔지니어링 없이 이번 슬라이스 범위(FAILED 사유 + INDEXING 진행률) 밖의 파일은 건드리지 않는다.

## 구현 로그 (사후, 2026-07-21)

1. **최종 채택**: 설계대로 구현. 단 **마이그레이션은 V5→V7로 정정** — 설계 초안 작성 시점 이후 V5(`repo_feature`)·V6(`features_extracted_at`)가 이미 다른 슬라이스에서 선점되어 있어, `error_message` 컬럼 추가는 `V7__add_repository_error_message.sql`로 넘버링했다(`ALTER TABLE repository ADD COLUMN error_message VARCHAR(500)`, nullable, 백필 없음). 실패 사유는 설계대로 `IndexingFailureMessages`가 고정 한국어 문자열만 리턴하는 정제 계층으로 분리하고(원문 예외 메시지·경로는 절대 리턴값에 보간하지 않음), 로그(`log.warn`)엔 원본을 그대로 남기는 이원화를 지켰다. `repository.error_message` 컬럼은 인덱싱 시작·재예약 시점에 클리어하고 파이프라인 실패 시점에만 세팅한다. `/repositories/{id}/progress`는 쿼리 6개 고정(존재 확인 1 + 집계 5), phase는 5분기 휴리스틱, 퍼센트/분모 필드는 설계대로 만들지 않았다. 프론트는 FAILED에 기존 `ErrorState` 재사용, INDEXING에 진행률 텍스트·하트비트·순수 CSS 스피너를 추가했다. 신규 의존성·신규 LLM 호출 0, 인덱싱 파이프라인 로직은 무변경.
2. **실검증(브라우저)**: 존재하지 않는 레포 URL로 인덱싱을 트리거해 실제로 `FAILED` 상태를 만들고, 화면에 "오류: Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)"라는 정제된 문구만 표시됨을 확인했다(임시 디렉토리 경로·원본 stderr 등 유출 없음). git clone 실패는 LLM 호출 이전 단계라 이 검증 자체의 토큰 비용은 0.
3. **리뷰/QA 확정 사항**: 리뷰가 `GitCloneSource`의 clone 실패 stderr 원문(서버 임시 경로를 포함할 수 있음)이 예외 메시지에 실제로 섞여 들어옴을 코드 추적으로 확인 — 설계가 §④에서 우려했던 유출 위협이 이론이 아니라 실재하는 경로였고, `IndexingFailureMessages`의 "키워드 매칭 → 고정 상수" 구조가 이를 정확히 차단함을 보안 회귀 테스트 2건(원본 메시지 부분 문자열 미포함, 서버 임시 경로 미포함)으로 확정했다. QA가 이후 감사에서 커버리지 갭 7건을 추가로 메꿨다(단독 키워드 매칭 케이스, phase 계산에서 `status`가 null인 경우의 FAILED/PENDING 분기, 목록 응답의 `errorMessage` 필드, 프론트 XSS 비회귀 확인, PENDING 상태 폴링 동작). 최종 `./gradlew test` 337개, `npm test` 85개 전부 그린.
4. **운영 메모(재발 방지)**: 샌드박스 환경에서 Gradle을 병렬 워커로 실행하면 실제 테스트 결과와 무관하게 JUnit XML 리포트 writer 단계에서 `Buffer underflow`/`EOFException`류 오류로 빌드가 실패한 것처럼 보이는 아티팩트가 발생했다(리뷰·QA 양쪽에서 재현·확인). `--max-workers=1`로 실행하면 정상적으로 `BUILD SUCCESSFUL`이 나온다 — 이 증상을 향후 "테스트 실패"로 오판하지 말 것.
5. **유보(backlog로 이관)**: 다음은 이번 슬라이스 범위 밖으로 유보하고 `docs/backlog.md`에 신규 항목으로 보강했다 — `RepositoryListPage`의 FAILED 행 1줄 요약(설계에서 이미 "선택 사항"으로 명시, 미구현 상태 유지 — **2026-07-22 후속 슬라이스에서 완료, §6 참고**), 상시(always-on) JaCoCo 커버리지 태스크 도입(신규 Gradle 플러그인이라 별도 승인 필요), 두 폴링 타이머(`repoState`/`progressState`)의 위상차(리뷰에서 미약 등급, 기능 결함 아님).

## 구현 로그 추가분 — `RepositoryListPage` FAILED 행 1줄 요약 (2026-07-22)

§②C가 "선택 사항"으로 권고만 하고 미뤄뒀던 목록 화면 슬라이스. 스펙이 이미 정해져 있는 작은 프론트 전용 변경이라 별도 design 문서 없이 여기 addendum으로 남긴다.

- **구현**: `RepositoryListPage.tsx`의 identifier 셀에 `repo.status === 'FAILED' && repo.errorMessage`일 때만 `<div className={styles.errorSubtext} title={repo.errorMessage}>`를 추가 렌더 — 리액트 기본 텍스트 바인딩이라 `dangerouslySetInnerHTML` 없이 XSS 안전. `errorMessage`가 null(=FAILED 아님)이면 아무것도 렌더하지 않아 다른 상태 행은 기존과 동일. 행 클릭→상세 이동(`styles.row` onClick)은 그대로 유지 — 서브텍스트가 별도 클릭 핸들러를 갖지 않으므로 이벤트 버블링으로 자연히 상속됨.
- **CSS**: `RepositoryListPage.module.css`에 `.errorSubtext` 1개 추가(`color: var(--color-danger)`, `font-size: 0.75rem`, `overflow: hidden` + `text-overflow: ellipsis` + `white-space: nowrap`, `max-width: 28rem`). `--color-danger`는 `index.css`가 이미 라이트/다크 두 톤을 정의해 두고 있어 별도 `prefers-color-scheme` 분기 불필요. 좁은 화면(≤600px, 기존 카드형 반응형 분기)에서도 `width: 100%`로 컬럼 폭에 맞춰 줄어듦.
- **테스트(`RepositoryListPage.test.tsx`, 실제 렌더 확장)**: (a) FAILED 행에 `errorMessage` 텍스트 렌더, (b) READY/INDEXING/PENDING 3개 상태 모두 실패 사유 미표시(`errorMessage: null` 픽스처, `queryByTitle` 부재로 검증), (c) 매우 긴 `errorMessage`도 DOM엔 전문이 그대로 존재(ellipsis는 CSS 전용, 텍스트 잘림 아님), (d) FAILED 행 클릭 시에도 기존과 동일하게 상세 페이지로 라우팅(실제 `<Routes>`로 렌더해 목적지 텍스트 확인 — 회귀 없음).
- **결과**: `npx vitest run` 102/102 그린(신규 4건 포함), `npx tsc --noEmit` 0, `npm run build` 성공. 신규 의존성 0, 백엔드 변경 0, 신규 LLM 호출 0.
- **backlog 갱신**: "RepositoryListPage FAILED 행 1줄 요약 미구현" 항목 완료 처리(`docs/backlog.md`).
