# 리뷰: JaCoCo 커버리지 리포트 상시화 (build.gradle.kts)

- 대상 커밋 전 diff: `build.gradle.kts`, `docs/backlog.md`
- 리뷰어: agent-b-reviewer
- 리뷰 방식: `git diff` 코드 검토 + `./gradlew clean test --max-workers=1` 실제 실행 + `./gradlew tasks --all` / `--dry-run` 태스크 그래프 확인 + 산출물(`build/reports/jacoco/...`) 직접 열람

## 1. 변경 개요

`plugins { jacoco }` (Gradle 코어 번들 플러그인, 외부 Maven 좌표 없음) 추가.
`tasks.withType<Test> { finalizedBy(tasks.jacocoTestReport) }` 로 `./gradlew test` 실행 시
HTML+XML 커버리지 리포트가 부산물로 생성되도록 배선. `jacocoTestReport`에
`CodelearnApplication` 클래스와 `web/dto/**` 패키지만 `classDirectories` exclude.

## 2. 코드 조각별 동작 예측 및 검증

### 2.1 `plugins { jacoco }`

- 예측: Gradle 8.10.2 코어 배포판에 번들된 JaCoCo 버전(0.8.12)이 그대로 적용되고, 외부
  저장소 조회나 신규 Maven 좌표가 늘지 않는다.
- 검증: `dependencies` 블록에 jacoco 관련 좌표 없음(diff 확인). CLAUDE.md §2 "새 의존성
  추가 전 물어볼 것"에 해당하는 **외부** 의존성이 아님 — Gradle 코어 플러그인은 별도
  네트워크 다운로드나 승인 대상 좌표가 아니라고 판단.
- 등급: 문제 없음.

### 2.2 `tasks.withType<Test> { finalizedBy(tasks.jacocoTestReport) }`

- 예측: `test` 태스크가 (성공이든 실패든) 끝나면 `finalizedBy` 시맨틱상 `jacocoTestReport`가
  뒤이어 항상 실행된다. `dependsOn`이 아니라 `finalizedBy`를 쓴 선택이 맞다 — 테스트가
  일부 실패해도 커버리지 리포트 자체는 계속 나와야 디버깅에 유용하다.
- 실측: `./gradlew clean test --max-workers=1` 실행 결과 `:test` → `:jacocoTestReport` 순으로
  실행됨을 확인(`BUILD SUCCESSFUL in 38s`, `7 actionable tasks: 7 executed`).
- 등급: 문제 없음.

### 2.3 `tasks.jacocoTestReport { reports { html/xml required = true } }`

- 예측: `build/reports/jacoco/test/html/index.html`, `.../jacocoTestReport.xml`이 생성된다.
- 실측: 두 파일 모두 실제로 생성됨을 직접 확인 (`html/index.html` 존재, `jacocoTestReport.xml`
  266,895 bytes). `index.html`의 `Total` 행에서 instructions 96%(246/7,210 miss/total 아님,
  실제로는 "246 of 7,210" = miss 246, 즉 96% 커버 — PM 보고 수치와 일치).
- 등급: 문제 없음.

### 2.4 `classDirectories.setFrom(...exclude(...))`

- 예측: `com.codelearn.CodelearnApplication`과 `com.codelearn.web.dto.*`는 리포트의 패키지
  목록에서 아예 빠진다.
- 실측: 리포트 HTML의 패키지 목록에 `com.codelearn.domain / indexing / service / llm / web /
  repository`만 노출되고 `web.dto`는 별도 행으로 나타나지 않음(당연히 상위 `com.codelearn.web`
  패키지 자체는 컨트롤러가 있어 남아있고, 그 하위 `web.dto`만 제외됨).
- **제외 타당성 재확인**: `web/dto/` 디렉터리의 12개 파일 중 11개는 `record`, 나머지 1개
  `RepositorySourceType.java`는 필드/분기 로직 없는 2-값 enum(`LOCAL, GIT`) — 실제로 확인한
  결과 로직을 가진 클래스가 숨겨지는 사례는 없음. `CodelearnApplication`도 `@SpringBootApplication`
  + `main()` 뿐, 자체 분기 로직 없음.
- 등급: 문제 없음(과도한 제외 아님).

### 2.5 커버리지 게이트 부재 확인

- 예측: PM 지시대로 `jacocoTestCoverageVerification` 관련 설정이 build.gradle.kts에 전혀
  없어야 하고, 있다 해도 `test`/`check`에 연결되어 있지 않아야 빌드를 커버리지로 실패시키지
  않는다.
- 실측: `grep -n "jacocoTestCoverageVerification" build.gradle.kts` → 매치 없음(exit 1).
  `./gradlew tasks --all`에는 플러그인이 기본 제공하는 `jacocoTestCoverageVerification` 태스크
  자체는 나열되지만(플러그인 적용 시 항상 등록됨), 규칙(rule)이 하나도 설정되지 않았고
  `test`/`check`/`build`의 태스크 그래프 어디에도 연결되지 않아 `./gradlew test`로는 절대
  트리거되지 않는다. → 리포트 전용이라는 설명이 정확함.
- 등급: 문제 없음.

### 2.6 Node/프론트엔드 불변식 유지 확인

- 예측: jacoco 배선이 `test`에만 붙었으므로 Week 6에서 확립된 "Node 없이 `./gradlew test`
  그린" 불변식(파일 하단 `buildFrontend`/`npmInstall`/`npmRunBuild` 섹션 주석 참고)에
  영향이 없어야 한다.
- 실측: `./gradlew test --dry-run 2>&1 | grep -iE "npm|frontend|node"` → 매치 없음. jacoco
  섹션이 `bootJar`/`buildFrontend` 블록보다 위에서 독립적으로 끝나고, 서로 참조하지 않음을
  코드로도 확인.
- 등급: 문제 없음.

### 2.7 부수 발견 (이번 변경과 무관, 참고용)

- `./gradlew test`에 `--warning-mode all`을 붙이면 "automatic loading of test framework
  implementation dependencies has been deprecated" 경고가 뜬다. 이번 diff 적용 전
  (`git stash` 후 main 상태)에서도 동일하게 재현되어, **이번 jacoco 변경과 무관한 기존
  경고**임을 확인했다. Gradle 9 대비 과제로 backlog에 남길 만하지만 이번 리뷰의 차단
  사유는 아니다. 등급: 미약(minor), 이번 슬라이스와 무관하므로 조치 불요.

## 3. Hard Rule 체크리스트 (CLAUDE.md §2)

- [x] `./gradlew test` 통과 — `clean test --max-workers=1` 재실행, 436 tests / 0 failures / 1 skipped, BUILD SUCCESSFUL.
- [x] 신규 LLM 호출 없음 (build 설정 변경뿐).
- [x] 원본 소스코드 DB 저장 없음 (해당 없음).
- [x] 신규 외부 의존성 없음 — Gradle 코어 번들 플러그인만 사용, Maven 좌표 추가 0.
- [x] 파일 삭제 없음.
- [x] 하드코딩 키/토큰 없음.
- [x] 아키텍처 불변식(analyze-once-reuse, per-file hash, RAG-only, 계층 요약) 무관 — 빌드 설정 변경으로 해당 로직 미접촉.

## 4. 오버엔지니어링 점검

- 변경 범위가 `build.gradle.kts` + `docs/backlog.md` 두 파일로 정확히 요청된 슬라이스("상시
  JaCoCo 리포트")에만 한정됨. 커버리지 게이트/임계값처럼 요청받지 않은 v1성 강제 규칙을
  끼워 넣지 않음 — PM 지시("게이트 없음")를 정확히 지킴.
- exclude 목록도 최소(2건)로, "커버리지 수치를 좋아 보이게 만들려는" 과도한 제외 패턴 아님.

## 5. 결론

발견된 이상 없음(심각/보통 0건, 미약 1건은 이번 변경과 무관한 기존 경고). 커밋 진행 가능.
