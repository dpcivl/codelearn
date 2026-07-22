// Gradle Kotlin DSL (build.gradle.kts) is used: type-safe build config with
// first-class IDE completion — the modern Spring Boot default. Groovy would work
// equally; this is a minor preference in favor of tooling support.

plugins {
    java
    jacoco
    id("org.springframework.boot") version "3.3.4"
    id("io.spring.dependency-management") version "1.1.6"
}

group = "com.codelearn"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // --- Web / persistence / ops (Week 1 approved deps) ---
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // --- pgvector native JPA mapping (Hibernate 6.4+ vector module) ---
    // Version pinned to the Hibernate ORM version managed by Spring Boot 3.3.4,
    // since the Boot BOM does not manage hibernate-vector itself.
    implementation("org.hibernate.orm:hibernate-vector:6.5.3.Final")

    // --- Flyway (pure-SQL migrations); Postgres support is a separate module in Flyway 10+ ---
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")

    // --- PostgreSQL JDBC driver ---
    runtimeOnly("org.postgresql:postgresql")

    // --- Test: Spring + Testcontainers (pgvector image; NOT H2) ---
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")

    // NOTE: No LLM/Claude SDK in Week 1 (that is Week 2+). No embedding client (Week 3+).
    // No Lombok (kept minimal).
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Report-only, always-on coverage (backlog: "JaCoCo 커버리지 상시화"). `./gradlew test`
    // now produces an HTML+XML coverage report as a side effect, with no build-breaking
    // threshold -- see jacocoTestReport below. finalizedBy (not dependsOn on test itself)
    // so the report still gets generated even when some tests fail.
    finalizedBy(tasks.jacocoTestReport)
}

// JaCoCo tool version left at the Gradle-8.10.2-bundled default (0.8.12), which already
// supports Java 21 bytecode -- no need to pin an external coordinate.
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        html.required.set(true)
        xml.required.set(true)
    }
    // Light, justified exclusions only -- not a way to hide untested code:
    //   - CodelearnApplication: Spring Boot main()/@SpringBootApplication bootstrap, no
    //     branching logic of our own to cover.
    //   - web/dto/**: plain Java records used as request/response DTOs, no logic.
    // Everything else (service/, llm/, indexing/, domain/, repository/, web/ controllers)
    // stays fully in the report.
    classDirectories.setFrom(
        classDirectories.files.map {
            fileTree(it) {
                exclude(
                    "com/codelearn/CodelearnApplication.class",
                    "com/codelearn/web/dto/**",
                )
            }
        }
    )
}

// --- Week 6: React frontend (Vite) build integration ------------------------------
//
// Design doc week6-frontend-react.md §②-3-B. HARD RULE this section exists to protect:
// `./gradlew test` must stay green on a machine with no Node installed. So none of the
// tasks below are wired into `test`'s dependency graph -- only into `bootJar`
// (packaging), which is a separate concern ("build a runnable jar") from "run the test
// suite". `sourceSets.main.resources.srcDir(...)` below only *declares a directory
// path*; it does not itself create a task dependency, so `processResources`/`test` can
// still run against an empty/missing `build/frontend-dist` with no failure -- verified
// via `./gradlew test --dry-run` during implementation (no npm/node task appears in the
// graph).
val frontendDir = file("frontend")

// `-PskipFrontendNpm` (set by the Dockerfile's `frontend-build` stage, which already
// produced `frontend/dist` itself) skips re-invoking npm here entirely -- the JDK-only
// Docker build stage has no Node available anyway.
val skipFrontendNpm = project.hasProperty("skipFrontendNpm")

val npmInstall = tasks.register<Exec>("npmInstall") {
    onlyIf { !skipFrontendNpm }
    workingDir = frontendDir
    commandLine("npm", "ci")
    inputs.file(frontendDir.resolve("package-lock.json"))
    outputs.dir(frontendDir.resolve("node_modules"))
}

val npmRunBuild = tasks.register<Exec>("npmRunBuild") {
    onlyIf { !skipFrontendNpm }
    dependsOn(npmInstall)
    workingDir = frontendDir
    commandLine("npm", "run", "build")
    inputs.dir(frontendDir.resolve("src"))
    inputs.file(frontendDir.resolve("index.html"))
    inputs.file(frontendDir.resolve("vite.config.ts"))
    inputs.file(frontendDir.resolve("tsconfig.json"))
    outputs.dir(frontendDir.resolve("dist"))
}

// The task `bootJar` actually depends on. Copies the Vite build output into
// `build/frontend-dist/static` -- the `static/` nesting matters: Spring Boot's static
// resource handler only serves classpath:/static|public|resources|META-INF/resources,
// literally by that directory name (a plain `frontend-dist/index.html` with no `static/`
// wrapper would land at the classpath *root* and never be served -- caught during
// implementation via a real `./gradlew bootJar` + `curl localhost:8080/` smoke check,
// see ⑥ manual verification log).
tasks.register<Copy>("buildFrontend") {
    onlyIf { !skipFrontendNpm }
    dependsOn(npmRunBuild)
    from(frontendDir.resolve("dist"))
    into(layout.buildDirectory.dir("frontend-dist/static"))
}

sourceSets {
    main {
        resources {
            srcDir(layout.buildDirectory.dir("frontend-dist"))
        }
    }
}

// `mustRunAfter` (ordering only), NOT `dependsOn` -- this fixes Gradle's "implicit
// dependency" validation warning (both tasks touch build/frontend-dist) WITHOUT pulling
// buildFrontend into every task that happens to consume main's resources (which would
// include `test`, breaking the Node-independence hard rule above). Only `bootJar`
// itself gets the real `dependsOn`.
// IMPORTANT: this ordering constraint means `processResources`/`jar` run standalone (e.g.
// `./gradlew jar` or `./gradlew processResources` alone) will NOT trigger `buildFrontend`
// -- packaging with the frontend bundle included must always go through `bootJar` (or
// `build`, which depends on it). Running `jar`/`processResources` in isolation can copy a
// stale or missing `build/frontend-dist` into the output.
tasks.named("processResources") {
    mustRunAfter("buildFrontend")
}

tasks.named("bootJar") {
    dependsOn("buildFrontend")
}
