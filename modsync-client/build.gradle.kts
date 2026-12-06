plugins { id("modsync.conventions"); kotlin("plugin.serialization"); `java`; application; id("org.graalvm.buildtools.native") }
dependencies {
    implementation(project(":modsync-protocol"))
    implementation(project(":modsync-scanner"))
    implementation("info.picocli:picocli:4.7.7")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
    implementation(project(":modsync-resolver"))
}
// The release version reaches the JVM and native binary as a resource; it is not Protocol.COMPONENT_VERSION.
tasks.processResources {
    val releaseVersion = project.version.toString()
    inputs.property("releaseVersion", releaseVersion)
    doLast { destinationDir.resolve("modsync-version.properties").writeText("version=$releaseVersion\n") }
}
application { mainClass.set("de.alexandermora.modsync.client.ClientKt") }
graalvmNative {
    binaries {
        named("main") {
            imageName.set("modsync")
            mainClass.set(application.mainClass)
            sharedLibrary.set(false)
            buildArgs.add("--no-fallback")
        }
    }
}
dependencies { testImplementation(project(":modsync-test-fixtures")) }
