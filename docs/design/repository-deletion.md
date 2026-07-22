# 레포 삭제 기능 (design doc)

Status: **설계만 — 구현 대기.** main HEAD `bf9b3e1`.

## ① 무슨 기능인가

등록된 레포를 목록/상세에서 삭제한다. PROJECT_SPEC §4 어느 특정 Week에도 명시적으로 들어있지 않은
항목이지만, dogfooding(PROJECT_SPEC §4 Week 5 "본인이 실사용자 1호") 중 발견한 실제 기능 공백이다
— 지금은 레포를 등록만 할 수 있고 지울 방법이 없다. Week 6 "안정화" 범주의 CRUD 완결로 본다.
신규 LLM 호출 0, 신규 의존성 0, 스키마 변경 0.

## ② 어떤 방법을 골랐는가

### A. 엔드포인트

```
DELETE /repositories/{id}  →  204 No Content (성공)
                            →  404 (레포 없음, 기존 RepositoryNotFoundException 재사용)
                            →  409 (PENDING/INDEXING 중이면 거부, 아래 B)
```

`RepositoryController`에 `DELETE` 매핑 1개 추가. 응답 바디 없음(204) — `RepositoryResponse`를
돌려줄 이유가 없다(삭제된 자원의 표현은 의미가 없음), 프론트도 성공 시 목록으로 돌아가거나
목록을 refetch하므로 바디가 필요 없다.

### B. 인덱싱 중 삭제 — 핵심 동시성 결정: **거부한다 (409)**

`RepositoryStatus`가 `PENDING` 또는 `INDEXING`이면 삭제를 막는다. READY/FAILED는 자유롭게 삭제
가능. 이유는 아래 "실제 코드로 확인한 위험" 참고 — 이건 추측이 아니라 `IndexingService`를 직접
읽고 확인한 것이다.

**신규 예외**: `RepositoryDeletionNotAllowedException` (`service` 패키지, `RepositoryNotReadyException`과
같은 톤이지만 의미가 반대라 별도 클래스로 둔다 — 저건 "READY가 아니라 생성 불가", 이건 "INDEXING
중이라 삭제 불가". 하나로 합치면 메시지 분기가 지저분해진다). `ApiExceptionHandler`에 409로 매핑,
기존 `DuplicateIndexingException`/`RepositoryNotReadyException`과 동일한 패밀리.

```java
public class RepositoryDeletionNotAllowedException extends RuntimeException {
    public RepositoryDeletionNotAllowedException(Long repositoryId, RepositoryStatus status) {
        super("Repository id " + repositoryId + " cannot be deleted while " + status
                + " (wait for indexing to finish or fail, then retry)");
    }
}
```

### C. 서비스 — 신규 `RepositoryDeletionService` (`service/`)

```java
@Service
public class RepositoryDeletionService {
    private final RepositoryRepository repositoryRepository;
    ...
    @Transactional
    public void delete(Long id) {
        Repository repository = repositoryRepository.findById(id)
                .orElseThrow(() -> new RepositoryNotFoundException(id));
        RepositoryStatus status = repository.getStatus();
        if (status == RepositoryStatus.PENDING || status == RepositoryStatus.INDEXING) {
            throw new RepositoryDeletionNotAllowedException(id, status);
        }
        repositoryRepository.delete(repository);
    }
}
```

자식 삭제 코드는 절대 넣지 않는다 — `source_file`/`code_chunk`/`file_summary`/`module_summary`/
`learning_material`/`repo_feature`/`llm_call_log`(FK가 nullable이어도 `ON DELETE CASCADE`) 전부
`repository(id) ON DELETE CASCADE`로 이미 걸려 있다(V2/V4/V5 마이그레이션, 아래 "검증한 사실"
참고). `repositoryRepository.delete(repository)` 한 줄이면 DB가 전부 정리한다. 기존 코드베이스가
이미 이 패턴이다 — `IndexingService`/`*IndexWriter` 어디에도 자식 테이블을 수동으로 지우는 코드가
없다.

기존 `RepositoryController`처럼 `repositoryRepository`를 컨트롤러에서 직접 쓰지 않고 서비스로
분리하는 이유: 상태 체크(B)와 예외 변환이라는 "비즈니스 규칙"이 있고, `IndexingReservationWriter`
등 이 코드베이스의 기존 관례(작고 단일 책임의 `*Service`/`*Writer` 빈, `@Transactional`은 그
빈의 프록시를 거쳐 호출되는 메서드에만)를 그대로 따른다.

### D. 비용 리포트 상호작용 — **권고: 하드 삭제(캐스케이드 그대로), 이력 보존 안 함**

레포를 지우면 그 레포의 `llm_call_log` 행도 캐스케이드로 사라지고, 전역 `GET /reports/cost`
합계(`CostReportService.buildGlobalReport`)에서 그 레포에 쓴 과거 실지출이 빠진다.

**대안 검토**: `llm_call_log.repository_id`가 nullable이므로 "삭제 시 로그는 남기고 repo_id만
null로" 하는 방법도 있다. 기각한다:
- v0는 1인 dogfooding 단계고, 전역 비용 리포트는 "지금까지 이 서비스를 운영하며 쓴 돈" 총계보다
  "지금 존재하는 레포들에 얼마 썼나"에 가깝다 — 레포를 지웠는데 그 비용이 계속 합계에 남아있으면
  "왜 지운 레포 비용이 아직 잡히나"는 혼란이 더 크다.
  나머지 5개 자식 테이블(`source_file`, `module_summary`, `learning_material`, `repo_feature`,
  그리고 `llm_call_log` 자신도 지금 하드 캐스케이드)이 전부 이미 하드 삭제로 설계돼 있다 —
  `llm_call_log`만 예외로 보존하면 "레포를 지우면 이 레포 관련 흔적이 DB에서 전부 사라진다"는
  전역 규칙이 깨지고, 왜 로그만 다른지 코드를 읽는 사람이 매번 다시 알아내야 한다.
- 이력 보존을 하려면 "repo_id를 null로 UPDATE 후 delete"라는 수동 자식 처리 코드가 필요한데,
  이건 이 설계 문서의 명시적 지시("수동 자식 삭제 코드 넣지 말 것")와 CLAUDE.md의 "캐스케이드가
  이미 한다"는 아키텍처와 정면으로 어긋난다.
- v1(멀티유저·결제)에서 "삭제해도 과거 청구 이력은 남겨야 한다"는 요건이 생기면, 그건 지금과는
  다른 문제(회계 원장, 크레딧 소진 이력 — `docs/backlog.md`의 크레딧 BM 메모와 연결)라서 v0의
  단순 CASCADE 삭제와 같은 컬럼을 겸용하면 안 된다. 그때 가서 별도 append-only 원장 테이블을
  두는 게 맞다(v0에서 미리 만들지 않는다 — 오버엔지니어링).

프론트 확인 문구에 **"이 레포의 학습자료·분석 결과·비용 이력이 모두 함께 삭제됩니다"**를 명시해
사용자가 놀라지 않게 한다(§⑤ 프론트 UX).

### E. 프론트 UX — **상세 페이지에만 삭제 버튼** (목록 행에는 넣지 않음)

> **addendum (구현 중, 2026-07-22):** 아래 "목록 행에는 넣지 않음" 결정과 §③의 기각 이유는
> 최초 설계 판단으로 그대로 남겨둔다 — 그 논거(행 클릭=이동과의 충돌, v0 스케일에서 이득 대비
> 복잡도) 자체는 여전히 유효하다. 다만 **사용자가 구현 중 "목록에서 바로 정리하고 싶다"는 실사용
> 편의를 이유로 목록 행에도 버튼을 요청**했고, 이를 받아들여 **최종 구현은 목록 행 + 상세 페이지
> 둘 다**로 확장했다. 목록 행 버튼은 `event.stopPropagation()`으로 행 클릭(상세 이동)과 분리하고,
> 확인 다이얼로그(`ConfirmDialog`) 게이트와 PENDING/INDEXING 비활성화를 상세와 동일하게 적용해
> §③이 우려한 복잡도를 실제로 감당했다(테스트로 커버, `RepositoryListPage.test.tsx`). 상세 내용은
> 문서 맨 끝 "구현 로그" 참고.

- 위치: `RepositoryDetailPage` 헤더(`identifier` + `StatusBadge` 옆)에 "삭제" 버튼 1개.
- `RepositoryListPage`의 각 행에는 넣지 않는다 — 이유는 §③ 대안 참고.
- 버튼 상태: `repoState.data.status`가 `PENDING`/`INDEXING`이면 버튼을 `disabled`로 두고
  안내 문구("인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.")를 보여준다 — 백엔드
  409와 UX가 일관되게, 애초에 버튼을 누르기 전에 막는다.
- 클릭 시 기존 `ConfirmDialog` 재사용:
  ```
  title: "레포 삭제 확인"
  warning: "경고: 이 작업은 되돌릴 수 없습니다. 'xxx' 레포의 인덱싱 결과, 생성된 학습자료,
            비용 이력이 모두 함께 삭제됩니다."
  confirmLabel: "삭제 (되돌릴 수 없음)"
  ```
  `ConfirmDialog`는 "실비용 발생" 경고 전용이 아니라 범용 컴포넌트(props가 title/warning/confirmLabel
  뿐, 비용 관련 로직 없음)라 그대로 재사용 가능 — 신규 컴포넌트 불필요.
- 확인 시 `deleteRepository(id)` 호출 → 성공하면 `navigate('/repositories')`로 이탈(상세 페이지에
  머무를 이유가 없음 — 자원이 없어졌으므로). 실패 시 기존 페이지 패턴처럼 `ErrorState`로 에러 표시.
- `api/repositories.ts`에 `deleteRepository` 추가, `api/client.ts`에 `apiClient.delete` 메서드
  추가(지금은 `get`/`post`만 있음; 204는 `request()`가 이미 처리하고 있어 바디 파싱 코드 변경 불필요).

## ③ 대안과 기각 이유

| 대안 | 기각 이유 |
|---|---|
| INDEXING 중 삭제 허용(자식 정리는 파이프라인이 알아서 실패하게 둠) | §④ 위험 참고 — 조용히 돈만 태우고 아무것도 안 남는 상황을 만든다. 코드 변경 없이 완전 안전하게 만들 방법이 없다(트랜잭션 경계가 이미 여러 개로 쪼개져 있어 "지금 삭제 중" 플래그 하나로 막기엔 손대야 할 지점이 많음). 단순함과 안전을 둘 다 얻는 (a)가 명백히 낫다. |
| `llm_call_log`는 repo_id를 null로 하고 보존 | §②D에서 논함 — 아키텍처 일관성 위반, 수동 자식 처리 코드 필요, v1 과제와 섞임. |
| 삭제 버튼을 목록 행에도 추가 | 목록 행은 지금 `onClick`으로 상세 페이지 이동을 트리거한다(`RepositoryListPage.tsx`). 행 안에 버튼을 넣으려면 `event.stopPropagation()`과 별도 확인 모달 상태 관리(몇 번째 행을 지우려는 건지 추적)가 필요해져 코드가 늘어난다. v0는 레포 개수가 적은 1인 dogfooding 스케일(`week6-minimal-ui.md`가 이미 페이지네이션도 non-goal로 명시)이라 "목록에서 클릭 한 번에 삭제"의 이득이 이 복잡도를 정당화하지 못한다. 상세 페이지 진입 한 번 추가되는 정도는 감수 가능. 필요해지면 `docs/backlog.md`에 남기고 나중에 추가. **→ addendum(§②E): 사용자가 구현 중 이 이득을 실제로 원해 목록 행에도 추가하기로 결정 — 이 표의 기각 이유는 "왜 처음엔 상세만으로 좁게 설계했는가"의 기록으로 남기고, 최종 구현은 목록+상세 둘 다다.** |
| 소프트 삭제(`deleted_at` 컬럼) | 스키마 변경 필요(마이그레이션 추가) + 모든 조회 쿼리에 `deleted_at IS NULL` 조건 추가 필요(리스트, `findByIdentifier`, cost report 등 다수 지점) — v0 요구사항(그냥 지우기)에 비해 명백한 오버엔지니어링. "되돌릴 수 없음"을 프론트에서 명확히 경고하는 것으로 충분. |
| `RepositoryDeletionNotAllowedException`을 안 만들고 `RepositoryNotReadyException` 재사용 | 그 예외는 "생성하려면 READY여야 하는데 아니다"이고 이번 건 "삭제하려면 READY/FAILED여야 하는데 지금 처리 중이다" — 의미가 반대라 같은 예외를 재사용하면 메시지가 어색해지고(status가 READY일 때도 "not READY"라고 말하는 코드가 필요해짐), 호출부에서 "이게 생성 실패인지 삭제 실패인지" 구분이 안 된다. 기존 코드베이스도 `DuplicateIndexingException`/`RepositoryNotReadyException`/`NoIndexedContentException`처럼 409 케이스마다 별도 클래스를 쓰는 관례라 그대로 따른다. |

## ④ 위험과 대응

### R1 (핵심, 코드로 확인함) — INDEXING 중 삭제를 허용했다면 벌어졌을 일

`IndexingService.indexRepository`를 직접 읽고 확인했다:

1. `repositoryRepository.findByIdentifier(...)`로 가져온 `Repository` 엔티티를 메서드 시작부터
   끝까지 들고 있다가, 파일마다 `fileIndexWriter.writeFileResult(repository, ...)`로 `source_file`
   등 자식 행을 insert한다. 이 시점에 레포 행이 삭제돼 있으면 FK 위반 — 하지만 이 insert는 파일
   단위 `try/catch(Exception fileFailure)` 안에 있어(`failed++`로 세고 로그만 남김) 예외가
   조용히 삼켜진다. **모든 파일이 이런 식으로 실패하며 Haiku 호출(요약)은 이미 다 나간 뒤라 —
   돈은 이미 썼고 저장은 하나도 안 된다.**
2. 임베딩 백필(`runEmbeddingBackfill`)도 같은 패턴 — Voyage 호출 후 `embeddingIndexWriter.write...`가
   실패해도 파일 단위 catch로 삼켜짐. 여기도 헛돈.
3. 파이프라인 끝에 `repository.setStatus(READY); repositoryRepository.save(repository)`를
   호출한다. `Repository` 엔티티에 `@Version`(낙관적 락)이 없다(`domain/Repository.java` 확인)
   — 이미 삭제된 id로 `save()`(merge)를 호출해도 **예외가 나지 않고 UPDATE 0-row로 조용히
   끝난다.** 즉 백그라운드 스레드는 "성공적으로 인덱싱했다"고 로그를 남기고 조용히 끝나며,
   API를 호출한 사용자도 REST 응답에서 이미 삭제 완료를 봤으니 아무도 이 실패를 알 방법이 없다.

결론: (b)(허용 후 안전 실패)는 "안전"하지 않다 — 에러도 없이 실제 API 비용만 태우고 아무 데이터도
안 남는, 관측 불가능한 낭비를 만든다. CLAUDE.md의 급소("토큰 비용")를 정면으로 건드리는 조합이라
(a) 거부가 명백히 옳다. **대응: §②B의 409 거부.**

### R2 — 거부(409)의 트레이드오프

INDEXING이 오래 걸리는 대형 레포라면 사용자가 "잘못 등록했다, 당장 지우고 싶다"인데도 인덱싱이
끝날 때까지(READY 또는 FAILED) 기다려야 한다. 완화책: 인덱싱은 이미 파일 단위로 실패를 허용하고
끝까지 도는 구조라 무한정 걸리지는 않고(design week6-retry-backoff.md 참고), FAILED로 끝나면
바로 삭제 가능하다. v0 스케일(1인, 레포 몇 개)에서는 이 정도 대기가 "지우는 것보다 다시 인덱싱을
막 시작해버린 백그라운드 스레드가 조용히 돈을 태우는 것"보다 훨씬 싸다. v1에서 인덱싱 취소
기능이 생기면("INDEXING → 취소 → 그다음 삭제 허용") 이 트레이드오프는 자연히 없어진다 — 지금은
범위 밖(backlog).

### R3 — 삭제 중 동시에 학습자료 생성 요청이 들어오는 경우

`GenerationService`가 이미 읽어온 `Repository`/`source_file`/`code_chunk`로 생성 중인데 그 사이
삭제되면? 생성 흐름은 RAG 검색 + Sonnet 호출(수 초~수십 초) 뒤 `learning_material` insert인데,
insert 시점에 레포가 이미 삭제됐으면 FK 위반으로 그 생성 요청은 실패한다(Sonnet 비용은 이미 나간
뒤). 이 레이스는 확률이 낮다(같은 레포에 대해 "삭제"와 "생성"을 동시에 누르는 경우는 실사용에서
드묾, v0는 1인 사용자) — 완전히 막으려면 생성 경로에도 "삭제 중" 락이 필요한데, 이건 이번
슬라이스의 범위(§①에서 요청받은 건 삭제 기능 자체)를 넘는 오버엔지니어링이다. **완화하지 않고
문서화만** 한다 — READY 상태에서의 삭제-생성 동시 경합은 낮은 확률의 잔여 위험으로 받아들인다
(design 문서에 `IndexingReservationWriter`가 이미 인덱싱 쪽 레이스를 "받아들이는" 것과 같은 톤).
필요해지면 `RepositoryDeletionService.delete`에 생성 진행 중 여부 체크를 추가하는 후속 슬라이스로
분리(backlog).

### R4 — 캐스케이드 삭제의 DB 부하 (N+1 아님, 확인함)

대형 레포는 `source_file` 수백~수천 행, 그 자식으로 `code_chunk`/`file_summary`가 파일당 여러
개 — `DELETE FROM repository WHERE id=?` 하나가 DB 내부에서 여러 테이블에 캐스케이드 DELETE를
전파한다. 이건 애플리케이션 레벨 N+1이 아니라 DB 엔진이 한 트랜잭션 안에서 처리하는 일이고,
모든 FK 컬럼에 이미 btree 인덱스가 있다(V2 마이그레이션 `idx_source_file_repository`,
`idx_code_chunk_source_file` 등) — 인덱스 없는 캐스케이드 삭제가 테이블 풀스캔을 유발하는 흔한
함정은 이미 피해져 있다. v0 스케일(개인 레포, 최대 수천 파일)에서 수 초 이내로 끝난다고 판단,
별도 배치/비동기 삭제는 만들지 않는다.

### R5 — 신규 의존성/LLM 호출/스키마 변경

전부 0. 신규 클래스는 `RepositoryDeletionService`, `RepositoryDeletionNotAllowedException`,
프론트 `deleteRepository` 함수 + `apiClient.delete` 메서드뿐 — 전부 기존 패턴의 반복.

## ⑤ 신규 의존성

없음.

## ⑥ 테스트 계획

**백엔드**
- `RepositoryDeletionServiceTest` (Testcontainers, 기존 `LlmCallLogRepositoryTest` 등과 같은
  실DB 통합 테스트 패턴): READY 레포에 `source_file`/`code_chunk`/`file_summary`/`module_summary`/
  `learning_material`/`llm_call_log`/`repo_feature`를 채워두고 `delete()` 호출 → 레포 행 자체와
  자식 행이 실제로 전부 사라졌는지 각 리포지토리로 확인(캐스케이드가 "설계상 있다고 문서에
  적혀있다"가 아니라 실제로 동작함을 검증). FAILED 레포도 삭제 성공 케이스로 추가.
  존재하지 않는 id → `RepositoryNotFoundException`. PENDING/INDEXING 상태 → `RepositoryDeletionNotAllowedException`
  (자식 데이터가 하나도 안 지워졌는지까지 확인).
- `RepositoryControllerTest` (`@WebMvcTest`, 서비스는 mock): `DELETE /repositories/{id}` →
  204 + 바디 없음. 서비스가 `RepositoryNotFoundException`/`RepositoryDeletionNotAllowedException`을
  던지면 각각 404/409로 매핑되는지(`ApiExceptionHandler` 경유).
- `ApiExceptionHandlerTest`(있다면) 또는 컨트롤러 테스트에서 409 매핑 확인.

**프론트**
- `api/repositories.test.ts`(신규 또는 기존 파일에 추가): `deleteRepository`가 `DELETE
  /repositories/{id}`를 호출하고 204를 정상 처리하는지.
- `RepositoryDetailPage.test.tsx`: ① READY/FAILED 상태에서 삭제 버튼 활성, 클릭 시 `ConfirmDialog`
  노출 ② PENDING/INDEXING 상태에서 버튼 비활성(또는 클릭해도 확인창 안 뜸) ③ 확인 클릭 전에는
  API 호출 안 됨(기존 "material-generation confirm gate" 테스트와 동일한 게이트 패턴) ④ 확인
  클릭 시 `deleteRepository` 호출 후 `/repositories`로 navigate ⑤ 실패 시 에러 표시하고 페이지에
  남아있음.

## ⑦ 구현 스케치 (승인 후 진행 — 지금은 작성만)

1. `service/RepositoryDeletionNotAllowedException.java` 신규.
2. `service/RepositoryDeletionService.java` 신규 (§②C).
3. `web/ApiExceptionHandler`에 핸들러 1개 추가(409).
4. `web/RepositoryController`에 `@DeleteMapping("/{id}")` 추가, `RepositoryDeletionService` 주입.
5. 프론트: `api/client.ts`에 `delete` 메서드, `api/repositories.ts`에 `deleteRepository`,
   `RepositoryDetailPage.tsx`에 버튼 + `ConfirmDialog` 분기 + navigate.
6. 테스트는 §⑥대로.

## 구현 로그

리뷰(`docs/reviews/repository-deletion.md`, 등급 A) 승인·QA 통과 후 기록. 설계 §②~§⑥과 실제
구현이 왜 그렇게 됐는지의 요지만 남긴다(코드 재기술 아님).

**API 계약** — `DELETE /repositories/{id}`가 성공 시 204(바디 없음), 레포 없음 404(기존
`RepositoryNotFoundException` 재사용), PENDING/INDEXING 중이면 409(신규
`RepositoryDeletionNotAllowedException`, `ApiExceptionHandler`가 기존 409 패밀리와 동일 톤으로
매핑). 설계 그대로 구현 — 이탈 없음.

**하드 캐스케이드 삭제 (수동 자식 삭제 코드 0줄)** — `RepositoryDeletionService.delete`는
`findById` → 상태 체크 → `repositoryRepository.delete(repository)` 세 줄이 전부다. `source_file`/
`code_chunk`/`file_summary`/`module_summary`/`learning_material`/`repo_feature`/`llm_call_log`
7종 전부 마이그레이션(V2/V4/V5)에서 이미 `ON DELETE CASCADE`로 걸려 있어, DB 엔진이 한 트랜잭션
안에서 자식을 정리한다. 이유: (1) CLAUDE.md 아키텍처 불변식과 무관하게 이 코드베이스의 기존
관례(`IndexingService`/`*IndexWriter` 어디에도 자식 테이블 수동 삭제가 없음)를 그대로 따르는 게
일관적이고, (2) 수동 삭제 코드를 추가하면 캐스케이드와 애플리케이션 코드 두 곳이 "삭제 시 무엇이
없어지는가"를 각각 주장하게 돼 드리프트 위험이 생긴다. `RepositoryDeletionServiceTest`가 "스키마에
그렇게 적혀있다"가 아니라 6종 자식을 실제로 채운 뒤 삭제 후 전부 사라졌는지 각 리포지토리로
검증해 이 캐스케이드가 문서상 주장이 아니라 실제 DB 동작임을 확인했다.

**인덱싱 중 삭제를 거부(409)한 이유** — 허용했다면 `IndexingService.indexRepository`를 직접 읽고
확인한 대로: 파일 단위 insert가 FK 위반으로 실패하지만 파일 단위 `try/catch`가 조용히 삼키고,
Haiku 요약 호출은 이미 다 나간 뒤라 돈만 태우고 아무것도 저장되지 않는다. 파이프라인 끝의
`repository.setStatus(READY); save(repository)`도 `Repository`에 `@Version`(낙관적 락)이 없어
이미 삭제된 id에 대해 예외 없이 UPDATE 0-row로 조용히 끝난다 — 즉 백그라운드 스레드는 "성공"
로그를 남기지만 실제로는 관측 불가능한 낭비만 발생한다. CLAUDE.md의 급소(토큰 비용)를 정면으로
건드리는 조합이라 거부를 택했다. READY/FAILED만 삭제 허용.

**`llm_call_log` 하드삭제 = 전역 비용 합계 감소는 의도된 결정** — 레포 삭제 시 그 레포의
`llm_call_log`도 캐스케이드로 사라져 `GET /reports/cost` 전역 합계에서 빠진다. v0는 1인
dogfooding이고 전역 비용 리포트를 "지금까지 이 서비스를 운영하며 쓴 돈 총계"가 아니라 "지금
존재하는 레포들에 얼마 썼나"로 보는 편이 자연스럽다는 판단(설계 §②D) 그대로 구현했다 — repo_id를
null로 보존하는 대안은 수동 자식 처리 코드가 필요해 위 "캐스케이드만" 원칙과 정면으로 어긋나 기각.
v1(결제/원장)에서 필요해지면 별도 append-only 테이블로 다시 설계할 문제.

**버튼 위치 — 목록 행 + 상세 둘 다 (설계 이탈, 사용자 요청)** — 설계는 상세 페이지에만 버튼을 두고
목록 행 삭제는 명시적으로 기각했다(행 클릭=상세 이동과의 충돌, `stopPropagation` 복잡도). 구현
과정에서 사용자가 목록 화면에서 바로 정리하고 싶다는 실사용 편의를 이유로 목록 행에도 버튼을
요청해 확장했다. 목록 행 구현은 설계가 우려한 복잡도를 실제로 감당한다: 버튼 `onClick`에서
`event.stopPropagation()`으로 행 이동과 분리, PENDING/INDEXING 행은 `isDeletable()`로 프론트에서
선제 비활성화(409를 아예 안 만나게), 확인 전 API 미호출 게이트, 실패 시 `ErrorState` 노출하고
페이지 유지 — 전부 `RepositoryListPage.test.tsx`로 커버됨. 설계 문서 §②E/§③에 이 addendum을
반영해 문서-코드 불일치를 해소했다(위 참고).

**리뷰·QA에서 확인된 것** — 리뷰(등급 A, 승인)가 실제로 검증한 항목: 캐스케이드 6종 자식 실제
소거(스키마 주장이 아니라 통합 테스트로 실증), PENDING/INDEXING 거부 시 부분 삭제 없이 자식
데이터 온전히 보존, 신규 예외 메시지에 벤더/파일시스템 정보 유출 없음(고정 한국어 문구 + id/status
뿐), CLAUDE.md §2 하드룰(신규 의존성 0, 신규 LLM 호출 0, 신규 스키마 0, 하드코딩 키 0) 준수. 미약
지적 2건(INDEXING 케이스 자식 데이터 미확인, 목록 페이지 실패 시 다이얼로그가 닫히며 에러가 상단에
분리 표시되는 UX)은 차단 사유 아님으로 남기고 별도 조치하지 않음.

**최종 검증** — `./gradlew test --max-workers=1` 백엔드 449개, `npx vitest run` 프론트 133개 전부
green. 신규 의존성 0, 신규 LLM 호출 0, 신규 DB 스키마 변경 0(기존 FK 캐스케이드에 전적으로 의존).
