# Week 2 설계 — 인덱싱 파이프라인 (Phase 0 / Week 2, "심장")

> 상태: **구현 완료 · 리뷰 PASS · 구현 로그 작성 완료(§7)** (아래 §6 결정 잠금 반영, 리뷰: `docs/reviews/week2-indexing.md`)
> 담당: Agent A (agent-a-coder)
> 관련 스펙: PROJECT_SPEC §3(데이터 모델), §4(Week 2), CLAUDE.md Hard Rules·§4 아키텍처 불변식, WORKFLOW §3
> 선행 문서: `docs/design/week1-skeleton-db.md`(스키마·엔티티 as-built), `docs/backlog.md`(W1 리뷰 후속)

이 문서는 **설계만** 담는다. 코드/의존성/LLM 호출은 아직 만들지 않는다. 특히 이번 주는 **프로젝트 최초의 LLM 호출**을 도입하므로, CLAUDE.md Hard Rule("LLM 호출을 새로 추가하기 전에 물어볼 것")에 따라 §6의 승인 없이는 구현에 들어가지 않는다.

---

## 1. 이번 주 Scope

PROJECT_SPEC §4 Week 2 그대로:

- 로컬 경로 또는 단일(공개) 레포 파일 수집 → 언어별 파싱 → 청킹
- 파일 `content_hash` 저장, 해시가 같으면 재요약 스킵(증분 처리)
- 파일별 요약(**Haiku**) → `file_summary` 저장

### Non-goals (이번 주에 명시적으로 안 하는 것)

- **임베딩 생성·유사도 검색** (`code_chunk.embedding` 채우기, pgvector 인덱스) → W3.
- **계층 요약(모듈→레포)** → W3. W2는 파일 층만 만든다.
- **`@Async` 백그라운드 처리, REST 트리거 엔드포인트, 프롬프트 캐싱, `llm_call_log`의 비용(`estimated_cost`) 계산** → W4. (단, `llm_call_log`의 토큰수 기록 자체는 W2에서 시작할지 여부를 §2.g에서 별도로 논의·제안한다.)
- **GitHub OAuth·private 레포·남의 레포** → Phase 1 (CLAUDE.md Non-goals). W2가 다루는 "단일 레포"는 인증 없이 접근 가능한 **공개** 레포 또는 로컬 경로로 한정.
- **동시성/병렬 파일 처리** → W2는 파일을 한 번에 하나씩, 단일 스레드로 순차 처리한다. 병렬화는 이후 성능 이슈가 실제로 확인되면 별도 슬라이스로.
- **재시도/백오프 프레임워크** → 없음. 실패한 파일은 스킵하고 계속 진행(§4 R5).
- **엔티티에 비즈니스 로직 없음**은 W1과 동일 원칙 유지 — 파이프라인 로직은 `service/`·`indexing/`·`llm/`에 둔다.

---

## 2. 핵심 결정 (선택 · 기각한 대안 · 이유)

### 2.a 파일 수집 소스 — 로컬 경로 + (보조) git clone

| 후보 | 판정 | 이유 |
|---|---|---|
| **로컬 파일시스템 경로** | ✅ 채택(주) | 네트워크 의존 없음, 결정적, 샘플 레포로 디버깅하기 가장 쉬움(CLAUDE §5). 파이프라인 입력을 "디스크 위의 디렉토리"로 추상화하면 이후 어떤 소스든 여기로 수렴시킬 수 있음. |
| **`git clone`(공개 레포 URL, 시스템 git 셸아웃)** | ✅ 채택(보조) | "레포 하나 넣으면 학습자료가 나온다"는 실제 제품 시나리오에 필요. `ProcessBuilder`로 시스템 `git`을 얕은 클론(`--depth 1`)하는 방식은 **신규 Gradle 의존성이 없음**(JGit 등 라이브러리 불필요) — Hard Rule("새 의존성 추가 전 물어볼 것")을 건드리지 않는 가장 단순한 방법. 클론 결과 디렉토리를 로컬 경로 소스와 동일한 인터페이스로 취급. |
| GitHub REST API로 파일 개별 fetch | ❌ 기각 | git clone보다 구현이 복잡(페이지네이션, rate limit, 트리 재귀 조회)하고 얻는 이점이 없음. v0엔 과함. |
| JGit(순수 Java git 구현) | ❌ 기각 | 신규 의존성. 시스템 `git` 셸아웃으로 충분한데 굳이 라이브러리를 더할 이유가 없음. |

**설계:** `indexing/` 패키지에 작은 전략 인터페이스 `RepositorySource`(로컬 디렉토리 경로를 반환)를 두고, `LocalPathSource`(이미 존재하는 경로 그대로 사용)와 `GitCloneSource`(임시 디렉토리에 `--depth 1` 클론 후 그 경로 반환, 인덱싱 종료 후 임시 디렉토리 삭제)를 구현한다. 어느 쪽이든 이후 파이프라인은 "로컬 디렉토리 하나"만 알면 된다.

**`repository.identifier` 매핑:**
- git URL 소스: URL에서 `owner/repo`를 파싱해 identifier로 사용(예: `octocat/hello-world`).
- 로컬 경로 소스: 정규화된 절대경로에 `local:` 접두어를 붙여 identifier로 사용(예: `local:/Users/d/dev/sample-repo`) — owner/repo 형태 identifier와 네임스페이스 충돌 방지.

**파일 필터링(공통, 수집 단계에서 적용):**
- 디렉토리 전체 제외: `.git/`, `node_modules/`, `target/`, `build/`, `dist/`, `.gradle/`, `.idea/`, `vendor/`, `__pycache__/`, `venv/`, `.venv/`, `.next/` 등 통상적인 vendored/build 산출물.
- 바이너리 파일 제외: 파일 앞부분 바이트에 NUL(`0x00`)이 있거나 UTF-8 디코딩이 실패하면 바이너리로 간주하고 스킵(로그만 남김, 에러 아님).
- 파일 크기 상한: 파일당 예) 1MB 초과 시 전체 스킵(생성된 파일·데이터 파일일 가능성이 높고, 어차피 요약 입력 상한(§2.d)을 훨씬 초과함).
- 확장자 화이트/블랙리스트는 두지 않음(언어 감지가 이미 확장자 기반이라 이중 관리 불필요) — 위 필터를 통과하면 언어 불명이어도 일단 수집하고, 언어=null로 처리.

### 2.b 언어 감지 & 파싱/청킹 전략 — 핵심 결정

| 후보 | 판정 | 이유 |
|---|---|---|
| 고정 라인 윈도우(언어 무관, N줄씩 자르고 겹치기) | ❌ 기각(단독 사용) | 구현은 가장 단순하지만 함수/클래스 중간에서 잘려 요약·이후 RAG(W3) 품질을 해침. 의존성은 없지만 "심장" 기능치고 품질이 너무 낮음. |
| AST 기반(tree-sitter 등) | ❌ 기각(v0) | 언어별 정확한 함수/클래스 경계를 얻을 수 있지만, 언어별 grammar 바인딩이 필요한 **무거운 신규 의존성**이고 네이티브 라이브러리 통합 리스크가 큼. "오버엔지니어링 금지" 원칙과 6주 타임박스에 안 맞음. 품질이 실제로 부족하다고 판명되면(W3 RAG 검증 시) 그때 재검토 후보로 backlog. |
| **정규식 기반 언어 휴리스틱 + fallback 고정 윈도우** | ✅ 채택 | 신규 의존성 0개(표준 `java.util.regex`만). 언어별로 함수/클래스 선언 줄(Java `(public\|private\|protected\|static...).*\{`, Python `^def `/`^class `, JS/TS `function `/`class `/화살표 함수 등)을 찾아 그 경계로 자름. 경계를 못 찾는 파일(설정파일·마크다운·인식 못하는 언어)은 고정 라인 윈도우로 폴백. tree-sitter만큼 정확하지는 않지만 "함수/클래스 단위로 대체로 묶인다" 수준은 충분히 달성하고, v0 품질 검증(사람이 요약을 눈으로 확인)에 적합. |

**언어 감지:** 확장자 매핑 테이블(`.java`→java, `.py`→python, `.js`/`.jsx`→javascript, `.ts`/`.tsx`→typescript, `.go`→go, `.rb`→ruby, `.md`→markdown, 등). 콘텐츠 스니핑 라이브러리(linguist류)는 추가하지 않음 — 확장자만으로 v0엔 충분. 매핑에 없는 확장자는 `language=null`, 청킹은 고정 윈도우 폴백.

**청크 크기/경계 정책:**
- 목표 청크 크기: 약 100~150줄 또는 약 1500~2000자 중 먼저 도달하는 쪽에서 자름(정규식으로 찾은 다음 경계 전까지).
- 구조적 경계(정규식 매치)로 자르는 경우 겹침(overlap) 없음 — 경계 자체가 의미 단위이므로 불필요.
- 고정 윈도우 폴백은 100줄 단위 + 10줄 겹침(임의의 지점에서 자르므로 경계 문맥 유실을 조금 보완).
- `code_chunk`에 저장: `content`(청크 텍스트, 최소 단위), `symbol_name`(정규식이 캡처한 함수/클래스명, 폴백 청크는 null), `start_line`/`end_line`. `embedding`은 W2에서 계속 NULL(W3에서 채움) — W1 스키마·엔티티 그대로 재사용, 변경 없음.

**파일 요약(Haiku)과 청킹의 관계 — 별도 입력 소스로 결정:** 파일 요약의 LLM 입력은 청크를 이어붙인 것이 아니라 **원본 파일 내용을 문자수 상한으로 truncate한 것**을 그대로 사용한다(§2.d). 청크 concat 방식(청킹 결과를 재사용해 요약 입력을 만드는 방식)도 검토했으나, 임의 청크 경계에서 잘린 텍스트를 이어붙이면 요약 품질이 오히려 예측하기 어려워지고, 두 관심사(RAG용 청킹 vs 요약용 컨텍스트)를 커플링시켜 코드가 복잡해짐 — 이득 대비 결합도가 높아 기각. 파일 요약과 청킹은 같은 파일 콘텐츠를 입력으로 받는 **독립된 두 단계**로 유지한다(둘 다 파일을 한 번만 읽으므로 원본 재조회 비용도 없음).

### 2.c 증분 처리 — sha-256 `content_hash`

CLAUDE.md §4 "파일 단위 해시가 같으면 재요약 안 함"을 그대로 구현한다.

- 수집된 각 파일의 바이트 내용으로 sha-256 hex 해시 계산.
- 기존 `SourceFile`을 `(repository_id, path)`로 조회(**`SourceFileRepository.findByRepositoryIdAndPath`** — W1에서 이미 선제 추가된 파생 쿼리, W2가 첫 실사용처이자 첫 테스트가 됨).
  - **없음(신규 파일)** → `SourceFile` insert, 청킹 + Haiku 요약 실행.
  - **있고 해시 동일** → **스킵**. 기존 `file_summary`/`code_chunk`를 그대로 재사용. LLM 호출 없음, 청킹도 다시 안 함. (이번 주기 아키텍처 불변식의 핵심 — 로그로 스킵 개수를 남겨 "이번 재인덱싱에서 몇 개를 재사용했는지"를 보여줄 수 있게 함.)
  - **있고 해시 다름(변경된 파일)** → 기존 `code_chunk`/`file_summary` 삭제 후 재청킹 + 재요약, `content_hash`/`language` 갱신.
- **삭제된 파일 처리**: 이번 스캔에서 발견된 경로 집합과, DB에 이미 있는 해당 레포의 `SourceFile.path` 집합을 비교해, DB에만 있고 디스크엔 없는 `SourceFile`을 삭제(`ON DELETE CASCADE`로 `file_summary`/`code_chunk`도 함께 삭제됨, W1 스키마 그대로). 이를 위해 `SourceFileRepository`에 레포 단위 전체 조회 메서드(`findByRepositoryId` 또는 경로만 뽑는 프로젝션)를 새로 추가해야 함(W1엔 없음).
- **동시성은 W2에서 다루지 않음**: 인덱싱은 동기 메서드 호출 하나로 트리거되고(테스트/수동 호출), 같은 레포에 대한 동시 실행을 막는 락은 없음. 실질 위험은 낮음(REST 트리거가 아직 없어 동시 호출 경로 자체가 없음) — W4에서 `@Async` + REST 트리거가 생길 때 "이미 INDEXING인 레포는 재시작 거부" 같은 가드를 정식으로 설계한다(§4 위험에도 명시).

### 2.d 파일 요약 = Haiku — ⚠️ 열린 결정(사용자 승인 필요, 프로젝트 최초의 LLM 호출)

CLAUDE.md Hard Rule: "LLM 호출을 새로 추가하기 전에 물어볼 것." 아래는 **제안**이며, 사용자 승인 전까지 구현하지 않는다.

**모델:** Claude **Haiku** 계열(PROJECT_SPEC §4 명시). 정확한 model id 문자열은 지금 하드코딩하지 않고 `application.yml`의 프로퍼티(예: `anthropic.model.haiku`)로 빼서, 구현 시점에 Anthropic 문서에서 최신 Haiku 모델 id를 확인해 채운다(모델 id가 자주 바뀌므로 설정으로 분리).

**클라이언트 — Spring `RestClient` vs Anthropic 공식 Java SDK:**

| 후보 | 판정 | 이유 |
|---|---|---|
| **Spring `RestClient`**(이미 `spring-boot-starter-web`에 포함, Boot 3.2+ 내장) | ✅ 권장 | **신규 의존성 0개**. 호출 지점이 "파일 하나 요약" 단 하나뿐인 W2 스코프엔 충분 — 단건 POST `/v1/messages`, 응답 JSON 파싱(텍스트 + `usage.input_tokens`/`usage.output_tokens`)만 하면 됨. |
| Anthropic 공식 SDK(`com.anthropic:anthropic-java`) | ❌ 기각(W2엔) | 타입 세이프·재시도·스트리밍·프롬프트 캐싱(cache_control 헤더)을 기본 지원해 W4(프롬프트 캐싱·다양한 호출 패턴)엔 값어치가 커지지만, 지금은 신규 의존성 승인이 필요하고 W2엔 그 기능들을 안 씀. 호출 패턴이 복잡해지는 W4 시점에 재검토(그때 새 의존성으로 다시 승인 요청). |

**프롬프트 형태:**
- 시스템 프롬프트: "코드 파일을 읽고 목적/역할 중심의 간결한 기술 요약을 2~4문장으로 작성. 코드를 그대로 재현하지 말 것."
- 유저 메시지: 파일 경로 + 언어 + (아래 상한이 적용된) 파일 원본 내용.
- 응답: 순수 텍스트(JSON 스키마 강제 안 함 — 파싱 리스크·토큰 낭비 최소화).
- `max_tokens`(출력 상한) 낮게 고정(예: 300) — 요약이 길어질 이유가 없음.
- temperature 낮게(예: 0.2) — 일관성 우선.

**입력 최소화(토큰 비용 방어):** 파일 원본 내용을 문자수 상한(예: 6000자 ≈ 입력 토큰 1500 내외)으로 truncate해서 보냄. 레포 전체나 여러 파일을 한 번에 넣지 않음(아키텍처 불변식 §4 "레포 전체를 컨텍스트에 넣지 않는다"). 상한을 넘는 파일은 앞부분만 잘라 보내고 로그에 truncate 여부 표시(별도 컬럼 추가는 안 함 — 오버엔지니어링).

**대략적 비용 감(정확한 단가는 구현 시점 Anthropic 가격표로 재확인 필요):** Haiku급 모델은 Sonnet 대비 입출력 단가가 한 자릿수 배 저렴함. 샘플 레포(파일 30개, 평균 입력 ~1000토큰/출력 ~150토큰) 1회 인덱싱은 총 입력 ~3만 토큰/출력 ~4500토큰 — 센트 단위. 실제 레포(파일 500개)는 선형으로 ~500배지만, **증분 해시 스킵(§2.c) 덕분에 재인덱싱은 변경분만** 호출됨 — 비용 방어의 핵심은 "매 호출을 싸게"가 아니라 "안 바뀐 건 아예 안 부른다"는 것.

**개발/디버깅 규율(CLAUDE §5 재확인):** 파이프라인 로직 검증은 작은 샘플 레포(테스트 픽스처, 5~10개 파일) + Haiku로만 한다. 단위 테스트는 실제 네트워크 호출 없이 `HaikuSummaryClient`를 목(mock)/스텁으로 대체 — 테스트 실행이 토큰을 태우지 않게 한다. 실제 Haiku 호출은 사용자가 명시적으로 요청하는 수동 검증 1~2회로 제한.

### 2.e 원본 미보존 재확인

- `file_summary`는 요약 텍스트만 저장(W1 스키마 변경 없음).
- `code_chunk`는 RAG 최소 단위 청크 텍스트만 저장 — W1 §3.4에서 이미 "원본 통째 보존 금지"와 "청크는 최소 단위로 의도적 보관"의 경계를 문서화했고, W2는 그 경계를 그대로 따른다. 새로운 원본 보존 지점을 추가하지 않는다.
- 원본 파일 바이트는 파이프라인 실행 중 **메모리에서만** 다뤄진다(수집→해시→청킹→요약 입력 truncate) — 디스크/DB 어디에도 "다음 재인덱싱을 위해 원본을 캐싱"하는 로직을 두지 않는다. 재인덱싱은 항상 소스(로컬 경로 또는 새 git clone)에서 다시 읽는다.
- git clone 소스는 인덱싱 종료 후 임시 클론 디렉토리를 삭제(성공/실패 무관하게 `finally`) — 클론된 원본이 서버에 영구적으로 남지 않게 함.

### 2.f `repository.status` 전이 + 타임스탬프 자동화 선결 과제

**전이:** `PENDING`(최초 생성 또는 아직 인덱싱 안 됨) → `INDEXING`(파이프라인 시작 시 설정) → `READY`(전 과정 성공, `last_indexed_at = now()` 갱신) 또는 `FAILED`(파이프라인 레벨의 예외 — 예: git clone 실패, DB 연결 불가 — 발생 시). 개별 파일 하나의 실패(파싱 실패·LLM 호출 실패)는 레포 전체를 `FAILED`로 만들지 않는다 — 스킵하고 계속 진행(§4 R2/R5). 상태 전이는 `IndexingService`(파이프라인을 감싸는 try/finally)에서 관리.

**Repository row 생성:** W2엔 아직 REST 트리거가 없으므로, `IndexingService.indexRepository(identifier, source)` 자신이 `RepositoryRepository.findByIdentifier`로 조회하고 없으면 `status=PENDING`으로 새로 생성한다(get-or-create).

**타임스탬프 자동화 — `docs/backlog.md`의 "[W2 시작 전]" 항목을 여기서 처리:** 현재 `Repository`/`SourceFile`의 `created_at`/`updated_at`은 `insertable=false, updatable=false` + DB `DEFAULT now()`뿐이라, (1) save 직후 in-memory 객체의 타임스탬프가 null이고 (2) `updated_at`이 UPDATE 시 절대 갱신되지 않는다. W2가 `repository.status`를 여러 번 갱신(PENDING→INDEXING→READY/FAILED)하고 `source_file.content_hash`도 갱신하므로, 이 결함이 있는 채로 파이프라인을 얹으면 상태 변경 시각을 전혀 알 수 없게 된다 — **W2 구현에 앞서 반드시 고친다.**

- **채택:** Hibernate `@CreationTimestamp`/`@UpdateTimestamp` 애노테이션을 `Repository.createdAt/updatedAt`, `SourceFile.createdAt/updatedAt`에 적용(신규 의존성 없음, Hibernate 코어 기능). 컬럼의 `insertable`/`updatable`을 Hibernate가 관리하도록 바꾸고, DB `DEFAULT now()`는 안전망으로 유지.
- **기각:** DB 트리거(`BEFORE UPDATE` 함수) — 동작은 하지만 로직이 SQL과 Java 두 곳에 나뉘고, Flyway 마이그레이션에 트리거 DDL을 추가해야 해서 관리 지점이 늘어남. 애노테이션 방식이 기존 JPA-first 스타일과 일관되고 더 단순.
- 이 수정은 **새 기능이 아니라 W1 리뷰에서 이미 필요성이 합의된 결함 수정**이라 W2 체크리스트에 포함해 바로 진행할 계획이지만, 혹시 사용자가 별도 확인을 원할 수 있어 §6에 항목으로 남겨둔다.

### 2.g `llm_call_log` — W2부터 최소 기록 시작 (제안)

PROJECT_SPEC은 "비용 기록"을 W4로 예정했지만, 아래 이유로 **W2부터 최소 기록을 시작하는 것을 제안**한다(사용자 승인 필요, §6).

- Anthropic API 응답은 매 호출마다 `usage.input_tokens`/`usage.output_tokens`를 이미 포함해서 돌려준다 — **추가 API 호출 없이** 얻을 수 있는 데이터.
- `llm_call_log` 테이블·JPA 리포지토리는 W1에서 이미 만들어졌고 지금 미사용 상태 — 파이프라인에서 insert 한 줄 추가하는 정도로 비용이 매우 낮음.
- "요청당 $1 → $?" 서사(PROJECT_SPEC §0, Week 6)의 진짜 흥미로운 지점은 **"레포를 처음 인덱싱할 때 드는 원가"**인데, 그 원가가 실제로 발생하는 시점이 바로 W2다. W4까지 미루면 이미 증분 스킵이 W2부터 걸려 있어서 "첫 인덱싱 원가"를 재현하기 어려워진다.
- **범위는 최소로 한정**: `model`, `input_tokens`, `output_tokens`, `purpose="FILE_SUMMARY"`, `repository_id`만 채우고, `estimated_cost`는 W2엔 **NULL로 남긴다**(가격표 상수·계산 로직은 W4에서 비용 리포트를 실제로 만들 때 추가 — 지금 만들면 가격이 바뀔 때 유지보수 지점만 늘어남, 오버엔지니어링).

---

## 3. 처리 흐름 (파이프라인 단계)

동기(synchronous) 단일 스레드로 동작. W4에서 이 메서드 전체를 `@Async`로 감싸고 REST 트리거를 앞에 붙인다(아래 9번 참고).

1. **진입점** `IndexingService.indexRepository(String identifier, RepositorySource source)` — `service/`.
2. `RepositoryRepository.findByIdentifier` 조회, 없으면 `status=PENDING`으로 생성 — `service/` + `repository/`.
3. `status = INDEXING`으로 전이·저장 — `service/`(§2.f 애노테이션 반영).
4. `source.resolveLocalDirectory()`로 로컬 디렉토리 확보(로컬 경로는 그대로, git URL은 얕은 클론) — `indexing/`.
5. `FileCollector`가 디렉토리를 순회하며 필터(§2.a) 통과한 후보 파일 목록(상대경로) 생성 — `indexing/`.
6. 후보 파일마다(순차, 한 파일씩):
   a. 바이트 읽기 → sha-256 `content_hash` 계산 — `indexing/`.
   b. 확장자로 언어 감지 — `indexing/`.
   c. `SourceFileRepository.findByRepositoryIdAndPath`로 기존 레코드 조회 — `repository/`.
   d. 해시 동일 → **스킵**(다음 파일로, DB 쓰기 없음, LLM 호출 없음).
   e. 신규/변경 → `Chunker`로 청크 리스트 생성(§2.b, 정규식 휴리스틱 + 폴백) — `indexing/`. *(순수 CPU 연산, DB/네트워크 없음.)*
   f. `HaikuSummaryClient.summarize(path, language, truncatedContent)` 호출(§2.d) — `llm/`. *(네트워크 호출. 아래 R9 때문에 DB 트랜잭션 밖에서 실행.)*
   g. **하나의 짧은 `@Transactional` 블록**으로 DB 반영: 변경된 파일이면 기존 `code_chunk`/`file_summary` 삭제 → `SourceFile` insert/update(`content_hash`, `language`) → `CodeChunk` 리스트 insert(`embedding=null`) → `FileSummary` insert(`summary_text`, `token_count`, `model`) → (승인 시) `LlmCallLog` insert — `service/` + `repository/`. *(네트워크 호출 없음, DB만.)*
7. 전체 순회 후, 이 레포의 기존 `SourceFile` 중 이번 스캔에 없던 경로를 조회해 삭제(cascade) — `service/` + `repository/`.
8. 성공 시 `status = READY`, `last_indexed_at = now()` 저장. 파이프라인 레벨 예외(4~7 어디서든 발생한, 개별 파일 처리 실패가 아닌 인프라성 예외) 발생 시 `status = FAILED` 저장 후 로그·재throw — `service/`(try/finally).
9. **W4 확장 지점**: 3~8을 감싸는 이 메서드 시그니처는 그대로 두고, W4에서 `@Async` 래퍼 + `web/`의 REST 컨트롤러(트리거 후 즉시 202 + repository id 반환, 상태는 DB 폴링)를 얹는다. W2는 이 seam만 남겨두고 실제로 비동기화하지 않는다.

---

## 4. 위험 + 완화

| # | 위험 | 완화 |
|---|---|---|
| R1 | **토큰 폭증** — 큰 파일을 통째로 Haiku에 보내면 입력 토큰·비용이 급증 | 파일 크기 상한(수집 단계, 1MB 초과 스킵) + 요약 입력 문자수 상한(6000자 truncate, §2.d). 레포 전체를 한 호출에 넣지 않음(파일 단위 호출만). |
| R2 | **파싱 실패/바이너리 파일** | 수집 단계에서 바이너리 휴리스틱(NUL 바이트/UTF-8 디코딩 실패)으로 사전 제외. 파일 하나 처리 중 예외 발생 시 그 파일만 catch해서 스킵·로그, 레포 전체를 `FAILED`로 만들지 않음(§3-8). |
| R3 | **큰 레포(파일 수)** | vendored/build 디렉토리 제외(§2.a)가 실제 대부분의 파일 수를 걷어냄. 개발·디버깅은 작은 샘플 레포로 고정(CLAUDE §5). 성능 최적화(병렬 처리·스트리밍)는 실제 필요가 확인되기 전엔 만들지 않음(오버엔지니어링 금지) — 처리한 파일 수/스킵 수를 로그로 남겨 나중에 필요성을 판단할 근거만 남김. |
| R4 | **부분 실패 시 파일이 "반쯤 인덱싱"된 상태로 남음** | 파일 단위로 DB 쓰기를 **하나의 짧은 트랜잭션**(§3-6g)으로 묶어 all-or-nothing 보장. 트랜잭션 범위를 레포 전체가 아니라 파일 하나로 좁혀서, 한 파일 실패가 이미 커밋된 다른 파일들에 영향을 주지 않고, 트랜잭션이 오래 열려 있지도 않음. |
| R5 | **Rate limit/일시 오류(Anthropic API)** | v0엔 자동 재시도 프레임워크를 만들지 않음(오버엔지니어링 가드) — 호출 실패는 해당 파일의 실패로 취급, 스킵하고 계속 진행. 샘플 레포 규모에선 문제될 가능성 낮음. 실제 레포에서 빈번해지면 그때 재시도 정책 도입을 backlog. |
| R6 | 해시 충돌 | sha-256이므로 무시 가능한 확률 — 별도 완화 없음(표준 관례). |
| R7 | **커넥션풀 고갈** | W2는 단일 스레드·순차 처리라 이 파이프라인이 동시에 여는 커넥션은 최대 1개. Hikari 기본값(10) 그대로 사용, 별도 튜닝 없음. 병렬 처리를 도입하지 않는 한 위험 낮음. |
| R8 | **개발 중 비용** | 파이프라인 로직 검증은 전부 작은 샘플 레포 픽스처(`src/test/resources/sample-repo/`, 5~10개 파일) + Haiku로. 단위 테스트는 `HaikuSummaryClient`를 목/스텁 처리해 **실제 네트워크·토큰 소비 없이** 돈다. 실제 Haiku 호출은 사용자가 명시적으로 요청한 수동 검증에서만. |
| **R9** | **LLM 호출을 DB 트랜잭션 안에서 실행 → 느린 외부 네트워크 호출 동안 DB 커넥션을 계속 점유 → 이후 동시성이 생기면(W4) 커넥션풀 고갈로 직결** | 파이프라인 순서를 명시적으로 분리: 네트워크 호출(청킹·Haiku 요약, §3-6e/f)은 트랜잭션 **밖**에서 먼저 끝내고, 그 결과를 갖고 **DB 쓰기만** 짧은 `@Transactional` 블록(§3-6g) 안에서 수행. 트랜잭션 안에 네트워크 호출이 들어가지 않도록 구현·리뷰 단계에서 반드시 확인. |
| R10 | **git clone 소스가 실패(잘못된 URL/네트워크 오류)** | 클론 실패는 파이프라인 레벨 예외로 취급 → `status=FAILED`(§3-8). 임시 클론 디렉토리는 성공/실패 무관 `finally`에서 정리해 디스크에 남지 않게 함(§2.e). |

---

## 5. 다음(구현) 스텝 산출물 체크리스트

- [ ] `Repository`/`SourceFile`에 `@CreationTimestamp`/`@UpdateTimestamp` 적용(§2.f, W2 착수 전 선결)
- [ ] `SourceFileRepository`에 레포 단위 조회 메서드 추가(삭제된 파일 감지용)
- [ ] `indexing/` — `RepositorySource` 인터페이스 + `LocalPathSource`/`GitCloneSource`
- [ ] `indexing/` — `FileCollector`(디렉토리 필터·바이너리 감지·크기 상한)
- [ ] `indexing/` — 언어 감지(확장자 매핑)
- [ ] `indexing/` — `Chunker`(정규식 휴리스틱 + 폴백 고정 윈도우)
- [ ] `llm/` — `HaikuSummaryClient`(`RestClient` 기반, 단건 `/v1/messages` 호출, 입력 truncate)
- [ ] `service/` — `IndexingService`(파이프라인 오케스트레이션, 상태 전이, 트랜잭션 경계 관리)
- [ ] (승인 시) `LlmCallLog` 기록 연결(§2.g, 토큰수만)
- [ ] 샘플 레포 테스트 픽스처(`src/test/resources/sample-repo/`, 여러 언어 5~10개 파일) + `HaikuSummaryClient` 목/스텁 기반 단위 테스트(실토큰 소비 없음)
- [ ] `application.yml`에 Anthropic 설정 placeholder 추가(`ANTHROPIC_API_KEY` env var, base-url, model id) — 시크릿 리터럴 0 유지, `application-local.yml`(gitignore)로 실제 키 주입
- [ ] `./gradlew test` 그린 확인

### 의존성 — 추가 예정 목록 (Hard Rule: 추가 전 사용자 승인 필요)

현재 설계상 **신규 Gradle 의존성은 없음**:
- LLM 클라이언트 = 이미 있는 `spring-boot-starter-web`의 `RestClient` 사용.
- 청킹 = 표준 `java.util.regex`만 사용, tree-sitter 등 파싱 라이브러리 도입 안 함.
- git clone = 시스템 `git` 바이너리를 `ProcessBuilder`로 셸아웃, JGit 등 라이브러리 도입 안 함.

→ 구현 중 위 방식으로 감당 안 되는 지점이 발견되면(예: 프롬프트 캐싱이 필요해 Anthropic 공식 SDK가 필요해지는 경우) 그때 별도로 승인 요청한다.

**시크릿 처리:** `ANTHROPIC_API_KEY`는 코드에 하드코딩하지 않고 환경변수로만 주입, `application.yml`엔 `${ANTHROPIC_API_KEY:}` 형태의 플레이스홀더만(W1과 동일한 패턴), 로컬 실값은 `application-local.yml`(gitignore)에.

---

## 6. 결정 — Resolved (사용자 승인 완료, 잠금)

아래 항목은 사용자 승인으로 **확정**되었으며 구현에 그대로 반영됨. 재론의 없음.

1. **Haiku LLM 호출을 프로젝트에 처음 추가** (Hard Rule 정면 대상) — 승인됨. 모델 id는 `application.yml`의 `anthropic.haiku-model` 프로퍼티로 분리, 기본값 `claude-3-5-haiku-20241022`(구현 시점 기준 알려진 유효 Haiku 모델 id). 실사용 전 Anthropic 문서에서 최신 id 재확인 권장(§7.5 참고).
2. **LLM 클라이언트 = Spring `RestClient`**(신규 의존성 없음) 확정 — Anthropic 공식 SDK는 W2에 넣지 않음(§2.d).
3. **청킹 전략 = 정규식 휴리스틱 + 폴백 고정 윈도우** 확정 (tree-sitter 등 AST 파싱은 기각)(§2.b).
4. **파일 요약 입력 = 원본 파일 내용을 6000자 상한으로 truncate**해서 전송 확정(청크 concat 방식 기각)(§2.b/d).
5. **파일 수집 소스 = 로컬 경로(주) + git clone 시스템 셸아웃(보조)** 확정(§2.a).
6. **`llm_call_log`를 W2부터 최소 기록**(모델·토큰수·`purpose`만, `estimated_cost`는 NULL로 W4까지 유보) 시작 확정(§2.g).
7. **`Repository`/`SourceFile` 타임스탬프를 `@CreationTimestamp`/`@UpdateTimestamp`로 전환** 확정(W1 백로그 항목, DB 트리거 대안 기각)(§2.f) — W2 구현 착수 전에 선행 적용됨.
8. **`ANTHROPIC_API_KEY` 등 설정 프로퍼티 구조** 확정 — `anthropic.api-key`/`anthropic.base-url`/`anthropic.haiku-model`/`anthropic.max-tokens`/`anthropic.temperature`, 전부 `${ENV:default}` 플레이스홀더로 `application.yml`에 커밋(시크릿 리터럴 0), 실키는 env var 또는 `application-local.yml`(gitignore)로만 주입(§5).

이 문서의 §7(구현 로그, as-built)은 Agent B 리뷰 통과 후 추가된다(W1과 동일한 순서).

---

## 7. 구현 로그 (as-built)

> Agent B 리뷰(`docs/reviews/week2-indexing.md`) NEEDS-FIX → 심각 #1 수정 → 재검토 **PASS** 후 작성. §1~§6의 설계 근거는 그대로 두고 여기서 반복하지 않는다 — 실제로 무엇이 만들어졌는지, 설계와 다르게 간 지점과 그 이유만 기록한다.

### 7.1 무엇이 만들어졌나 (as-built)

- **`indexing/`**: `RepositorySource`, `LocalPathSource`, `GitCloneSource`, `FileCollector`, `LanguageDetector`, `Chunker`/`LanguageBoundaries`/`BoundaryMatch`/`ChunkResult` — §5 체크리스트 항목 전부 구현.
- **`llm/`**: `SummarizationClient`(인터페이스) + `SummaryResult`, `HaikuSummaryClient`(`RestClient` 기반), `AnthropicProperties`, `AnthropicRestClientCustomizer`(설계엔 없던 타임아웃 전담 빈 — §7.2).
- **`service/`**: `IndexingService`(오케스트레이션), `FileIndexWriter`(트랜잭션 쓰기 전담, 설계엔 "짧은 `@Transactional` 블록"으로만 서술 — §7.2), `IndexingResult`, `IndexingException`.
- **`domain/`**: `Repository`/`SourceFile`에 `@CreationTimestamp`/`@UpdateTimestamp` 적용(§2.f 선결 과제, W2 착수 전 반영) — `createdAt`은 `insertable=false` 유지, `updatedAt`은 `updatable=false` 제거.
- **`repository/`**: `SourceFileRepository.findByRepositoryId`(삭제 감지용 전체 조회), `CodeChunkRepository`/`FileSummaryRepository`에 `deleteBySourceFileId` 추가.
- **`application.yml`/`application-local.yml.example`**: `anthropic.*`(`api-key`/`base-url`/`haiku-model`/`max-tokens`/`temperature`) + connect/read timeout 프로퍼티, 전부 `${ENV:default}` 플레이스홀더(시크릿 리터럴 0).
- §5 체크리스트 전 항목 완료(문서의 체크박스 자체는 갱신하지 않음 — 이 로그를 증빙으로 남김). `GitCloneSource` 하드닝만 backlog로 이관(§7.6).

### 7.2 설계 대비 실제 (편차/보강 + 이유)

- **`FileIndexWriter`를 별도 `@Service` 빈으로 분리.** Spring self-invocation 시 `@Transactional` 프록시가 우회되는 문제를 피하기 위함 — `IndexingService`가 생성자 주입으로 `FileIndexWriter` 인스턴스를 받아 호출(`this.fileIndexWriter.writeFileResult(...)`, self-invocation 아님)하므로 AOP 프록시가 정상 적용됨. 이 분리 덕분에 R9(네트워크 호출은 트랜잭션 밖)이 구조적으로 강제됨 — `processFile()`에서 `summarizationClient.summarizeFile(...)` 호출은 어떤 `@Transactional` 메서드에도 감싸이지 않고, 그 결과만 들고 짧은 트랜잭션 메서드를 호출한다.
- **변경 파일 처리 = delete+reinsert가 아니라 update-in-place.** `SourceFile`은 같은 row(PK 불변)를 갱신하고, `code_chunk`/`file_summary`만 지웠다가 다시 쓴다. 설계 §3-6g는 "기존 삭제 후 `SourceFile` insert/update"로만 서술했으나, 실제로는 `SourceFile` 자체를 delete+insert하면 `(repository_id, path)` unique 제약 위에서 Hibernate flush 순서에 따라 "삭제가 flush되기 전에 새 insert가 먼저 나가 제약 위반"이 나는 흔한 함정이 있어 이를 피했다. 부가로 FK 안정성(향후 `learning_material`이 특정 chunk id를 참조할 가능성)에도 유리하다.
- **RestClient 타임아웃 = `AnthropicRestClientCustomizer`(`RestClientCustomizer` 빈)로 분리.** 설계는 타임아웃을 다루지 않았다(리뷰 보통#3). `HaikuSummaryClient` 생성자에서 직접 `requestFactory`를 설정하는 방식도 가능했으나, `HaikuSummaryClientTest`는 `RestClient.builder()`를 직접 호출해 `MockRestServiceServer.bindTo(builder)`로 붙이는 구조라 생성자 안에서 타임아웃을 걸면 목 서버용 요청 팩토리를 덮어써 테스트가 깨진다. Spring Boot `RestClientAutoConfiguration`이 프로토타입 `RestClient.Builder` 빈을 만들 때 등록된 모든 `RestClientCustomizer`를 실행하는 메커니즘을 이용해, 프로덕션 경로에서만 타임아웃이 적용되고 컨텍스트 미기동인 테스트 경로는 영향받지 않게 분리했다.
- **Blank/whitespace 요약 = 파일 단위 실패로 처리.** 설계엔 명시 없던 방어. `IndexingService.processFile()`에서 `summarizationClient.summarizeFile(...)` 응답의 `summaryText`가 null/blank면 `IllegalStateException`을 던져 기존 파일 단위 catch 경로(스킵 + `failed++`, 레포 전체 `FAILED` 아님)로 합류시킨다. W3 RAG가 빈 요약을 검색 결과로 돌려주는 사태를 선제 차단하려는 의도이며, 기존 실패 격리 경로를 재사용해 새 분기를 만들지 않았다. (부작용: 이미 소비된 토큰이 `llm_call_log`엔 안 남는 사각지대 — §7.6.)
- **`FileCollector`의 심볼릭 링크 배제.** 설계 §2.a 필터 목록엔 명시적으로 없었다(디렉토리 제외/바이너리/크기 상한만 명시). 리뷰 심각#1(심볼릭 링크로 루트 바깥 파일이 레포 파일처럼 읽혀 Haiku로 전송·DB 저장될 수 있음) 발견 후 `collect()`에 `Files.isSymbolicLink(p)` 필터를 `Files::isRegularFile`보다 먼저 추가했다. "루트 바깥을 가리키는 링크만"이 아니라 모든 심볼릭 링크를 무조건 배제하는 보수적 형태로 구현 — 부가 효과로 "루트 안쪽을 가리키는 링크로 인한 중복 수집(같은 콘텐츠 이중 청킹·이중 과금)"까지 막았다.
- **Haiku 모델 id 갱신.** 설계 초안 기본값(`claude-3-5-haiku-20241022`)에서 구현 시점 최신 Haiku 4.5(`claude-haiku-4-5-20251001`)로 갱신, `application.yml`/`AnthropicProperties` 기본값 일치 확인(리뷰에서 드리프트 없음 확인됨).

### 7.3 검증

`./gradlew test` = **52/52 green**(W1 종료 시점 27개 → qa-tester 감사로 21개 추가 → 심각/보통 수정 대응 회귀 테스트 4개 추가). 전 LLM 호출은 mock/stub 처리(`SummarizationClient`는 `IndexingServiceTest`에서 `@MockBean`, `HaikuSummaryClient` 자체는 `MockRestServiceServer`로 HTTP 왕복만 검증) — 실네트워크 호출 0회, 토큰 소비 0. DB는 Testcontainers pgvector 컨테이너로 실 스키마(Flyway V1/V2) 기준 검증.

핵심 테스트가 단언하는 것:
- `IndexingServiceTest` — 최초 인덱싱, 해시-동일 파일 스킵(증분 재사용), 해시-변경 파일 재요약, 스캔에서 사라진 파일의 cascade 삭제, 파이프라인 레벨 실패(`FAILED`), 파일 단위 실패 격리(레포는 `READY` 유지), blank 요약의 파일 단위 실패 처리, `createdAt`/`updatedAt` not-null.
- `HaikuSummaryClientTest` — 요청 shape(`x-api-key` 헤더 포함) 및 응답 파싱(텍스트+토큰수) 검증, 실네트워크 0회.
- `FileCollectorTest` — vendored 디렉토리 제외, 바이너리 스킵, 크기 상한, 심볼릭 링크(루트 바깥/루트 내부 양쪽) 배제.
- `ChunkerTest`/`LanguageDetectorTest` — 언어별 구조 경계 청킹 + 폴백 윈도우, 확장자→언어 매핑 경계값.
- `GitCloneSourceTest` — `file://` 로컬 오리진만 사용(네트워크 0회), 클론 성공/실패 경로에서 임시 디렉토리 정리.

### 7.4 환경/실행 각주

W2엔 REST 트리거가 아직 없다(W4 스코프). 실제 레포로 end-to-end 인덱싱을 수동 확인하려면 `ANTHROPIC_API_KEY`를 환경변수 또는 `application-local.yml`로 주입한 뒤 `IndexingService.indexRepository(identifier, source)`를 테스트/수동 드라이버 코드에서 직접 호출해야 한다(디버깅은 CLAUDE §5에 따라 작은 샘플 레포 + Haiku로 제한).

### 7.5 리뷰 결과

Agent B 리뷰(`docs/reviews/week2-indexing.md`): 심각 1건(`FileCollector` 심볼릭 링크) + 보통 3건(`GitCloneSource` URL 미검증·클론 타임아웃 부재, `HaikuSummaryClient` 타임아웃 부재) + 미약 5건 발견 → 판정 NEEDS-FIX. 심각 1건 + 보통 1건(`HaikuSummaryClient` 타임아웃) 수정 후 재검토 **PASS**. 나머지 보통 2건(`GitCloneSource` 하드닝)과 미약 항목 전부 `docs/backlog.md`로 이관.

### 7.6 알려진 후속 (비차단)

`docs/backlog.md` "Week 2에서 나온 후속" 절 참고, 요약:
- **[W4 REST 트리거 이전 필수]** `GitCloneSource` 하드닝 — URL 스킴 화이트리스트/인자 주입(`-`로 시작하는 값) 방어, 클론 프로세스 타임아웃 + `GIT_TERMINAL_PROMPT=0`.
- **[정리]** `RepositorySource.cleanup()` 계약 문서화 — "자기 실패는 자기가 정리" 계약을 인터페이스 Javadoc에 명시.
- **[정리]** `FileSummary.tokenCount` 필드명이 사실 output 토큰수만 가리켜 의미가 모호 — 리네이밍/Javadoc 검토.
- **[W4 비용]** blank 요약 시 이미 소비된 토큰이 `llm_call_log`에 미기록되는 사각지대.
- **[미약 다수]** `Chunker`의 초대형 심볼 미분할, truncate의 UTF-16 서로게이트 경계, `LlmCallLog` Javadoc 드리프트, `GitCloneSource.identifierFor` 엣지케이스, `AnthropicRestClientCustomizerTest`의 타임아웃 값 미검증, 커스터마이저가 모든 `RestClient.Builder`에 무차별 적용되는 구조.

전부 W2 스코프를 막을 사유는 아니며 지금 조치하지 않는다.
