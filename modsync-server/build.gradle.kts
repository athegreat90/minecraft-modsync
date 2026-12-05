plugins { id("modsync.conventions"); kotlin("plugin.serialization"); `java-library`; kotlin("plugin.spring"); kotlin("plugin.jpa"); id("org.springframework.boot") }
dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    // Boot 4.2.0 manages Tomcat 11.0.27, which Grype flags with 2 critical and 6 high CVEs fixed in 11.0.29. Remove when the Boot BOM catches up.
    constraints {
        listOf("core", "el", "websocket").forEach { implementation("org.apache.tomcat.embed:tomcat-embed-$it:11.0.29") }
    }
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
val frontendDir = rootProject.layout.projectDirectory.dir("frontend")
val npm = if (System.getProperty("os.name").lowercase().contains("win")) "npm.cmd" else "npm"
val installFrontend = tasks.register<Exec>("installFrontend") {
    workingDir = frontendDir.asFile
    commandLine(npm, "ci", "--no-audit", "--no-fund")
    inputs.file(frontendDir.file("package-lock.json"))
    outputs.dir(frontendDir.dir("node_modules"))
}
val buildFrontend = tasks.register<Exec>("buildFrontend") {
    dependsOn(installFrontend)
    workingDir = frontendDir.asFile
    commandLine(npm, "run", "build")
    inputs.files(frontendDir.file("package.json"), frontendDir.file("angular.json"), frontendDir.file("tsconfig.json"), frontendDir.file("tsconfig.app.json"))
    inputs.dir(frontendDir.dir("src"))
    inputs.dir(frontendDir.dir("public"))
    outputs.dir(frontendDir.dir("dist"))
}
if (!project.hasProperty("withoutFrontend")) {
    tasks.processResources {
        dependsOn(buildFrontend)
        from(frontendDir.dir("dist")) { into("static/ui") }
    }
}
