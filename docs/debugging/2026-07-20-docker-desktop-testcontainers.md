# 디버깅 로그 — Week 1 `./gradlew test`가 Docker/Testcontainers에서 실패

> 날짜: 2026-07-20 · 단계: Phase 0 / Week 1 기능 테스트(user) · 결과: **해결(리포 무수정, 로컬 환경 설정으로)**

`CLAUDE.md`의 유일한 검증 루프(`./gradlew test`)가 도는지 처음 로컬 검증하는 자리였는데, 코드가 아니라 **로컬 Docker 툴체인** 때문에 두 겹의 문제로 막혔다. 아래는 증상 → 시도 → 원인 → 해결 순서.

## 1. 증상 (초기)

```
CodelearnApplicationTests > contextLoadsAndHealthIsUp() FAILED
  Caused by: java.lang.IllegalStateException at DockerClientProviderStrategy.java:277
```
Testcontainers가 "유효한 Docker 환경을 못 찾음". 두 번째 테스트는 첫 context 로드 실패가 캐시돼 연쇄 실패.

## 2. 조사 타임라인 (시도한 것들)

1. **Docker 미기동 의심** → `docker info`는 정상(Server 29.6.1, context `desktop-linux`). 소켓(`/var/run/docker.sock` 심링크, `~/.docker/run/docker.sock`)도 존재. 재실행하니 에러가 바뀜:
   `ContainerFetchException → BadRequestException (Status 400)` — 소켓엔 붙었고 `/info`에서 400.

2. **400 본문이 특이** — 정상 에러(`{"message":...}`)가 아니라 **거의 빈 Info JSON에 `Labels`만 실제값**(`com.docker.desktop.address=...docker-cli.sock`). Docker Desktop **프록시 계층**이 주는 스텁 응답으로 판단.

3. **가설 소거 (curl로 정밀 재현)**:
   - `/info`를 curl 단발로 치면 **모든 API 버전에서 200**. 데몬 자체는 건강.
   - 헤더(Content-Type/Accept/UA), HTTP/1.0, GET+body, 버전 프리픽스 — **전부 200**. 요청 형태 문제 아님.
   - 프록시 env·`~/.docker/config.json` proxies — **비어 있음**. 프록시 아님.
   - Testcontainers 버전도 무관: **1.19.8(docker-java 3.3.6) / 1.20.6(3.4.1) / 1.21.3(3.4.2) 전부 동일 400**.

4. **진짜 방아쇠 = keep-alive 커넥션 재사용**: `_ping` 다음 `/info`를 **같은 연결로** 파이프라인하면(=docker-java 동작) 두 번째 요청이 **400/500**. 모든 Desktop 소켓에서 재현:
   ```
   /var/run/docker.sock          → 500, 400
   ~/.docker/run/docker.sock     → 500, 400
   docker.raw.sock               → 200, 400
   ```
   curl 단발은 연결마다 새로 열어서 통과했던 것. **→ 근본 원인 #1: Docker Desktop 29.6.1 소켓 프록시의 keep-alive 버그.**

5. **Colima(네이티브 dockerd)로 전환** → 같은 keep-alive 프로브가 **200/200**. #1 해결. 그런데 **가려져 있던 두 번째 문제**가 드러남:
   ```
   Status 400: client version 1.32 is too old. Minimum supported API version is 1.40
   ```
   **→ 근본 원인 #2: docker-java가 API 1.32로 협상 → Colima dockerd(Docker 29, 최소 API 1.40)가 거부.**

6. **원인 #2 우회 시도**:
   - `DOCKER_API_VERSION=1.44` env → **무효**(Gradle 데몬/워커로 전파 안 됨, 또는 docker-java 미반영).
   - build.gradle.kts `environment("DOCKER_API_VERSION","1.44")` 주입 → **무효**(여전히 1.32).
   - Testcontainers 1.20.6/1.21.3 업그레이드 → **무효**(버전 무관, 여전히 1.32).
   - **`systemProperty("api.version","1.44")`(테스트 JVM 시스템 프로퍼티) → 성공.** `JAVA_TOOL_OPTIONS="-Dapi.version=1.44"`로도 성공.
   - (properties 파일 `api.version`은 docker-java로 전달 안 됨.)

7. **Ryuk 소켓 마운트 문제**: 위까지 하면 컨테이너는 뜨지만 clean 터미널에선
   ```
   Status 500: error while creating mount source path '/Users/d/.colima/default/docker.sock':
   mkdir ...: operation not supported
   ```
   Ryuk가 **호스트 소켓 경로**를 마운트하려다 실패(Colima VM 안 실제 소켓은 `/var/run/docker.sock`). **`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`(env)** 필요. (properties `docker.socket.override`는 미반영 — env여야 함.)

## 3. 근본 원인 (두 겹)

| # | 원인 | 성격 |
|---|---|---|
| 1 | **Docker Desktop 29.6.1** 소켓 프록시의 **HTTP keep-alive 재사용 버그** — 재사용 연결의 2번째 요청을 400/500 | 벤더 툴 특정 버전 회귀 |
| 2 | 번들 **docker-java가 API 1.32로 협상** → 최신 dockerd(min API 1.40) 거부 | 클라이언트-데몬 버전 갭 |

**코드·스키마·마이그레이션·Testcontainers 선택은 모두 무죄.** #1이 #2를 가리고 있어 진단이 길어졌다.

## 4. 해결 (리포 무수정 — 전부 로컬 환경 설정)

Docker Desktop을 버리고 **Colima(네이티브 dockerd)** 사용:

- `brew install colima docker docker-compose` → Docker Desktop 종료 → `colima start`
  (재부팅 자동기동: `brew services start colima`)
- `~/.testcontainers.properties`:
  ```
  docker.host=unix:///Users/d/.colima/default/docker.sock
  ```
- `~/.gradle/init.gradle.kts` (머신 전역, test 태스크 한정 — 다른 엔진/CI엔 무해):
  ```kotlin
  allprojects {
      tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
          systemProperty("api.version", "1.44")
          environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
      }
  }
  ```

**결과:** clean 터미널에서 `./gradlew test` → **BUILD SUCCESSFUL, 2/2 통과**(Flyway V1/V2까지 실 Postgres 검증). `build.gradle.kts` 등 커밋 대상 파일 변경 0.

## 5. 교훈 / 참고

- **"Docker" ≠ "Docker Desktop".** Desktop은 맥/윈도 GUI 래퍼일 뿐, 표준 엔진은 dockerd. Colima는 같은 dockerd를 Lima VM에서 돌린다 → Testcontainers·CLI·이미지 전부 동일.
- **CI 영향 없음.** GitHub Actions `ubuntu-latest`는 **네이티브 dockerd**라 #1(keep-alive)·#2(API 최소버전 낮음) 모두 무관. 이 문제는 이 맥 로컬 한정.
- 진단 팁: `_ping`+`/info`를 **한 연결로 파이프라인**해 재현.
  ```
  printf 'GET /_ping HTTP/1.1\r\nHost: localhost\r\n\r\nGET /info HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' | nc -U <socket> | grep 'HTTP/1.1'
  ```
  두 줄 다 200이어야 정상.
- 이 사례는 PROJECT_SPEC Week 6 "겪은 문제 기록"(면접 서사)의 후보 → 요약을 `docs/decisions.md`에도 남길지 검토.
