# 인덱싱 UX 개선 — 비용 카드 갱신 버그 + 실시간 경과 시간 (설계)

design + 구현 함께 진행하는 슬라이스(스코프가 명확한 dogfooding 발견 2건). Phase 0 Week 6 "안정화"
연장선. 현재 main HEAD `89184e3` 기준. 커밋·푸시 금지.

## ① 기능

실사용(dogfooding) 중 발견한 두 UX 갭:

1. **비용 카드가 인덱싱 완료 후 갱신 안 됨** — `RepositoryDetailPage`의 `costState`는 마운트 시
   1회만 fetch된다(`useFetch(() => getRepositoryCost(id), [id])` — deps가 `id`뿐이라 인덱싱이
   PENDING→INDEXING→READY로 바뀌어도 재실행 안 됨). 인덱싱이 끝나 새 `llm_call_log` 행이 쌓여도
   화면은 새로고침 전까지 인덱싱 시작 전 비용(대개 $0 또는 이전 값)을 계속 보여준다.
2. **인덱싱 중 살아있는지/얼마나 걸렸는지 알 수 없음** — 기존 week6-indexing-status.md 슬라이스가
   4초 폴링 해상도의 "마지막 활동: N초 전" 하트비트는 이미 만들어 뒀지만, "지금까지 총 얼마나
   걸렸는지"(경과 시간)는 없다. 사용자가 명시적으로 확정: **ETA(예상 완료 시각)는 넣지 않는다** —
   인덱싱 초반에는 전체 파일 수 자체가 미확정이라(`IndexingProgressResponse`가 분모 없는 설계인
   이유와 동일, week6-indexing-status.md §②B) ETA를 계산해도 신뢰도가 낮고, 프로젝트 원칙상
   "가짜 숫자를 보여주지 않는다"에 위배된다. **경과 시간만** 보여준다.

**신규 LLM 호출 0.** 둘 다 기존 데이터 재조합(비용) 또는 순수 시각 계산(경과 시간)이다.

## ② 고른 방법

### A. 비용 카드 버그 수정 — "폴링이 멈추는 순간 1회 refetch"

`isPolling`(`status === 'PENDING' || status === 'INDEXING'`)이 `true → false`로 전이하는
순간(=인덱싱이 방금 끝났다는 신호, READY든 FAILED든)에 `costState.refetch()`와
`materialsState.refetch()`를 각 1회 호출한다. `useRef`로 이전 렌더의 `isPolling` 값을 들고 있다가
`useEffect([isPolling])` 안에서 `prevIsPolling.current === true && isPolling === false`일 때만
refetch를 트리거하고, 매 렌더 끝에 `prevIsPolling.current = isPolling`으로 갱신한다.

```
const prevIsPolling = useRef(isPolling);
useEffect(() => {
  if (prevIsPolling.current && !isPolling) {
    costState.refetch();
    materialsState.refetch();
  }
  prevIsPolling.current = isPolling;
}, [isPolling]);
```

`refetch`는 `useFetch`가 `useCallback`으로 안정된 참조를 주므로(`useFetch.ts:54`) effect의 deps에
넣지 않아도 안전하다(넣으면 오히려 최신 클로저를 강제하려다 규칙만 복잡해짐 — 기존 관례상 다른
`usePolling` 호출부도 `callback`을 ref로만 참조하고 deps에 안 넣는 패턴을 그대로 따른다).
`materialsState`도 같이 refetch하는 이유: 인덱싱 자체는 학습자료를 만들지 않지만, "폴링 종료"
시점에 자료 목록도 최신으로 맞춰두면 이후 별도 버그 리포트를 막을 수 있고 비용은 GET 1회뿐이라
무시 가능 — 사용자 지시에 이미 "materialsState.refetch()도" 명시돼 있음.

### B. 실시간 경과 시간

**백엔드**: 인덱싱 "시작 시각"이 지금 DB에 없다. `createdAt`은 레포 최초 등록 시각(재인덱싱 때
안 바뀜), `updatedAt`은 인덱싱 중 계속 바뀌는 아무 필드 변경에도 갱신되는 범용 타임스탬프라
"이번 인덱싱 런이 언제 시작했는지"를 안정적으로 담지 못한다. → 신규 컬럼
`repository.indexing_started_at` (nullable `TIMESTAMPTZ`).

- `V8__add_indexing_started_at.sql`: `ALTER TABLE repository ADD COLUMN indexing_started_at TIMESTAMPTZ;`
  기존 V1~V7과 동일 패턴, 백필 없음(기존 행은 NULL로 남고, 다음 재인덱싱부터 채워짐).
- `Repository` 엔티티에 `indexingStartedAt`(`OffsetDateTime`) 필드 + getter/setter, 컬럼명
  `indexing_started_at`.
- **기록 지점**: `IndexingReservationWriter.reserve()` — 이미 이 메서드가 "이번 요청이 실제로
  인덱싱을 시작시키는" 유일한 커밋 지점이고(REST 트리거의 경우), `errorMessage` 클리어도 여기서
  한다(week6-indexing-status.md §②A 패턴 그대로 따름). `repository.setStatus(INDEXING)`과 같은
  트랜잭션에서 `repository.setIndexingStartedAt(OffsetDateTime.now())`를 설정 — **매 예약(재인덱싱
  포함)마다 갱신**이 맞다: "이번 인덱싱이 언제 시작했는지"를 묻는 필드지 "역대 최초 인덱싱
  시각"이 아니므로.
  - `IndexingService.indexRepository`의 자체 redundant 플립(§②A가 `errorMessage`에도 적용한 이중
    방어 지점, `IndexingService.java:113-119`)에는 **이번 슬라이스에서 손대지 않는다** — 정상
    REST 경로는 항상 `IndexingReservationWriter.reserve()`를 먼저 거치므로 이 필드는 이미
    채워져 있고, 그 redundant 플립은 이름 그대로 상태만 다시 맞추는 자리라 `indexingStartedAt`을
    거기서도 덮어쓰면 오히려 "reserve 시점"이 아니라 "IndexingService 진입 시점"으로 의미가
    흔들린다. 테스트가 `IndexingService`를 `reserve()` 없이 직접 호출하는 경우
    `indexingStartedAt`은 `null`로 남는데, 이 필드는 프론트 표시 전용(non-critical)이라 null이면
    그냥 경과 시간을 안 보여줄 뿐 — 오버엔지니어링을 피하려 범위를 사용자 지시 그대로 좁게 잡는다.
- `IndexingProgressResponse`에 `indexingStartedAt`(`OffsetDateTime`, nullable) 필드 추가.
  `IndexingProgressService.buildProgress`가 이미 `findById`로 `Repository`를 읽고 있으므로
  거기서 `repository.getIndexingStartedAt()`을 그대로 실어 보낸다 — **추가 쿼리 0개**, 기존
  "쿼리 6개 고정" 불변식 유지.

**프론트** (`RepositoryDetailPage.tsx`):
- `api/types.ts`의 `IndexingProgressResponse`에 `indexingStartedAt: string | null` 추가.
- **1초 ticker**: `isPolling`인 동안만 도는 `useState<number>`(현재시각, ms) +
  `useEffect(() => { if (!isPolling) return; const id = setInterval(() => setNow(Date.now()), 1000); return () => clearInterval(id); }, [isPolling])`.
  기존 하트비트(`formatHeartbeat`)가 "4초 폴링 해상도로 충분, 1초 타이머는 오버엔지니어링"이라고
  기각했던 것(week6-indexing-status.md §③.7)과 **표면적으로 모순돼 보이지만 목적이 다르다**:
  하트비트는 "살아있는가"(대략적 신호로 충분)를 보여주고, 이번 기능은 "정확히 몇 분 몇 초
  지났는가"(사용자가 이번에 명시적으로 재확정한 요구)를 보여준다 — 후자는 4초 단위로 뚝뚝
  끊기면 "실시간"이라는 요구 자체를 만족 못 한다. 별도 상태(`now`) 하나만 추가하고, 기존
  4초 폴링(`progressState`/`repoState`)은 손대지 않는다 — ticker는 순수 프레젠테이션(리렌더
  트리거)이지 네트워크 요청이 아니므로 폴링 부하와 무관.
  `formatElapsed(startedAt, now)` 헬퍼: `startedAt`이 null이면 문구 자체를 생략(레거시 행,
  이번 슬라이스 전에 이미 INDEXING이던 레포).
- **phase 한국어 라벨**: `PHASE_LABELS` 맵(`COLLECTING→'수집'`, `SUMMARIZING→'요약'`,
  `EMBEDDING→'임베딩'`, `FINALIZING→'마무리'`) 하나 추가, `progress.phase`를 그대로 문자열
  결합하던 기존 자리에 라벨을 얹는다. 기존 "파일 요약 N개 완료 · 임베딩 X/Y" 문구는 그대로 두고
  그 앞에 `[단계] · 경과 Xm Ys`를 붙이는 형태로 합성 — 기존 테스트가 매칭하는
  정규식(`/파일 요약 12개 완료 · 임베딩 15\/40/`)이 부분 매칭이라 앞에 텍스트가 붙어도 깨지지
  않는다(직접 확인 필요, §⑥ 테스트에서 회귀 확인).
- **READY 이후 소요 시간 표시(§⑦에서 기각, 생략)**.

## ③ 대안과 기각 이유

1. **cost도 progress처럼 4초 폴링** — 기각: 인덱싱 중엔 비용이 실시간으로 안 바뀌어도(파일별
   Haiku 호출마다 매번 새 비용이 쌓이긴 하지만, "인덱싱 중 비용 실시간 추적"은 이번 요청 범위
   밖) 상관없다는 게 사용자 확정 사항 — "완료 시 1회가 더 가볍다"고 이미 명시. 4초마다 GET을
   추가하면 요청 수가 배로 늘고(이미 `repoState`+`progressState` 2개가 돌고 있음), 정작 필요한
   시점은 "완료 직후 딱 한 번"뿐이라 실익이 없다.
2. **ETA 계산(수집 완료 후 파일당 평균 소요 × 남은 파일 수)** — 기각(사용자 명시): 인덱싱 초반
   파일 수 자체가 미확정(`IndexingProgressResponse`가 애초에 분모 없는 설계, 위 §① 인용)이라
   ETA가 부정확할 수밖에 없고, "가짜 숫자를 보여주지 않는다"는 프로젝트 원칙과 충돌. 다만
   나중(수집 완료 후 대략치 정도는 재검토 여지 있음)을 위해 `docs/backlog.md`에 후보로 남긴다.
3. **`indexingStartedAt`을 `RepositoryResponse`(목록/상세 기본 응답)에도 노출해 READY 후 "소요
   시간" 표시** — 기각(과함): `RepositoryResponse`는 기존 설계가 "얇은 프로젝션" 불변식으로 이미
   못박아 둔 계약이고(week6-indexing-status.md §③.3), 이번 요청 원문도 "과하면 생략"이라 명시.
   경과 실시간(진행 중)이 핵심 요구고, 완료 후 요약은 부가 기능이라 이번 슬라이스에서는 만들지
   않는다 — 필요해지면 별도 작은 슬라이스로.
4. **`updatedAt`을 그대로 "시작 시각"으로 재활용** — 기각: `@UpdateTimestamp`는 인덱싱 파이프라인
   내내 다른 필드 저장(`processFile`마다의 `source_file`/`file_summary` 저장 등, 단 이들은
   `Repository` 엔티티 자체가 아니라 자식 엔티티 저장이므로 실제로는 `Repository.updatedAt`
   자체는 `reserve()`/상태 플립 시점에만 바뀜)에 걸쳐 있어 "인덱싱 시작"이라는 의미를 명시적으로
   보장하지 않는다 — 신규 컬럼으로 의도를 명확히 하는 편이 이후 로직이 실수로 `updatedAt`을
   다른 목적(예: "마지막 활동" 대체)으로 재해석하는 사고를 막는다. 컬럼 하나 추가 비용이 낮다는
   판단(week6-indexing-status.md가 `error_message`에 이미 적용한 것과 같은 판단 기준).

## ④ 위험과 비용 영향

- **신규 LLM 호출: 0.**
- **신규 의존성: 0.** 스키마 변경은 있음(V8 컬럼 추가) — Flyway 마이그레이션이라 새 의존성이
  아니라 기존 패턴의 반복.
- **비용 refetch 무한루프 위험** — `useEffect`가 `isPolling`을 deps로 갖고, `refetch()`가 호출한
  `setRefetchToken`이 `costState`/`materialsState`의 내부 state만 바꿀 뿐 `isPolling`(즉
  `repoState.data?.status`에서 파생)에는 영향을 주지 않으므로 이 effect가 재실행되지 않는다 —
  `costState.refetch`/`materialsState.refetch` 자체를 deps에 넣지 않는 것도 이 루프를 막는
  핵심(둘 다 `useCallback`으로 안정 참조이긴 하지만, 명시적으로 배제해 실수로 다른 값이 끼어들
  여지를 없앤다). `prevIsPolling` ref는 렌더마다 최신값으로 갱신되므로 같은 전이를 두 번 감지할
  일도 없다(다음 INDEXING 사이클이 시작해 다시 `false→true→false`를 거쳐야 재발생).
- **ticker 누수** — `setInterval`이 `isPolling`이 꺼지는 순간(effect cleanup, `isPolling`이
  deps라 재실행되며 이전 interval을 정리) 또는 컴포넌트 언마운트 시 항상 `clearInterval`된다 —
  기존 `usePolling` 훅과 동일한 cleanup 패턴을 새 `useEffect`에도 그대로 적용.
- **1초 ticker의 리렌더 비용** — INDEXING 상태에서만 돌고(READY/FAILED에서는 꺼짐), 리렌더
  대상은 이 페이지 하나뿐(전역 상태 아님) — v0 단일 사용자 규모에서 무시 가능. 상태 갱신은
  `now`(숫자 하나)뿐이라 다른 fetch를 트리거하지 않는다(진짜 위험은 "1초마다 API 호출"인데
  이건 없음).
- **동시성** — `indexingStartedAt` 쓰기는 기존 `reserve()`의 같은 트랜잭션·같은 `save()` 호출에
  얹을 뿐이라 신규 동시성 경로 없음(그 메서드의 기존 TOCTOU 잔여 위험은 이번 변경으로 늘거나
  줄지 않음, week6-indexing-status.md §④와 동일 판단).
- **레거시 데이터** — 이 슬라이스 배포 전부터 이미 INDEXING 상태이던 레포(있다면)는
  `indexingStartedAt`이 `null`인 채로 재예약 전까지 남는다 — 프론트는 null을 "경과 시간 표시
  생략"으로 처리해 깨지지 않는다(크래시·NaN 노출 없음).

## ⑤ 신규 의존성

없음. Flyway 마이그레이션 1개(V8), 기존 React/Vitest/JPA 스택만 사용.

## ⑥ 테스트 계획 (실토큰 0)

### 백엔드
1. `IndexingReservationWriterTest` 확장 — `reserve()` 호출 후 `indexingStartedAt`이 non-null로
   기록되는지(신규 레포/기존 READY/기존 FAILED 3가지 기존 케이스 각각), 재예약 시 값이 갱신되는지
   (첫 reserve 후 짧게 대기 없이 두 번째 reserve를 호출해 두 타임스탬프가 다르거나 최소
   "두 번째 호출도 non-null"임을 확인 — 시계 해상도 문제를 피하려 `isAfterOrEqualTo` 사용).
2. `IndexingProgressServiceTest` 확장 — `stubRepository`에 `indexingStartedAt` 설정 옵션을
   추가해, 응답 DTO가 그 값을 그대로 통과시키는지(null/non-null 둘 다) 확인.
3. `RepositoryControllerTest`의 두 `new IndexingProgressResponse(...)` 생성 호출부를 신규 필드
   포함하도록 수정(레코드 필드 추가라 컴파일 에러 방지 차원에서 필수) + `indexingStartedAt`
   JSON 필드 존재/null 검증 케이스 추가.
4. Testcontainers로 V8 마이그레이션이 실제 적용되는지는 기존 스위트(모든 `@SpringBootTest` +
   `TestcontainersConfiguration`)가 Flyway를 매번 돌리므로 별도 마이그레이션 전용 테스트 불필요
   — 기존 방식 그대로(V1~V7도 전용 테스트가 없음).
5. 회귀: `./gradlew test --max-workers=1` 전체 그린.

### 프론트 (Vitest)
1. **비용 refetch**: `isPolling`이 `true→false`로 바뀌는 시나리오(가짜 타이머로 폴링 상태를
   INDEXING→READY로 전환)에서 `getRepositoryCost`/`listMaterials`가 초기 1회 + 전이 시 1회 = 정확히
   2회 호출되는지(mock 호출 횟수 단언). 처음부터 READY인 경우(전이 없음)는 1회만 호출되는지
   (회귀 방지 — 무한루프였다면 이 케이스에서 호출 수가 계속 늘어남을 잡아낸다).
2. **경과 타이머**: `indexingStartedAt`이 있는 INDEXING 픽스처 + 가짜 시계로 1초씩 진행시키며
   "경과 Xm Ys" 텍스트가 갱신되는지. `indexingStartedAt`이 null이면 경과 문구가 아예 없는지.
3. **phase 라벨**: `phase: 'SUMMARIZING'` 등 4가지 값 각각 한국어 라벨("요약" 등)이 렌더되는지.
4. **ticker 정리**: 언마운트 시/`READY`로 전이 시 이후 `setInterval` 틱이 더 이상 리렌더를
   유발하지 않는지(간접적으로 — 언마운트 후 타이머를 진행시켜도 에러 없이 통과하는 것으로 충분,
   기존 `usePolling` 언마운트 테스트와 같은 패턴).
5. READY 상태에서는 경과 문구가 전혀 렌더되지 않는지(§③.3에서 기각한 "소요 시간 표시"가 실수로
   같이 들어가지 않았는지 확인하는 회귀 테스트 역할도 겸함).
6. 기존 폴링/하트비트/스피너 테스트 전부 회귀 없이 통과.
7. 최종: `cd frontend && npx vitest run` 전부 그린 + `npx tsc --noEmit` 0 + `npm run build` 성공.

## ⑦ 구현 스케치

```
src/main/resources/db/migration/
  V8__add_indexing_started_at.sql        # ALTER TABLE repository ADD COLUMN indexing_started_at TIMESTAMPTZ

src/main/java/com/codelearn/
  domain/Repository.java                  # + indexingStartedAt 필드/getter/setter
  service/IndexingReservationWriter.java  # reserve()에서 setIndexingStartedAt(OffsetDateTime.now())
  service/IndexingProgressService.java    # buildProgress에서 repository.getIndexingStartedAt() 실어보냄
  web/dto/IndexingProgressResponse.java   # + indexingStartedAt 필드

frontend/src/
  api/types.ts                            # IndexingProgressResponse + indexingStartedAt
  pages/RepositoryDetailPage.tsx          # 비용 refetch 전이 감지, 1초 ticker, phase 라벨, 경과 텍스트
```

수정 파일은 위 8개뿐 — 이번 슬라이스 범위(비용 버그 + 경과 시간) 밖은 건드리지 않는다.

## 구현 로그 (사후, 2026-07-22)

1. **최종 채택**: 설계대로 구현, 이탈 없음.
   - 비용 카드 버그: `RepositoryDetailPage.tsx`에 `prevIsPolling`(`useRef`) + `useEffect([isPolling])`
     조합으로 `true→false` 전이 시에만 `costState.refetch()`/`materialsState.refetch()`를 1회씩
     호출. `refetch`는 deps에서 의도적으로 제외(§④의 무한루프 우려에 대한 실제 방어).
   - 백엔드: `V8__add_indexing_started_at.sql`(`ALTER TABLE repository ADD COLUMN
     indexing_started_at TIMESTAMPTZ`, nullable, 백필 없음) + `Repository.indexingStartedAt`
     필드/getter/setter + `IndexingReservationWriter.reserve()`에서 `setIndexingStartedAt(OffsetDateTime.now())`
     (기존 `setErrorMessage(null)`과 같은 트랜잭션·같은 `save()`) + `IndexingProgressResponse`에
     필드 추가(레코드라 필드 추가 시 기존 두 테스트의 위치 기반 생성자 호출부도 함께 수정) +
     `IndexingProgressService.buildProgress`가 이미 읽은 `repository`에서 그대로 실어보냄(추가
     쿼리 0, 기존 "쿼리 6개 고정" 불변식 유지). `IndexingService`의 자체 redundant 플립 지점은
     설계대로 손대지 않음(REST 경로는 항상 `reserve()`를 먼저 거침).
   - 프론트: `PHASE_LABELS` 맵으로 phase 4종 한국어 라벨, `formatElapsed(startedAt, nowMs)` +
     1초 `setInterval`(`isPolling`일 때만, cleanup 포함) ticker로 실시간 "경과 Xm Ys" 렌더. 기존
     "파일 요약 N개 완료 · 임베딩 X/Y" 문구 앞에 `[단계] · 경과 Xm Ys ·`를 합성 — 기존 정규식
     기반 텍스트 매칭 테스트가 부분 매칭이라 회귀 없이 그대로 통과함을 확인. READY 이후 소요
     시간 표시(§③.3)는 설계대로 생략.
2. **테스트**: 백엔드 신규 6건(`IndexingReservationWriterTest` 2 — 신규 예약 시 기록, 재예약 시
   갱신; `IndexingProgressServiceTest` 2 — 값 통과 null/non-null; `RepositoryControllerTest` 기존
   2건 확장 — `indexingStartedAt` JSON 필드 존재/부재), 프론트 신규 10건(`RepositoryDetailPage.test.tsx`
   — 비용/자료 refetch 전이 3건[정상 전이·전이 없음·FAILED 전이도 포함], 경과 타이머 실시간 갱신·
   phase 라벨 4종·`indexingStartedAt` null 시 미표시·READY에서 미표시+ticker 무해 확인 3건).
   `./gradlew test --max-workers=1` **453개** 전부 그린(신규 6 포함). `cd frontend && npx vitest run`
   **140개** 전부 그린(신규 10 포함, 기존 130 회귀 없음). `npx tsc --noEmit` 0 에러, `npm run build`
   성공.
3. **신규 의존성 0, 신규 LLM 호출 0.** 스키마 변경 1건(V8 — 컬럼 추가, 마이그레이션이라 승인
   불필요 범주로 명시된 대로 처리).
4. **backlog 갱신**: "인덱싱 ETA" 후보를 `docs/backlog.md`에 신규 섹션으로 추가(수집 완료 후
   대략치 정도는 재검토 여지가 있다는 단서와 함께, 착수 조건 명시).
5. **커밋/푸시**: 하지 않음 — 사용자 지시대로 이번 슬라이스는 코드·문서만, 형상관리는
   agent-b-reviewer 리뷰 이후 별도 승인 절차.
