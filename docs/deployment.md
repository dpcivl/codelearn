# 배포 런북 (Week 5)

> 설계: `docs/design/week5-deployment.md` (§0 보안 수정, §2 결정, §6 Resolved).
> 이 문서의 절차는 **전부 사용자 본인이 실행**한다 — 사용자의 서버, 사용자의 계정, 사용자의 실제 API 키·실비용.
> Agent A는 이 리포에 있는 코드/설정 산출물만 준비했고, 서버 프로비저닝·실행·실제 키 검증은 하지 않았다.

토폴로지(확정, §6): 단일 VPS + docker-compose, `app`(이 리포의 이미지) + `db`(컨테이너화 pgvector), **IP+HTTP만**(도메인이 없어 TLS는 이번엔 배선하지 않음 — 나중에 도메인이 생기면 `docker-compose.prod.yml`에 주석 처리된 Caddy 서비스를 활성화).

---

## 0. 사전 확인 (반드시 순서대로)

1. `./gradlew test`가 그린인지 로컬에서 재확인.
2. `git status`로 `.env`가 스테이징/커밋되지 않았는지 확인(`.gitignore`에 이미 등록돼 있음, `.env.example`만 커밋 대상).
3. GHCR로 이미지를 배포할 계획이면: GitHub 리포 Settings → Actions → General → **Workflow permissions**을 "Read and write permissions"로 설정(`docker-publish.yml`의 `packages: write` 권한이 실제로 동작하려면 필요).
4. 최초 이미지 publish 후: GitHub → 프로필/조직 → **Packages** → 해당 패키지 → Package settings에서 가시성(Visibility)이 **Private**인지 직접 확인할 것 — 워크플로우 자체는 가시성을 강제하지 않고 GitHub의 기본 동작(비공개 리포 → 기본 private)에 의존한다(`docs/backlog.md` Week 5 후속 항목 참고).

---

## 1. 서버 프로비저닝 (사용자 본인 — VPS 제공자/계정/예산 선택)

1. VPS 한 대 생성(제공자는 자유 선택, §2.a 근거: 규모·비용상 안 1 채택).
2. SSH 접속 확인.
3. Docker + Docker Compose plugin 설치:
   ```bash
   curl -fsSL https://get.docker.com | sh
   sudo usermod -aG docker $USER   # 재로그인 필요
   docker compose version          # v2 plugin 확인
   ```
4. 방화벽: 최소 SSH(22) + 앱 포트(8080)만 열기. DB 포트(5432)는 컴포즈 파일이 호스트에 노출하지 않으므로 별도로 열 필요 없음.

---

## 2. 이 리포/이미지를 서버로 가져오기

두 방법 중 하나:

**(A) GHCR 이미지 pull (권장, §6 결정)**
```bash
git clone <this-repo-url> codelearn && cd codelearn   # docker-compose.prod.yml 등 설정 파일만 필요
docker login ghcr.io -u <github-username>              # private 이미지면 PAT 또는 GITHUB_TOKEN 필요
```
`main` 브랜치에 push되면 `.github/workflows/docker-publish.yml`이 `ghcr.io/<owner>/codelearn:latest`를 자동 빌드·푸시한다.

**(B) 서버에서 직접 빌드 (대안)**
```bash
git clone <this-repo-url> codelearn && cd codelearn
docker build -t codelearn:local .
# .env에서 APP_IMAGE=codelearn:local 로 지정
```

---

## 3. `.env` 생성 (서버에서만, 절대 커밋하지 않음)

```bash
cp .env.example .env
vi .env   # DB_PASSWORD, ANTHROPIC_API_KEY, VOYAGE_API_KEY 실값 채우기
chmod 600 .env
```

`.env.example`이 요구하는 키: `DB_NAME`/`DB_USER`/`DB_PASSWORD`, `ANTHROPIC_API_KEY`, `VOYAGE_API_KEY`, `SPRING_PROFILES_ACTIVE=prod`(그대로 유지), 선택적 `APP_IMAGE`.

---

## 4. 기동

```bash
docker compose -f docker-compose.prod.yml --env-file .env up -d
docker compose -f docker-compose.prod.yml logs -f app   # Flyway 마이그레이트 로그(V1/V2) 확인
```

확인:
```bash
curl -f http://<server-ip>:8080/actuator/health
# {"status":"UP"} 기대
```

`SPRING_PROFILES_ACTIVE=prod`가 적용되면: `codelearn.local-source.enabled=false`(LOCAL 소스 요청은 403), actuator 노출은 `health`만, Hikari/비동기 풀이 축소된 값(`application-prod.yml` 참고)으로 뜬다.

---

## 5. 첫 실제 검증 — **여기부터 실비용 발생** (설계 §2.h를 그대로 절차화)

CLAUDE.md 비용 규율: "개발·디버깅은 작은 샘플 레포 + Haiku로. 실제 레포·Sonnet은 마지막 검증에만." 아래 순서를 반드시 지킬 것 — 단계마다 결과를 확인한 뒤에만 다음으로.

### 5.1 로컬(서버에 올리기 전)에서 먼저 — API 계약 검증

개발 머신의 `application-local.yml`에 진짜 `ANTHROPIC_API_KEY`/`VOYAGE_API_KEY`를 채우고, 가장 작은 샘플 레포(파일 몇 개짜리, 기존 테스트 픽스처 수준)를 1회 인덱싱한다. 이 프로젝트 **최초의 실제(비-mock) LLM 호출**이므로 아래를 실응답으로 확인:

- 모델 id가 실존하는지: `claude-haiku-4-5-20251001` / `claude-sonnet-5`(각주 각인 — 이번이 첫 실검증) / `voyage-code-3`.
- 요청 헤더가 Anthropic이 실제로 받아들이는지: `x-api-key`, `anthropic-version: 2023-06-01`.
- 응답 JSON이 우리 파서(`HaikuSummaryClient`/`HaikuHierarchicalSummaryClient`/`SonnetGenerationClient`)의 record 필드명과 일치하는지 — 특히 `usage.input_tokens`/`usage.output_tokens`.
- `cache_control: {"type": "ephemeral"}`(`SonnetGenerationClient`가 보내는 그대로의 shape)를 Anthropic이 실제로 인식하는지 — 캐시 생성/히트 관련 필드(`cache_creation_input_tokens`/`cache_read_input_tokens`)가 응답에 나타나는지(현재 코드는 이 필드들을 파싱하지 않고 무시하도록 방어돼 있음 — `docs/backlog.md` Week 4c 항목 참고).
- Voyage `input_type`(`document`/`query`)·`output_dimension: 1024`이 실제로 요청된 차원의 벡터를 돌려주는지 — 불일치하면 `code_chunk.embedding vector(1024)` insert 자체가 즉시 실패하므로 조용히 틀어질 수 없음.

### 5.2 `llm_call_log`에서 실비용 확인

5.1 결과로 쌓인 행의 `estimated_cost`/`input_tokens`/`output_tokens`를 조회해, `application.yml`의 `llm.pricing.*`(구현 시점 스냅샷, 실시간 피드 아님)가 Anthropic/Voyage 공식 가격표와 여전히 맞는지 재확인. 다르면 `llm.pricing.models.*`만 갱신(코드 변경 없음).

### 5.3 서버 배포 후, 딱 한 번 더

배포된 인스턴스에서 같은 작은 샘플 레포로 1회 인덱싱 + 학습자료 생성 1회. 목적은 "로컬에서 되던 게 컨테이너/prod 프로파일에서도 되는지"만 확인(아웃바운드 네트워크/방화벽, `.env` 로딩, `application-prod.yml` 적용 등 배포 환경 특유의 문제) — LLM 계약 자체는 5.1에서 이미 검증했으므로 반복하지 않는다.

### 5.4 본인 실제 레포 1개, Sonnet 포함 1~2회만

5.1~5.3이 전부 통과한 뒤에만 진행. 자기 레포 1개 인덱싱 + 학습자료 생성 1~2건. 큰 레포로 반복 실험하지 말 것(디버깅에 상위 모델 태우지 않는다, CLAUDE.md §5).

### 5.5 미리 인지해 둘 조정 예상 지점

- Anthropic 응답 `content` 배열에 텍스트 블록 외 다른 타입이 섞여 올 수 있음(파서가 현재 텍스트 블록만 가정).
- `usage` 필드 키 이름이 문서와 미세하게 다를 가능성 — `@JsonIgnoreProperties(ignoreUnknown = true)`로 크래시는 안 나지만 값을 못 읽으면 `estimated_cost`가 조용히 부정확해질 수 있음.
- Voyage 응답 `data[].embedding` 배열 순서가 요청 순서와 항상 일치하는지.
- 429(rate limit) 응답 시 현재 재시도 로직이 없음(Week 6 스코프로 연기됨) — 해당 인덱싱/생성 요청은 그냥 실패하고 끝남(의도된 동작).

---

## 6. 운영 메모

- **백업**: v0은 자동 백업 인프라를 두지 않는다(원본 소스 미보존 설계상 최악의 손실도 재인덱싱으로 복구 가능, §2.c). 가볍게 하려면:
  ```bash
  docker exec codelearn-db pg_dump -U codelearn codelearn > backup-$(date +%F).sql
  ```
- **이미지 갱신**: `docker compose -f docker-compose.prod.yml pull && docker compose -f docker-compose.prod.yml up -d`.
- **로그**: `docker compose -f docker-compose.prod.yml logs -f app`, 로테이션은 compose의 `json-file` `max-size`/`max-file`로 이미 설정됨.
- **도메인이 생기면**: `docker-compose.prod.yml`의 `app.ports`(`8080:8080`)를 제거하고, 주석 처리된 `caddy` 서비스를 활성화 + `Caddyfile` 추가(설계 §2.e 스케치 참고).

---

## 7. 사용자가 직접 해야 하는 것 (요약, 설계 §4.2와 동일)

- [ ] VPS 프로비저닝, Docker 설치.
- [ ] 리포 clone 또는 GHCR 이미지 pull(§2 방법 A/B 중 선택).
- [ ] `.env` 실값 채우기(리포에 올리지 않음).
- [ ] GHCR 사용 시 리포 패키지 쓰기 권한 부여.
- [ ] `docker compose -f docker-compose.prod.yml up -d` 실행, `/actuator/health` 확인.
- [ ] §5의 실제 키 검증 절차를 본인이 직접 실행(진짜 과금 발생).
- [ ] `llm_call_log` 실비용으로 가격표 재확인.
