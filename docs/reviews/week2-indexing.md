# Week 2 리뷰 — 인덱싱 파이프라인 (Phase 0 / Week 2, "심장")

> 담당: Agent B (agent-b-reviewer)
> 대상: `feat/week2-indexing` 브랜치, `docs/design/week2-indexing.md` §6 승인 사항 기준 구현분 (인덱싱 파이프라인, 프로젝트 최초 LLM 호출 포함)
> 검증 상태: 사용자/CI 확인 **27/27 PASS** (LLM은 전부 mock). 본 리뷰는 그 결과를 신뢰하고 `./gradlew test`를 재실행하지 않았음(qa-tester와의 Gradle 데몬 충돌 방지 지시에 따름) — 코드를 정적으로 읽고, 의심되는 지점 1건은 별도 격리된 스크래치 환경에서 재현 스크립트로 직접 검증함(아래 심각 #1).

## 결론 (요약)

- **심각(critical) 발견: 1건** — `FileCollector`가 심볼릭 링크를 걸러내지 않아, 인덱싱 대상 디렉토리 바깥의 임의 파일(예: 서버의 `application-local.yml`, SSH 키 등)을 레포 파일인 것처럼 읽어 해시·청킹·**Haiku 요약(제3자 API로 전송)**·DB 저장까지 전부 태워버릴 수 있음. 직접 재현 확인함.
- **보통(moderate) 발견: 3건** — `GitCloneSource`의 URL 검증 부재(인자 주입/`file://` 스킴), 클론 프로세스에 타임아웃/prompt 억제 없음, `HaikuSummaryClient`의 `RestClient`에 connect/read 타임아웃 없음.
- **미약(minor) 발견: 5건** — 문서 드리프트 1건, 청커의 초대형 단일 심볼 처리, truncate 경계, 파일당 중복 조회 1회, `GitCloneSource.identifierFor`의 엣지케이스.
- Hard Rule 체크: 신규 LLM 호출(승인됨, §6.1) 외 위반 없음 — 하드코딩 시크릿 없음, 신규 의존성 없음(`build.gradle.kts` 무변경 확인), 파일 삭제 없음, 원본 소스는 (심각 #1을 제외하면) DB에 저장되지 않음.
- **판정: NEEDS-FIX.** 심각 #1은 커밋 이전에 반드시 고쳐야 함(Agent A에게 되돌림). 보통 3건은 W2 스코프 안에서 지금 당장 고칠 필요는 없지만(현재 이 파이프라인을 외부 입력으로 트리거하는 REST 엔드포인트가 아직 없음 — W4), W4에서 REST 트리거가 붙기 **전에** 반드시 해결해야 함. 아래에 각각 명시.

---

## 1. 파일별 walkthrough

### 1.1 `indexing/RepositorySource.java`, `LocalPathSource.java` — 이상 없음

인터페이스 설계 그대로. `LocalPathSource.identifierFor`는 절대경로 정규화 + `local:` 접두어로 설계 §2.a와 일치. `resolveLocalDirectory()`가 디렉토리 존재를 검증하지 않지만, 존재하지 않으면 이후 `FileCollector.collect`의 `Files.walk`가 `NoSuchFileException`을 던져 파이프라인 레벨 예외로 자연스럽게 처리됨(§3.4 참조) — 별도 방어 불필요.

### 1.2 `indexing/GitCloneSource.java` — **보통(moderate) 2건**

`ProcessBuilder(git, clone, --depth, 1, repositoryUrl, tempDir)` — 인자 리스트 형태로 실행되므로 셸 인젝션(`; rm -rf` 류)은 불가능함(맞게 구현됨). 클론 성공/실패/인터럽트 전 경로 모두 `deleteRecursively(tempDir)`을 호출해 임시 클론 디렉토리가 남지 않음 — 설계 §2.e/R10과 정확히 일치, 원본 미보존 원칙 지킴.

다만 아래 2가지는 `repositoryUrl`이 신뢰할 수 없는 값일 때(지금은 아무도 이 클래스를 호출하지 않으므로 W2엔 도달 불가능하지만, W4에서 REST 엔드포인트가 사용자 입력을 이 생성자에 그대로 넘기게 될 시점에 반드시 문제가 됨) 문제:

> **[보통 #1] URL 검증/화이트리스트 없음 — git 인자 주입 및 `file://` 스킴.** `repositoryUrl`이 `-`로 시작하면(예: `--upload-pack=/bin/sh -c ...`) git이 이를 위치 인자(clone 대상 URL)가 아니라 옵션으로 해석해 임의 명령 실행으로 이어질 수 있는, 잘 알려진 "git clone 인자 주입" 패턴을 막지 않음. 또한 스킴 제한이 없어 `file:///etc` 같은 로컬 경로도 그대로 `git clone`에 전달되어 **서버가 접근 가능한 임의의 로컬 git 저장소**를 클론할 수 있음(로컬 파일 유출 경로). 완화안: 스킴을 `https`/`git`/`ssh`로 화이트리스트하고, 값이 `-`로 시작하면 거부하거나 `--` 구분자를 `repositoryUrl` 앞에 추가(`git clone --depth 1 -- <url> <dir>`)해 옵션 해석 자체를 차단. **W2 자체는 이 코드를 아무도 호출하지 않아(그렙 확인: `IndexingService`도, 어떤 컨트롤러도 참조 안 함) 지금 당장 악용 경로가 없어 커밋을 막을 사유는 아니지만, W4에서 REST 트리거를 이 클래스에 연결하기 전에 반드시 고쳐야 함.**
>
> **[보통 #2] 클론 프로세스에 타임아웃 없음 + 인증 프롬프트 억제 없음.** `process.waitFor()`가 무기한 대기함 — 존재하지 않는 자격증명이 필요한 저장소(설계상 "공개 레포"만 대상이지만 사용자가 실수로 private URL을 넣는 경우 포함)를 클론하면 git이 터미널에서 자격증명 입력을 기다리며 프로세스가 영원히 멈출 수 있음(`GIT_TERMINAL_PROMPT=0` 미설정). W2는 단일 스레드 동기 파이프라인이라 이 하나의 hang이 전체 인덱싱 요청을 무기한 블록시킴. 완화안: `processBuilder.environment().put("GIT_TERMINAL_PROMPT", "0")` + `process.waitFor(N, TimeUnit.SECONDS)` 실패 시 `process.destroyForcibly()`. 설계 문서 R10엔 "클론 실패→FAILED" 완화만 있고 "무기한 대기"는 다루지 않음 — 설계 갭으로 봐야 함.

### 1.3 `indexing/FileCollector.java` — **심각(critical) 1건**

디렉토리 제외(vendored/build), 바이너리 스니핑(NUL/UTF-8 디코딩 실패), 1MB 상한 — 설계 §2.a와 정확히 일치, 필터 순서(크기→바이너리)도 합리적. **그런데 심볼릭 링크를 전혀 걸러내지 않음.**

> **[심각] 심볼릭 링크를 통한 루트 디렉토리 바깥 파일 읽기 → 요약 API 전송 → DB 저장까지 전부 발생.** `Files.walk(rootDir)`은 심볼릭 링크가 걸린 디렉토리는 따라 들어가지 않지만(옵션 미지정, 순환 방지는 됨), **심볼릭 링크 파일 자체는 정상적인 디렉토리 엔트리로 나열되고, `Files.isRegularFile(p)`는 기본적으로 링크를 따라가(target을 확인)** `true`를 반환함. `FileCollector`엔 이를 걸러낼 필터가 없으므로, 인덱싱 대상 디렉토리(로컬 경로든 `git clone` 결과든) 안에 루트 바깥을 가리키는 심볼릭 링크가 하나라도 있으면 그 타겟 파일의 **실제 내용**이 그대로 후보 목록에 들어가고, 이후 `IndexingService.processFile`이 `Files.readAllBytes(rootDir.resolve(relativePath))`로 읽어 해시·청킹한 뒤 **Haiku(제3자 API)로 전송**하고 `code_chunk`/`file_summary`로 **DB에 저장**함.
>
> 실제로 재현 확인함(스크래치 디렉토리에서 심볼릭 링크 하나로 `Files.walk` + `Files.isRegularFile` 조합이 링크 타겟을 그대로 노출하는 것을 별도 Java 프로그램으로 검증):
> ```
> symlinktest/repo/link.txt isRegularFile=true isSymbolicLink=true
> ```
> 공격 시나리오: "공개 레포"라는 게 곧 신뢰할 수 없는 제3자가 만든 콘텐츠라는 뜻이므로(설계 §2.a가 명시한 `GitCloneSource`의 존재 이유 자체), 악의적인 레포에 `../../../../etc/passwd`나(클론 디렉토리 자체가 임시 디렉토리라 상대 탈출은 OS 권한에 따라 제한적이지만) 서버 프로세스가 읽기 권한을 가진 다른 파일(예: 같은 컨테이너/호스트의 `application-local.yml`, 환경변수 파일, SSH 키 등)을 가리키는 심볼릭 링크를 심어두면, 그 내용이 그대로 Anthropic API로 전송되고 DB에 영구 저장됨. 이는 (a) "원본 소스는 응답 생성 후 DB에 저장하지 않는다"는 Hard Rule을 파일 경계 밖에서 우회하는 결과이자, (b) 그보다 심각한 **임의 파일 유출/전송** 문제.
>
> **현재 도달 가능성:** W2엔 이 파이프라인을 트리거하는 REST 엔드포인트가 없고(`web/`엔 `HealthController`뿐, `IndexingService`를 참조하는 컨트롤러 없음 — 그렙으로 확인), `GitCloneSource`도 어디서도 호출되지 않음. 즉 **지금 이 순간 외부 공격자가 네트워크로 도달할 방법은 없음.** 그럼에도 심각으로 매기는 이유: (1) `LocalPathSource` + `IndexingService.indexRepository`는 이미 완전히 동작하는 프로덕션 코드이고 수동 드라이버/차후 REST 트리거가 그대로 연결될 지점이며, (2) 이 취약점의 근본 원인(FileCollector가 링크를 안 거른다)은 W4에서 REST 트리거가 `GitCloneSource`에 연결되는 순간 자동으로 외부에서 트리거 가능한 취약점으로 승격됨 — 그때 가서 고치면 "임시로 열려 있던 시간"이 생기고, 파이프라인의 핵심 컴포넌트(FileCollector)라 나중에 고치기엔 지금보다 회귀 테스트 범위가 커짐. **완화안(간단함, 새 의존성 불필요):** `Files.isSymbolicLink(p)` 필터를 `collect()`의 스트림에 추가해 심볼릭 링크를 무조건 제외하거나(가장 단순, 권장), 혹은 링크를 허용하고 싶다면 `p.toRealPath()`가 `rootDir.toRealPath()` 하위인지 검증. 전자를 권장 — "레포 콘텐츠만 다룬다"는 설계 의도에 부합하고 코드 한 줄 추가로 끝남.

### 1.4 `indexing/LanguageDetector.java` — 이상 없음

확장자 매핑 테이블, 대소문자 무시(`toLowerCase`), 미인식 확장자는 `null` 반환 — 설계 §2.b와 일치. 신규 의존성(linguist류) 없음 확인.

### 1.5 `indexing/Chunker.java`, `LanguageBoundaries.java`, `ChunkResult.java`, `BoundaryMatch.java` — 대체로 이상 없음, **미약(minor) 1건**

정규식 휴리스틱(언어별 함수/클래스 선언 패턴) + 목표 크기(150줄/2000자) 도달 시 다음 경계에서 컷 + 폴백 고정 윈도우(100줄/10줄 오버랩) — 설계 §2.b 그대로. `LanguageBoundaries`는 패턴당 캡처 그룹 1개, "첫 매치만 채택"으로 중복 카운트 방지 — 깔끔함. 신규 의존성(tree-sitter 등) 없음 확인. `Chunker.toLines`의 트레일링 개행 처리도 합리적.

> **[미약] 경계 안에 있는 단일 심볼이 목표 크기를 훨씬 초과해도 더 쪼개지 않음.** `structuralChunks`는 "다음 줄이 경계 + 목표 크기 도달"일 때만 컷하므로, 다음 경계가 한참 뒤에 나오는(즉 매우 큰 함수/클래스 하나) 파일은 청크 하나가 수백~수천 줄이 될 수 있음(파일 크기 상한 1MB가 최종 상한이긴 함). 하드 룰 위반은 아니고 W3 RAG 품질에만 영향 — 지금 조치 불필요, backlog 후보로만 기록.

### 1.6 `llm/SummarizationClient.java`, `SummaryResult.java` — 이상 없음

인터페이스/레코드 모두 설계 그대로. 테스트가 이 인터페이스를 mock/stub해서 `HaikuSummaryClient`를 완전히 대체하는 구조 확인(`IndexingServiceTest`의 `@MockBean SummarizationClient`) — 실토큰 소비 없이 파이프라인 로직을 검증한다는 설계 §2.d 규율을 그대로 지킴.

### 1.7 `llm/AnthropicProperties.java` — 이상 없음

`api-key`가 빈 문자열 기본값(리터럴 시크릿 아님), `${ANTHROPIC_API_KEY:}` 플레이스홀더로만 채워짐 — 하드코딩 없음 확인. `haiku-model` 기본값 `claude-haiku-4-5-20251001`이 `application.yml`과 정확히 일치(드리프트 없음). `max-tokens=300`, `temperature=0.2` — 설계 §2.d 값과 일치.

### 1.8 `llm/HaikuSummaryClient.java` — 대체로 이상 없음, **보통(moderate) 1건**

`RestClient` 기반, `/v1/messages` 단건 POST, 시스템 프롬프트가 "요약만, 코드 재현 금지"를 명시 — 설계 §2.d와 일치. 응답 파싱(`content[0].text`, `usage.input_tokens`/`output_tokens`)도 설계 요구사항 그대로. 비-2xx 응답은 `RestClient`가 기본 동작으로 예외(`HttpClientErrorException`/`HttpServerErrorException`)를 던지고, 그 예외가 `IndexingService`의 파일 단위 `catch (Exception)`에서 잡혀 해당 파일만 스킵됨 — 설계 R5("재시도 프레임워크 없음, 실패 파일 스킵")와 정확히 일치, **의도적으로 재시도가 없는 것으로 확인**(추가 조치 불필요). 예외 로그(`log.warn(..., fileFailure)`)에 원본 소스나 API 키가 노출되는지 확인 — `RestClientResponseException`은 응답 바디(Anthropic 쪽 에러 메시지)만 담고 요청 바디(잘린 소스코드)나 `x-api-key` 헤더는 포함하지 않음, 별도 로깅 인터셉터도 없음 — **로그를 통한 소스/키 유출 없음 확인**.

> **[보통] connect/read 타임아웃이 전혀 설정되어 있지 않음.** `restClientBuilder.baseUrl(...).defaultHeader(...).build()`뿐이고 `ClientHttpRequestFactorySettings`/`ClientHttpRequestFactory` 커스터마이징이 없어 JDK 기본 타임아웃(사실상 무제한에 가까움)을 그대로 씀. W2는 동기 단일 스레드 파이프라인이므로, 네트워크가 멈추면(Anthropic 쪽 지연·중간 프록시 문제 등) 그 파일 하나의 처리가 사실상 무기한 멈추고 전체 인덱싱 요청이 함께 멈춤. 설계 문서는 "재시도 없음"만 명시했고 "타임아웃 없음"까지 의도한 것으로 보이진 않음 — 재시도 정책과 달리 **기본 타임아웃 설정은 새 정책 도입이 아니라 인프라 안전장치**이므로 W2 스코프를 벗어나지 않는다고 판단, 지금 추가해도 오버엔지니어링이 아님. 조치 권장(예: connect 5s / read 30s 수준), 다만 커밋을 막을 정도는 아님(W2는 아직 실사용 트리거가 없어 "멈추면 그 수동 호출만 멈춘다"는 낮은 폭발반경).

### 1.9 `service/IndexingService.java` — 이상 없음 (R9 준수 확인)

파이프라인 오케스트레이션이 설계 §3 순서와 1:1 매칭. **R9(트랜잭션 밖 네트워크 호출) 직접 확인**: `processFile()`에서 `summarizationClient.summarizeFile(...)` 호출은 어떤 `@Transactional` 메서드에도 감싸여 있지 않고, 그 결과를 들고 `fileIndexWriter.writeFileResult(...)`(별도 빈의 `@Transactional` 메서드)를 호출하는 구조 — DB 커넥션이 네트워크 호출 동안 열려 있지 않음. 파일 단위 `try/catch`로 개별 실패를 스킵(레포 전체 `FAILED` 방지, §3-8/R2/R5)하는 것도 정확. 상태 전이(get-or-create → INDEXING → READY/FAILED)와 `deleteStaleFiles` 호출 순서도 설계 §3-2/3/7/8과 일치. `source.cleanup()`이 `finally`로 감싸져 있어 `resolveLocalDirectory()` 성공 이후의 모든 예외 경로에서 클론 임시 디렉토리가 정리됨(그 이전에 실패하면 `GitCloneSource` 스스로 정리 — §1.2 확인).

### 1.10 `service/FileIndexWriter.java` — 이상 없음, 설계상 의도적 선택 2건 모두 타당함 확인

**별도 빈으로 분리한 이유(자기 호출 프록시 우회 방지)** — 실제로 `IndexingService`가 생성자 주입으로 `FileIndexWriter` 인스턴스를 받아 호출하므로(`this.fileIndexWriter.writeFileResult(...)`, self-invocation 아님) `@Transactional`이 Spring AOP 프록시를 정상적으로 타는 구조 확인. 근거 있는 설계 선택.

**변경 파일을 delete+reinsert가 아니라 update-in-place로 처리한 것** — `SourceFile`은 같은 row(`id` 불변, 테스트로 검증됨)를 갱신하고 `code_chunk`/`file_summary`만 지우고 다시 씀 — FK 참조 안정성(예: 나중에 `learning_material.source_chunk_ids`가 특정 chunk id를 참조하는 상황이 생겨도 `source_file_id` 자체는 안정적으로 유지)과 불필요한 PK 재발급을 피한다는 점에서 타당함. `@Transactional` 메서드 내부에 네트워크 호출이 전혀 없음(순수 리포지토리 호출만) — R9 재확인.

`deleteStaleFiles`가 삭제 대상 파일 수만큼 개별 `delete()` 호출을 반복하는 것은 N+1스러운 패턴이지만, 삭제된 파일 수는 통상 리인덱싱 시 극소수일 것이고 W2 스코프(작은 샘플 레포) 기준으로는 문제없음 — 설계 R3와 동일한 논리로 조치 불필요.

### 1.11 `service/IndexingResult.java`, `IndexingException.java` — 이상 없음

단순 레코드/예외 클래스, 설계 그대로. `IndexingException`이 파일 단위 실패에는 쓰이지 않고 파이프라인 레벨 실패에만 쓰인다는 문서화도 정확(테스트로 검증됨: `pipelineLevelFailureMarksRepositoryFailed` vs `perFileFailureIsSkippedWithoutFailingTheWholeRepository`).

### 1.12 `domain/Repository.java`, `SourceFile.java` — 이상 없음

`@CreationTimestamp`/`@UpdateTimestamp` 적용, `insertable=false`는 `createdAt`만 유지(자동 생성값이므로 맞음), `updatable=false`는 `updatedAt`에서 제거됨 — 설계 §2.f/§6.7과 정확히 일치. W1 리뷰가 지적했던 "저장 직후 null / UPDATE 시 절대 안 바뀜" 문제를 정확히 해소함 — `IndexingServiceTest`가 `createdAt`/`updatedAt` 둘 다 not-null로 직접 검증하고 있어 회귀도 막혀 있음.

### 1.13 `repository/SourceFileRepository.java`, `CodeChunkRepository.java`, `FileSummaryRepository.java` — 이상 없음

`findByRepositoryId`(삭제 감지용), `findByRepositoryIdAndPath`(증분 조회, W1에서 이미 있었음), `deleteBySourceFileId` 2종(chunk/summary) — 전부 설계 §2.c/§3-6g/§5 체크리스트와 1:1 매칭, 전부 실제로 사용됨(W1 리뷰 미약#3이었던 "미사용 파인더" 문제가 W2에서 자연히 해소).

### 1.14 `application.yml`, `application-local.yml.example` — 이상 없음

`anthropic.*` 5개 프로퍼티 전부 `${ENV:default}` 패턴, 시크릿 리터럴 0 확인(`api-key`는 빈 문자열 fallback). `application-local.yml.example`도 실키 없이 안내 주석뿐 — W1과 동일한 패턴 유지. `management.endpoint.health.show-details: never`도 W1 그대로라 `anthropic.*` 설정값이 액추에이터로 유출되지 않음(재확인).

### 1.15 테스트 (`ChunkerTest`, `FileCollectorTest`, `LanguageDetectorTest`, `LocalPathSourceTest`, `GitCloneSourceTest`, `HaikuSummaryClientTest`, `IndexingServiceTest`) — 커버리지는 준수하나, **심각 #1과 직결되는 갭 1건**

`IndexingServiceTest`가 최초 인덱싱/재인덱싱 스킵/변경 파일 재요약/삭제 파일 cascade/파이프라인 실패/파일 단위 실패, 6개 시나리오를 Testcontainers 실DB로 검증 — 설계 §3 흐름과 R2/R4/R5/R9를 실질적으로 증명하는 좋은 테스트 세트. `HaikuSummaryClientTest`는 `MockRestServiceServer`로 요청 shape(헤더 포함 `x-api-key`)와 토큰 파싱을 검증 — 실네트워크 0회. `GitCloneSourceTest`도 `file://` 로컬 오리진만 써서 네트워크 0회 — 설계 R8 규율 그대로.

다만 `FileCollectorTest`엔 심볼릭 링크 케이스가 전혀 없음(§1.3 심각 #1과 직결) — 이 테스트가 있었다면 구현 시점에 바로 잡혔을 결함. qa-tester에게도 별도로 전달 권장.

---

## 2. 항목별 하드룰/리뷰 관점 체크

| 관점 | 결과 |
|---|---|
| 하드코딩된 키/토큰 | 없음. `application.yml`/`application-local.yml.example` 모두 env 플레이스홀더뿐. |
| 로그를 통한 시크릿/소스 유출 | 없음(§1.8에서 예외 메시지 구성 직접 확인 — 요청 바디/헤더 미포함). |
| 신규 LLM 호출 | **있음 — Haiku 요약, 설계 §6.1로 사전 승인됨.** 승인 범위(모델 프로퍼티화, truncate, max_tokens/temperature 제한) 그대로 구현됨. |
| 원본 소스 DB 저장 | 레포 파일 경계 안에서는 없음(설계대로 요약/청크만). **심각 #1로 인해 레포 경계 "밖"의 임의 파일은 저장될 수 있음 — 이건 신규 위반.** |
| 입력 검증 | 파일 크기/바이너리 필터는 있음. **심볼릭 링크 미검증(심각 #1)**. `GitCloneSource` URL 미검증(보통 #1, 현재 도달 불가). |
| N+1/트랜잭션 경계 | R9 직접 확인, 위반 없음(§1.9/§1.10). `deleteStaleFiles`의 개별 delete 반복은 W2 규모에서 무해. |
| 타임아웃/hang 방지 | `HaikuSummaryClient`(보통), `GitCloneSource`(보통) 둘 다 없음 — 재시도와는 별개로 인프라 안전장치 성격이라 지금 추가해도 스코프 이탈 아님. |
| 신규 의존성 | 없음(`build.gradle.kts` diff 없음 확인 — `git diff main -- build.gradle.kts` 결과 빈 diff). |
| 파일 삭제 | 없음. |
| 오버엔지니어링 | 없음. `@Async`/임베딩/계층요약/`estimated_cost`/REST 트리거 전부 스코프 밖으로 정확히 유지됨. `FileIndexWriter` 분리, update-in-place 두 가지 설계상 의도적 선택 모두 근거 확인·타당함(§1.10). |
| 설정 일관성 | `anthropic.*` 5개 프로퍼티, `application.yml` 기본값과 `AnthropicProperties` 기본값 완전 일치(모델 id `claude-haiku-4-5-20251001` 포함). |

---

## 3. 등급별 발견 사항 총정리

### 심각(critical) — 1건

1. **`FileCollector`가 심볼릭 링크를 걸러내지 않음** — 인덱싱 대상 디렉토리 바깥의 임의 파일이 "레포 파일"로 취급되어 해시·청킹·Haiku API 전송·DB 저장까지 이어질 수 있음. 직접 재현 확인. 현재는 `IndexingService`를 외부에서 트리거하는 경로가 없어 즉시 악용 불가하지만, 파이프라인 핵심 컴포넌트의 구조적 결함이라 지금 고쳐야 함. 완화안: `collect()`에 `Files.isSymbolicLink(p)` 필터 한 줄 추가(신규 의존성 불필요). (§1.3)

### 보통(moderate) — 3건

1. `GitCloneSource`가 `repositoryUrl`을 검증 없이 그대로 `git clone`에 넘김 — 인자 주입(`-`로 시작하는 값) 및 `file://` 스킴을 통한 로컬 파일 유출 가능성. 현재 아무도 이 클래스를 호출하지 않아 도달 불가능하지만 W4 REST 트리거 이전에 반드시 해결. (§1.2)
2. `GitCloneSource`의 클론 프로세스에 타임아웃/`GIT_TERMINAL_PROMPT=0`이 없어 무기한 hang 가능. (§1.2)
3. `HaikuSummaryClient`의 `RestClient`에 connect/read 타임아웃이 없어 네트워크 지연 시 파이프라인이 무기한 멈출 수 있음. 재시도(W4 스코프)와는 별개의 기본 안전장치라 지금 추가해도 스코프 이탈 아님. (§1.8)

### 미약(minor) — 5건

1. `LlmCallLog.java`(W2에서 손대지 않은 W1 파일)의 클래스 Javadoc이 여전히 "writing rows is wired in Week 4"라고 되어 있으나 실제로는 W2(§2.g 승인)부터 씀 — 문서 드리프트, 동작엔 영향 없음.
2. `Chunker`가 목표 크기를 크게 초과하는 단일 심볼(거대 함수/클래스)을 더 쪼개지 않음 — 파일 크기 상한(1MB)이 최종 방어선이라 하드 룰 위반은 아니고 W3 RAG 품질에만 영향. (§1.5)
3. 요약 입력 truncate가 UTF-16 char 인덱스 기준이라 이론상 서로게이트 페어 경계에서 잘릴 수 있음 — 실질 영향 미미. (§1.8 인접)
4. `IndexingService.processFile`과 `FileIndexWriter.writeFileResult`가 같은 파일에 대해 `findByRepositoryIdAndPath`를 각 1회씩, 총 2회 조회함 — R9(트랜잭션 경계 분리)상 구조적으로 필요한 재조회라 고전적 N+1은 아니며 W2 규모에서 무해. (§1.9/§1.10)
5. `GitCloneSource.identifierFor`가 슬래시/콜론이 없는 URL을 받으면 `owner/repo` 대신 원본 문자열을 그대로 반환 — 극단적 엣지케이스, 실사용 경로(GitHub HTTPS/SSH URL)엔 영향 없음. (§1.2)

---

## 4. Agent A에게 요청

1. **심각 #1(`FileCollector` 심볼릭 링크)을 먼저 고쳐주세요.** `Files.isSymbolicLink(p)`를 `collect()`의 필터 체인에 추가하는 한 줄 수정으로 충분해 보입니다(새 의존성 불필요, 새 설계 문서 불필요 — 이미 승인된 §2.a "파일 필터링" 범위 안의 버그 수정으로 판단). 수정 후 `FileCollectorTest`에 심볼릭 링크가 루트 바깥을 가리키는 경우를 배제하는 회귀 테스트를 하나 추가해주세요.
2. 보통 #1/#2(`GitCloneSource` URL 검증·타임아웃)와 보통 #3(`HaikuSummaryClient` 타임아웃)은 **지금 커밋을 막을 사유는 아니지만**, `docs/backlog.md`에 "[W4 REST 트리거 이전 필수]" 항목으로 남겨주세요 — 지금 고쳐도 좋고(트리비얼한 수정들이라 스코프 이탈은 아니라고 판단합니다), W4 설계 시점에 한 번에 다뤄도 됩니다. 어느 쪽이든 본 리뷰가 명시적으로 짚었다는 근거만 backlog에 남으면 됩니다.
3. 위 항목들 반영 후, 다시 리뷰 요청해주시면 심각 #1 해소를 확인하고 **구현 로그("why" 로그)** 작성 요청으로 넘어가겠습니다.

**커밋 보류.** 위 심각 #1이 해소되기 전까지는 형상관리(커밋)를 진행하지 않습니다 — CLAUDE.md/WORKFLOW.md가 규정한 "리뷰 → (이상 없으면) 로그 → 커밋" 순서상, 심각 발견이 있는 상태에서 커밋으로 넘어가는 것은 리뷰어 역할 범위를 벗어난다고 판단합니다.

---

## 재검토 (Re-review)

> 대상: 위 심각 #1 및 보통 #3 관련 3건 수정분(재검토 지시 기준). `./gradlew test` 52/52 PASS는 재검토 요청자가 이미 확인한 값을 신뢰하고 재실행하지 않았음(정적 리딩으로만 검증).

### 심각 #1 (`FileCollector` 심볼릭 링크) — **RESOLVED**

`collect()`의 스트림에 `.filter(p -> !Files.isSymbolicLink(p))`가 `Files::isRegularFile`보다 **먼저** 삽입됨(`FileCollector.java:39-40`) — 순서가 정확함. `Files.isRegularFile`은 기본적으로 링크를 따라가 타겟을 확인하므로, 이 필터가 뒤에 있었다면 여전히 취약했을 것인데 그렇지 않음. 또한 `Files.walk(rootDir)`은 `FOLLOW_LINKS` 옵션을 넘기지 않은 기본 호출(`FileCollector.java:30`)이라 디렉토리 심볼릭 링크는애초에 따라 들어가지 않음(순환/탈출 재유입 경로 없음) — 파일 심볼릭 링크만 신경 쓰면 충분하다는 원래 분석과 일치.

수정은 "루트 바깥을 가리키는 링크만"이 아니라 **모든 심볼릭 링크를 무조건 제외**하는 더 단순하고 보수적인 형태로 구현됨(권장했던 두 완화안 중 "전자" 그대로 채택) — 부가 효과로 "루트 안쪽을 가리키는 링크"로 인한 중복 수집(같은 콘텐츠가 실제 파일 경로와 링크 경로 두 번 청킹·요약되어 이중 과금되는 경로)까지 막아, 애초 리뷰가 짚지 않았던 잠재 이슈까지 함께 닫힘.

신규 테스트 2건(`FileCollectorTest.java:114-155`) 모두 실질적임:
- `excludesSymlinksThatEscapeTheRootDirectory` — 루트 바깥 `@TempDir`에 실제 시크릿 문자열을 담은 파일을 만들고, 그걸 가리키는 링크가 수집 결과에서 **완전히 배제**되는지 `containsExactly(Main.java)`로 정확히 확인(단순 size 비교가 아님 — 의미 있는 단언).
- `excludesSymlinksThatPointWithinTheRootTooToAvoidDoubleCollectionViaTheirTarget` — 위에서 설명한 부가 효과(내부 링크로 인한 이중 수집)까지 회귀 방지.
- 둘 다 `Files.createSymbolicLink`가 실패하면(`UnsupportedOperationException`/`IOException`) `Assumptions.abort`로 우아하게 스킵 — CI 환경이 심볼릭 링크 생성을 막는 경우에도 빌드가 실패로 오염되지 않으면서 로컬/대부분의 CI에서는 실질적으로 검증됨.

재현 스크립트로 확인했던 원래 취약점(`Files.walk` + `Files.isRegularFile`가 링크 타겟을 그대로 노출)이 정확히 이 한 줄로 닫히는 것을 코드 읽기로 재확인. **결론: 심각 #1 완전히 해소.**

### 수정 2 — Blank/whitespace 요약 처리 — **검증 완료, 정상**

`IndexingService.processFile()`(`IndexingService.java:136-142`)에서 `summarizationClient.summarizeFile(...)` 호출 직후, `fileIndexWriter.writeFileResult(...)` 호출 **이전에** `summary.summaryText() == null || summary.summaryText().isBlank()`를 확인해 `IllegalStateException`을 던짐. 이 예외는 `writeFileResult` 호출부에 도달하기 전에 발생하므로 **빈 `file_summary` row가 저장될 경로가 존재하지 않음**(DB에 아무것도 안 씀) — 확인.

이 예외는 `indexRepository()`의 파일 단위 `try { processFile(...) } catch (Exception fileFailure)`(`IndexingService.java:85-95`)에 그대로 잡혀 기존 파일 단위 실패 격리 경로(스킵 + `failed++` + 로그, 레포 전체는 `FAILED`로 가지 않음)를 그대로 탐. 새 시드 seam(서비스 계층에서 체크)이 `HaikuSummaryClient`가 던지는 HTTP 예외와 동일한 catch 경로로 합류하므로 별도 처리 분기가 생기지 않음 — seam 선택이 적절함(클라이언트 쪽에 체크를 넣었다면 `SummarizationClient` 인터페이스 계약이 모호해졌을 것).

`IndexingServiceTest.blankSummaryIsTreatedAsAPerFileFailureAndDoesNotAbortTheRun`(`IndexingServiceTest.java:236-259`)이 `failed=1`, `processed=count-1`, 레포 상태 `READY`(전체 실패 아님), 대상 파일의 `SourceFile` row 부재, 그리고 `fileSummaryRepository.findAll()`에 blank text row가 전혀 없음(`noneMatch(isBlank)`)까지 4중으로 확인 — 의미 있는 테스트.

**신규 발견(미약/minor):** `summarizeFile` 호출은 이미 Anthropic API에 실제로 전송되어 응답(및 토큰 사용량)을 받은 뒤 blank로 판정되므로, 그 호출은 실제 비용을 발생시켰음. 그런데 예외가 `writeFileResult` 도달 전에 던져지므로 `llm_call_log` insert(`FileIndexWriter.java:75-77`, 같은 트랜잭션 안에서 `FileSummary`와 함께 기록됨)도 함께 스킵됨 — 이 케이스만 토큰 사용량이 로깅되지 않는 "코스트 트래킹 사각지대"가 생김. `estimated_cost`는 W4까지 어차피 NULL이라 하드 룰(원본 미보존/신규 LLM 호출 승인 범위) 위반은 아니고, blank 응답 자체가 드문 엣지케이스라 임팩트도 작음 — **미약(minor)**으로 분류, 지금 조치 불필요. Backlog에 한 줄 남기는 것을 권장(아래 참조).

### 수정 3 — RestClient 타임아웃 — **검증 완료, 정상**

`AnthropicRestClientCustomizer`(신규 `@Component`, `RestClientCustomizer` 구현)가 `AnthropicProperties`의 `connectTimeoutSeconds`(기본 5)/`readTimeoutSeconds`(기본 30)로 `ClientHttpRequestFactorySettings`를 구성해 주입받은 `RestClient.Builder`에 적용함. Spring Boot의 `RestClientAutoConfiguration`은 프로토타입 스코프 `RestClient.Builder` 빈을 만들 때 등록된 모든 `RestClientCustomizer` 빈을 실행한 뒤 그 빌더를 주입하므로, `HaikuSummaryClient`의 생성자 주입 `RestClient.Builder`(`HaikuSummaryClient.java:43`)는 **실제로 이 커스터마이저를 거친 빌더**를 받음 — 프로덕션 경로에서 타임아웃이 적용됨을 확인.

`HaikuSummaryClientTest`의 모든 테스트 메서드가 `RestClient.builder()`를 직접 호출해 만든 빌더에 `MockRestServiceServer.bindTo(builder)`를 붙이는 구조(Spring 컨텍스트 미기동, `@SpringBootTest` 아님) — 이 경로는 `RestClientAutoConfiguration`을 전혀 타지 않으므로 커스터마이저가 적용될 여지가 없음 — "테스트에 영향 없음" 주장이 코드로 확인됨. `HaikuSummaryClient` 생성자 자체도 `.requestFactory(...)`를 호출하지 않도록 그대로 유지되어 있어(구 버전처럼 생성자에서 타임아웃을 걸었다면 목 서버용 요청 팩토리를 덮어썼을 것) 리뷰가 요구한 정확한 위치에 수정이 들어감.

타임아웃 값(connect 5s / read 30s)은 상식적인 범위. 신규 의존성 없음 확인(`ClientHttpRequestFactories`/`ClientHttpRequestFactorySettings`는 `spring-boot`에 이미 포함, `git diff main -- build.gradle.kts` 여전히 빈 diff). `application.yml`/`AnthropicProperties`의 기본값(5/30) 완전 일치, 시크릿 없음.

**신규 발견(미약/minor, 테스트 커버리지):** `AnthropicRestClientCustomizerTest.installsARequestFactoryOnTheGivenBuilder`가 `verify(builder).requestFactory(any(ClientHttpRequestFactory.class))`만 확인하고, 실제로 설정한 타임아웃 값(2s/9s로 세팅해놓고)이 만들어진 `ClientHttpRequestFactory`에 반영됐는지는 단언하지 않음 — 즉 "뭔가 requestFactory가 호출됐다"만 검증하고 "그 값이 맞다"는 미검증. 구현 자체는 `ClientHttpRequestFactorySettings.DEFAULTS.withConnectTimeout(...).withReadTimeout(...)`를 그대로 쓰는 단순한 코드라 오검증 가능성은 낮지만, 테스트 품질 관점에서 미약한 갭. 지금 커밋을 막을 사유는 아님.

**신규 발견(참고, minor 미만/관찰):** `AnthropicRestClientCustomizer`는 컨텍스트 안의 **모든** `RestClient.Builder` 빈에 무차별 적용되는 구조(현재는 `HaikuSummaryClient`가 유일한 소비자라 문제 없음, 그렙으로 확인). 향후(W4+) Anthropic이 아닌 다른 외부 API용 `RestClient` 소비자가 추가되면 이 커스터마이저가 의도치 않게 anthropic 전용 타임아웃 값을 그 빌더에도 적용하게 됨 — 지금 조치 불필요, 두 번째 소비자가 생기는 시점에 커스터마이저를 anthropic 전용 빈 이름/한정자로 스코프를 좁히면 됨. 기록만 남김.

### 리그레션 스캔 결과

수정 3건이 서로 나쁘게 상호작용하는 지점 없음:
- blank-summary 예외 처리(수정 2)는 `llm_call_log` insert가 있는 `writeFileResult` 이전에 위치해 트랜잭션/상태 전이와 충돌 없음(위 미약 발견 1건 제외).
- 커스터마이저(수정 3)는 심볼릭 링크 필터(수정 1)나 blank-summary 체크(수정 2)와 완전히 독립된 레이어(HTTP 클라이언트 설정 vs 파일 수집 vs 서비스 로직)라 교차 영향 없음.
- `git diff main -- build.gradle.kts`는 여전히 빈 diff — 3건 모두 신규 의존성 없이 구현됨 확인.
- `docs/backlog.md`에 보통 #1/#2(`GitCloneSource`)/보통 #3(당시 `HaikuSummaryClient` 타임아웃, 이번에 해소됨) 항목이 실제로 기록되어 있음을 확인(`docs/backlog.md:19-21`) — 오케스트레이터가 유예하기로 한 항목들이 유실 없이 추적되고 있음.

### 신규 발견 총정리 (이번 재검토에서 새로 나온 것만)

- **미약** `FileIndexWriter.writeFileResult` 도달 전에 blank-summary 예외가 던져지면서, 실제로 발생한 Haiku 토큰 사용량이 `llm_call_log`에 기록되지 않는 코스트 트래킹 사각지대. Backlog 권장 문구: "[미약] blank Haiku 응답 시 `llm_call_log` 미기록(토큰은 실제 소비됨) — W4 비용 계산 붙일 때 함께 재검토."
- **미약** `AnthropicRestClientCustomizerTest`가 `requestFactory(...)` 호출 여부만 확인하고 실제 타임아웃 값 반영은 미검증.
- **관찰(조치 불필요)** `AnthropicRestClientCustomizer`가 모든 `RestClient.Builder` 빈에 무차별 적용되는 구조 — 현재는 소비자가 하나뿐이라 무해, 두 번째 외부 API 클라이언트가 생기는 시점에 재검토.

### 최종 판정: **PASS**

심각 #1 완전 해소, 수정 2/3 모두 의도대로 정확히 동작함을 코드 읽기로 확인. 이번에 새로 나온 3건은 전부 미약/관찰 수준이라 커밋을 막을 사유가 아님 — Agent A가 원하면 backlog 한 줄 추가로 충분(선택 사항, 블로킹 아님). **구현 로그("why" 로그) 작성 요청 단계로 진행 가능.**
