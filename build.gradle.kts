import java.security.MessageDigest
import javax.inject.Inject

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "me.knighthat"
version = "0.1.0"

/*
 * The ffmpeg that is put next to the server: a shared GPL build for linux x86_64 from FFmpeg-Builds (formerly BtbN).
 * To change it, take the release tag, the file name and its line in the release's checksums.sha256. Only the
 * last build of each month is kept (for two years); daily builds disappear after 14 days.
 */
val ffmpegRelease = "autobuild-2026-11-28-13-45"
val ffmpegBuild = "ffmpeg-n9.1-6-gb2efecda3d-linux64-gpl-shared-9.1"
val ffmpegSha256 = "a207ab53b600655f9cd70580bc555adc6e7bcc8c32ac476599f6b7a926bfa928"

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository {
            ivy {
                url = uri("https://github.com/FFmpeg-Builds/FFmpeg-Builds/releases/download")
                patternLayout { artifact("[revision]/[module].[ext]") }
                metadataSources { artifact() }
            }
        }
        filter { includeGroup("ffmpeg-builds") }
    }
}

val ffmpegArchive = configurations.create("ffmpegArchive") { isTransitive = false }

dependencies {
    ffmpegArchive("ffmpeg-builds:$ffmpegBuild:$ffmpegRelease@tar.xz")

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

/** Checks the downloaded archive and unpacks what the server needs of it into an FFMPEG_HOME. */
abstract class UnpackFfmpeg : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: ConfigurableFileCollection

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun unpack() {
        val source = archive.singleFile
        val actual = hash(source)
        if (actual != sha256.get()) {
            throw GradleException("$source has SHA-256 $actual, expected ${sha256.get()}")
        }
        val unpacked = temporaryDir.resolve("unpacked")
        val home = output.get().asFile
        files.delete { delete(unpacked, home) }
        unpacked.mkdirs()
        exec.exec {
            commandLine("tar", "-xJf", source.absolutePath, "-C", unpacked.absolutePath, "--strip-components=1")
        }

        // Of the libraries only the names the loader asks for (libx.so.N) are needed, as regular files. The
        // programs find them in ../lib.
        val libraries = unpacked.resolve("lib").listFiles()!!.filter { it.name.matches(Regex("lib.+\\.so\\.\\d+")) }
        val programs = listOf("bin/ffmpeg", "bin/ffprobe")
        for (name in programs + "LICENSE.txt" + libraries.map { "lib/${it.name}" }) {
            unpacked.resolve(name).copyTo(home.resolve(name))
        }
        programs.forEach {
            check(home.resolve(it).setExecutable(true, false)) { "Cannot make $it executable" }
        }
        files.delete { delete(unpacked) }
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/*
 * `./gradlew assemble` lays out what a server needs:
 *   build/start.sh           launch script
 *   build/transcode-server/  the executable jar
 *   build/ffmpeg/            the pinned ffmpeg, the script's default FFMPEG_HOME
 */
val ffmpegHome = layout.buildDirectory.dir("ffmpeg")

val unpackFfmpeg = tasks.register<UnpackFfmpeg>("unpackFfmpeg") {
    // -PffmpegArchive=<file> supplies the same archive from disk, for builds that cannot download it.
    val local = providers.gradleProperty("ffmpegArchive")
    if (local.isPresent) archive.from(local.get()) else archive.from(ffmpegArchive)
    sha256 = ffmpegSha256
    output = ffmpegHome
}

val launchScript = tasks.register("launchScript") {
    val source = layout.projectDirectory.file("src/dist/start.sh")
    val target = layout.buildDirectory.file("start.sh")
    inputs.file(source)
    outputs.file(target)
    doLast {
        val script = target.get().asFile
        source.asFile.copyTo(script, overwrite = true)
        check(script.setExecutable(true, false)) { "Cannot make $script executable" }
    }
}

tasks.bootJar {
    destinationDirectory = layout.buildDirectory.dir("transcode-server")
    archiveFileName = "transcode-server.jar"
}

tasks.assemble {
    dependsOn(unpackFfmpeg, launchScript)
}

// One jar only: the executable one.
tasks.jar {
    enabled = false
}

tasks.test {
    useJUnitPlatform()
    // The tests run the pinned ffmpeg.
    dependsOn(unpackFfmpeg)
    systemProperty("transcode.test.ffmpeg-home", ffmpegHome.get().asFile.absolutePath)
    // A hung ffmpeg or socket must fail a test, not the whole build.
    systemProperty("junit.jupiter.execution.timeout.default", "3 m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    testLogging {
        events("failed", "skipped")
        if (providers.gradleProperty("verboseTests").isPresent) events("started", "passed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
