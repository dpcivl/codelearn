# 디버깅 로그 — Week 5 첫 실제(비-mock) End-to-End 검증

> 날짜: 2026-07-21 · 단계: Phase 0 / Week 5 §2.h 실제 검증 런북(user, `sindresorhus/slugify`, 실제 Anthropic + Voyage API 키) · 결과: **해결(코드 수정 1건 — `SonnetGenerationClient`, 나머지는 로컬 환경/설정)**

이 프로젝트 최초로 진짜 API 키·진짜 과금·진짜 네트워크로 인덱싱→임베딩→계층요약→학습자료 생성 전 과정을 실행한 자리. `docker-compose.yml`(로컬 개발용, DB 전용)로 pgvector를 띄우고 `bootRun`으로 앱을 기동해 실제 GitHub 공개 레포(`sindresorhus/slugify`)를 인덱싱했다. W2~W4가 전부 mock(`MockRestServiceServer`, Testcontainers hermetic git) 기반으로 개발됐으므로(design week5-deployment.md §2.h가 미리 인지한 R1) 실 계약과의 첫 충돌 지점이었다. 다섯 개 이슈가 순서대로 나왔다 — 넷은 로컬 환경/설정, 하나는 실제 코드 버그.

---

## 이슈 1 — `role "codelearn" does not exist`

**증상**

앱 기동 직후 DB 커넥션 시도가 `org.postgresql.util.PSQLException: FATAL: role "codelearn" does not exist`로 실패. `docker-compose.yml`의 pgvector 컨테이너는 `POSTGRES_USER=codelearn`으로 정의돼 있어 정상이라면 그 role이 있어야 함.

**시도**

- `docker compose ps` → pgvector 컨테이너는 `Up (healthy)`. 컨테이너 자체는 정상.
- `docker exec -it <container> psql -U codelearn` → 컨테이너 **안에서는** 정상 접속됨. role은 실제로 존재.
- 그렇다면 앱이 붙는 대상이 이 컨테이너가 아니라는 뜻 → `lsof -i :5432` 확인.

**원인**

로컬에 예전에 설치해둔 **Homebrew `postgresql@16`(네이티브, 컨테이너 아님)**가 `brew services`로 백그라운드에 이미 떠서 호스트의 `localhost:5432`를 선점하고 있었다. Docker의 포트 매핑(`5432:5432`)이 있어도 호스트 소켓이 먼저 그 네이티브 postgres에 붙어버려, 앱의 JDBC 연결이 Docker 컨테이너가 아니라 이 네이티브 인스턴스로 갔다 — 거기엔 당연히 `codelearn` role이 없다(로컬 개발 초기에 다른 목적으로 설치해뒀던 것으로, 이번이 처음으로 5432 충돌을 실제로 겪은 순간).

**해결**

```
brew services stop postgresql@16
```
이후 `docker compose down && docker compose up -d`로 컨테이너를 재기동하니 정상적으로 Docker의 pgvector 인스턴스에 붙었다. 리포 코드/설정 변경 없음 — 순수 로컬 환경 문제.

---

## 이슈 2 — `password authentication failed for user "codelearn"`

**증상**

이슈 1을 해결한 뒤 포트 충돌은 사라졌지만 이번엔 `password authentication failed for user "codelearn"`으로 여전히 실패. role은 이제 확실히 맞는 컨테이너를 보고 있는데 비밀번호가 안 맞음.

**시도**

- `docker-compose.yml`의 `POSTGRES_PASSWORD` 기본값과 `application.yml`의 `${DB_PASSWORD:codelearn}`(기본값 `codelearn`)을 비교 → 코드 자체는 일치해야 정상.
- 로컬에 있던 `.env` 파일 확인 → `DB_PASSWORD=`에 기본값이 아닌 다른 값이 들어 있었음. 이 `.env`는 Week 5 배포 산출물(`docker-compose.prod.yml`이 `env_file: .env`로 읽는 **prod 배포용** 템플릿, `.env.example`을 복사해 로컬에 미리 채워뒀던 것)이었다.
- 그런데 `bootRun`은 `.env`를 읽지 않는다(dotenv 로더가 붙어있지 않음 — Spring Boot는 기본적으로 `.env` 파일을 자동 로드하지 않고, `application.yml`의 `${DB_PASSWORD:codelearn}`은 **환경변수** `DB_PASSWORD`를 찾는데 `.env`는 파일일 뿐 셸 환경변수로 export되지 않음). 그럼에도 `docker-compose.yml`(로컬 개발용 compose)이 같은 디렉토리의 `.env`를 **암묵적으로 읽어**(Docker Compose는 `.env`를 자동으로 읽어 `${DB_PASSWORD}` 같은 compose 파일 내 변수 치환에 씀) DB 컨테이너의 비밀번호를 그 값으로 바꿔버렸다 — 즉 DB는 `.env`의 값을 실제로 쓰고 있는데, 앱(`bootRun`)은 그걸 못 읽고 기본값 `codelearn`으로 접속을 시도해 불일치가 난 것.

**원인**

`.env`는 **prod docker-compose 배포용**으로 설계된 파일(design week5-deployment.md §2.d)인데, 로컬 개발 `docker-compose.yml`이 같은 디렉토리에 있으면 Docker Compose 자체의 기본 동작으로 **같이 읽혀버려** DB 컨테이너 자격증명이 로컬 개발 기본값과 갈라졌다. `bootRun`(로컬 앱 실행)은애초에 이 `.env`를 읽는 경로가 아니므로, "prod용 값 vs 로컬 기본값" 불일치가 그대로 인증 실패로 드러났다.

**해결**

`docs/design/week5-deployment.md`가 이미 명시한 원칙("prod 프로파일은 env var/`.env`, 로컬은 `application-local.yml`")을 따라, DB 자격증명·API 키를 **`application-local.yml`(gitignore 대상)에 고정**해 넣고 `SPRING_PROFILES_ACTIVE=local`로 `bootRun`을 실행하는 방식으로 정리:

- `application-local.yml`에 `spring.datasource.password: codelearn`(컨테이너 실제 기본값과 일치) 명시.
- 근본 교훈: **`.env`는 prod compose 배포 전용, 로컬 `bootRun`은 `application-local.yml`/코드 기본값을 쓴다** — 두 메커니즘이 같은 디렉토리에 있으면 섞일 수 있으니 로컬 개발 중엔 `.env`를 아예 두지 않거나 값을 로컬 기본값과 동일하게 맞춰야 함(이번엔 후자 대신 전자 방식 — `.env`는 실제 배포 시점까지 만들지 않기로 함).

---

## 이슈 3 — Voyage 401 (`embedQuery`)

**증상**

인덱싱 파이프라인이 Haiku 요약 단계까지는 통과했는데 임베딩 단계에서 Voyage API가 `401 Unauthorized`.

**시도**

- API 키 자체가 유효한지 Voyage 대시보드에서 재확인 → 키는 유효.
- 앱이 실제로 어떤 값을 헤더에 보내는지 확인 → 빈 문자열 또는 플레이스홀더.

**원인**

이슈 2와 같은 뿌리 — `VOYAGE_API_KEY`가 `.env`(prod용, `bootRun`이 안 읽음)에만 있었고 `application-local.yml`에는 없었다. `bootRun`으로 로컬 실행하는 이번 검증 경로에선 애초에 도달할 수 없는 곳에 키를 넣어뒀던 것.

**해결**

`ANTHROPIC_API_KEY`/`VOYAGE_API_KEY`를 **`application-local.yml`**로 옮겨 넣음(gitignore 대상 파일이라 커밋 위험 없음, `application-local.yml.example`의 기존 템플릿 형태 그대로 채움). 재기동 후 정상 인증.

---

## 이슈 4 — Voyage 429 (임베딩 백필)

**증상**

이슈 3 해결 후 개별 쿼리 임베딩은 되는데, 인덱싱 중 `code_chunk` 전체를 임베딩하는 백필 단계에서 다수의 요청 중 일부가 `429 Too Many Requests`로 실패.

**시도**

- 요청 수를 세어봄 → slugify는 약 13개 파일, 청크 수는 그보다 많음(파일당 여러 청크) — 짧은 시간에 여러 건이 몰림.
- Voyage 요금제/한도 페이지 확인.

**원인**

Voyage **무료 티어(결제수단 미등록)**의 레이트리밋이 **3 RPM / 10K TPM**으로 매우 낮음 — slugify처럼 작은 레포조차 초당 여러 청크를 순차 임베딩하면 쉽게 넘는다. `EmbeddingIndexWriter`/Voyage 클라이언트 쪽에 재시도/백오프 로직이 아직 없다(W4c 설계 시점에 이미 "재시도는 W6" 언급, backlog에도 기록됨) — 429는 그냥 그 청크의 임베딩 실패로 끝나고 `embedding IS NULL`로 남는다.

**해결**

- 사용자가 Voyage 계정에 **결제수단을 등록**(무료 200M 토큰 크레딧은 그대로 유지되므로 이 규모에선 여전히 사실상 무료, 한도만 완화됨).
- 이미 있는 **증분 재인덱싱**(파일 해시 동일 → 재요약 스킵, 하지만 `embedding IS NULL`인 청크는 임베딩 갱신 대상)을 그대로 다시 트리거해 남아있던 NULL 임베딩들이 자연 치유됨 — 별도 백필 스크립트나 코드 수정 없이 아키텍처 불변식("증분 처리")이 그대로 복구 경로로 작동함을 실측 확인.
- **코드 수정 없음.** 재시도/백오프 로직 자체는 W6로 명시적으로 연기(아래 backlog 갱신 참고) — 이번엔 결제수단 등록으로 한도를 높여 우회.

---

## 이슈 5 — Sonnet 400 (`temperature` deprecated) — 유일한 실제 코드 버그

**증상**

학습자료 생성(Sonnet 호출) 단계에서 `400 Bad Request`, 응답 본문: `"temperature" is deprecated for this model`.

**시도**

- Haiku 요약/계층요약은 같은 요청 shape(`temperature` 포함)로 이미 정상 동작 중이었으므로, 처음엔 API 키/과금 문제로 의심 → 아님(에러 메시지가 명확히 파라미터를 지목).
- Anthropic 문서 재확인 → `claude-sonnet-5`(설계 시점엔 각주로만 남겨둔 가정 모델 id, week5-deployment.md §2.h가 "이번이 첫 실제 검증"이라 미리 지목했던 지점)가 실제로는 `temperature`를 받지 않는 최신 세대 모델임을 확인.

**원인**

`SonnetGenerationClient.generate`가 Haiku 클라이언트들과 동일한 패턴으로 요청 바디에 `temperature`를 무조건 포함시키고 있었는데, `claude-sonnet-5`는 이 파라미터 자체를 deprecated로 취급해 400을 던진다. Haiku(`claude-haiku-4-5-20251001`)는 여전히 `temperature`를 받아들여 지금까지 어떤 테스트/실행에서도 이 문제가 드러나지 않았다 — mock 기반 단위테스트는 애초에 실 API의 파라미터 수용 여부를 검증할 수 없는 영역이라(design R1이 정확히 예견한 지점) 실제 호출에서만 드러날 수 있는 버그였다.

**해결(코드 수정, 라이브 핫픽스)**

`SonnetGenerationClient.generate`의 요청 바디 생성에서 `temperature` 필드를 제거(Haiku 클라이언트들은 그대로 유지 — 아직 `temperature`를 받아들이므로 변경 불필요). 코드에 근거 주석을 남김:

```java
// NOTE: `temperature` is intentionally NOT sent — claude-sonnet-5 rejects it
// ("`temperature` is deprecated for this model", 400), confirmed against the real
// API during Week 5 validation. Haiku (summary/hierarchical) still accepts it.
```

재기동 후 동일 요청으로 재시도 → 200, 학습자료 생성 정상 완료. 이 수정을 잠그기 위한 회귀 테스트를 `SonnetGenerationClientTest`에 추가(`requestBody...doesNotExist("$.temperature")` — 향후 리팩토링이 실수로 다시 넣는 것을 막음).

---

## 실제 첫 실행 비용 (`llm_call_log` 실측)

인덱싱(slugify, ~13개 파일) + 학습자료 생성 1건 기준, `llm_call_log`를 용도별로 집계한 실측 합계:

| 용도 | 모델 | 비용(USD) |
|---|---|---|
| GENERATION | Sonnet | $0.051 |
| FILE_SUMMARY | Haiku | $0.015 |
| MODULE_SUMMARY | Haiku | $0.0025 |
| EMBEDDING | Voyage | $0.0016 |
| REPO_SUMMARY | Haiku | $0.0010 |
| QUERY_EMBEDDING | Voyage | $0.000003 |
| **합계** | | **≈ $0.072** |

**핵심 인사이트 (PROJECT_SPEC §0/§2 서사 재료):**

- 인덱싱(FILE_SUMMARY+MODULE_SUMMARY+REPO_SUMMARY+EMBEDDING) 합계 ≈ **$0.02**, 이건 레포당 **한 번만** 나가고 이후 재사용된다(아키텍처 불변식 "analyze-once-reuse"가 실측으로 확인됨).
- 학습자료 한 건 생성은 ≈ **$0.05**(전부 Sonnet) — 인덱싱보다 비싸지만 반복 요청마다 매번 레포 전체를 다시 넣는 게 아니라 저장된 요약+RAG로 가벼운 컨텍스트만 태우는 구조라 이 정도로 억제됨.
- 나이브 구현("매 요청마다 레포 전체를 Sonnet에 재투입")이었다면 요청당 $1 근처였을 초기 문제의식(PROJECT_SPEC §0)과 대비되는 숫자 — 인덱싱 재사용(1), Haiku/Sonnet 이중화(2), RAG(3), 프롬프트 캐싱(4), 계층 요약+증분(5) 다섯 대응이 전부 실제로 반영된 상태에서 나온 첫 실측치.
- 이 표는 면접 서사("처음엔 요청당 $1 → 인덱싱 재사용·모델 이중화·RAG·캐싱으로 X까지 줄였다")의 X 자리에 들어갈 실측 근거로 Week 6 정리 때 그대로 인용 가능.

---

## 요약

| # | 증상 | 원인 | 해결 | 코드 변경 |
|---|---|---|---|---|
| 1 | `role "codelearn" does not exist` | 네이티브 Homebrew `postgresql@16`이 5432 선점, Docker 컨테이너를 가림 | `brew services stop postgresql@16` | 없음 |
| 2 | `password authentication failed` | `.env`(prod용, `bootRun` 미독)가 로컬 compose에 암묵적으로 읽혀 DB 비밀번호가 로컬 기본값과 갈라짐 | 자격증명을 `application-local.yml`에 고정 + `SPRING_PROFILES_ACTIVE=local` | 없음 |
| 3 | Voyage 401 | API 키가 `bootRun`이 읽지 않는 위치(`.env`)에만 있었음 | 키를 `application-local.yml`로 이동 | 없음 |
| 4 | Voyage 429 | 무료 티어 3 RPM/10K TPM, 재시도/백오프 미구현(W6 예정) | 결제수단 등록으로 한도 완화 + 증분 재인덱싱으로 NULL 임베딩 자연 치유 | 없음(재시도 로직은 W6로 연기) |
| 5 | Sonnet 400 (`temperature` deprecated) | `claude-sonnet-5`가 `temperature` 파라미터 자체를 거부, Haiku는 계속 수용 | `SonnetGenerationClient`에서 `temperature` 제거 + 회귀 테스트 추가 | **있음** (`SonnetGenerationClient.java`, `SonnetGenerationClientTest.java`) |

전체 파이프라인(인덱싱→임베딩→계층요약→학습자료 생성)이 실제 API로 end-to-end 성공, 유일한 실제 코드 버그(#5)를 실비용 $0.072로 발견·수정 완료.
