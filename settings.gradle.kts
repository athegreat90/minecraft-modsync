// MAVEN_MIRROR_URL is set only for the disposable integration test images, because Maven Central rate-limits shared CI
// addresses. The mirror is searched first and dependency verification still checks every artifact.
pluginManagement { includeBuild("build-logic"); repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; mavenCentral() } }
rootProject.name = "minecraft-modsync"
include("modsync-domain", "modsync-protocol", "modsync-modrinth", "modsync-curseforge", "modsync-scanner", "modsync-resolver", "modsync-agent", "modsync-client", "modsync-client-tui", "modsync-server", "modsync-test-fixtures")
