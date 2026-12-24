plugins { id("modsync.conventions"); `java-library`; application }
dependencies {
    implementation(project(":modsync-client"))
    implementation("org.jline:jline:4.7.1")
    implementation("info.picocli:picocli:4.7.7")
}
application {
    mainClass.set("de.alexandermora.modsync.client.tui.InteractiveKt")
    // JLine calls native code; `modsync interactive` passes the same option to its own child JVM.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}
// The launcher smoke test runs the start scripts of the installed distribution.
tasks.test {
    inputs.files(tasks.installDist).withPropertyName("installedDistribution").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("modsync.tui.install", tasks.installDist.get().destinationDir.absolutePath)
}
