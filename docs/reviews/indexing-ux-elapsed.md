# 인덱싱 UX 개선(비용 카드 새로고침 + 실시간 경과 시간) — 리뷰 보고서

리뷰 대상: main `89184e3` 위 미커밋 워킹트리 diff. 설계 로그: `docs/design/indexing-ux-elapsed.md`.
범위: 백엔드 `V8` 마이그레이션 + `Repository`/`IndexingReservationWriter`/`IndexingProgressService`/
`IndexingProgressResponse`, 프론트 `RepositoryDetailPage.tsx`/`api/types.ts`, `docs/backlog.md` 갱신.

## 1. 코드 워크스루 및 동작 예측

### 백엔드 — `indexingStartedAt`
- `V8__add_indexing_started_at.sql`: `ALTER TABLE repository ADD COLUMN indexing_started_at
  TIMESTAMPTZ` — nullable, 백필 없음. V1~V7과 형식·네이밍 일관. **판정: 문제 없음.**
- `IndexingReservationWriter.reserve()`: `setStatus(INDEXING)`·`setErrorMessage(null)`과 같은
  트랜잭션·같은 `save()` 호출에 `setIndexingStartedAt(OffsetDateTime.now())`를 얹음 — 신규 예약뿐
  아니라 **재인덱싱(reindex)마다 갱신**됨을 `reservingAnExistingRepositoryAgainRefreshesIndexingStartedAt`
  테스트로 직접 확인(READY→재예약 후 `isAfter(firstStartedAt)` 단언). `IndexingService`의 자체
  redundant 상태 플립 지점은 설계대로 손대지 않음 — REST 정상 경로는 항상 `reserve()`를 먼저
  거치므로 이 필드는 이미 채워져 있고, 우회 경로(테스트가 `IndexingService`를 직접 호출하는 경우)만
  `null`로 남는데 표시 전용 필드라 안전. **판정: 요구사항대로 정확. 문제 없음.**
- `IndexingProgressService.buildProgress()`: 이미 읽은 `repository`에서 `getIndexingStartedAt()`을
  그대로 실어보냄 — 신규 쿼리 0, 기존 "쿼리 6개 고정" 불변식 유지 확인(코드에 신규 리포지토리
  호출 없음). `phase`는 `status == INDEXING`일 때만 계산되지만, **`indexingStartedAt`은 status와
  무관하게 항상 노출**된다(널이 아니면 READY/FAILED에서도 그대로 나감) — 마지막 인덱싱 런의
  타임스탬프가 완료 후에도 API 응답에 남는 셈. 이번 슬라이스의 유일한 소비자인 프론트는
  `isPolling`(=PENDING/INDEXING) 블록 안에서만 이 필드를 렌더링하므로 사용자에게 노출되는 문제는
  없음 — 다만 이 API를 직접 두드리는 향후 소비자(스크립트·다른 프론트) 입장에선 "언제 시작했는지"
  필드가 완료된 레포에도 값을 갖고 있어 의미가 다소 모호할 수 있음. **판정: 미약(minor)** —
  차단 아님, 필요 시 "status==INDEXING일 때만 값 노출"로 좁히는 걸 백로그 후보로 남길 만함.
- `IndexingProgressResponse`/`RepositoryControllerTest`: 레코드 필드 추가에 따른 두 생성자 호출부
  수정 확인, JSON 존재/부재(null) 케이스 모두 테스트로 커버. **판정: 문제 없음.**

### 프론트 — 비용/자료 refetch (핵심)
- `prevIsPolling = useRef(isPolling)` 초기값은 마운트 시점의 `isPolling`인데, `repoState.data`가
  아직 `null`(첫 fetch 전)이라 `isPolling`은 항상 `false`로 시작함 — 초기 마운트에서 오발동
  가능성 없음을 코드로 확인(`isReady`/`isPolling` 모두 옵셔널 체이닝 후 기본 `false`).
- `useEffect(() => { if (prev && !isPolling) { refetch×2 } prev.current = isPolling }, [isPolling])`:
  `refetch`는 `useFetch`의 `useCallback([])`로 안정 참조이고 의도적으로 deps에서 제외됨(주석·
  설계 §④ 모두 명시) — `refetch()` 호출은 `costState`/`materialsState`의 내부 `refetchToken`만
  바꿀 뿐 `repoState.data?.status`(=`isPolling`의 소스)에는 영향을 주지 않으므로 이 effect가
  스스로를 재트리거할 경로가 없음. 실제로 신규 테스트 `advanceTimersByTimeAsync(20000)` 이후에도
  호출 횟수가 2회에서 멈추는 것으로 무한루프 없음을 런타임으로 실증. **판정: 정확, 문제 없음.**
- `true→false` 전이는 `status`가 READY든 FAILED든 동일하게 감지됨 — FAILED 케이스 전용 테스트로
  확인. FAILED에서의 refetch는 "실패해도 비용은 이미 발생했을 수 있으니 최신화"라는 점에서 무해하고
  오히려 맞는 동작. **판정: 문제 없음.**
- 처음부터 READY로 로드되는 경우(전이 없음) 추가 refetch가 없음을 별도 테스트로 확인 — 회귀 방지용
  케이스가 실제로 존재. **판정: 문제 없음.**

### 프론트 — 1초 ticker (누수 점검)
- `useEffect(() => { if (!isPolling) return undefined; const id = setInterval(...,1000); return
  () => clearInterval(id); }, [isPolling])`: `isPolling`이 꺼지는 순간 cleanup이 실행되어
  `clearInterval` 호출, 언마운트 시에도 React가 동일 cleanup을 호출 — 기존 `usePolling` 훅과
  동일한 패턴. "언마운트/READY 전이 후 타이머 진행시켜도 에러 없음" 테스트로 간접 확인(직접적으로
  setInterval 호출 횟수를 spy하는 강한 단언은 아니지만, 기존 `usePolling` 관례와 동일 수준).
  **판정: 문제 없음.**
- `formatElapsed`: `indexingStartedAt`이 `null`이면 조기 `return null`로 문구 자체 생략 — 레거시
  행(마이그레이션 이전부터 INDEXING이던 레포) 안전 처리 확인. `Math.max(0, ...)`로 음수 경과(클라이언트
  시계가 서버보다 빠른 경우) 방어. **판정: 문제 없음.**
- 경과 계산이 서버 타임스탬프(`indexingStartedAt`) 대비 **클라이언트 로컬 시계**(`Date.now()`)를
  기준으로 함 — 클라이언트 시계가 크게 어긋난 환경(드문 케이스)에서는 경과 표시가 부정확할 수
  있음. v0 단일 사용자·개발자 도구 규모에서는 무시 가능한 리스크. **판정: 미약(minor)**, 비차단.
- `phaseLabel`/`elapsedLabel` 모두 `isPolling &&` 블록 안에서만 렌더 — READY/FAILED 전환 후
  즉시 사라짐, `progressState`도 `isPolling`이 꺼지면 `null`로 재요청되어 이중으로 안전. **판정:
  문제 없음.**

## 2. 회귀 확인

- `./gradlew test --max-workers=1` 직접 재실행(`--rerun`): **BUILD SUCCESSFUL**, 전체 그린(백엔드
  신규 6건 포함).
- `cd frontend && npx vitest run` 직접 재실행: **9 files / 140 tests 전부 통과**(신규 10건 포함).
- `npx tsc --noEmit`: 에러 0.
- 기존 하트비트(`formatHeartbeat`)·폴링(`usePolling`)·스피너 테스트 회귀 없음(diff에 기존 테스트
  삭제/수정 없음, 신규 describe 블록만 추가).

## 3. 과설계 여부

- 1초 ticker는 "4초 폴링 해상도로 충분"했던 하트비트 판단(week6-indexing-status.md §③.7)과
  표면적으로 배치되지만, 목적이 다름(생존 신호 vs 정확한 경과 시간) — 사용자가 "실시간"을 명시
  요구했고 네트워크 요청이 아닌 순수 리렌더 트리거라 폴링 부하와 무관. **과설계 아님.**
- ETA 미구현(사용자 명시 배제) + `RepositoryResponse`(얇은 프로젝션)에는 필드 노출 안 함 — 범위
  확장 없음. `docs/backlog.md`에 ETA 후보만 문서화, 코드로 선반영하지 않음. **적절.**

## 4. Hard Rule 체크리스트

- `./gradlew test`: 통과 확인(직접 재실행).
- 신규 LLM 호출: **0.**
- 원본 소스코드 DB 저장: 해당 없음(타임스탬프·표시 로직만).
- 신규 의존성: **0**(마이그레이션 V8 1건은 기존 Flyway 패턴 반복, 새 의존성 아님).
- 파일 삭제: 없음.
- 하드코딩 키/토큰: 없음(diff grep 확인).
- 쿼리 6개 고정 불변식: 유지 확인(`IndexingProgressService`에 신규 리포지토리 호출 없음).

## 5. 종합 판정

- **차단 사유: 없음.**
- **비용 refetch 판정: 정확** — `useRef` 기반 `true→false` 전이 감지, 초기 마운트 오발동 없음,
  `refetch` deps 제외가 무한루프를 실제로 막음(런타임 재확인), READY/FAILED 둘 다 커버.
- **`indexingStartedAt` 판정: 정확** — 재인덱싱마다 리셋됨을 테스트로 실증, 쿼리 0 추가, V8
  마이그레이션 형식 일관. status 무관 노출은 미약 이슈(현재 소비자 기준 무해).
- **ticker 판정: 누수 없음** — cleanup 패턴이 `isPolling` 변화·언마운트 모두에서 동작.
- **발견 이슈: 심각 0건 / 보통 0건 / 미약 2건**(① `indexingStartedAt`이 status 무관하게 노출되어
  향후 API 직접 소비자에게 의미가 모호할 수 있음, ② 경과 계산이 클라이언트 로컬 시계 기준이라
  시계 스큐에 취약) — 둘 다 비차단, 필요 시 backlog 후속 항목으로 이관 권장.
- **등급: 승인(정상 진행 가능).**

agent-a-coder에게: 리뷰 통과. `docs/design/indexing-ux-elapsed.md`에 이미 "구현 로그(사후)" 절이
설계와 함께 작성되어 있어 WORKFLOW상 요구되는 별도 "구현 이유" 로그가 사실상 충족된 것으로 판단됨.
추가 로그 없이 다음 단계(커밋은 user 지시 대기)로 넘어가도 무방. 지시대로 이번 라운드는 커밋·푸시
하지 않음.
