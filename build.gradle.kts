plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "me.knighthat"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Deliberately no Jackson Kotlin module. The Jackson 2 one took kotlin-reflect locks inside a synchronized
    // serializer cache, which on Java 21 pinned every virtual-thread carrier and deadlocked the server.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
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
