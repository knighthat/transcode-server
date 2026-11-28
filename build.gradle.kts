plugins {
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.spring") version "2.4.10"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "me.knighthat"
version = "0.1.0"

// The Boot BOM pins an older Kotlin; keep the runtime in step with the compiler.
extra["kotlin.version"] = "2.4.10"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Deliberately no jackson-module-kotlin: on Java 21 it takes kotlin-reflect locks inside Jackson's
    // synchronized serializer cache, which pins every virtual-thread carrier and deadlocks the server.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.flywaydb:flyway-core")
    implementation("org.xerial:sqlite-jdbc")

    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        // The tests use real collaborators and small fakes; Mockito would only add a JVM self-attach agent.
        exclude(group = "org.mockito")
    }
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
        // Lets Jackson rebuild the stored pipeline state from constructor parameter names.
        javaParameters = true
        allWarningsAsErrors = false
    }
}

// One artifact in build/libs: the executable jar.
tasks.jar {
    enabled = false
}

tasks.test {
    useJUnitPlatform()
    // A hung ffmpeg or socket must fail a test, not the whole build.
    systemProperty("junit.jupiter.execution.timeout.default", "3 m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    testLogging {
        events("failed", "skipped")
        if (providers.gradleProperty("verboseTests").isPresent) events("started", "passed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
