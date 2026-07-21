# Multi-stage build (design doc week5-deployment.md §2.b). "Blindly-writable" scope
# only: build a deployable image for this repo's own boot jar. No secrets are ever
# baked into either stage -- API keys/DB password are injected at container run time via
# env vars (docker-compose.prod.yml `env_file: .env`), never via ARG/ENV here.

# ---- Frontend build stage ---------------------------------------------------
# React/Vite build (design doc week6-frontend-react.md §②-3-D). Kept as its own stage,
# separate from the JDK `build` stage below -- Node is NEVER installed into the `build`
# stage, and the final `runtime` stage doesn't even see this stage's base image. Only
# the built static files (`dist/`) cross the stage boundary via `COPY --from=`.
FROM node:20-alpine AS frontend-build
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# ---- Build stage -----------------------------------------------------------
# Uses the Gradle wrapper (not a pinned `gradle:` image) so the exact Gradle version this
# repo already commits to (gradle/wrapper/gradle-wrapper.properties) is what builds the
# jar -- same reproducibility argument as running ./gradlew locally/in CI (ci.yml).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

# Copy build config first so Gradle's dependency-download layer is cached across builds
# that only change application source.
COPY gradlew build.gradle.kts settings.gradle.kts ./
COPY gradle ./gradle
RUN chmod +x gradlew
COPY src ./src

# Pre-built frontend output, placed exactly where build.gradle.kts's `buildFrontend` task
# would have put it itself (`static/` nesting matters -- see that task's comment) --
# `-PskipFrontendNpm=true` below tells Gradle not to re-run npm (this JDK-only stage has
# no Node anyway, design doc §②-3-D).
COPY --from=frontend-build /workspace/frontend/dist ./build/frontend-dist/static

# -x test: this stage's only job is producing the jar. The test suite already gates
# every commit via the existing `ci.yml` workflow -- re-running it inside the image build
# would duplicate that gate, not add a new one, and slows down every image build/publish.
# --no-daemon: don't leave a background Gradle daemon running in this throwaway container.
RUN ./gradlew bootJar --no-daemon -x test -PskipFrontendNpm=true

# ---- Runtime stage -----------------------------------------------------------
# JRE only (no JDK/Gradle shipped) -- smaller image, smaller attack surface (design §2.b).
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

# curl is needed for the HEALTHCHECK below; the JRE base image does not include it by
# default. Trade-off called out as open in the design doc (§2.b) -- resolved here in favor
# of a plain `curl -f` check over hand-writing a Java HTTP client, for clarity.
RUN apt-get update \
    && apt-get install --no-install-recommends -y curl \
    && rm -rf /var/lib/apt/lists/*

# Non-root user: standard container hardening, limits blast radius if the container is
# ever compromised (design §2.b).
RUN groupadd --system codelearn && useradd --system --gid codelearn --no-create-home codelearn

COPY --from=build /workspace/build/libs/*.jar app.jar
RUN chown codelearn:codelearn app.jar
USER codelearn

EXPOSE 8080

# Liveness signal for docker/compose (design §2.f). No -Xmx here: Java 21's container
# awareness (cgroup memory/CPU detection, on by default since JDK 10) sizes the heap from
# whatever memory limit the container is actually run with (docker-compose.prod.yml /
# `docker run --memory=`), so the image itself does not hardcode an assumption about the
# VPS's RAM.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl --fail --silent http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
