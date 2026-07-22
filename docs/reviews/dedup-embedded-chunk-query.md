# 리뷰: `existsEmbeddedByRepositoryId`/`countEmbeddedByRepositoryId` WHERE절 중복 정리

날짜: 2026-07-22
브랜치: `refactor/dedup-embedded-chunk-query`
관련 백로그: `docs/backlog.md` "비용 리포트 개선(failed 버킷)에서 나온 후속" 항목, 원 리뷰 `docs/reviews/cost-report-failed-bucket.md` §7 미약 #1

## 변경 요약

`CodeChunkRepository.existsEmbeddedByRepositoryId(id)` (`SELECT COUNT(c) > 0 ...`, boolean 반환) 메서드와 그 Javadoc 삭제. 동일 WHERE절(`c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL`)을 가진 기존 `countEmbeddedByRepositoryId(id)` (long 반환)로 호출부 2곳을 통합:

- `GenerationService.generate()` L91: `!exists(id)` → `count(id) == 0`
- `GenerationEstimateService.estimate()` L107: 동일 패턴

## 코드 리뷰 (실제 diff 기준)

### `CodeChunkRepository.java`
`existsEmbeddedByRepositoryId` 메서드 전체(쿼리 + 19줄 Javadoc)가 삭제되고 `countEmbeddedByRepositoryId`만 남음. 남은 메서드의 쿼리 텍스트를 확인한 결과 삭제된 메서드와 WHERE절이 글자 그대로 동일(`c.sourceFile.repository.id = :repositoryId AND c.embedding IS NOT NULL`) — 중복 제거 목적 달성. `IndexingProgressService`가 기존에 쓰던 동일 메서드이므로 그쪽 회귀 없음(코드 무변경, 별도 확인 완료).

### `GenerationService.java` (L91, L107 주석)
`if (codeChunkRepository.countEmbeddedByRepositoryId(repositoryId) == 0)` — `count == 0`은 `!exists`(=`count > 0`이 false)와 논리적으로 완전히 동치. `NoIndexedContentException` throw, try 블록 진입 전 위치, READY 체크 직후라는 배치 순서 모두 무변경. 이 프리벤션 체크가 막는 것(청크 0개 또는 전부 미임베딩 상태에서 Voyage 호출 자체를 막아 낭비 지출 방지)도 동일하게 동작.

`chunks.isEmpty()` 사후 체크(L106~117, 동시성 레이스 방어용 backstop)는 로직 변경 없이 주석의 메서드명만 `existsEmbeddedByRepositoryId()` → `countEmbeddedByRepositoryId()`로 정정됨 — 실제 코드가 아닌 주석 텍스트 갱신이라 리스크 없음.

### `GenerationEstimateService.java` (L107)
동일 패턴, 동일 판정. `RepositoryNotReadyException` 체크 뒤, `NoIndexedContentException` 위치 그대로.

### 예외/HTTP 매핑
`web/ApiExceptionHandler.java`의 `NoIndexedContentException` → 409 핸들러는 이번 diff에 포함되지 않음(무변경 확인). 예외 타입·전파 경로가 그대로이므로 API 응답(409, 바디 포맷)도 무변경.

### 잔존 참조 grep
`existsEmbeddedByRepositoryId` 문자열이 남아있는 곳은 전부 과거 설계/리뷰 문서(`docs/design/cost-report-failed-bucket.md`, `docs/design/generation-cost-estimate.md`, `docs/reviews/cost-report-failed-bucket.md`)와 `CodeChunkRepositoryTest.java`의 "removed" 설명 주석 한 줄뿐 — 코드·활성 로직에는 잔존 참조 없음. 과거 설계/리뷰 문서는 그 시점의 기록이므로 소급 수정 대상 아님(정상).

### 테스트 재타겟 (`CodeChunkRepositoryTest.java`)
4개 테스트가 `exists...isTrue()/isFalse()` → `count...isEqualTo(1)/isZero()`로 이름과 단언을 바꿔가며 재타겟됨. 원래 커버하던 4개 엣지 — ①임베딩 1개 이상 존재 ②청크는 있으나 전부 미임베딩(가장 중요한 엣지 — `embedding IS NOT NULL` 조건이 살아있는지 검증) ③청크 자체가 0개 ④레포 격리(다른 레포 청크가 안 섞임) — 를 값만 boolean→count로 바꿔 그대로 유지. 커버리지 손실 없음.

`GenerationServiceTest.java`/`GenerationEstimateServiceTest.java`는 실제 단언 로직 변경 없이 주석 텍스트 정정과, mock 기반 레이스 컨디션 테스트 1건의 스텁(`when(...existsEmbeddedByRepositoryId...).thenReturn(true)` → `when(...countEmbeddedByRepositoryId...).thenReturn(1L)`)만 변경. 스텁 타입(`long`)과 반환값(`1L`, "청크 1개 있음"을 시뮬레이션)이 실제 메서드 시그니처와 일치 — 정확함.

## 판정별 등급

발견된 이상 없음. 전 항목 정상.

- **동작 불변**: 확인됨. `count==0 ⟺ !exists`이고 예외 타입·HTTP 상태·호출 순서·후속 backstop 로직 모두 무변경.
- **중복 제거**: 확인됨. 동일 WHERE절을 가진 쿼리가 이제 한 곳(`countEmbeddedByRepositoryId`)에만 존재.
- **커버리지 보존**: 확인됨. exists 4종 엣지가 count 값 기반으로 동일하게 커버됨.
- **회귀**: 없음. `IndexingProgressService`는 애초에 `countEmbeddedByRepositoryId`를 쓰고 있었고 이번 diff에 포함되지 않음.
- **CLAUDE.md §2 하드룰**: 신규 의존성/LLM 호출/스키마 변경 0. 순수 리팩터.

## 결론

**클린.** 차단급(심각) 또는 보통 등급 이슈 없음. 커밋 진행 가능.
