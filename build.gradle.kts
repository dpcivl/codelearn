// Gradle Kotlin DSL (build.gradle.kts) is used: type-safe build config with
// first-class IDE completion — the modern Spring Boot default. Groovy would work
// equally; this is a minor preference in favor of tooling support.

plugins {
    java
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
}
