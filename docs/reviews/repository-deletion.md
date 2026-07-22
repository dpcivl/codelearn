# 레포 삭제 기능 — 코드 리뷰

리뷰 대상: main `bf9b3e1` 위 미커밋 워킹트리 (설계 `docs/design/repository-deletion.md`).
검증: `./gradlew test --max-workers=1 --rerun` BUILD SUCCESSFUL (Testcontainers 실행 포함),
`frontend`에서 `npx vitest run` 133 passed. 두 다 이 리뷰 시점에 직접 재실행해 확인함(캐시된
UP-TO-DATE 결과 아님).

## 1. 캐스케이드 하드삭제 — 정확

`RepositoryDeletionService.delete`는 `findById` → 상태 체크 → `repositoryRepository.delete(repository)`
3줄이 전부이고, 자식 테이블을 수동으로 지우는 코드가 없다. 마이그레이션(V2/V4/V5)을 직접 grep해
`source_file`/`code_chunk`/`file_summary`/`module_summary`/`learning_material`/`repo_feature`/
`llm_call_log` 전부 `REFERENCES repository (id) ON DELETE CASCADE`인 것을 확인했다(설계 문서 주장과
일치). `RepositoryDeletionServiceTest.deletingAReadyRepositoryCascadesEveryChildTable`이 6종 자식을
실제로 채워 넣고 삭제 후 전부 사라졌는지 각 리포지토리로 검증 — "스키마에 적혀있다"가 아니라 실제
DB 동작으로 증명한 좋은 통합 테스트다. `@Transactional`도 적절(단일 삭제 오퍼레이션, 롤백 필요 범위와
일치). 이상 없음.

## 2. 인덱싱 중 409 — 정확, PENDING/INDEXING 거부 시 데이터 무결 유지

`RepositoryDeletionServiceTest`의 pending/indexing 케이스가 예외 발생 후 `repositoryRepository.findById`와
자식 행(`SourceFile`)이 그대로 남아있는지까지 확인한다 — "거부됐는데 일부만 지워짐" 같은 부분 실패
가능성을 배제. `RepositoryDeletionNotAllowedException` 메시지는 고정 한국어 문장 + id/status뿐이라
벤더/파일시스템 정보 유출 없음(`ApiExceptionHandler` 409 매핑도 기존 패밀리와 동일 패턴). 신규
예외를 `RepositoryNotReadyException`과 분리한 판단도 타당(의미가 반대라 재사용 시 메시지가 어색해짐,
설계 문서 §③에 근거 있음).

**미약**: `RepositoryDeletionServiceTest`가 PENDING 케이스만 자식 데이터 보존을 assert하고 INDEXING
케이스(`deletingAnIndexingRepositoryIsRejectedAndLeavesEverythingIntact`)는 레포 행 존재만 확인하고
자식 데이터는 확인하지 않는다. 로직이 상태값만 분기하므로 실질 리스크는 낮음 — 굳이 안 고쳐도 무방.

## 3. 프론트 안전/정확 — 설계 대비 확장, 근거 있음

- `RepositoryListPage`: 행 버튼 `onClick`에서 `event.stopPropagation()`을 호출하고, 테스트
  (`does not navigate to the detail page when the delete button is clicked`)로 실제 검증됨.
- 확인 전 API 미호출: `does not call deleteRepository just from clicking...` 테스트로 게이트 확인.
  `ConfirmDialog` 문구에 "되돌릴 수 없습니다" 경고 포함.
- 확인 후 목록은 `refetch()`, 상세는 `navigate('/repositories')` — 설계대로.
- PENDING/INDEXING 행/버튼 비활성 — `isDeletable` 함수로 프론트에서 409를 사전 차단, 테스트로 커버.
- 삭제 실패 시 `ErrorState`로 에러 노출, 페이지 이탈 안 함(상세는 `stays on the page` 테스트, 목록은
  `deleteTarget`을 닫고 에러만 표시 — 로직은 맞으나 아래 4번 참고).

**설계 이탈 — 목록 행에도 버튼 추가**: 설계 문서 §②E/§③은 "목록 행에는 넣지 않음"을 명시적으로
결정하고 이유(행 클릭 이동과의 충돌, stopPropagation 복잡도 증가)까지 적어뒀는데, 실제 구현은
목록에도 추가했다. 코드 주석과 테스트 설명에 `task addendum: 사용자가 목록 행 + 상세 둘 다 요청`이라고
명시돼 있어 **user가 직접 요청해 설계를 확장한 것**으로 보이고, 리뷰 시점 코드 자체는 문제없이 잘
구현됐다(stopPropagation·게이트·비활성화 전부 테스트로 커버). **미약**: 다만 `docs/design/repository-deletion.md`
본문(§②E, §③ "대안과 기각 이유" 표)이 이 addendum을 반영하지 않은 채 "목록엔 안 넣음"으로 남아있어
문서와 실제 코드가 어긋난다 — 나중에 이 문서만 보는 사람이 혼동할 수 있으니 A가 로그 작성 시 §②E에
addendum 한 줄만 추가해두는 게 좋겠다(코드 변경 아님, 문서 동기화).

## 4. 목록 페이지 삭제 실패 시 UX — 미약

`RepositoryListPage.handleConfirmDelete`의 catch 블록이 에러를 표시하면서 동시에
`setDeleteTarget(null)`로 `ConfirmDialog`를 닫는다. 사용자가 "삭제 확인" 버튼을 눌렀는데 창이
사라지고 페이지 상단에 별도 `ErrorState`가 뜨는 흐름이라, 실패 원인이 방금 누른 행과 시각적으로
분리돼 보일 수 있다(레포가 여러 개일 때 어떤 레포가 실패했는지 에러 메시지 텍스트로만 알 수 있음).
치명적이진 않음(에러 메시지 자체엔 식별 정보 없음 확인 필요 — 실제로는 백엔드 메시지에 레포 id가
들어가 있어 식별은 가능). **미약**: UX 다듬을 여지는 있으나 차단 사유 아님.

## 5. 비용 리포트 상호작용 — 설계 결정과 일치, 의도된 동작

레포 삭제 시 `llm_call_log`도 캐스케이드로 사라져 전역 비용 리포트 합계가 줄어든다. 설계 §②D에서
"하드 삭제, 이력 보존 안 함"을 명시적으로 결정하고 대안(soft delete, repo_id null화)을 각각 기각
사유와 함께 적어뒀다 — 코드가 그 결정과 정확히 일치한다. v1에서 결제/원장이 생기면 재검토 대상이라는
것도 명시돼 있어 향후 추적 가능. 문제없음.

## 6. 과설계/일관성 — 문제없음

`RepositoryDeletionService`를 별도 클래스로 분리한 것은 기존 코드베이스 관례(`IndexingReservationWriter`
등 작고 단일 책임의 `*Service`/`*Writer`)와 일치하고, 컨트롤러가 리포지토리를 직접 만지지 않는
기존 패턴도 유지된다. 코드량이 설계 문서 스케치(§⑦)를 정확히 따르고 그 이상을 하지 않음 — v1 기능
(소프트 삭제, 삭제 취소, 생성-중-삭제 락 등) 전부 배제됐고 설계 문서 §③/§④에 기각/보류 사유가
남아있다. 오버엔지니어링 없음.

## 7. CLAUDE.md §2 하드룰 준수

- 신규 의존성: `git diff frontend/package.json`/`build.gradle` 변경 없음 — 0건.
- 신규 LLM 호출: 0건 (설계·코드 모두 확인).
- 신규 스키마: 마이그레이션 파일 추가 없음(`find db/migration` 결과 V7까지 그대로) — 기존 캐스케이드
  FK에 전적으로 의존, 옳은 판단.
- 하드코딩 키/토큰: diff 전체 grep 결과 없음.
- 원본 소스 DB 미보존 원칙: 이번 슬라이스는 삭제만 다루므로 해당 없음(영향 없음).

## 결론

차단 사유 없음. 등급: **A (승인, 사소한 문서 동기화 권고 1건 외 조치 불필요)**. 캐스케이드 삭제·409
동시성 거부·프론트 파괴적 UX 게이트 모두 코드와 테스트로 실증됐고 CLAUDE.md 하드룰 위반 없음. 목록
페이지 버튼 추가는 설계 문서 대비 확장이지만 user 요청에 의한 것으로 보이고 구현 자체는 안전하다.
agent-a-coder에게 구현 "why" 로그 작성을 요청한다(로그 작성 시 design doc §②E에 "목록에도 추가"
addendum 한 줄 동기화 권고).
