plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

group = "org.stuvvion"
version = "0.1.0-SNAPSHOT"
description = "StuvGraph 2: CMS headless reactivo (REST + GraphQL) con IA sobre Amazon Bedrock"

kotlin {
    jvmToolchain((findProperty("javaVersion") as String? ?: System.getenv("JAVA_VERSION") ?: "25").toInt())
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

repositories { mavenCentral() }

dependencyManagement {
    imports {
        mavenBom(libs.spring.ai.bom.get().toString())
        mavenBom(libs.aws.bom.get().toString())
    }
}

dependencies {
    // Web reactivo (WebFlux obligatorio: no añadir spring-boot-starter-web)
    implementation(libs.boot.webflux)
    implementation(libs.boot.webclient)
    implementation(libs.boot.validation)
    implementation(libs.boot.security)
    implementation(libs.boot.oauth2.resource.server)
    implementation(libs.boot.actuator)
    implementation(libs.boot.graphql)
    implementation(libs.springdoc.webflux.ui)

    // Persistencia reactiva: R2DBC. JDBC existe SOLO para que Flyway migre.
    implementation(libs.boot.data.r2dbc)
    implementation(libs.r2dbc.postgresql)
    implementation(libs.boot.flyway)
    implementation(libs.flyway.postgresql)
    implementation(libs.postgresql.jdbc)

    // IA (Amazon Bedrock: Converse para texto/visión, Titan para embeddings) y medios (S3)
    implementation(libs.spring.ai.bedrock.converse)
    implementation(libs.spring.ai.bedrock)
    implementation(libs.aws.s3)

    implementation(libs.micrometer.prometheus)
    implementation(libs.jackson.kotlin)
    implementation(libs.kotlin.reflect)
    implementation(libs.caffeine)
    implementation(libs.reactor.kotlin)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.reactor)

    testImplementation(libs.boot.test)
    testImplementation(libs.reactor.test)
    testImplementation(libs.graphql.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.security.test)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.archunit.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test { useJUnitPlatform { excludeTags("integration") } }

// Requiere Docker (Testcontainers con pgvector). Ejecutar: ./gradlew integrationTest
tasks.register<Test>("integrationTest") {
    description = "Pruebas de integración con PostgreSQL + pgvector real (Testcontainers)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    shouldRunAfter(tasks.test)
}

tasks.bootJar { archiveFileName.set("stuvgraph-api.jar") }
