# codelearn

**깃허브 레포를 넣으면, 그 코드로 학습 자료를 만들어주는 서비스.**
*Turn any Git repository into learning material — built around LLM cost engineering.*

AI로 빠르게 만든 코드를 정작 본인이 이해·유지보수하지 못하는 문제를 푼다. 레포를 한 번
인덱싱해두고, 이후에는 저장된 요약 + RAG 검색만으로 원하는 주제의 학습 자료를 생성한다.

이 프로젝트의 실질적인 주제는 "LLM을 서비스에 넣으면 돈이 새는 지점을 어떻게 막는가"다.
나이브하게 구현했을 때 **요청당 약 $1**이 나왔고, 아래 §2의 설계로 **학습자료 1편당 ≈$0.05
(+ 레포당 최초 인덱싱 1회 ≈$0.02)** 까지 내렸다. 실측 근거는 [docs/costs.md](docs/costs.md)에
원장으로 기록한다.

---

## 1. 무엇을 하는가

두 개의 흐름으로 나뉜다. 이 분리가 비용 설계의 뼈대다 — **무거운 일은 레포당 한 번, 가벼운
일만 반복된다.**

```
① 인덱싱 (무겁다 · 레포당 한 번)
   레포 clone → 파일 수집 → 언어 감지 → 청킹
        → 파일별 요약 (Haiku)        → file_summary
        → 청크 임베딩 (voyage-code-3) → code_chunk.embedding  (pgvector)
        → 계층 요약 파일→모듈→레포     → module_summary / repository
   비동기(@Async) 백그라운드 실행, 진행 상태는 DB에 기록하고 REST로 폴링

② 생성 (가볍다 · 반복)
   섹션 선택 → 관련 청크만 RAG 검색(top-k) → 저장된 계층 요약 + 검색 결과로 생성 (Sonnet)
        → learning_material 저장 → UI에 마크다운 렌더링
   ※ 이 단계에서 레포 원본을 LLM에 다시 통째로 넣지 않는다.
```

모든 LLM/임베딩 호출은 모델·입출력 토큰·추정 비용과 함께 `llm_call_log`에 남고,
`GET /reports/cost`로 집계된다. 생성 버튼을 누르기 전에 **최악 상황 상한 비용**을 먼저 보여준다
(`GET /repositories/{id}/generation-estimate`).

## 2. 비용 설계 (핵심)

| 기법 | 무엇을 막는가 |
|---|---|
| **인덱싱 결과 재사용** | 요청마다 레포를 다시 LLM에 넣지 않는다. 이후 요청은 "재분석"이 아니라 "저장된 것 조합". |
| **모델 이중화** | 1차 요약·기능 추출·분류는 Haiku, 최종 학습자료 생성만 Sonnet. 토큰 대부분이 싼 모델을 통과. |
| **RAG로 부분만 투입** | 레포 전체를 컨텍스트에 넣지 않고, 질의와 가까운 청크만 pgvector로 검색해 투입. |
| **계층 요약 + 증분 처리** | 상위 층은 원본이 아니라 하위 요약을 입력으로 받는다. 파일 `content_hash`가 같으면 재요약하지 않는다. |
| **프롬프트 캐싱** | 반복되는 큰 공통 컨텍스트에 캐싱 적용. |
| **재시도 정책 제한** | 429/5xx만 지수 백오프 재시도, 그 외 4xx는 즉시 반환 — 실패를 돈으로 반복하지 않는다. |

부수 효과로 프라이버시 표면도 줄어든다: 원본 소스코드는 응답 생성 후 저장하지 않고(경로·해시·
언어·요약·임베딩·RAG에 필요한 청크만 남는다), 전송량도 관련 청크로 최소화된다. 다만 서드파티
LLM API를 쓰는 한 "유출 0"은 성립하지 않으므로, 목표는 **최소화 + 투명성**이다
([PROJECT_SPEC §6](docs/PROJECT_SPEC.md)).

## 3. 기술 스택

- **백엔드** — Java 21, Spring Boot 3.3, Gradle (Kotlin DSL), Spring Web + Spring Data JPA
- **DB** — PostgreSQL 16 + **pgvector** (임베딩과 관계 데이터를 DB 하나로), Flyway 마이그레이션
- **LLM** — Anthropic Claude (Haiku 4.5 = 요약·기능 추출, Sonnet = 최종 생성),
  Voyage `voyage-code-3` (1024차원, 코드 특화 임베딩)
- **비동기** — Spring `@Async` + 경계 있는 스레드풀, 작업 상태는 DB
- **프런트엔드** — React 19 + TypeScript + Vite, Vitest. 별도 배포물이 아니라
  Spring Boot jar에 정적 리소스로 함께 패키징된다(단일 배포물).
- **배포/CI** — Docker (멀티스테이지), docker-compose, GitHub Actions (테스트 + GHCR 이미지 publish)

## 4. 빠른 시작 (로컬)

전제: JDK 21, Docker, Node 20+.

```bash
docker compose up -d
```

```bash
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml
```

`application-local.yml`에 `ANTHROPIC_API_KEY` / `VOYAGE_API_KEY`를 채운다. 이 파일은
`.gitignore` 대상이며, 키를 코드나 커밋되는 yml에 직접 넣지 않는다.

```bash
./gradlew bootRun
```

`http://localhost:8080` — 같은 포트에서 REST API와 React UI가 함께 서빙된다.
헬스체크는 `/actuator/health`.

테스트:

```bash
./gradlew test
```

백엔드 테스트는 Testcontainers로 실제 pgvector 컨테이너를 띄우므로 Docker 데몬이 필요하고,
LLM 호출은 전부 목(`MockRestServiceServer`)이라 **토큰을 소모하지 않는다.**
커버리지 리포트는 test 이후 `build/reports/jacoco/test/html/index.html`에 자동 생성된다.

프런트엔드만 따로:

```bash
cd frontend && npm install && npm test
```

## 5. API

| 메서드 | 경로 | 설명 |
|---|---|---|
| `POST` | `/repositories` | 인덱싱 시작 (202). 비동기 — 즉시 반환하고 백그라운드에서 처리 |
| `GET` | `/repositories` | 레포 목록 (상태·실패 사유 포함) |
| `GET` | `/repositories/{id}` | 레포 상태 (`PENDING`/`INDEXING`/`READY`/`FAILED`) |
| `GET` | `/repositories/{id}/progress` | 인덱싱 진행 카운터 + 경과 시간 (폴링용) |
| `GET` | `/repositories/{id}/sections` | 생성 가능한 섹션(기능 단위) 후보 목록 |
| `GET` | `/repositories/{id}/generation-estimate` | 생성 1회의 **상한 비용 추정** (LLM 호출 없음) |
| `POST` | `/repositories/{id}/materials` | 학습자료 생성 (여기서 실제로 Sonnet 과금 발생) |
| `GET` | `/repositories/{id}/materials` | 생성 이력 목록 |
| `GET` | `/repositories/{id}/materials/{materialId}` | 학습자료 본문 |
| `DELETE` | `/repositories/{id}` | 레포 + 파생 데이터 전체 삭제 (인덱싱 중이면 409) |
| `GET` | `/reports/cost`, `/repositories/{id}/cost` | 실제 LLM 지출 집계 (`llm_call_log` 기반) |

인덱싱 요청:

```bash
curl -X POST localhost:8080/repositories -H 'Content-Type: application/json' \
  -d '{"sourceType":"GIT","location":"https://github.com/owner/repo.git"}'
```

학습자료 생성 요청:

```bash
curl -X POST localhost:8080/repositories/1/materials -H 'Content-Type: application/json' \
  -d '{"section":"인덱싱 파이프라인","materialType":"EXPLANATION"}'
```

`sourceType`은 `GIT` 또는 `LOCAL`. `GIT`은 `https://` / `git@` 스킴만 허용한다(`file://`은
임의 경로 읽기가 되므로 거부). `LOCAL`은 로컬 디버깅 전용이며 **prod 프로필에서 비활성화**된다.

## 6. 프로젝트 구조

```
src/main/java/com/codelearn/
  web/         REST 컨트롤러 · 요청 검증 · 예외 → HTTP 매핑
  service/     인덱싱 오케스트레이션 · 생성 · 비용 리포트 · 삭제
  indexing/    파일 수집 · 언어 감지 · 청킹 · 소스(Git clone / 로컬 경로)
  llm/         Claude · Voyage 클라이언트, 재시도 인터셉터, 비용 계산기
  domain/      JPA 엔티티
  repository/  Spring Data 리포지토리 (+ pgvector 유사도 검색)
src/main/resources/db/migration/   Flyway 마이그레이션
frontend/src/                      React SPA (pages / api / hooks / components)
docs/                              설계 · 리뷰 · 결정 · 비용 원장 · 디버깅 로그
```

## 7. 검증

- 백엔드 **453개 테스트**, 프런트엔드 Vitest 스위트. `./gradlew test` 통과가 커밋의 전제 조건.
- GitHub Actions: 백엔드 테스트 잡과 프런트엔드+패키징 잡을 **분리** — 프런트엔드 빌드 실패가
  백엔드 테스트 신호를 가리지 않게 했다.
- 기능 하나마다 `docs/design/` 설계 문서 → 구현 → `docs/reviews/` 리뷰 문서가 남아 있다.
  큰 삽질은 `docs/debugging/`에 증상·시도·원인·해결로 기록한다.

## 8. 배포

단일 VPS + `docker-compose.prod.yml` (앱 컨테이너 + pgvector 컨테이너) 구성이며, 절차는
[docs/deployment.md](docs/deployment.md)에 런북으로 정리돼 있다. `main`에 push되면 GitHub
Actions가 GHCR 이미지를 빌드·푸시한다. 실제 키·실제 비용이 걸린 단계는 런북의 체크리스트로
분리해 두었다.

prod 프로필이 바꾸는 것: `LOCAL` 소스 비활성화, actuator 노출을 `health`로만 축소
(`show-details: never`), 커넥션풀·스레드풀 축소, stdout 로깅.

## 9. 현재 범위와 한계 (솔직하게)

v0은 **"레포 하나가 학습자료 한 편이 되기까지"** 를 끝까지 뚫는 세로 관통선이다. 다음은
의도적으로 만들지 않았다:

- **인증·멀티유저 없음.** "신뢰된 단일 사용자" 전제다. 그래서 이 API를 인증 없이 공개
  인터넷에 노출하면 누구나 인덱싱을 트리거해 **소유자 지갑에서 LLM 비용을 발생시킬 수 있다.**
  공개 노출 전에는 인증 또는 네트워크 수준 접근 제한이 선결 과제다.
- GitHub OAuth / private 레포 / 남의 레포 → Phase 1
- 복습·문제 출제 → Phase 1
- UI는 개발자 도구 수준. 디자인 시스템·i18n·페이지네이션 없음.
- 청킹은 정규식 휴리스틱(+ 크기 기반 폴백). tree-sitter AST 전환은 자료 품질이 실제로
  아쉬워진 뒤에 검토한다 — 선제 도입은 오버엔지니어링.
- 가격표(`llm.pricing.*`)는 구현 시점 스냅샷이다. 실지출 판단 전에는 공식 가격 페이지로
  반드시 재확인한다.

## 10. 문서

| 문서 | 내용 |
|---|---|
| [docs/PROJECT_SPEC.md](docs/PROJECT_SPEC.md) | 전체 스펙 · 비용 설계 · 6주 계획 |
| [docs/costs.md](docs/costs.md) | 실지출 원장 (인프라 + LLM) |
| [docs/decisions.md](docs/decisions.md) | 큰 결정과 뒤집은 결정의 이유 |
| [docs/deployment.md](docs/deployment.md) | 배포 런북 |
| [docs/backlog.md](docs/backlog.md) | 보류한 아이디어와 보류한 이유 |
| [docs/design/](docs/design/) · [docs/reviews/](docs/reviews/) | 기능별 설계 문서 · 리뷰 리포트 |
| [CLAUDE.md](CLAUDE.md) · [docs/WORKFLOW.md](docs/WORKFLOW.md) | AI 에이전트 협업 규칙 (설계→구현→리뷰→커밋) |
