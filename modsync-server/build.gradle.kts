import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.security.MessageDigest
import javax.inject.Inject

plugins { id("modsync.conventions"); kotlin("plugin.serialization"); `java-library`; kotlin("plugin.spring"); kotlin("plugin.jpa"); id("org.springframework.boot") }
dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    // Boot 4.2.0 manages Tomcat 11.0.27, which Grype flags with 2 critical and 6 high CVEs fixed in 11.0.29. Remove when the Boot BOM catches up.
    constraints {
        listOf("core", "el", "websocket").forEach { implementation("org.apache.tomcat.embed:tomcat-embed-$it:11.0.29") }
    }
    implementation("org.springframework.boot:spring-boot-starter-log4j2")
    modules {
        module("org.springframework.boot:spring-boot-starter-logging") {
            replacedBy("org.springframework.boot:spring-boot-starter-log4j2", "Keep a single provider without the Logback vendor test utility")
        }
    }
    testImplementation("org.apache.logging.log4j:log4j-core")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.anthropic:anthropic-java:3.16.0")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation(project(":modsync-protocol"))
    implementation(project(":modsync-modrinth"))
    implementation(project(":modsync-curseforge"))
    implementation(project(":modsync-resolver"))
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    implementation("org.flywaydb:flyway-mysql")
    runtimeOnly("org.mariadb.jdbc:mariadb-java-client:4.0.0")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-mariadb")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testRuntimeOnly("org.mariadb.jdbc:mariadb-java-client:4.0.0")
}
tasks.jar { enabled = false }
dependencies { testImplementation(project(":modsync-test-fixtures")) }
tasks.bootJar { archiveFileName.set("modsync-server.jar") }
tasks.processResources { from(rootProject.file("docs/architecture/openapi.json")) }

// The Angular administration UI is built once by npm and packaged under /ui in the server jar (no Node at runtime).
// Pass -PwithoutFrontend to skip it, for example when only Kotlin is being compiled.
@CacheableTask
abstract class BuildFrontendTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations
    @get:Internal abstract val frontendDir: DirectoryProperty
    @get:Input abstract val npmExecutable: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val packageJson: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val packageLock: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val angularJson: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tsconfigJson: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tsconfigAppJson: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val srcDir: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val publicDir: DirectoryProperty
    @get:OutputDirectory abstract val distDir: DirectoryProperty

    @TaskAction
    fun build() {
        val dir = frontendDir.get().asFile
        val npm = npmExecutable.get()
        val lockBytes = packageLock.get().asFile.readBytes()
        val lockDigest = MessageDigest.getInstance("SHA-256").digest(lockBytes).joinToString("") { "%02x".format(it) }
        val marker = dir.resolve("node_modules/.modsync-lock.sha256")
        if (!marker.isFile || marker.readText().trim() != lockDigest) {
            execOperations.exec {
                workingDir = dir
                commandLine(npm, "ci", "--no-audit", "--no-fund")
            }
            marker.parentFile.mkdirs()
            marker.writeText("$lockDigest\n")
        }
        execOperations.exec {
            workingDir = dir
            commandLine(npm, "run", "build")
        }
    }
}

val baseFrontendDir = rootProject.layout.projectDirectory.dir("frontend")
val npm = if (providers.systemProperty("os.name").getOrElse("").lowercase().contains("win")) "npm.cmd" else "npm"
val installFrontend = tasks.register<Exec>("installFrontend") {
    workingDir = baseFrontendDir.asFile
    commandLine(npm, "ci", "--no-audit", "--no-fund")
    inputs.file(baseFrontendDir.file("package-lock.json"))
    outputs.dir(baseFrontendDir.dir("node_modules"))
}
val buildFrontend = tasks.register<BuildFrontendTask>("buildFrontend") {
    mustRunAfter(installFrontend)
    frontendDir.set(baseFrontendDir)
    npmExecutable.set(npm)
    packageJson.set(baseFrontendDir.file("package.json"))
    packageLock.set(baseFrontendDir.file("package-lock.json"))
    angularJson.set(baseFrontendDir.file("angular.json"))
    tsconfigJson.set(baseFrontendDir.file("tsconfig.json"))
    tsconfigAppJson.set(baseFrontendDir.file("tsconfig.app.json"))
    srcDir.set(baseFrontendDir.dir("src"))
    publicDir.set(baseFrontendDir.dir("public"))
    distDir.set(baseFrontendDir.dir("dist"))
}
if (!project.hasProperty("withoutFrontend")) {
    tasks.processResources {
        dependsOn(buildFrontend)
        from(baseFrontendDir.dir("dist")) { into("static/ui") }
    }
}

// The native image is built only on request (-PnativeServer, used by the native-server workflow). Applying the plugin always would add
// AOT and reachability-metadata tasks to every `check` and to the JVM release, which this module must not pay for.
if (providers.gradleProperty("nativeServer").isPresent) {
    apply(plugin = "org.graalvm.buildtools.native")
    configure<org.graalvm.buildtools.gradle.dsl.GraalVMExtension> {
        binaries {
            named("main") {
                imageName.set("modsync-server")
                mainClass.set("de.alexandermora.modsync.server.ServerApplicationKt")
                sharedLibrary.set(false)
                // Caps the builder heap so the build fits a 16 GB hosted runner (uncapped it peaked at 16.2 GiB on a larger machine).
                buildArgs.add("-J-Xmx10g")
                // The plain jar is disabled (only bootJar is published), so the module's own classes join the classpath directly.
                classpath.from(sourceSets.main.get().output)
            }
        }
    }
}
